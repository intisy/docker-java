. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
Stop-Docker
Allow-Dockerd
"[wsl2]`r`nlocalhostForwarding=false" | Set-Content "$env:USERPROFILE\.wslconfig" -Encoding ascii
wsl --shutdown
Start-Sleep 10
Run-Library forwarding-off
Assert-Says 'start failed: .*localhostForwarding=true'
Assert 'the own daemon is ended' (-not (RootScript 'pgrep -af data-root'))
Finish
