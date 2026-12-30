. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
RootScript "printf '# mine\nalice ALL=(ALL) NOPASSWD: /usr/bin/true' > /etc/sudoers.d/dockerd; chmod 440 /etc/sudoers.d/dockerd; sha256sum /etc/sudoers.d/dockerd; od -c /etc/sudoers.d/dockerd | tail -2"
Block-Port2375
Run-Library foreign '-Ddocker.allow.system.changes=true'
RootScript "sha256sum /etc/sudoers.d/dockerd; od -c /etc/sudoers.d/dockerd | tail -2; ls -la /etc/sudoers.d"

exit 0
