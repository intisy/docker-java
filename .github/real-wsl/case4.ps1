. $PSScriptRoot\lib.ps1
Install-Ubuntu
Block-Port2375
Snapshot before
Run-Library own-daemon '-Ddocker.allow.system.changes=true'
Snapshot after
Compare-Snapshots before after
Root 'cat /etc/sudoers.d/dockerd; visudo -c'
$blocker.Stop()
Run-Library then-port-free '-Ddocker.allow.system.changes=true'

exit 0
