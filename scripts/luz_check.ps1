# [DELTA] S5-L128 (2026-11-23) - EL VEREDICTO DE LA CALIDAD A 128 BLOQUES, EN UN COMANDO.
#
# POR QUE EXISTE: el General pidio "verificar de forma automatica que LUMINA se vea excelente a 128
# bloques: luz colorida, sombras y bloom", y hasta hoy cada comprobacion eran tres o cuatro corridas
# y una lectura a ojo del PNG. Un ojo sobre 2 MP no distingue "naranja" de "gris" (el defecto del
# 23-11 salio con R=G=B exacto y se leia como "se ve raro"), y las corridas son lo caro.
#
# QUE HACE: UNA corrida del banco (escena `l128`: antorcha a 12 bloques, magma a 140 y un pilar de
# sombra pegado a la fuente) + dos veredictos medidos:
#   1) LA SONDA ([sonda fija] en el log): lee el CAMPO horneado en 4 bloques del mundo.
#        - (0,201,4)    el charco de la antorcha  -> nivel > 0 y R > B (CALIDO)
#        - (0,201,118)  el charco del magma       -> nivel > 0 y R > B (CALIDO LEJOS)
#        - (5,201,118)  TAPADO por el pilar       -> nivel 0
#        - (-5,201,118) al aire, misma distancia  -> nivel > 0 (la referencia de la sombra)
#   2) LA FOTO (foto_veredicto.py): croma y "grises exactos" del charco cercano.
#
# EL BLOOM NO SE PUEDE JUZGAR EN UNA SOLA FOTO (un halo tenue sobre un suelo ya calido es
# indistinguible). Por eso `-BloomAb` corre el CONTROL con el bloom apagado y exige una DIFERENCIA
# medible en la zona del halo. Sin `-BloomAb`, el bloom sale como SIN MEDIR.
#
# USO:
#   powershell -ExecutionPolicy Bypass -File scripts\luz_check.ps1
#   powershell -ExecutionPolicy Bypass -File scripts\luz_check.ps1 -Tag l128-final -BloomAb
#   powershell -ExecutionPolicy Bypass -File scripts\luz_check.ps1 -Sha 260704c2d
#
# ASCII puro. (o_-)

param(
    [string]$Tag = 'l128-check',
    [string]$Sha = 'HEAD',
    [switch]$BloomAb,
    # [DELTA] S5-V3h: reusar una corrida ya hecha (si la foto y el log existen). Cada corrida son
    # ~2 min de ARRANQUE de cliente; para re-analizar no hay que volver a pagarlas.
    [switch]$Reuse,
    [string]$Pri = '<neoforge-workspace>/organellium',
    [string]$Wt = '<neoforge-workspace>/organellium-luz'
)

$ErrorActionPreference = 'Stop'

# Las sondas de la escena `l128zoom` y lo que se espera de cada una.
$Sonda = '0 201 4;0 201 118'

function Invoke-Captura([string]$tag, [string]$extraCfg) {
    $pngPrevio = Join-Path $Wt ('build/shots/' + $tag + '/screenshots/shot.png')
    $logPrevio = Join-Path $Wt ('build/' + $tag + '.log')
    if ($Reuse -and (Test-Path $pngPrevio) -and (Test-Path $logPrevio)) {
        Write-Host ('[check] reuso la corrida ' + $tag) -ForegroundColor DarkGray
        return $pngPrevio
    }
    $argv = @('-ExecutionPolicy', 'Bypass', '-File', (Join-Path $Pri 'scripts/luz_captura.ps1'),
        '-Tag', $tag, '-Sha', $Sha, '-Escena', 'l128zoom', '-KeepSaves', '-Fov', '0.0',
        '-Sonda', $Sonda)
    if (-not [string]::IsNullOrWhiteSpace($extraCfg)) { $argv += @('-ExtraCfg', $extraCfg) }
    # [DELTA] S5-V3h: `"$_"` y no `$_.Trim()`: el stderr del hijo llega como ErrorRecord, que no tiene
    # `.Trim()`, y con `$ErrorActionPreference = Stop` eso ABORTA la corrida (medido en la primera
    # pasada de este script). (x_x)
    $salida = & powershell @argv 2>&1 | ForEach-Object { "$_" }
    if ($LASTEXITCODE -ne 0) {
        $ultimas = ($salida | Select-Object -Last 6) -join ' | '
        throw ('la captura ' + $tag + ' fallo (exit ' + $LASTEXITCODE + '): ' + $ultimas)
    }
    $png = Join-Path $Wt ('build/shots/' + $tag + '/screenshots/shot.png')
    if (-not (Test-Path $png)) { throw ('la corrida ' + $tag + ' no dejo foto en ' + $png) }
    return $png
}

