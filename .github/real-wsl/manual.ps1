param([string]$user, [string]$settings)
. $PSScriptRoot\lib.ps1
Install-Ubuntu $user
Install-Docker
if ($settings) { Block-Port2375 }
Run-Library refused $settings
$command = [regex]::Match((Get-Content $work\refused.log -Raw), 'run (echo "#.*? \| sudo tee \S+)').Groups[1].Value
"PRINTED: $command"
RootScript "echo '%sudo ALL=(ALL) NOPASSWD: /usr/bin/tee' > /etc/sudoers.d/zz-test; chmod 440 /etc/sudoers.d/zz-test"
UserScript $command
RootScript "rm /etc/sudoers.d/zz-test; visudo -c; ls -la /etc/sudoers.d"
UserScript "whoami; id -u; sudo -n dockerd --version && echo 'dockerd allowed'; sudo -n id || echo 'everything else refused'"
Run-Library with-rule
