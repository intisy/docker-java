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
function Start-Library([string]$name, [string]$settings = '') {
    Write-Host "===== $name [$settings]"
    $script:log = "$work\$name.log"
    Remove-Item $log, "$log.done" -ErrorAction SilentlyContinue
    @"
"$java" $settings -cp "$jar;$work\classes" RealWsl < NUL > "$log" 2>&1
echo exit %errorlevel% > "$log.done"
"@ | Set-Content "$work\$name.cmd" -Encoding ascii
    runas /trustlevel:0x20000 "cmd /c $work\$name.cmd" | Out-Null
}

function Wait-For([string]$text, [int]$seconds = 900) {
    for ($i = 0; $i -lt $seconds; $i++) {
        if ((Test-Path "$log.done") -or ($text -and (Get-Content $log -Raw -ErrorAction SilentlyContinue) -match $text)) { break }
        Start-Sleep 1
    }
    $script:out = (Get-Content $log | Where-Object { $_ -notmatch 'Pull' }) -join "`n"
    Write-Host (($out -split "`n" | Where-Object { $_ -notmatch 'DEBUG|WINDOWS.*:(135|445|5985|47001|49\d\d\d|139|5040)\s' }) -join "`n")
    if (-not $text) { Assert 'the program ended' (Test-Path "$log.done") }
}

function Run-Library([string]$name, [string]$settings = '') { Start-Library $name $settings; Wait-For '' }

$script:failures = 0
function Assert([string]$claim, [bool]$holds) {
    if ($holds) { Write-Host "ASSERT ok: $claim" } else { Write-Host "ASSERT FAILED: $claim"; $script:failures++ }
}
function Assert-Says([string]$pattern) { Assert "says '$pattern'" ($out -match $pattern) }
function Assert-NotSays([string]$pattern) { Assert "does not say '$pattern'" ($out -notmatch $pattern) }
function Finish { Write-Host "$failures assertions failed"; if ($failures) { exit 1 }; exit 0 }

function Section([string]$from, [string]$to) { [regex]::Match($out, "(?s)PROBE $from(.*?)(PROBE $to|`$)").Groups[1].Value }

function Assert-Loopback([string]$text, [string]$port) {
    $lines = $text -split "`n" | Where-Object { $_ -match "[\]\d*]:$port\s" -and $_ -match 'LISTEN' }
    foreach ($system in 'WSL', 'WINDOWS') {
        $own = @($lines | Where-Object { $_ -match "^\s+$system " })
        Assert "$system listens on port $port on 127.0.0.1 only" ($own.Count -ge 1 -and -not ($own | Where-Object { $_ -notmatch "127\.0\.0\.1:$port\s" }))
    }
}

# $kind: 'installed' is the Docker of the distribution on port 2375, 'own' the daemon of the library
# $others: a dockerd that ran before and has to stay
function Assert-Works([string]$kind, [string]$others = 'none') {
    $port = [regex]::Match($out, 'PROBE host tcp://localhost:(\d+)').Groups[1].Value
    Assert "uses the $kind Docker (port $port)" ($port -and (($port -eq '2375') -eq ($kind -eq 'installed')))
    Assert-Says 'container said: hello from a container'
    Assert-Says 'after an idle minute \d'
    Assert-Loopback (Section 'while running:' 'after stop:') $port
    $after = (Section 'after stop:' 'done') -split "`n" | Where-Object { $_ -notmatch "dockerd .*$others" } | Out-String
    Assert 'after stop nothing listens and no socat or own dockerd runs' ($after.Length -gt 0 -and $after -notmatch "[^\d]$port\s|socat|--data-root")
}

function Assert-Unchanged { $r = Compare-Snapshots before after; Write-Host ($r -join "`n"); Assert 'the system is unchanged' ($r -contains 'SNAPSHOT UNCHANGED') }

function Keep-Running { $script:keeper = Start-Process wsl -ArgumentList '-d', 'Ubuntu-24.04', '-u', 'root', '-e', 'sleep', '3000' -PassThru -WindowStyle Hidden; Start-Sleep 3 }

function Leftovers {
    $wsl = RootScript 'ss -tlnpH | grep -E ":(2[3-9]|3[0-3])[0-9][0-9] "; pgrep -a -x socat; pgrep -af "data-root|cat >/dev/null|read -r"'
    $windows = Get-NetTCPConnection -State Listen | Where-Object { $_.LocalPort -ge 2375 -and $_.LocalPort -le 3374 } | ForEach-Object { "windows listens $($_.LocalAddress):$($_.LocalPort)" }
    $processes = Get-CimInstance Win32_Process -Filter "Name='wsl.exe'" | Where-Object { $_.CommandLine -notmatch 'sleep"? 3000' } | ForEach-Object { "wsl.exe $($_.ProcessId) $($_.CommandLine)" }
    @($wsl) + @($windows) + @($processes) | Where-Object { $_ }
}

function Assert-Running([string]$what, [string]$pattern) {
    $now = @(Leftovers); Write-Host ($now -join "`n")
    Assert "before: $what, in WSL, on Windows and as wsl.exe" (($now -match $pattern) -and ($now -match 'windows listens') -and ($now -match '^wsl.exe'))
}

function Assert-NothingLeft {
    $clock = [Diagnostics.Stopwatch]::StartNew()
    do { $left = @(Leftovers); if ($left.Count -eq 0) { break }; Start-Sleep 1 } while ($clock.Elapsed.TotalSeconds -lt 30)
    Write-Host "after $([int]$clock.Elapsed.TotalSeconds) s: $($left -join ' | ')"
    Assert 'nothing is left in WSL, on Windows and as wsl.exe' ($left.Count -eq 0)
    Assert 'the distribution ran all the time' (-not $keeper.HasExited)
}

function Kill-Library {
    $id = [regex]::Match($out, 'PROBE pid (\d+)').Groups[1].Value
    taskkill /F /PID $id | Write-Host
    Assert 'the Java process is gone' (-not (Get-Process -Id $id -ErrorAction SilentlyContinue))
}

function Service-State([string]$unit) { "$(Root "systemctl is-active $unit")".Trim() }

function Allow-Dockerd { RootScript "echo 'alice ALL=(ALL) NOPASSWD: /usr/bin/dockerd' > /etc/sudoers.d/dockerd; chmod 440 /etc/sudoers.d/dockerd" }

function Stop-Docker { Root 'systemctl disable --now docker.service docker.socket 2>/dev/null'; Assert 'before: the installed Docker is stopped' (-not (Root 'pgrep -x dockerd')) }
function Go([int]$step) { New-Item -ItemType File "$work\go$step" | Out-Null }
function Own-Port { [regex]::Match($out, 'PROBE host tcp://localhost:(\d+)').Groups[1].Value }
function Own-Folder { "$(Root 'ls -d /home/alice/.docker-java/instances/* 2>/dev/null')".Trim() }

function Block-Port2375 {
    $global:blocker = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 2375); $global:blocker.Start()
    'another Windows program now holds port 2375'
}

New-Item -ItemType Directory -Force "$work\classes" | Out-Null
& "$env:JAVA_HOME_17_X64\bin\javac.exe" -cp $jar -d "$work\classes" "$here\RealWsl.java"