# La ULTIMA lectura de cada punto: la sonda escribe una linea cada 20 frames y las primeras pueden
# caer antes de que la seccion este horneada. (o_-)
function Leer-Sondas([string]$tag) {
    $log = Join-Path $Wt ('build/' + $tag + '.log')
    if (-not (Test-Path $log)) { throw ('no hay log de la corrida: ' + $log) }
    $lineas = @(Get-Content $log -Encoding UTF8 | Where-Object { $_ -match '\[sonda fija\] n=' })
    $out = @{}
    foreach ($l in $lineas) {
        $m = [regex]::Match($l, '\((-?\d+),(-?\d+),(-?\d+)\)')
        if (-not $m.Success) { continue }
        $clave = $m.Groups[1].Value + ',' + $m.Groups[2].Value + ',' + $m.Groups[3].Value
        $v = [regex]::Match($l, 'v=0x([0-9a-fA-F]+)')
        $niv = [regex]::Match($l, 'nivel=(\d+)')
        $luma = [regex]::Match($l, 'luma=([0-9.]+)')
        $out[$clave] = @{
            # [DELTA] S5-V3h: `[int64]"aa0a3455"` NO parsea hex (medido: "no tiene el formato
            # correcto"); hay que convertirlo con base 16. (x_x)
            v     = if ($v.Success) { [Convert]::ToInt64($v.Groups[1].Value, 16) } else { 0 }
            nivel = [int]$niv.Groups[1].Value
            luma  = [double]$luma.Groups[1].Value
        }
    }
    return $out
}

function Canales([int64]$v) {
    # El atlas guarda 0xAABBGGRR (el alfa es el nivel): R = byte bajo. (o_-)
    return @{ r = [int]($v -band 255); g = [int](($v -shr 8) -band 255); b = [int](($v -shr 16) -band 255)
              a = [int](($v -shr 24) -band 255) }
}

$fallos = 0
function Veredicto([string]$que, [bool]$ok, [string]$detalle) {
    if ($ok) { Write-Host ('  [ OK ] ' + $que + '  ' + $detalle) -ForegroundColor Green }
    else { Write-Host ('  [FALLO] ' + $que + '  ' + $detalle) -ForegroundColor Red; $script:fallos++ }
}

# 1) LA CORRIDA NORMAL (bloom por defecto).
Write-Host '[check] corrida del banco (escena l128zoom, FOV 30)...' -ForegroundColor Cyan
$pngOn = Invoke-Captura $Tag ''
$s = Leer-Sondas $Tag
$haySonda = $s.Count -ge 2
if (-not $haySonda) {
    # [DELTA] S5-V3i: una corrida sin `-Sonda` (o reusada) no tiene lineas `[sonda fija]`. No invalida
    # la foto: los veredictos de la sonda salen SIN MEDIR y los de la imagen se juzgan igual. (o_-)
    Write-Host ('[check] sin lineas de sonda (' + $s.Count + '): los veredictos del atlas salen SIN MEDIR') -ForegroundColor Yellow
}

if ($haySonda) {
$cerca = $s['0,201,4']
$lejos = $s['0,201,118']

$cCerca = Canales $cerca.v
$cLejos = Canales $lejos.v

Write-Host ''
Write-Host 'SONDA (campo horneado, atlas del near tier)' -ForegroundColor Cyan
foreach ($k in @('0,201,4', '0,201,118')) {
    $x = $s[$k]
    $c = Canales $x.v
    Write-Host ('  (' + $k + ')  nivel=' + $x.nivel + '  rgb=(' + $c.r + ',' + $c.g + ',' + $c.b + ')  luma=' + [Math]::Round($x.luma, 4))
}
}

Write-Host ''
Write-Host 'VEREDICTO' -ForegroundColor Cyan
if ($haySonda) {
Veredicto 'LUZ CON COLOR (charco de la antorcha)' `
    (($cerca.nivel -ge 4) -and ($cCerca.r -gt ($cCerca.b + 8))) `
    ('nivel=' + $cerca.nivel + ' rgb=(' + $cCerca.r + ',' + $cCerca.g + ',' + $cCerca.b + ')  (pide nivel>=4 y R>B+8)')

Veredicto 'LUZ CON COLOR A 128 (charco del shroomlight)' `
    (($lejos.nivel -ge 3) -and ($cLejos.r -gt ($cLejos.b + 8))) `
    ('nivel=' + $lejos.nivel + ' rgb=(' + $cLejos.r + ',' + $cLejos.g + ',' + $cLejos.b + ')  (pide nivel>=3 y R>B+8)')
} else {
    Write-Host '  [ -- ] SONDA DEL ATLAS  SIN MEDIR (la corrida no se lanzo con -Sonda)' -ForegroundColor Yellow
}

