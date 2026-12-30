. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
Snapshot before
Run-Library attach '-Ddocker.allow.system.changes=true'
Snapshot after
Compare-Snapshots before after
RootScript "systemctl stop docker.service docker.socket"
Run-Library service-stopped '-Ddocker.allow.system.changes=true'
Snapshot after
Compare-Snapshots before after
$env:WSL_UTF8 = '1'
Run-Library utf8-list '-Ddocker.allow.system.changes=true'

exit 0
