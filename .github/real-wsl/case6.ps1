. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
Stop-Docker
RootScript "printf '# mine\nalice ALL=(ALL) NOPASSWD: /usr/bin/true' > /etc/sudoers.d/dockerd; chmod 440 /etc/sudoers.d/dockerd"
$before = Root 'sha256sum /etc/sudoers.d/dockerd; stat -c %a%U%Y /etc/sudoers.d/dockerd'
Block-Port2375
Run-Library foreign '-Ddocker.allow.system.changes=true'
Assert-Says 'start failed: .*/etc/sudoers.d/dockerd already exists with other content'
Assert 'the foreign rule is as it was' ("$(Root 'sha256sum /etc/sudoers.d/dockerd; stat -c %a%U%Y /etc/sudoers.d/dockerd')" -eq "$before")
Finish
