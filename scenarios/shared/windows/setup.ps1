# Automatic updates change the lab while it runs and can fill the OpenStack host's disk
reg add 'HKLM\SOFTWARE\Policies\Microsoft\Windows\WindowsUpdate\AU' /v NoAutoUpdate /t REG_DWORD /d 1 /f
if ($LASTEXITCODE) { exit 1 }

# DHCP also routes each NIC's own /24 through the other NIC, at a better metric. Two /25 routes on the right NIC win.
$nics = @(Get-NetAdapter -Physical | Where-Object Status -eq 'Up')
if ($nics.Count -gt 1) {
  try {
    foreach ($nic in $nics) {
      $end = (Get-Date).AddMinutes(2)
      while (-not ($ip = Get-NetIPAddress -InterfaceIndex $nic.ifIndex -AddressFamily IPv4 -ErrorAction SilentlyContinue | Where-Object PrefixLength -eq 24 | Select-Object -First 1)) {
        if ((Get-Date) -gt $end) { throw "No /24 IPv4 address on $($nic.Name)" }
        Start-Sleep 5
      }
      $net = $ip.IPAddress -replace '\d+$'
      foreach ($prefix in "${net}0/25", "${net}128/25") {
        if (-not (Get-NetRoute -InterfaceIndex $nic.ifIndex -DestinationPrefix $prefix -ErrorAction SilentlyContinue)) {
          New-NetRoute -InterfaceIndex $nic.ifIndex -DestinationPrefix $prefix -NextHop 0.0.0.0 -ErrorAction Stop | Out-Null
        }
      }
    }
  } catch { Write-Error $_ -ErrorAction Continue; exit 1 }
}
