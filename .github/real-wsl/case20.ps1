. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
Allow-Dockerd
Keep-Running
function Network { Write-Host ((RootScript 'ip -4 -br addr; ip route; timeout 20 curl -sS -o /dev/null -w "registry answers %{http_code}\n" https://registry-1.docker.io/v2/ 2>&1') -join "`n") }
Network
$subnet = [regex]::Match("$(Root 'ip -4 -br addr show eth0')", ' 172\.(\d+)\.').Groups[1].Value
"the subnet of WSL itself is 172.$subnet"
foreach ($which in 'other', 'same') {
    $wanted = if ($which -eq 'same') { [int]$subnet } elseif ($subnet -eq '25') { 26 } else { 25 }
    if ($wanted -lt 18 -or $wanted -gt 31) { "172.$wanted is none the library takes"; continue }
    Write-Host "===== the library takes the $which subnet, 172.$wanted"
    Start-Library "subnet-$which" "-Dmode=hold -Dsubnet=$wanted -Ddocker.auto.setup=false"
    Wait-For 'PROBE ready' 300
    Root "docker -H tcp://127.0.0.1:$(Own-Port) run -d alpine sleep 3000"
    Network
    if (-not (Test-Path "$log.done")) { Kill-Library }
    Start-Sleep 20
}
Finish
