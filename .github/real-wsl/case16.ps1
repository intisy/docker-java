. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
Stop-Docker
Allow-Dockerd
Keep-Running
function On-Disk { RootScript 'ls -A /home/alice/.docker-java/instances 2>&1; ls -d /tmp/docker-java-* 2>/dev/null; grep docker-java /proc/mounts; pgrep -af containerd-shim' }
RootScript 'mkdir -p /home/alice/.docker-java/instances/of-another/data; touch /home/alice/.docker-java/instances/of-another/data/keep; chown -R alice: /home/alice/.docker-java'
foreach ($end in 'stop', 'exit', 'stop-busy') {
    Start-Library "disk-$end" "-Dmode=$end -Dtwice=true -Ddocker.auto.setup=false"
    Wait-For ''
    Assert-Says 'PROBE second start did nothing'
    Write-Host 'on disk afterwards:'
    $left = @(On-Disk); Write-Host ($left -join "`n")
    Assert "after $end only the folder of another program is left" (($left -join ' ') -eq 'of-another')
    Assert-NothingLeft
    Assert 'what is in that folder is still there' ("$(Root 'ls /home/alice/.docker-java/instances/of-another/data')".Trim() -eq 'keep')
}
Write-Host '===== killed: the folder stays, as CONTENT.md says'
Start-Library killed '-Dmode=hold -Ddocker.auto.setup=false'; Wait-For 'PROBE ready'; Kill-Library; Assert-NothingLeft
$left = @(On-Disk); Write-Host ($left -join "`n")
Assert 'the folder of the killed program stays' (@($left | Where-Object { $_ -match '^[0-9a-f]{8}' }).Count -eq 1)
Write-Host '===== killed while the daemon is being started'
foreach ($after in 0, 200, 600, 1500) {
    Start-Library "early-$after" "-Dmode=halt -DhaltAfter=$after -Ddocker.auto.setup=false"; Wait-For ''
    Assert-Says 'PROBE halts'
    Assert-NothingLeft
    Start-Sleep 15
    Write-Host 'the daemon came this far:'; Write-Host ((RootScript "tail -n 3 `$(ls -t /tmp/docker-java-*.log | head -n 1) | cut -c1-160") -join "`n")
    Assert-NothingLeft
}
Finish
