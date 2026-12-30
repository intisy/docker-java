. $PSScriptRoot\lib.ps1
Install-Ubuntu
Snapshot before
Run-Library nothing-set
Snapshot after
Compare-Snapshots before after
Get-Content $work\after.txt

exit 0
