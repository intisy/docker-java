param([string]$user, [string]$settings)
. $PSScriptRoot\lib.ps1
Install-Ubuntu $user
Install-Docker
Stop-Docker
if ($settings) { Block-Port2375 }
Run-Library refused $settings
$command = [regex]::Match((Get-Content $work\refused.log -Raw), 'PROBE start failed: .* run (echo "#[^\r\n]*)').Groups[1].Value
"PRINTED: $command"
RootScript "echo '%sudo ALL=(ALL) NOPASSWD: /usr/bin/tee, /usr/bin/chmod' > /etc/sudoers.d/zz-test; chmod 440 /etc/sudoers.d/zz-test"
UserScript $command
Assert-Says "start failed"
Root "rm /etc/sudoers.d/zz-test; visudo -c"; Assert "visudo accepts it" ($LASTEXITCODE -eq 0)
$may = (UserScript "sudo -n dockerd --version >/dev/null && echo dockerd-allowed; sudo -n id 2>/dev/null || echo rest-refused") -join ' '
Assert 'the rule works for this user and allows dockerd only' ($may -eq 'dockerd-allowed rest-refused')
Run-Library with-rule
$out = $out -replace '(?m)^.*WINDOWS.*127\.0\.0\.1:2375 .*$', ''
Assert-Works own
Finish
