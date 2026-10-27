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
    [string]$DiffOut = '',
    # [DELTA] 2026-10-19: salida MAQUINA (una linea JSON) para que otros scripts puedan decidir sin
    # parsear texto humano. Con -Json se imprime SOLO el JSON (y el codigo de salida sigue siendo 0).
    [switch]$Json,
    # [DELTA] 2026-10-19: REGION DE INTERES. "x,y,w,h" en pixeles (origen arriba-izquierda). Sirve para
    # medir la ESTABILIDAD DE LA LUZ sin que la distraiga lo que se ANIMA en los bordes (hojas con
    # viento, nubes, el chat de la esquina): se compara solo la region que nos importa.
    [string]$Rect = ''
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
    # OJO: el nombre NO puede ser `$rect`: PowerShell no distingue mayusculas y colisionaria con el
    # parametro `-Rect` (la region de interes) => LockBits recibia una cadena y reventaba.
    $fullRect = New-Object System.Drawing.Rectangle 0, 0, $w, $h
    # LockBits: leer pixel a pixel con GetPixel es ~100x mas lento y con 1920x1080 se nota.
    $fmt = [System.Drawing.Imaging.PixelFormat]::Format32bppArgb
    $bitsA = $imgA.LockBits($fullRect, [System.Drawing.Imaging.ImageLockMode]::ReadOnly, $fmt)
    $bitsB = $imgB.LockBits($fullRect, [System.Drawing.Imaging.ImageLockMode]::ReadOnly, $fmt)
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
        # [DELTA] 2026-10-19: REGION DE INTERES (opcional). "x,y,w,h" => solo se comparan esos
        # pixeles (el total y el porcentaje se calculan sobre la region, no sobre el frame entero).
        $rx = 0; $ry = 0; $rw = $w; $rh = $h
        if ($Rect -ne '') {
            $parts = $Rect.Split(',')
            if ($parts.Count -eq 4) {
                $rx = [Math]::Max(0, [int]$parts[0])
                $ry = [Math]::Max(0, [int]$parts[1])
                $rw = [Math]::Min($w - $rx, [int]$parts[2])
                $rh = [Math]::Min($h - $ry, [int]$parts[3])
            }
        }
        for ($y = $ry; $y -lt ($ry + $rh); $y++) {
            for ($x = $rx; $x -lt ($rx + $rw); $x++) {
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
        $total = [long]$rw * $rh
        $mean = [Math]::Round($sum / (3.0 * $total), 3)
        $pct = [Math]::Round(100.0 * $changed / $total, 2)
        if ($diffBitmap -ne $null) {
            $diffBitmap.Save($DiffOut, [System.Drawing.Imaging.ImageFormat]::Png)
        }
        if ($Json) {
            # [DELTA] 2026-10-19: la linea de verdad para los scripts (el test multi-angulo decide
            # con estos numeros, no con el texto de arriba).
            $obj = [ordered]@{
                a           = $A
                b           = $B
                width       = $w
                height      = $h
                rect        = "$rx,$ry,$rw,$rh"
                threshold   = $Threshold
                mean        = $mean
                pctChanged  = $pct
                changed     = $changed
                total       = $total
                maxDelta    = $maxDelta
                diffOut     = $DiffOut
            }
            Write-Output ($obj | ConvertTo-Json -Compress)
        } else {
            Write-Host ("A: {0}" -f $A)
            Write-Host ("B: {0}" -f $B)
            Write-Host ("tamano      : {0}x{1}  region: {2}" -f $w, $h, "$rx,$ry,$rw,$rh")
            Write-Host ("magnitud    : {0} / 255 (media de los 3 canales)" -f $mean)
            Write-Host ("pixeles >{0}  : {1}% ({2} de {3})" -f $Threshold, $pct, $changed, $total)
            Write-Host ("delta max   : {0}" -f $maxDelta)
            if ($diffBitmap -ne $null) {
                Write-Host ("diferencias : {0} (x8 para que se vea)" -f $DiffOut)
            }
            if ($pct -lt 0.5) {
                Write-Host "[OK] practicamente IDENTICAS (no hay animacion ni churn en esta escena)"
            } else {
                Write-Host "[OJO] cambian: revisar si la escena tiene animacion (lava/agua/viento) o si hay churn"
            }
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
