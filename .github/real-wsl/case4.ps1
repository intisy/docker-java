. $PSScriptRoot\lib.ps1
Install-Ubuntu
Block-Port2375
Run-Library just-installed '-Ddocker.allow.system.changes=true'
Assert-Says 'start failed: .*port 2375 is taken'
Stop-Docker
Run-Library own-daemon '-Ddocker.allow.system.changes=true'
$blocker.Stop()
$out = $out -replace '(?m)^.*WINDOWS.*127\.0\.0\.1:2375 .*$', ''
Assert-Works own
Assert 'exactly the rule for dockerd was written' ((Root 'cat /etc/sudoers.d/dockerd') -eq 'alice ALL=(ALL) NOPASSWD: /usr/bin/dockerd')
Root 'visudo -c'; Assert 'visudo accepts it' ($LASTEXITCODE -eq 0)
Finish
