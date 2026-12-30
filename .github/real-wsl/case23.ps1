. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
RootScript @'
mkdir -p /etc/systemd/system/docker.service.d
printf '[Service]\nExecStart=\nExecStart=/usr/bin/dockerd --containerd=/run/containerd/containerd.sock\n' > /etc/systemd/system/docker.service.d/hosts.conf
echo '{ "hosts": ["unix:///var/run/docker.sock", "tcp://127.0.0.1:2375"] }' > /etc/docker/daemon.json
systemctl daemon-reload; systemctl restart docker; sleep 3; ss -tlnp | grep 2375
'@
Keep-Running
$id = Root 'docker info --format {{.ID}}'
$name = Root 'docker info --format {{.Name}}'
Assert 'before: the installed Docker answers' ("$id".Length -gt 10)
foreach ($socket in 'root only', 'readable') {
    if ($socket -eq 'readable') { Root 'usermod -aG docker alice' }
    foreach ($setting in '', '-Ddocker.auto.setup=false', '-Ddocker.allow.system.changes=true') {
        Snapshot before
        Run-Library "direct-$($socket -replace ' ')$($setting -replace '\W')" $setting
        Snapshot after
        Assert-Says 'PROBE host tcp://localhost:2375'
        Assert-Says 'existing containers \[/already-here\]'
        Assert-Says 'container said: hello from a container'
        Assert-Says 'after an idle minute \d'
        Assert-Says "Using the Docker that listens on port 2375 itself: $name, version \d\S+, data in /var/lib/docker"
        Assert "the socket is $socket" (($out -match 'cannot be read without root') -eq ($socket -eq 'root only'))
        Assert 'no socat and no own dockerd' (-not (Root 'command -v socat; pgrep -a -x dockerd | grep -e --data-root'))
        Assert 'after stop the same Docker answers on 2375' ((Root 'docker -H tcp://127.0.0.1:2375 info --format {{.ID}} 2>/dev/null') -eq $id)
        Assert-Unchanged
    }
}
Finish
