. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
Allow-Dockerd
Keep-Running
foreach ($kind in 'forwarder', 'own-daemon') {
    $setting = if ($kind -eq 'forwarder') { '-Ddocker.allow.system.changes=true' } else { '-Ddocker.auto.setup=false' }
    $pattern = if ($kind -eq 'forwarder') { 'socat' } else { 'data-root' }
    Run-Library "exit-$kind" "-Dmode=exit $setting"
    Assert-Says 'container said: hello'
    Assert-Says "PROBE ends without stop"
    Assert-NothingLeft
    Assert 'the Docker service still runs' ((Service-State docker.service) -eq 'active')
}
Finish
