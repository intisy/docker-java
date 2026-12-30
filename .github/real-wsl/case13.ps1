. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
Stop-Docker
Allow-Dockerd
RootScript "printf '[automount]\nenabled=false\n' >> /etc/wsl.conf"
wsl --terminate Ubuntu-24.04 | Out-Null
foreach ($utf8 in '', '1') {
    cmd /c "set WSL_UTF8=$utf8&& wsl -d Ubuntu-24.04 -e bash -c `"command -v dockerd`" > $work\raw$utf8.bin 2>&1"
    $bytes = [IO.File]::ReadAllBytes("$work\raw$utf8.bin")
    Write-Host "WSL_UTF8='$utf8': $($bytes.Length) bytes, $(@($bytes | Where-Object { $_ -eq 0 }).Count) of them zero, begins $([BitConverter]::ToString($bytes, 0, [Math]::Min(24, $bytes.Length)))"
}
Assert 'WSL puts a notice before the output of the command' ([IO.File]::ReadAllText("$work\raw1.bin") -match '(?s)^wsl: .*/usr/bin/dockerd')
$debug = '-Dorg.slf4j.simpleLogger.defaultLogLevel=debug'
Run-Library own "$debug -Ddocker.auto.setup=false"
Write-Host (($out -split "`n" | Where-Object { $_ -match 'Left out a notice' } | Select-Object -First 3) -join "`n")
Assert-Says 'Left out a notice of WSL: wsl: '
Assert-Says 'already installed in WSL2 at: /usr/bin/dockerd'
Assert-Works own
Run-Library installed "$debug -Ddocker.allow.system.changes=true"
Assert-Says 'Left out a notice of WSL: wsl: '
Assert-Works installed
Finish
