# niebla_blend_gate.ps1 - LA PUERTA DE LOS CAMINOS CON MEZCLA Y CON LA PROFUNDIDAD EN SITIO
# (docs/plans/multipass.md, Ruta B y escalon 1b)
#
# QUE HACE: guarda el brazo actual (la captura y el log del cliente) con una etiqueta y compara dos
# brazos. La comparacion son DOS COSAS:
#   1. EL DATO: la linea `[render]` (passes/cierres/copias/color/depth/bytes) -> dice cuantas COPIAS
#      de pantalla completa hace cada brazo y DE QUE (el legacy hace 3: color=1 depth=2; el blend
#      hace 2: color=0 depth=2; con la profundidad en sitio, 1: color=0 depth=1).
#   2. EL DAÑO: el diff de las capturas (scripts/png_diff.ps1) -> el camino nuevo tiene que verse
#      IGUAL que el viejo (el criterio es "bien o mejor", y aqui "igual" es el techo: si el camino
#      cambia la imagen, las copias que se ahorran no compran nada).
#
# USO:
#   # antes del brazo:
#   set NIEBLA_SONDA=1
#   set NIEBLA_BLEND=0
#   set NIEBLA_DEPTH=0
#   scripts\ab_niebla.bat on
#   powershell -File scripts\niebla_blend_gate.ps1 -Guardar legacy
#   # y luego el otro brazo:
#   set NIEBLA_BLEND=1
#   set NIEBLA_DEPTH=1
#   scripts\ab_niebla.bat on
#   powershell -File scripts\niebla_blend_gate.ps1 -Guardar nuevo
#   # y la puerta (CON el control: dos corridas del MISMO camino):
#   powershell -File scripts\niebla_blend_gate.ps1 -Comparar legacy -B nuevo -Control legacy2
#
# EL CONTROL (opcional pero RECOMENDADO): dos corridas del mismo camino NO son iguales (el dither
# del fade-in de los chunks depende del frame de la foto: landmine 40). MEDIDO 31-10: el control
# daba 2,82 % de pixeles => el criterio NO es "0 %" (imposible con este instrumento) sino "el cambio
# entre caminos NO supera el ruido del control".
#
# SALIDA: la diferencia de las capturas (magnitud media y % de pixeles) y las dos lineas `[render]`.
# Exit code: 0 si la puerta pasa, 1 si no (o si no hay los dos brazos).

param(
    [string]$Guardar = '',
    [string]$Comparar = '',
    [string]$B = '',
    [string]$Control = '',
    [int]$Threshold = 8,
    # La magnitud media maxima que se acepta como "la imagen es la misma" (0..255).
    [double]$MaxMagnitud = 0.5,
    [double]$MaxPixeles = 0.5
)

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot
Set-Location $repoRoot

$shots = "build\shots"
$cap = Join-Path $shots "niebla_on.png"
$log = "organellium-neoforge\run\logs\latest.log"

function Guardar-Brazo([string]$tag) {
    if (-not (Test-Path $cap)) {
        Write-Error "No hay captura en $cap (el banco no dejo el brazo). Ver build\niebla-on.out"
        exit 2
    }
    Copy-Item $cap (Join-Path $shots "niebla_$tag.png") -Force
    if (Test-Path $log) {
        Copy-Item $log "build\niebla_$tag.log" -Force
    }
    Write-Host "[gate] brazo '$tag' guardado: $shots\niebla_$tag.png"
}

function Linea-Render([string]$tag) {
    $f = "build\niebla_$tag.log"
    if (-not (Test-Path $f)) {
        return "(sin log: $f)"
    }
    $linea = Select-String -Path $f -Pattern '\[render\]' -Encoding UTF8 |
        Select-Object -Last 1 | ForEach-Object { $_.Line.Trim() }
    if (-not $linea) { return "(el log no tiene ninguna linea [render]: el flag -Dorganellium.sonda.frame no llego?)" }
    return $linea
}

function Valor-Render([string]$tag, [string]$clave) {
    $f = "build\niebla_$tag.log"
    if (-not (Test-Path $f)) { return -1 }
    $m = Select-String -Path $f -Pattern "\[render\].*$clave=(\d+)" -Encoding UTF8 | Select-Object -Last 1
    if (-not $m) { return -1 }
    return [int]$m.Matches[0].Groups[1].Value
}
if ($Guardar -ne "") {
    Guardar-Brazo $Guardar
    exit 0
}

