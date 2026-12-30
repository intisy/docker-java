param([string]$case)
git worktree add "$env:RUNNER_TEMP\old" 9a2830a
Push-Location "$env:RUNNER_TEMP\old"
$env:JAVA_HOME = $env:JAVA_HOME_17_X64
./gradlew.bat shadowJar --no-daemon -q
Pop-Location
$env:LIBRARY_JAR = "$env:RUNNER_TEMP\old\build\libs\docker-java-standalone.jar"
& "$PSScriptRoot\$case.ps1"
if ($LASTEXITCODE -eq 0) { 'the old code passed, so this case proves nothing'; exit 1 }
'the old code fails this case, as it should'
exit 0