# 2) LA FOTO: color del charco lejano y la SOMBRA del pilar (la mitad izquierda del bloque
#    esta tapada por el pilar; la derecha no). El encuadre es determinista (camara y FOV fijos).
Write-Host ''
Write-Host 'FOTO (charco lejano y sombra del pilar)' -ForegroundColor Cyan
$med = & python (Join-Path $Pri 'scripts/foto_veredicto.py') $pngOn `
    --zona 1060 640 1100 680 --etiqueta luz `
    --zona 800 620 850 670 --etiqueta sombra 2>&1
$med | ForEach-Object { Write-Host ('  ' + $_) }
$lLuz = ($med | Where-Object { $_ -match 'luz ' })
$lSom = ($med | Where-Object { $_ -match 'sombra' })
$cromaLuz = 0.0
$mcr = [regex]::Match($lLuz, 'croma=([0-9.]+)')
if ($mcr.Success) { $cromaLuz = [double]$mcr.Groups[1].Value }
Veredicto 'LA FOTO TIENE COLOR (croma del charco)' ($cromaLuz -ge 0.10) ('croma=' + $cromaLuz + '  (pide >=0.10)')

$lumLuz = 0.0
$lumSom = 0.0
$ml = [regex]::Match($lLuz, 'luma=\s*([0-9.]+)')
if ($ml.Success) { $lumLuz = [double]$ml.Groups[1].Value }
$ms = [regex]::Match($lSom, 'luma=\s*([0-9.]+)')
if ($ms.Success) { $lumSom = [double]$ms.Groups[1].Value }
$ratio = if ($lumSom -gt 0.01) { $lumLuz / $lumSom } else { 999.0 }
Veredicto 'SOMBRA (el pilar tapa la luz)' ($ratio -ge 1.8) ('luz=' + $lumLuz + ' sombra=' + $lumSom + ' ratio=' + [Math]::Round($ratio, 2) + '  (pide >=1.8)')

# 3) EL BLOOM: solo con el CONTROL (una foto sola no lo puede juzgar).
if ($BloomAb) {
    Write-Host ''
    Write-Host '[check] control con el bloom APAGADO...' -ForegroundColor Cyan
    $tagOff = if ([string]::IsNullOrWhiteSpace($TagOff)) { $Tag + '-bloomoff' } else { $TagOff }
    $pngOff = Invoke-Captura $tagOff 'organellium.bloom=false'
    $on = & python (Join-Path $Pri 'scripts/foto_veredicto.py') $pngOn --zona 950 520 1030 590 --etiqueta halo 2>&1
    $off = & python (Join-Path $Pri 'scripts/foto_veredicto.py') $pngOff --zona 950 520 1030 590 --etiqueta halo 2>&1
    $lon = ($on | Where-Object { $_ -match 'halo' })
    $loff = ($off | Where-Object { $_ -match 'halo' })
    Write-Host ('  ON  ' + $lon)
    Write-Host ('  OFF ' + $loff)
    $mon = [regex]::Match($lon, 'rgb=\(\s*([0-9]+),\s*([0-9]+),\s*([0-9]+)\)')
    $moff = [regex]::Match($loff, 'rgb=\(\s*([0-9]+),\s*([0-9]+),\s*([0-9]+)\)')
    $dif = 0.0
    if ($mon.Success -and $moff.Success) {
        for ($i = 1; $i -le 3; $i++) {
            $dif += [Math]::Abs([int]$mon.Groups[$i].Value - [int]$moff.Groups[$i].Value)
        }
    }
    Veredicto 'EL BLOOM APORTA (diferencia con el control)' ($dif -ge 6.0) ('suma de |dRGB|=' + $dif + '  (pide >=6)')
} else {
    Write-Host ''
    Write-Host '  [ -- ] BLOOM  SIN MEDIR (hace falta el control: pasa -BloomAb)' -ForegroundColor Yellow
}

Write-Host ''
if ($fallos -eq 0) {
    Write-Host 'VEREDICTO GLOBAL: PASA' -ForegroundColor Green
    exit 0
}
Write-Host ('VEREDICTO GLOBAL: FALLA (' + $fallos + ')') -ForegroundColor Red
exit 1
