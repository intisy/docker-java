. $PSScriptRoot\lib.ps1
Install-Ubuntu
Run-Library clean-install '-Ddocker.allow.system.changes=true'
Assert-Works installed
Assert 'no sudo rule was written' ("$(Root 'ls /etc/sudoers.d')" -eq 'README')
Finish
