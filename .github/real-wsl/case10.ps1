. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
Allow-Dockerd
Keep-Running
$service = 'active'
foreach ($kind in 'forwarder', 'own-daemon', 'own-daemon', 'own-daemon') {
    if ($kind -eq 'own-daemon' -and $service -eq 'active') { Stop-Docker; $service = 'inactive' }
    $setting = if ($kind -eq 'forwarder') { '-Ddocker.allow.system.changes=true' } else { '-Ddocker.auto.setup=false' }
    $pattern = if ($kind -eq 'forwarder') { 'socat' } else { 'data-root' }
    $method = if ($kind -eq 'forwarder') { 'isForwarderAnswering' } else { 'startOwnWslDaemon' }
    if ($kind -eq 'own-daemon') { $method = 'pause' }
    Run-Library "interrupt-$kind" "-Dmode=interrupt -DinterruptIn=$method $setting"
    Assert-Says "PROBE interrupts in $method"
    Assert-Says 'start failed: InterruptedException'
    $after = Section 'after interrupt, without stop:' 'none'
    Assert 'already gone while the program still runs' ($after.Length -gt 0 -and $after -notmatch ':(2[3-9]\d\d|3[0-2]\d\d|33[0-7]\d)\s|socat|--data-root')
    Assert-NothingLeft
    Assert-NotSays 'Could not remove'
    $disk = RootScript 'ls -A /home/alice/.docker-java/instances 2>/dev/null; grep docker-java /proc/mounts'
    Assert "nothing is left on disk ($disk)" (-not $disk)
    Assert "the Docker service is still $service" ((Service-State docker.service) -eq $service)
}
Finish
