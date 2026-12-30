. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
Run-Library attach '-Ddocker.allow.system.changes=true'
Assert-Works installed
Assert-Says 'existing containers \[/already-here\]'
Assert 'no sudo rule was written' ("$(Root 'ls /etc/sudoers.d')" -eq 'README')
RootScript 'systemctl stop docker.service docker.socket'
Assert 'the service is stopped' ((Service-State docker.service) -eq 'inactive')
Run-Library service-stopped '-Ddocker.allow.system.changes=true'
Assert-Works installed
Assert-Says 'existing containers \[/already-here\]'
Assert 'the service keeps running' ((Service-State docker.service) -eq 'active')
Finish
