# png_diff.ps1 - DIFERENCIA NUMERICA ENTRE DOS CAPTURAS.
#
# POR QUE EXISTE (2026-10-19): el General reporto "formas de bloques raras que FLUCTUAN constantemente".
# "Fluctua" es una afirmacion TEMPORAL y el ojo no la puede cuantificar: dos capturas del MISMO punto con
# la camara quieta tienen que ser IGUALES si nada se anima. Este script da el numero: cuantos pixeles
# cambian y cuanto. Sin esto, "parece que fluctua" y "se ve estable" son las dos opiniones y ninguna es
# un dato.
#
# USO:
#   .\scripts\png_diff.ps1 -A build\light-shots\a-0.png -B build\light-shots\a-1.png
#
# SALIDA: magnitud media (0..255) y % de pixeles que cambian mas que -Threshold.
# OJO: lava, agua, hojas con viento y nubes SE ANIMAN => compara escenas sin animacion (piedra, antorcha).

param(
    [Parameter(Mandatory = $true)][string]$A,
    [Parameter(Mandatory = $true)][string]$B,
    [int]$Threshold = 8,
    [string]$DiffOut = ''
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing

$imgA = [System.Drawing.Bitmap]::FromFile((Resolve-Path $A))
$imgB = [System.Drawing.Bitmap]::FromFile((Resolve-Path $B))
try {
    if ($imgA.Width -ne $imgB.Width -or $imgA.Height -ne $imgB.Height) {
        Write-Host "[FAIL] tamanos distintos: $($imgA.Width)x$($imgA.Height) vs $($imgB.Width)x$($imgB.Height)"
        exit 2
    }
    $w = $imgA.Width
    $h = $imgA.Height
    $rect = New-Object System.Drawing.Rectangle 0, 0, $w, $h
    # LockBits: leer pixel a pixel con GetPixel es ~100x mas lento y con 1920x1080 se nota.
    $fmt = [System.Drawing.Imaging.PixelFormat]::Format32bppArgb
    $bitsA = $imgA.LockBits($rect, [System.Drawing.Imaging.ImageLockMode]::ReadOnly, $fmt)
    $bitsB = $imgB.LockBits($rect, [System.Drawing.Imaging.ImageLockMode]::ReadOnly, $fmt)
    try {
        $stride = $bitsA.Stride
        $bytes = $stride * $h
        $bufA = New-Object byte[] $bytes
        $bufB = New-Object byte[] $bytes
        [System.Runtime.InteropServices.Marshal]::Copy($bitsA.Scan0, $bufA, 0, $bytes)
        [System.Runtime.InteropServices.Marshal]::Copy($bitsB.Scan0, $bufB, 0, $bytes)

        [long]$sum = 0
        [long]$changed = 0
        [long]$maxDelta = 0
        $diffBitmap = $null
        if ($DiffOut -ne '') {
            $diffBitmap = New-Object System.Drawing.Bitmap $w, $h, $fmt
        }
        $p = 0
        for ($y = 0; $y -lt $h; $y++) {
            for ($x = 0; $x -lt $w; $x++) {
                $i = $y * $stride + $x * 4
                # B,G,R (el orden en memoria es BGRA)
                $db = [Math]::Abs([int]$bufA[$i] - [int]$bufB[$i])
                $dg = [Math]::Abs([int]$bufA[$i + 1] - [int]$bufB[$i + 1])
                $dr = [Math]::Abs([int]$bufA[$i + 2] - [int]$bufB[$i + 2])
                $d = [Math]::Max($dr, [Math]::Max($dg, $db))
                $sum += [long]($dr + $dg + $db)
                if ($d -gt $Threshold) { $changed++ }
                if ($d -gt $maxDelta) { $maxDelta = $d }
                if ($diffBitmap -ne $null) {
                    $v = [Math]::Min(255, $d * 8)
                    $diffBitmap.SetPixel($x, $y, [System.Drawing.Color]::FromArgb(255, $v, $v, $v))
                }
                $p++
            }
        }
        $total = [long]$w * $h
        $mean = [Math]::Round($sum / (3.0 * $total), 3)
        $pct = [Math]::Round(100.0 * $changed / $total, 2)
        Write-Host ("A: {0}" -f $A)
        Write-Host ("B: {0}" -f $B)
        Write-Host ("tamano      : {0}x{1}" -f $w, $h)
        Write-Host ("magnitud    : {0} / 255 (media de los 3 canales)" -f $mean)
        Write-Host ("pixeles >{0}  : {1}% ({2} de {3})" -f $Threshold, $pct, $changed, $total)
        Write-Host ("delta max   : {0}" -f $maxDelta)
        if ($diffBitmap -ne $null) {
            $diffBitmap.Save($DiffOut, [System.Drawing.Imaging.ImageFormat]::Png)
            Write-Host ("diferencias : {0} (x8 para que se vea)" -f $DiffOut)
        }
        if ($pct -lt 0.5) {
            Write-Host "[OK] practicamente IDENTICAS (no hay animacion ni churn en esta escena)"
        } else {
            Write-Host "[OJO] cambian: revisar si la escena tiene animacion (lava/agua/viento) o si hay churn"
        }
        if ($diffBitmap -ne $null) { $diffBitmap.Dispose() }
    } finally {
        $imgA.UnlockBits($bitsA)
        $imgB.UnlockBits($bitsB)
    }
} finally {
    $imgA.Dispose()
    $imgB.Dispose()
}
