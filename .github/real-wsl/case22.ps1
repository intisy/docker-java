param([string]$what)
if ($what -eq '1.3.0') {
    $env:JAVA_HOME = $env:JAVA_HOME_17_X64
    git worktree add "$env:RUNNER_TEMP\old" 1.3.0 2>&1 | Out-Null
    Push-Location "$env:RUNNER_TEMP\old"; ./gradlew.bat shadowJar --no-daemon -q; Pop-Location
    $env:LIBRARY_JAR = "$env:RUNNER_TEMP\old\build\libs\docker-java-standalone.jar"
}
. $PSScriptRoot\lib.ps1
function In([string]$distribution, [string]$command) { wsl -d $distribution -u root -e bash -c $command }
function Start-Containers([string]$distribution, [string]$docker, [int]$port) {
    In $distribution "$docker run -d --name web -p ${port}:80 nginx:alpine; $docker run -d --name talker alpine sleep 30000" | Out-Null; Start-Sleep 3
}
function Probe([string]$when, [string]$distribution, [string]$docker, [int]$port) {
    $script = 'a=0; b=0; e=$(ip -4 -o addr show eth0 | tr -s [:space:] / | cut -d/ -f4); for n in 1 2 3 4 5; do curl -sf -m 2 -o /dev/null http://$e:PORT/ && a=$((a+1)); timeout 4 DOCKER exec talker nc -z -w 2 1.1.1.1 443 && b=$((b+1)); done; echo published port $a of 5, to the outside $b of 5, $(ip -4 -br addr show docker0)'
    Write-Host "MEASURED ${when}: $(In $distribution $script.Replace('PORT', "$port").Replace('DOCKER', $docker))"
}
$service = 'docker'
Install-Ubuntu

if ($what -eq 'other distribution') {
    wsl --install -d Debian --no-launch | Out-Null
    In Debian 'apt-get update -qq; apt-get install -y -qq curl ca-certificates iproute2 >/dev/null 2>&1; curl -fsSL https://get.docker.com | sh >/tmp/install.log 2>&1; service docker start; sleep 3' | Out-Null
    $other = Start-Process wsl -ArgumentList '-d', 'Debian', '-u', 'root', '-e', 'sleep', '3000' -PassThru -WindowStyle Hidden
    wsl --set-default Ubuntu-24.04 | Out-Null
    Install-Docker; Allow-Dockerd; Keep-Running
    Root 'systemctl stop docker.service docker.socket'
    In Debian 'service docker restart; sleep 4' | Out-Null
    Start-Containers Debian $service 8081
    Probe 'the Docker of Debian, before' Debian $service 8081
    Start-Library beside "-Dmode=stop-on-go -Dgo=$work\go -Ddocker.auto.setup=false"; Wait-For 'PROBE ready' 300
    Probe 'the Docker of Debian, own daemon in Ubuntu' Debian $service 8081
    Go 1; Wait-For ''; Probe 'the Docker of Debian, after stop' Debian $service 8081
    Finish
}
Install-Docker; Allow-Dockerd; Keep-Running

if ($what -eq 'two programs') {
    Root 'systemctl stop docker.service docker.socket'
    Start-Library first '-Dmode=hold -Dsubnet=20 -Ddocker.auto.setup=false'; Wait-For 'PROBE ready' 300
    $first = "docker -H tcp://127.0.0.1:$(Own-Port)"
    Start-Containers Ubuntu-24.04 $first 8081
    Probe 'the first program, before' Ubuntu-24.04 $first 8081
    Start-Library second "-Dmode=stop-on-go -Dsubnet=21 -Dgo=$work\go -Ddocker.auto.setup=false"; Wait-For 'PROBE ready' 300
    Probe 'the first program, a second runs' Ubuntu-24.04 $first 8081
    Go 1; Wait-For ''; Probe 'the first program, after stop of the second' Ubuntu-24.04 $first 8081
    Finish
}

Root 'printf "alice sudo: "; sudo -l -U alice | tail -n 2 | tr -s [:space:] " "'
Start-Containers Ubuntu-24.04 $service 8081
Probe 'the installed Docker, before' Ubuntu-24.04 $service 8081
$runs = if ($what -eq '1.3.0') { @{ 'nothing-set' = ''; 'auto-setup-false' = '-Ddocker.auto.setup=false' } } else { @{ 'consent-but-port-2375-taken' = '-Ddocker.allow.system.changes=true' } }
if ($what -ne '1.3.0') { Block-Port2375 }
foreach ($name in $runs.Keys) {
    Start-Library $name "-Dmode=hold $($runs[$name])"; Wait-For 'PROBE ready' 400
    Write-Host "MEASURED $what, ${name}: start $(if ($out -match 'PROBE host (\S+)') { 'works, ' + $Matches[1] } else { 'fails' }), container ran: $($out -match 'hello from a container')"
    Probe "$what, $name, the installed Docker" Ubuntu-24.04 $service 8081
    if (-not (Test-Path "$log.done")) { Kill-Library }
    RootScript 'pkill -f "^dockerd .*/instances/"; sleep 12; systemctl restart docker; sleep 5; docker start web talker; sleep 3'
    Probe "the installed Docker, restarted" Ubuntu-24.04 $service 8081
}
Finish
