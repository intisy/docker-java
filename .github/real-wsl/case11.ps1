. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
Allow-Dockerd
Root 'systemctl stop docker.service; systemctl start docker.socket'
Assert 'before: service stopped, socket active' ((Service-State docker.service) -eq 'inactive' -and (Service-State docker.socket) -eq 'active')
Run-Library no-consent '-Ddocker.auto.setup=false'
Assert-Works own
Assert 'without consent the service stays stopped' ((Service-State docker.service) -eq 'inactive')
Run-Library consent '-Ddocker.allow.system.changes=true'
Assert-Works installed
Assert-Says 'existing containers \[/already-here\]'
Assert 'with consent the service runs' ((Service-State docker.service) -eq 'active')
Finish
