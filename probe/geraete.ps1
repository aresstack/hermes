Add-Type -TypeDefinition @"
using System; using System.Runtime.InteropServices;
public class W {
  [DllImport("winmm.dll")] public static extern int waveOutGetNumDevs();
  [DllImport("winmm.dll", CharSet=CharSet.Unicode)] public static extern int waveOutGetDevCapsW(IntPtr d, ref C c, int s);
  [StructLayout(LayoutKind.Sequential, CharSet=CharSet.Unicode)]
  public struct C { public short a; public short b; public int v;
    [MarshalAs(UnmanagedType.ByValTStr, SizeConst=32)] public string name;
    public int f; public short ch; public short r; public int sup; }
}
"@
$n = [W]::waveOutGetNumDevs()
for ($i = 0; $i -lt $n; $i++) {
  $c = New-Object W+C
  [void][W]::waveOutGetDevCapsW([IntPtr]$i, [ref]$c, [Runtime.InteropServices.Marshal]::SizeOf($c))
  "GERAET $i : $($c.name)"
}
foreach ($f in 'defaults.json','setup.json') {
  $p = Join-Path $env:USERPROFILE ".ai-trader\$f"
  if (Test-Path $p) {
    $raw = Get-Content $p -Raw
    foreach ($m in [regex]::Matches($raw, '.{0,70}(ger\u00e4t|erät|evice|utsprecher|udio|laut|klang|sound).{0,70}', 'IgnoreCase')) { "SETTING($f): $($m.Value -replace '\s+', ' ')" }
  }
}
