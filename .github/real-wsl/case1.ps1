. $PSScriptRoot\lib.ps1
Install-Ubuntu
Snapshot before
Run-Library nothing-set
Snapshot after
Assert-Says 'PROBE console=false'
Assert-Says 'start failed: RuntimeException: Docker is not installed in WSL'
Assert-Says 'Set -Ddocker.allow.system.changes=true'
Assert-Unchanged
Finish
