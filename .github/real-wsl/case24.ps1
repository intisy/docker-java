. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
Allow-Dockerd
Root 'systemctl is-enabled docker.service'
foreach ($start in 'normal', 'slow') {
    if ($start -eq 'slow') {
        Root 'mkdir -p /etc/systemd/system/docker.service.d; printf ''[Service]\nExecStartPre=/bin/sleep 25\n'' > /etc/systemd/system/docker.service.d/slow.conf; sync'
        Assert 'the service is slowed down' ((Root 'cat /etc/systemd/system/docker.service.d/slow.conf') -contains 'ExecStartPre=/bin/sleep 25')
    }
    foreach ($try in 1..3) {
        wsl --shutdown
        Start-Sleep 5
        Run-Library "boot-$start-$try" '-Dorg.slf4j.simpleLogger.defaultLogLevel=debug'
        $state = Root 'systemctl show -p ActiveState -p Job docker.service; pgrep -a -x dockerd'
        Write-Host "right after the program: $($state -join ' | ')"
        Assert-Says 'start failed: .*a Docker runs in WSL'
        Assert-NotSays 'Starting Docker daemon in WSL2'
        if ($start -eq 'slow') { Assert 'the service was still starting' ("$state" -match 'activating') }
    }
}
Root 'sleep 40'
Root 'rm /etc/systemd/system/docker.service.d/slow.conf'
wsl --shutdown
Start-Sleep 5
Run-Library boot-consent '-Ddocker.allow.system.changes=true'
Assert-Works installed
Assert-Says 'existing containers \[/already-here\]'
Finish
