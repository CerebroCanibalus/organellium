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
    [string]$Pri = '<neoforge-workspace>/organellium',
    [string]$Wt = '<neoforge-workspace>/organellium-luz'
)

$ErrorActionPreference = 'Stop'

# Las cuatro sondas de la escena `l128` y lo que se espera de cada una.
$Sonda = '0 201 4;0 201 118;5 201 118;-5 201 118'

function Invoke-Captura([string]$tag, [string]$extraCfg) {
    $argv = @('-ExecutionPolicy', 'Bypass', '-File', (Join-Path $Pri 'scripts/luz_captura.ps1'),
        '-Tag', $tag, '-Sha', $Sha, '-Escena', 'l128', '-KeepSaves', '-Sonda', $Sonda)
    if (-not [string]::IsNullOrWhiteSpace($extraCfg)) { $argv += @('-ExtraCfg', $extraCfg) }
    & powershell @argv 2>&1 | ForEach-Object { $_.Trim() } | Out-Null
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
            v    = [int64]$v.Groups[1].Value
            nivel = [int]$niv.Groups[1].Value
            luma = [double]$luma.Groups[1].Value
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
Write-Host '[check] corrida del banco (escena l128)...' -ForegroundColor Cyan
$pngOn = Invoke-Captura $Tag ''
$s = Leer-Sondas $Tag
if ($s.Count -lt 4) { throw ('la sonda solo dejo ' + $s.Count + ' puntos: la corrida no es valida') }

$cerca = $s['0,201,4']
$lejos = $s['0,201,118']
$tapado = $s['5,201,118']
$aire = $s['-5,201,118']

$cCerca = Canales $cerca.v
$cLejos = Canales $lejos.v
$cTap = Canales $tapado.v
$cAire = Canales $aire.v

Write-Host ''
Write-Host 'SONDA (campo horneado, atlas del near tier)' -ForegroundColor Cyan
foreach ($k in @('0,201,4', '0,201,118', '5,201,118', '-5,201,118')) {
    $x = $s[$k]
    $c = Canales $x.v
    Write-Host ('  (' + $k + ')  nivel=' + $x.nivel + '  rgb=(' + $c.r + ',' + $c.g + ',' + $c.b + ')  luma=' + [Math]::Round($x.luma, 4))
}

Write-Host ''
Write-Host 'VEREDICTO' -ForegroundColor Cyan
Veredicto 'LUZ CON COLOR (charco de la antorcha)' `
    (($cerca.nivel -ge 4) -and ($cCerca.r -gt ($cCerca.b + 8))) `
    ('nivel=' + $cerca.nivel + ' rgb=(' + $cCerca.r + ',' + $cCerca.g + ',' + $cCerca.b + ')  (pide nivel>=4 y R>B+8)')

Veredicto 'LUZ CON COLOR A 128 (charco del magma)' `
    (($lejos.nivel -ge 3) -and ($cLejos.r -gt ($cLejos.b + 8))) `
    ('nivel=' + $lejos.nivel + ' rgb=(' + $cLejos.r + ',' + $cLejos.g + ',' + $cLejos.b + ')  (pide nivel>=3 y R>B+8)')

Veredicto 'SOMBRA (el pilar tapa la luz)' `
    (($tapado.nivel -eq 0) -and ($aire.nivel -ge 2)) `
    ('tapado nivel=' + $tapado.nivel + ' contra referencia nivel=' + $aire.nivel + '  (pide 0 contra >=2)')

# 2) LA FOTO: croma del charco cercano (el defecto del 23-11 daba R=G=B exacto).
Write-Host ''
Write-Host 'FOTO (croma del charco cercano)' -ForegroundColor Cyan
$med = & python (Join-Path $Pri 'scripts/foto_veredicto.py') $pngOn --zona 880 700 1000 800 --etiqueta charco 2>&1
$med | ForEach-Object { Write-Host ('  ' + $_) }
$linea = ($med | Where-Object { $_ -match 'charco' })
$croma = 0.0
$mcr = [regex]::Match($linea, 'croma=([0-9.]+)')
if ($mcr.Success) { $croma = [double]$mcr.Groups[1].Value }
Veredicto 'LA FOTO TIENE COLOR (croma)' ($croma -ge 0.10) ('croma=' + $croma + '  (pide >=0.10)')

# 3) EL BLOOM: solo con el CONTROL (una foto sola no lo puede juzgar).
if ($BloomAb) {
    Write-Host ''
    Write-Host '[check] control con el bloom APAGADO...' -ForegroundColor Cyan
    $tagOff = $Tag + '-bloomoff'
    $pngOff = Invoke-Captura $tagOff 'organellium.bloom=false'
    $zona = @('925 645 975 685')
    $on = & python (Join-Path $Pri 'scripts/foto_veredicto.py') $pngOn --zona 925 645 975 685 --etiqueta halo 2>&1
    $off = & python (Join-Path $Pri 'scripts/foto_veredicto.py') $pngOff --zona 925 645 975 685 --etiqueta halo 2>&1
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
