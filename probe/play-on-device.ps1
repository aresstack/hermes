param([string]$wav, [string]$device)
Add-Type -TypeDefinition @"
using System; using System.Runtime.InteropServices;
public class WO {
  [DllImport("winmm.dll")] public static extern int waveOutGetNumDevs();
  [DllImport("winmm.dll", CharSet=CharSet.Unicode)] public static extern int waveOutGetDevCapsW(IntPtr d, ref CAPS c, int s);
  [DllImport("winmm.dll")] public static extern int waveOutOpen(out IntPtr h, int id, byte[] fmt, IntPtr cb, IntPtr inst, int flags);
  [DllImport("winmm.dll")] public static extern int waveOutPrepareHeader(IntPtr h, IntPtr hdr, int s);
  [DllImport("winmm.dll")] public static extern int waveOutWrite(IntPtr h, IntPtr hdr, int s);
  [DllImport("winmm.dll")] public static extern int waveOutUnprepareHeader(IntPtr h, IntPtr hdr, int s);
  [DllImport("winmm.dll")] public static extern int waveOutClose(IntPtr h);
  [StructLayout(LayoutKind.Sequential, CharSet=CharSet.Unicode)]
  public struct CAPS { public short a; public short b; public int v;
    [MarshalAs(UnmanagedType.ByValTStr, SizeConst=32)] public string name;
    public int f; public short ch; public short r; public int sup; }
}
"@
$bytes = [IO.File]::ReadAllBytes($wav)
$n = [WO]::waveOutGetNumDevs(); $id = -1; $best = ''
$names = @()
for ($i = 0; $i -lt $n; $i++) {
  $c = New-Object WO+CAPS
  [void][WO]::waveOutGetDevCapsW([IntPtr]$i, [ref]$c, [Runtime.InteropServices.Marshal]::SizeOf($c))
  $names += $c.name
  $t = if ($c.name) { $c.name.Trim() } else { '' }
  if ($t.Length -gt 0 -and $device.ToLower().StartsWith($t.ToLower()) -and $t.Length -gt $best.Length) { $id = $i; $best = $t }
}
if ($id -lt 0) { "KEIN GERAET fuer '$device'; vorhanden:"; $names | ForEach-Object { " - $_" }; exit 1 }
"Spiele auf GERAET $id : $best"
$fmt = New-Object byte[] 18
[Array]::Copy($bytes, 20, $fmt, 0, 16)
$dataLen = $bytes.Length - 44
$data = [Runtime.InteropServices.Marshal]::AllocHGlobal($dataLen)
[Runtime.InteropServices.Marshal]::Copy($bytes, 44, $data, $dataLen)
$hdrSize = 4 * [IntPtr]::Size + 16
$hdr = [Runtime.InteropServices.Marshal]::AllocHGlobal($hdrSize)
for ($i = 0; $i -lt $hdrSize; $i++) { [Runtime.InteropServices.Marshal]::WriteByte($hdr, $i, 0) }
[Runtime.InteropServices.Marshal]::WriteIntPtr($hdr, 0, $data)
[Runtime.InteropServices.Marshal]::WriteInt32($hdr, [IntPtr]::Size, $dataLen)
$h = [IntPtr]::Zero
$r = [WO]::waveOutOpen([ref]$h, $id, $fmt, [IntPtr]::Zero, [IntPtr]::Zero, 0)
if ($r -ne 0) { "waveOutOpen Fehler $r"; exit 1 }
[void][WO]::waveOutPrepareHeader($h, $hdr, $hdrSize)
[void][WO]::waveOutWrite($h, $hdr, $hdrSize)
$flagsOff = 2 * [IntPtr]::Size + 8
$bytesPerSec = [BitConverter]::ToInt32($bytes, 28)
$ms = [int](1000.0 * $dataLen / $bytesPerSec) + 2000
$waited = 0
while ((([Runtime.InteropServices.Marshal]::ReadInt32($hdr, $flagsOff)) -band 1) -eq 0 -and $waited -lt $ms) { Start-Sleep -Milliseconds 100; $waited += 100 }
[void][WO]::waveOutUnprepareHeader($h, $hdr, $hdrSize)
[void][WO]::waveOutClose($h)
"Wiedergabe fertig nach $waited ms"
