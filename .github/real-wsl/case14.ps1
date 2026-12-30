. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
Stop-Docker
Allow-Dockerd
"[wsl2]`r`nnotASetting=1" | Set-Content "$env:USERPROFILE\.wslconfig" -Encoding ascii
$zeros = @{}
foreach ($utf8 in '0', '1') {
    wsl --shutdown
    Start-Sleep 8
    cmd /c "set WSL_UTF8=$utf8&& wsl -d Ubuntu-24.04 -e echo answer > $work\own$utf8.bin 2>&1"
    $bytes = [IO.File]::ReadAllBytes("$work\own$utf8.bin")
    $zeros[$utf8] = @($bytes | Where-Object { $_ -eq 0 }).Count
    Write-Host "WSL_UTF8='$utf8': $($bytes.Length) bytes, $($zeros[$utf8]) of them zero: $([Text.Encoding]::UTF8.GetString($bytes).Replace([string][char]0, ''))"
}
Assert 'without the variable wsl.exe writes its own notice in UTF-16' ($zeros['0'] -gt 0)
Assert 'with it the notice is UTF-8 and begins with wsl:' ($zeros['1'] -eq 0 -and [IO.File]::ReadAllText("$work\own1.bin") -match '(?m)^wsl: ')
wsl --shutdown
Start-Sleep 8
Run-Library own '-Ddocker.auto.setup=false'
Assert-Works own
Finish
