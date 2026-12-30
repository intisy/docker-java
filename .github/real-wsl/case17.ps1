param([string]$ending)
. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
Allow-Dockerd
if ($ending -eq 'live-restore') { RootScript @'
mkdir -p /etc/docker; echo '{ "live-restore": true }' > /etc/docker/daemon.json; cat /etc/docker/daemon.json; systemctl restart docker
'@ }
Keep-Running
Stop-Docker
RootScript @'
mkdir -p '/home/alice/my project/deep'; echo precious > '/home/alice/my project/work.txt'; echo deeper > '/home/alice/my project/deep/more.txt'
chown -R alice: '/home/alice/my project'
'@
function Project { (RootScript "cd '/home/alice/my project' && find . -type f -exec sha256sum {} + | sort") -join "`n" }
$before = Project; Write-Host $before
Start-Library bound "-Dmode=stop-on-go -Dgo=$work\go -Ddocker.auto.setup=false"
Wait-For 'PROBE ready'
$folder = Own-Folder
RootScript @"
docker -H tcp://127.0.0.1:$(Own-Port) volume create --opt type=none --opt o=bind --opt 'device=/home/alice/my project' mine
docker -H tcp://127.0.0.1:$(Own-Port) run -d --name busy -v mine:/work alpine sleep 3000
"@
function Mounts { @(RootScript "grep '$folder' /proc/self/mounts") }
Write-Host ((Mounts) -join "`n")
Assert 'before: the folder of the user is mounted in the volume' ([bool]((Mounts) -match '/volumes/mine/_data '))
if ($ending -eq 'killed') {
    Root "pkill -9 -f '^dockerd .*/instances/'"
    Start-Sleep 3
    Assert 'before: the dockerd is gone' (-not (Root "pgrep -f '^dockerd .*/instances/'"))
}
Go 1
Wait-For ''
Assert-Says 'PROBE stopped'
Write-Host 'mounts after stop:'; Write-Host ((Mounts) -join "`n")
Assert 'after stop the folder of the user is still mounted in the volume' ([bool]((Mounts) -match '/volumes/mine/_data '))
$after = Project; Write-Host $after
Assert 'the files of the user are all still there' ($before.Length -gt 100 -and $after -eq $before)
Assert 'the folder of the library stays' ((Own-Folder) -eq $folder)
Assert 'the volume and the container are still in it' ("$(Root "cat $folder/data/volumes/mine/opts.json | grep -c bind; ls $folder/data/containers | wc -l")".Trim() -eq '1 1')
Write-Host 'where the images are:'; Write-Host ((RootScript "ls -A $folder/data; du -sm $folder/data/containerd /var/lib/containerd; ls -l /run/containerd/containerd.sock; ctr -n moby images ls -q") -join "`n")
Assert-Says "Not removing $folder "
Assert 'no own dockerd runs' (-not (Root "pgrep -f '^dockerd .*/instances/'"))

Write-Host 'other processes left:'; Write-Host ((RootScript "ps -eo pid,args | grep -- '$folder' | grep -v grep | cut -c1-200") -join "`n")

Write-Host '===== the way CONTENT.md gives: wsl --shutdown, then rm'
wsl --shutdown; Start-Sleep 10
Assert 'nothing is mounted any more' (-not (Mounts))
Root "rm -rf --one-file-system $folder"
Assert 'the folder of the library is gone' (-not (Own-Folder))
Assert 'the files of the user are all still there' ((Project) -eq $before)
Finish
