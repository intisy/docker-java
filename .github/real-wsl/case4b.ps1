. $PSScriptRoot\lib.ps1
Install-Ubuntu
Snapshot before
Run-Library clean-install '-Ddocker.allow.system.changes=true'
Snapshot after
Compare-Snapshots before after

exit 0