if ($Comparar -ne "" -and $B -ne "") {
    $a = Join-Path $shots "niebla_$Comparar.png"
    $c = Join-Path $shots "niebla_$B.png"
    if (-not (Test-Path $a) -or -not (Test-Path $c)) {
        Write-Error "Faltan las capturas ($a / $c). Guarda los dos brazos antes."
        exit 2
    }

    Write-Host ""
    Write-Host "=== EL DATO (la sonda del frame) ==="
    Write-Host ("  {0,-8} {1}" -f $Comparar, (Linea-Render $Comparar))
    Write-Host ("  {0,-8} {1}" -f $B, (Linea-Render $B))
    $copA = Valor-Render $Comparar 'copias'
    $copB = Valor-Render $B 'copias'
    # [DELTA] (2026-10-31) EL DESGLOSE: cuantas de esas copias son de COLOR y cuantas de PROFUNDIDAD.
    # Sin esto la cuenta no dice QUE se quita (MEDIDO 31-10: dos brazos con el mismo total y distinto
    # desglose => no se puede atribuir el cambio a nada).
    $colA = Valor-Render $Comparar 'color'
    $colB = Valor-Render $B 'color'
    $depA = Valor-Render $Comparar 'depth'
    $depB = Valor-Render $B 'depth'
    Write-Host ("  copias: {0} -> {1}  (delta {2})" -f $copA, $copB, ($copB - $copA))
    Write-Host ("    color: {0} -> {1}   depth: {2} -> {3}" -f $colA, $colB, $depA, $depB)
    $anidA = Valor-Render $Comparar 'anidados'
    $anidB = Valor-Render $B 'anidados'
    Write-Host ("  anidados (el pass anidado, deberia ser 0): {0} -> {1}" -f $anidA, $anidB)

    Write-Host ""
    Write-Host "=== EL DAÑO (el diff de las capturas) ==="
    $json = & powershell -NoProfile -File scripts\png_diff.ps1 -A $a -B $c -Threshold $Threshold -Json
    Write-Host ("  " + ($json -join " "))
    $obj = $null
    foreach ($l in $json) { try { $obj = $l | ConvertFrom-Json; break } catch { } }
    if ($null -eq $obj) {
        Write-Host "  (no se pudo leer el JSON del diff; mira el numero de arriba)"
        exit 1
    }

    # [DELTA] (2026-10-31) EL SUELO DE RUIDO: dos corridas del MISMO camino NO son iguales (el
    # dither del fade-in de los chunks depende del frame de la foto: landmine 40). MEDIDO 31-10: el
    # control daba 2,82 % de pixeles => un diff del 0,48 % ENTRE CAMINOS esta POR DEBAJO del ruido.
    # Por eso el criterio no es "0 %" (imposible con este instrumento) sino "no mas que el control".
    $ruidoPct = -1.0
    $ruidoMean = -1.0
    if ($Control -ne "") {
        $ctrlA = Join-Path $shots "niebla_$Control.png"
        if (Test-Path $ctrlA) {
            $jsonC = & powershell -NoProfile -File scripts\png_diff.ps1 -A $ctrlA -B $a -Threshold $Threshold -Json
            Write-Host ("  CONTROL (el mismo camino dos veces): " + ($jsonC -join " "))
            foreach ($l in $jsonC) { try { $o = $l | ConvertFrom-Json; $ruidoPct = [double]$o.pctChanged; $ruidoMean = [double]$o.mean; break } catch { } }
        } else {
            Write-Host "  (no hay control '$Control': el criterio sera el absoluto)"
        }
    }

    Write-Host ""
    Write-Host "=== EL VEREDICTO ==="
    $ok = $true
    if ($ruidoPct -ge 0) {
        if ([double]$obj.pctChanged -gt $ruidoPct) {
            $ok = $false
            Write-Host ("  FALLO: el cambio entre caminos ({0} %) supera el RUIDO del control ({1} %)" -f $obj.pctChanged, $ruidoPct)
        } else {
            Write-Host ("  OK: el cambio entre caminos ({0} %) NO supera el ruido del control ({1} %)" -f $obj.pctChanged, $ruidoPct)
        }
        if ([double]$obj.mean -gt $ruidoMean) {
            $ok = $false
            Write-Host ("  FALLO: la magnitud media ({0}) supera la del control ({1})" -f $obj.mean, $ruidoMean)
        }
    } else {
        if ([double]$obj.meanMagnitude -gt $MaxMagnitud) { $ok = $false; Write-Host ("  FALLO: la magnitud media ({0}) > {1}" -f $obj.meanMagnitude, $MaxMagnitud) }
        if ([double]$obj.changedPercent -gt $MaxPixeles) { $ok = $false; Write-Host ("  FALLO: el % de pixeles ({0}) > {1}" -f $obj.changedPercent, $MaxPixeles) }
    }
    if ($copA -ge 0 -and $copB -ge 0 -and $copB -ge $copA) { $ok = $false; Write-Host ("  FALLO: el camino B NO ha quitado copias ({0} -> {1})" -f $copA, $copB) }
    else { Write-Host ("  OK: las copias {0} -> {1} (el camino B quita {2})" -f $copA, $copB, ($copA - $copB)) }
    if ($anidA -gt 0 -or $anidB -gt 0) { Write-Host ("  AVISO: hay passes ANIDADOS ({0} / {1}): el bug abierto del grafo es REAL (docs/plans/multipass.md 1.3)" -f $anidA, $anidB) }
    if ($ok) { Write-Host "  VEREDICTO: OK (la imagen no cambia mas que el ruido del instrumento y el blend quita copias)" }
    exit $(if ($ok) { 0 } else { 1 })
}

Write-Error "Uso: -Guardar <tag> | -Comparar <tagA> -B <tagB> [-Control <tag>]"
exit 2
