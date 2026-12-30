. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
Stop-Docker
Allow-Dockerd
Keep-Running
$quiet = '-Ddocker.auto.setup=false'
function Daemons { @(RootScript 'pgrep -a -x dockerd | grep -- --data-root') }
function Read-Program([string]$name) { $script:log = "$work\$name.log"; Wait-For 'PROBE ready' 300; $script:out }
function Port-Of([string]$text) { [regex]::Match($text, 'PROBE host tcp://localhost:(\d+)').Groups[1].Value }
function Containers([string]$port) { "$(Root "docker -H tcp://127.0.0.1:$port ps --format '{{.Names}}'")".Trim() }

function Network { Write-Host ((RootScript 'ip -4 -br addr; ip route') -join "`n") }
Network
Write-Host '===== two programs that want one port, started one after the other'
Start-Library first "-Dmode=hold -Dinstance=Aaaaaaaa $quiet"
$first = Read-Program first
$port = Port-Of $first
Root "docker -H tcp://127.0.0.1:$port run -d --name survivor alpine sleep 3000" | Out-Null
Assert 'before: the container of the first program runs' ((Containers $port) -eq 'survivor')
Network
Start-Library second "-Dmode=stop -Dinstance=BBaaaaaa $quiet"
Wait-For ''
$second = $out
Assert-Says 'WARN .*docker0 exists in WSL already'
Assert "the second took another port ($(Port-Of $second)) than the first ($port)" ((Port-Of $second) -and (Port-Of $second) -ne $port)
Assert-Works own '/instances/Aaaaaaaa/'
Assert 'the daemon of the first and its container still run' (@(Daemons).Count -eq 1 -and (Containers $port) -eq 'survivor')

Write-Host '===== the same race with a port that looks free: both start at once'
$script:out = $first; Kill-Library; Assert-NothingLeft
Start-Library race1 "-Dmode=hold -Dinstance=Aabbbbbb $quiet"
Start-Library race2 "-Dmode=hold -Dinstance=BBbbbbbb $quiet"
$race1 = Read-Program race1; $race2 = Read-Program race2
Write-Host ((Daemons) -join "`n")
Assert "both run, on ports $(Port-Of $race1) and $(Port-Of $race2)" ((Port-Of $race1) -and (Port-Of $race2) -and (Port-Of $race1) -ne (Port-Of $race2) -and @(Daemons).Count -eq 2)
Assert 'both worked with a container' ($race1 -match 'container said: hello' -and $race2 -match 'container said: hello')
$script:out = $race2; Kill-Library; Start-Sleep 25
Assert 'the other one still runs' (@(Daemons).Count -eq 1)
$script:out = $race1; Kill-Library; Assert-NothingLeft

Write-Host '===== a dockerd of the user on the wanted port'
$wanted = [regex]::Match($race1 + $race2, 'PROBE wants (\d+)').Groups[1].Value
$user = Start-Process wsl -ArgumentList '-d', 'Ubuntu-24.04', '-u', 'root', '-e', 'dockerd', '-H', "tcp://127.0.0.1:$wanted", '--data-root', '/srv/users-own', '--exec-root', '/run/users-own', '--pidfile', '/run/users-own.pid', '--bip', '172.31.0.1/16' -PassThru -WindowStyle Hidden
Start-Sleep 15
Assert 'before: the dockerd of the user answers' ("$(Root "docker -H tcp://127.0.0.1:$wanted info --format '{{.DockerRootDir}}'")".Trim() -eq '/srv/users-own')
Start-Library beside "-Dmode=stop -Dinstance=Aabbbbbb $quiet"
Wait-For ''
Assert-Says 'start failed: .*a Docker runs in WSL'
Assert 'no own dockerd runs' (@(Daemons | Where-Object { $_ -match '/instances/' }).Count -eq 0)
Assert 'the dockerd of the user still answers' ("$(Root "docker -H tcp://127.0.0.1:$wanted info --format '{{.DockerRootDir}}'")".Trim() -eq '/srv/users-own')
Finish
