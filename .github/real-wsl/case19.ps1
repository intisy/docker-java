. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
Stop-Docker
Allow-Dockerd
Keep-Running
function Own([string]$command) { "$(Root "docker -H tcp://127.0.0.1:$port $command 2>&1")".Trim() }
function Kill-Daemon {
    Root "pkill -9 -f '^dockerd .*/instances/'"; Start-Sleep 3
    Assert 'before: the dockerd is gone' (-not (Root "pgrep -f '^dockerd .*/instances/'"))
}
function Assert-Kept {
    Assert 'the image is still there' ((Own 'images -q alpine') -eq $image)
    Assert 'the volume and its file are still there' ((Own 'run --rm -v kept:/v alpine cat /v/file') -eq 'precious')
    Assert 'the container is still there' ((Own "ps -a --filter name=old --format '{{.Names}}'") -eq 'old')
}
Start-Library again "-Dmode=restart-on-go -Dgo=$work\go -Ddocker.auto.setup=false"
Wait-For 'PROBE ready'
$folder = Own-Folder; $port = Own-Port
$image = Own 'images -q alpine'
Own "run --name old -v kept:/v alpine sh -c 'echo precious > /v/file'"
Assert 'before: there is an image' ($image.Length -ge 12)
Assert-Kept

Write-Host '===== start after the daemon died'
Kill-Daemon; Go 1; Wait-For 'PROBE start 1 .*'
$port = [regex]::Match($out, 'PROBE start 1 ready at tcp://localhost:(\d+)').Groups[1].Value
Assert "it runs again on port $port" ([bool]$port)
Assert-Kept

Write-Host '===== a start that fails after the daemon died'
Kill-Daemon
Root "mkdir -p /etc/docker; echo broken > /etc/docker/daemon.json"
Go 2; Wait-For 'PROBE start 2 .*'
Assert-Says 'PROBE start 2 failed'
Assert 'the folder stays' ((Own-Folder) -eq $folder)
Root 'rm /etc/docker/daemon.json'
Go 3; Wait-For 'PROBE start 3 .*'
$port = [regex]::Match($out, 'PROBE start 3 ready at tcp://localhost:(\d+)').Groups[1].Value
Assert "it runs again on port $port" ([bool]$port)
Assert-Kept

Write-Host '===== stop removes it'
Go 4; Wait-For ''
Assert-Says 'PROBE stopped'
Assert 'the folder is gone' (-not (Own-Folder))
Assert-NothingLeft
Finish
