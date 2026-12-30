git worktree add "$env:RUNNER_TEMP\release" 1.3.0
Push-Location "$env:RUNNER_TEMP\release"
$env:JAVA_HOME = $env:JAVA_HOME_17_X64
./gradlew.bat shadowJar --no-daemon -q
Pop-Location
$env:LIBRARY_JAR = (Get-ChildItem "$env:RUNNER_TEMP\release\build\libs\*.jar" | Sort-Object Length | Select-Object -Last 1).FullName
"LIBRARY $env:LIBRARY_JAR"
. $PSScriptRoot\lib.ps1
Install-Ubuntu
Install-Docker
RootScript "echo 'alice ALL=(ALL) NOPASSWD: ALL' > /etc/sudoers.d/nopasswd-alice; chmod 440 /etc/sudoers.d/nopasswd-alice"
Run-Library last-release
exit 0
