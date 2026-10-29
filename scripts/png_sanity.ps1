# [DELTA] (2026-10-29) TEST VISUAL AUTOMATIZADO: "el juego se ve".
#
# POR QUE EXISTE: la suite de gametests ya saca una captura por test (TestRegistry ->
# TestUtils.obtainScreenshot, camara fija). Lo que faltaba es MIRARLAS sin ojos: este script dice si
# una captura esta ROTA (negra, de un solo color, o practicamente plana) y devuelve codigo de salida
# distinto de cero si alguna lo esta. Caza el fallo clasico del renderer: "arranca, los tests pasan,
# y la pantalla esta en negro".
#
# USO:
#   powershell -NoProfile -File scripts\png_sanity.ps1 -Dir organellium-neoforge\run\screenshots
#   powershell -NoProfile -File scripts\png_sanity.ps1 -Dir <dir> -Json
#
# CRITERIOS (por imagen, sobre una muestra dispersa):
#   - colores distintos (cuantizados a 5 bits por canal) >= -MinColors   -> hay escena, no un plano
#   - brillo medio (luma 0..255) >= -MinMean                             -> no esta en negro
#   - fraccion del color DOMINANTE <= -MaxUniform                        -> no es un color plano
#
# MUESTREO: se recorren -Samples x -Samples puntos (rejilla). 96x96 por imagen es de sobra para
# distinguir "escena" de "negro", y evita los 30 millones de pixeles que harian esto inusable.

param(
    [Parameter(Mandatory = $true)][string]$Dir,
    [int]$MinColors = 48,
    [double]$MinMean = 6.0,
    [double]$MaxUniform = 0.97,
    [int]$Samples = 96,
    # [DELTA] (2026-10-29) Solo unas pocas: 74 capturas por corrida es ruido, no revision.
    # Se miran las -Pick mas RECIENTES (las de esta corrida) y ya.
    [int]$Pick = 4,
    # [DELTA] (2026-10-29) Fraccion minima de pixeles de CIELO en el cuarto superior. Es lo que
    # distingue un paisaje de una plataforma en el vacio: el conteo de colores NO distingue (el
    # overlay de F3 ya aporta cien colores). 0 = no se comprueba.
    [double]$MinTopSky = 0.0,
    # [DELTA] (2026-10-29) Techo de brillo: una ESCENA de terreno llena el cuadro (luma ~77) y una
    # plataforma en el vacio es casi todo fondo claro (154-169). 999 = no se comprueba.
    [double]$MaxMean = 999.0,
    [switch]$Json
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing

$files = Get-ChildItem -Path $Dir -Filter *.png -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending | Select-Object -First $Pick
if (-not $files) { Write-Error "sin PNGs en $Dir"; exit 2 }

$bad = 0
$rows = @()

foreach ($f in $files) {
    $bmp = [System.Drawing.Bitmap]::FromFile($f.FullName)
    try {
        $w = $bmp.Width
        $h = $bmp.Height
        $counts = @{}
        $lumaSum = 0.0
        $n = 0
        $dominant = 0
        $topN = 0
        $topSky = 0

        for ($sy = 0; $sy -lt $Samples; $sy++) {
            $y = [int](($sy + 0.5) * $h / $Samples)
            if ($y -ge $h) { $y = $h - 1 }

            for ($sx = 0; $sx -lt $Samples; $sx++) {
                $x = [int](($sx + 0.5) * $w / $Samples)
                if ($x -ge $w) { $x = $w - 1 }

                $c = $bmp.GetPixel($x, $y)
                $lumaSum += 0.2126 * $c.R + 0.7152 * $c.G + 0.0722 * $c.B
                $n++

                # [DELTA] (2026-10-29) cielo = azul dominante, en el cuarto superior. (o_o)
                if ($sy -lt [int]($Samples / 4)) {
                    $topN++
                    if ($c.B -gt $c.R -and $c.B -gt $c.G -and $c.B -gt 120) { $topSky++ }
                }

                $key = (($c.R -shr 3) -shl 10) -bor (($c.G -shr 3) -shl 5) -bor ($c.B -shr 3)
                if ($counts.ContainsKey($key)) {
                    $v = $counts[$key] + 1
                    $counts[$key] = $v
                    if ($v -gt $dominant) { $dominant = $v }
                } else {
                    $counts[$key] = 1
                    if ($dominant -lt 1) { $dominant = 1 }
                }
            }
        }

        $mean = if ($n -gt 0) { $lumaSum / $n } else { 0.0 }
        $uniform = if ($n -gt 0) { [double]$dominant / $n } else { 1.0 }

        $fail = @()
        if ($counts.Count -lt $MinColors) { $fail += "colores=$($counts.Count)<$MinColors" }
        if ($mean -lt $MinMean) { $fail += ("luma={0:N1}<{1}" -f $mean, $MinMean) }
        if ($uniform -gt $MaxUniform) { $fail += ("dominante={0:P0}>{1}" -f $uniform, $MaxUniform) }

        $sky = if ($topN -gt 0) { [double]$topSky / $topN } else { 0.0 }
        if ($MinTopSky -gt 0 -and $sky -lt $MinTopSky) { $fail += ("cielo={0:P0}<{1:P0}" -f $sky, $MinTopSky) }
        if ($MaxMean -lt 999.0 -and $mean -gt $MaxMean) { $fail += ("luma={0:N1}>{1}" -f $mean, $MaxMean) }

        if ($fail.Count -gt 0) { $bad++ }

        $rows += [pscustomobject]@{
            name    = $f.Name
            colors  = $counts.Count
            luma    = [math]::Round($mean, 1)
            uniform = [math]::Round($uniform, 3)
            sky     = [math]::Round($sky, 3)
            size    = "$($w)x$($h)"
            ok      = ($fail.Count -eq 0)
            why     = ($fail -join ' ')
        }
    } finally {
        $bmp.Dispose()
    }
}

if ($Json) {
    $rows | ConvertTo-Json -Compress
} else {
    $rows | Sort-Object @{ Expression = 'ok'; Descending = $true }, name | ForEach-Object {
        $tag = if ($_.ok) { 'OK  ' } else { 'MAL ' }
        "{0} {1,-46} colores={2,5} luma={3,5} dominante={4,5} {5} {6}" -f $tag, $_.name, $_.colors, $_.luma, $_.uniform, $_.size, $_.why
    }
    ""
    "imagenes=$($rows.Count) mal=$bad (cielo arriba: " + (($rows | ForEach-Object { $_.sky }) -join ", ") + ")"
}

if ($bad -gt 0) { exit 1 }
exit 0
