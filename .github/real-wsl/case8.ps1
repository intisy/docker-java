. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
Allow-Dockerd
Keep-Running
foreach ($kind in 'forwarder', 'own-daemon') {
    $setting = if ($kind -eq 'forwarder') { '-Ddocker.allow.system.changes=true' } else { '-Ddocker.auto.setup=false' }
    $pattern = if ($kind -eq 'forwarder') { 'socat' } else { 'data-root' }
    Start-Library "kill-$kind" "-Dmode=hold $setting"
    Wait-For 'PROBE ready'
    Assert-Running $kind $pattern
    Kill-Library
    Assert-NothingLeft
    Assert 'the Docker service still runs' ((Service-State docker.service) -eq 'active')
}
Finish
