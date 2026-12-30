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
function Assert-Untouched([string]$when) {
    Write-Host "===== MEASURED $when"
    $lines = @(Root 'bash /root/probe.sh') + (Windows-Port 8081) + (Windows-Port 8083); Write-Host ($lines -join "`n")
    Assert "${when}: 11 checks, each 10 of 10" (@($lines | Where-Object { $_ -match ': 10 of 10$' }).Count -eq 11)
    $script:rules = (RootScript 'iptables -t nat -S; iptables -S; ip -4 -br addr show docker0') -join "`n"
    if (-not $firstRules) { $script:firstRules = $rules }
    Assert "${when}: iptables and docker0 are as before" ($rules -eq $firstRules)
    Assert "${when}: no own dockerd" (-not (Root 'pgrep -a -x dockerd | grep -e --data-root'))
}
Start-Sleep 5
Assert-Untouched 'before'
Run-Library no-consent
Assert-Says 'start failed: .*Set -Ddocker.allow.system.changes=true to'
Assert-Untouched 'after start without consent'

Root 'mv /usr/bin/apt-get /usr/bin/apt-get.away'
Assert 'before: socat is missing' (-not (Root 'command -v socat'))
Run-Library no-socat '-Ddocker.allow.system.changes=true'
Assert-Says 'start failed: .*socat is missing .*package manager'
Assert-Untouched 'after start without socat'
Root 'mv /usr/bin/apt-get.away /usr/bin/apt-get'

$taken = Start-Process wsl -ArgumentList '-d', 'Ubuntu-24.04', '-u', 'root', '-e', 'python3', '-m', 'http.server', '2375', '--bind', '127.0.0.1' -PassThru -WindowStyle Hidden
Start-Sleep 5
Run-Library port-taken '-Ddocker.allow.system.changes=true'
Assert-Says 'start failed: .*port 2375 is taken'
Assert-Untouched 'after start with port 2375 taken in WSL'
Root 'pkill -f [h]ttp.server'; Start-Sleep 3

Start-Library consent "-Dmode=stop-on-go -Dgo=$work\go -Ddocker.allow.system.changes=true"
Wait-For 'PROBE ready' 300
Assert 'with consent the installed Docker is used' ((Own-Port) -eq '2375')
Assert-Untouched 'while the library uses it'
Go 1; Wait-For ''
Assert-Untouched 'after stop'
Write-Host '===== every second'
$seconds = "$(Root 'grep -c port=ok.outside=ok /root/seconds.log; grep -vc port=ok.outside=ok /root/seconds.log')".Trim(); Write-Host "good and bad seconds: $seconds"
Assert 'at most one second in all had a failed try' ([int]($seconds -split ' ')[1] -le 1 -and [int]($seconds -split ' ')[0] -gt 60)
Finish
