. $PSScriptRoot\lib.ps1
Install-Ubuntu
wsl --install -d Debian --no-launch | Out-Null
function Other([string]$command) { wsl -d Debian -u root -e bash -c $command }
Other 'apt-get update -qq; apt-get install -y -qq curl ca-certificates >/dev/null 2>&1; curl -fsSL https://get.docker.com | sh >/tmp/install.log 2>&1; service docker start; sleep 3; docker create --name in-the-other hello-world' | Out-Null
$other = Start-Process wsl -ArgumentList '-d', 'Debian', '-u', 'root', '-e', 'sleep', '3000' -PassThru -WindowStyle Hidden
wsl --set-default Ubuntu-24.04 | Out-Null
function Other-Docker { "$(Other 'docker ps -a --format {{.Names}}')".Trim() }
Assert 'before: the other distribution has a running Docker' ((Other-Docker) -eq 'in-the-other')
Snapshot before
Run-Library nothing-set
Snapshot after
Assert-Says 'start failed: RuntimeException: Docker is not installed in WSL \(Ubuntu-24.04\)'
Assert-Unchanged
Run-Library clean-install '-Ddocker.allow.system.changes=true'
Assert-Works installed
Assert-Says 'existing containers \[\]'
Root 'systemctl stop docker.service docker.socket'
Run-Library stopped-here '-Ddocker.allow.system.changes=true'
Assert-Works installed
Assert-Says 'existing containers \[\]'
Assert 'the other Docker still answers with its container' ((Other-Docker) -eq 'in-the-other')
Finish
