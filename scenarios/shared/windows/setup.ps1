# Automatic updates change the lab while it runs and can fill the OpenStack host's disk
reg add 'HKLM\SOFTWARE\Policies\Microsoft\Windows\WindowsUpdate\AU' /v NoAutoUpdate /t REG_DWORD /d 1 /f
if ($LASTEXITCODE) { exit 1 }
