. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
RootScript "echo 'alice ALL=(ALL) NOPASSWD: ALL' > /etc/sudoers.d/nopasswd-alice; chmod 440 /etc/sudoers.d/nopasswd-alice; systemctl disable --now docker.service docker.socket 2>&1 | tail -1"
Snapshot before
Run-Library service-stopped '-Ddocker.auto.setup=false'
Snapshot after
Compare-Snapshots before after
RootScript "systemctl start docker; sleep 3"
Snapshot before
Run-Library service-running '-Ddocker.auto.setup=false'
Snapshot after
Compare-Snapshots before after

exit 0
