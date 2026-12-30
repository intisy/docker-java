. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
RootScript "echo 'alice ALL=(ALL) NOPASSWD: ALL' > /etc/sudoers.d/nopasswd-alice; chmod 440 /etc/sudoers.d/nopasswd-alice; systemctl disable --now docker.service docker.socket 2>&1 | tail -1"
foreach ($state in 'stopped', 'running') {
    if ($state -eq 'running') { RootScript 'systemctl start docker; sleep 3' }
    Snapshot before
    Run-Library "service-$state" '-Ddocker.auto.setup=false'
    Snapshot after
    Assert-Works own
    Assert-Says 'WARN .*Not using the Docker installed in WSL'
    Assert-Unchanged
}
Finish
