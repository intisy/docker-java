. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
Allow-Dockerd
Keep-Running

RootScript @'
docker network create own-net
docker run -d --name web -p 8081:80 nginx:alpine
docker run -d --name talker alpine sleep 30000
docker run -d --name webnet --network own-net -p 8083:80 nginx:alpine
docker run -d --name talknet --network own-net alpine sleep 30000
cat > /root/probe.sh <<'END'
# name, command: how many of 10 tries work
address=$(ip -4 -o addr show eth0 | awk '{print $4}' | cut -d/ -f1)
webip=$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' web)
try() { ok=0; for n in 1 2 3 4 5 6 7 8 9 10; do timeout 5 sh -c "$2" >/dev/null 2>&1 && ok=$((ok+1)); done; echo "  $1: $ok of 10"; }
try 'installed, bridge, published port at 127.0.0.1' 'curl -sf -m 3 http://127.0.0.1:8081/'
try 'installed, bridge, published port at eth0' "curl -sf -m 3 http://$address:8081/"
try 'installed, bridge, container to outside by address' 'docker exec talker nc -z -w 3 1.1.1.1 443'
try 'installed, bridge, container to outside by name' 'docker exec talker wget -q -T 3 -O /dev/null http://www.msftconnecttest.com/connecttest.txt'
try 'installed, bridge, container to container' "docker exec talker wget -q -T 3 -O /dev/null http://$webip/"
try 'installed, own network, published port at 127.0.0.1' 'curl -sf -m 3 http://127.0.0.1:8083/'
try 'installed, own network, published port at eth0' "curl -sf -m 3 http://$address:8083/"
try 'installed, own network, container to outside by address' 'docker exec talknet nc -z -w 3 1.1.1.1 443'
try 'installed, own network, container to container by name' 'docker exec talknet wget -q -T 3 -O /dev/null http://webnet/'
END
cat > /root/state.sh <<'END'
ip -4 -br addr; ip route
docker inspect -f '{{.Name}} {{range .NetworkSettings.Networks}}{{.IPAddress}} gateway {{.Gateway}}{{end}}' $(docker ps -q)
echo '-- nat'; iptables -t nat -S; echo '-- filter'; iptables -S; echo '-- raw'; iptables -t raw -S
END
cat > /root/second.sh <<'END'
webip=$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' web)
address=$(ip -4 -o addr show eth0 | awk '{print $4}' | cut -d/ -f1)
while true; do
a=-; b=-; curl -sf -m 1 http://$address:8081/ >/dev/null 2>&1 && a=ok; docker exec talker nc -z -w 1 1.1.1.1 443 >/dev/null 2>&1 && b=ok
echo "$(date +%T) port=$a outside=$b" >> /root/seconds.log; sleep 1; done
END
'@
$watch = Start-Process wsl -ArgumentList '-d', 'Ubuntu-24.04', '-u', 'root', '-e', 'bash', '/root/second.sh' -PassThru -WindowStyle Hidden

function Windows-Port([int]$port) { $ok = 0; 1..10 | ForEach-Object { try { if ((Invoke-WebRequest "http://localhost:$port/" -TimeoutSec 3 -UseBasicParsing).StatusCode -eq 200) { $ok++ } } catch { } }; "  Windows localhost:${port}: $ok of 10" }
function Measure-All([string]$when) {
    Write-Host "===== MEASURED $when, $(Root 'date +%T')"
    $script:state = @(Root 'bash /root/state.sh'); $state | Set-Content "$work\$($when -replace '\W', '-').txt"
    Write-Host ($state -join "`n")
    Write-Host ((Root 'bash /root/probe.sh') -join "`n")
    Write-Host (Windows-Port 8081); Write-Host (Windows-Port 8083)
}
function Rules-Diff([string]$from, [string]$to) {
    Write-Host "===== RULES $from -> $to"
    Compare-Object (Get-Content "$work\$($from -replace '\W', '-').txt") (Get-Content "$work\$($to -replace '\W', '-').txt") | ForEach-Object { Write-Host "  $($_.SideIndicator) $($_.InputObject)" }
}
function New-Container([string]$when) {
    Write-Host "  a new container of the installed Docker, ${when}: $(Root "docker run --rm alpine sh -c 'nc -z -w 3 1.1.1.1 443 && echo reaches the outside || echo no outside; ip route | head -1' 2>&1")"
}

Start-Sleep 5
Measure-All 'before'
New-Container 'before'
Start-Library beside "-Dmode=stop-on-go -Dgo=$work\go -Ddocker.auto.setup=false"
Wait-For 'PROBE ready' 300
Measure-All 'own daemon runs'
$port = Own-Port
Root "docker -H tcp://127.0.0.1:$port run -d --name ours -p 8082:80 nginx:alpine; docker -H tcp://127.0.0.1:$port run -d --name ourtalker alpine sleep 3000"
Start-Sleep 3
Measure-All 'own container with a port'
Write-Host (Windows-Port 8082)
Write-Host "  ours to the outside: $(Root "docker -H tcp://127.0.0.1:$port exec ourtalker nc -z -w 3 1.1.1.1 443 && echo yes || echo no")"
New-Container 'while ours runs'
Go 1; Wait-For ''
Start-Sleep 5
Measure-All 'after stop'
New-Container 'after stop'
Start-Sleep 60
Measure-All 'a minute after stop'
Rules-Diff 'before' 'own daemon runs'
Rules-Diff 'own daemon runs' 'own container with a port'
Rules-Diff 'before' 'a minute after stop'
Write-Host '===== every second (changes only)'
Write-Host ((RootScript @'
awk '{k=$2" "$3; if (k!=last) {if (NR>1) print "  until " t " " n " times " last; print "  from " $1 " " k; last=k; n=0} n++; t=$1} END {print "  until " t " " n " times " last}' /root/seconds.log
'@) -join "`n")
Root 'systemctl restart docker'; Start-Sleep 8
Root 'docker start web talker webnet talknet'; Start-Sleep 3
Measure-All 'after the user restarted the service'
Finish
