$ErrorActionPreference = 'Continue'
$here = $PSScriptRoot
$work = $env:RUNNER_TEMP
$java = "$env:JAVA_HOME_17_X64\bin\java.exe"
$jar = if ($env:LIBRARY_JAR) { $env:LIBRARY_JAR } else { "$env:GITHUB_WORKSPACE\build\libs\docker-java-standalone.jar" }
$env:WSL_UTF8 = $null

function Root([string]$command) { wsl -d Ubuntu-24.04 -u root -e bash -c $command }

function RootScript([string]$text) {
    [IO.File]::WriteAllText("$work\script.sh", $text.Replace("`r", ''))
    $path = wsl -d Ubuntu-24.04 -u root -e wslpath -a "$work\script.sh".Replace('\', '/')
    wsl -d Ubuntu-24.04 -u root -e bash $path
}

function UserScript([string]$text) {
    [IO.File]::WriteAllText("$work\user.sh", $text.Replace("`r", ''))
    $path = wsl -d Ubuntu-24.04 -u root -e wslpath -a "$work\user.sh".Replace('\', '/')
    wsl -d Ubuntu-24.04 -e bash $path
}

function Install-Ubuntu([string]$user = 'alice') {
    wsl --install -d Ubuntu-24.04 --no-launch | Out-Null
    RootScript @"
useradd --badname -m -s /bin/bash -G sudo '$user'
printf '[boot]\nsystemd=true\n[user]\ndefault=$user\n' > /etc/wsl.conf
"@
    wsl --terminate Ubuntu-24.04 | Out-Null
    "default user: $(wsl -d Ubuntu-24.04 -e whoami)"
}

function Install-Docker {
    RootScript "curl -fsSL https://get.docker.com | sh > /tmp/install.log 2>&1; docker version --format 'installed docker {{.Server.Version}}'; docker create --name already-here hello-world"
}

function Snapshot([string]$name) {
    RootScript @'
echo '--- sudoers'; ls -la /etc/sudoers.d /etc/sudoers | grep -v ' [.][.]$'; sha256sum /etc/sudoers.d/* /etc/sudoers
echo '--- packages'; dpkg-query -W | sha256sum; dpkg-query -W | wc -l
echo '--- listeners'; ss -tlnH | sort
echo '--- etc'; find /etc | sort | sha256sum; find /etc -type f -print0 | sort -z | xargs -0 sha256sum | sha256sum
echo '--- docker'; systemctl is-active docker docker.socket; pgrep -a dockerd; pgrep -a socat; command -v socat; getent group docker
'@ | Set-Content "$work\$name.txt"
    (Get-NetTCPConnection -State Listen | Where-Object { $_.LocalPort -ge 2375 -and $_.LocalPort -le 3374 } | ForEach-Object { "windows listens $($_.LocalAddress):$($_.LocalPort)" }) | Add-Content "$work\$name.txt"
}

function Compare-Snapshots([string]$before, [string]$after) {
    $diff = Compare-Object (Get-Content "$work\$before.txt") (Get-Content "$work\$after.txt")
    if ($diff) { "SNAPSHOT DIFFERS"; $diff | ForEach-Object { "$($_.SideIndicator) $($_.InputObject)" } } else { "SNAPSHOT UNCHANGED" }
}

# The runner is an elevated administrator, for whom the library uses native Windows Docker, so the
# program runs with a basic user's token, and with redirected streams, so without a console.
function Run-Library([string]$name, [string]$settings = '') {
    "===== $name [$settings]"
    $log = "$work\$name.log"
    $cp = "$jar;$work\classes"
    @"
"$java" $settings -cp "$cp" RealWsl < NUL > "$log" 2>&1
echo exit %errorlevel% > "$log.done"
"@ | Set-Content "$work\$name.cmd" -Encoding ascii
    runas /trustlevel:0x20000 "cmd /c $work\$name.cmd" | Out-Null
    for ($i = 0; $i -lt 900 -and -not (Test-Path "$log.done"); $i++) { Start-Sleep 1 }
    Get-Content $log | Where-Object { $_ -notmatch 'DEBUG|Pull' }
    if (Test-Path "$log.done") { Get-Content "$log.done" } else { "TIMED OUT" }
}

function Block-Port2375 {
    $global:blocker = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 2375); $global:blocker.Start()
    'another Windows program now holds port 2375'
}

New-Item -ItemType Directory -Force "$work\classes" | Out-Null
& "$env:JAVA_HOME_17_X64\bin\javac.exe" -cp $jar -d "$work\classes" "$here\RealWsl.java"
