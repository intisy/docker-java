. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
RootScript "echo 'alice ALL=(ALL) NOPASSWD: /usr/bin/dockerd' > /etc/sudoers.d/dockerd; chmod 440 /etc/sudoers.d/dockerd"
"[wsl2]`r`nlocalhostForwarding=false" | Set-Content "$env:USERPROFILE\.wslconfig" -Encoding ascii
wsl --shutdown
Start-Sleep 10
Run-Library forwarding-off
Root 'pgrep -a dockerd; ss -tlnpH'

exit 0
