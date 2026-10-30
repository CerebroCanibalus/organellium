# [DELTA] (2026-10-30) - Module: scripts
#
# CHECK DE MIXINS: detecta mixins que NO se aplican y clases con varios mixins sin `priority`.
#
# POR QUE EXISTE (medido el 30-10): los 8 mixins de `worldgen.mixin.voxeldedup` llevaban sin regla
# en `MixinConfig` desde que se portaron. El port de FerriteCore entero era CODIGO MUERTO y nadie lo
# noto: el unico sintoma eran 8 lineas `ERROR: No rules matched` entre cientos de lineas de log.
# Un mixin sin regla no avisa, no crashea y no se aplica. Esta es la puerta mecanica. (o_O)
#
# USO:  powershell -NoProfile -File scripts\check_mixins.ps1 [-Verbose]
# SALE: 0 si no hay huerfanos; 1 si hay alguno.
#
# FUENTE DE VERDAD: los arrays de `MixinConfig.java` (RENDER_RULES / WORLDGEN_RULES / GLUE_RULES)
# mas las listas de los `*.mixins.json`. Si se anade un mixin en un paquete nuevo, hay que anadir la
# regla o este script lo dice.

param(
    [switch]$Verbose
)

$ErrorActionPreference = 'Stop'

$raiz = Split-Path -Parent $PSScriptRoot
$src = Join-Path $raiz 'organellium-neoforge\src\main\java\team\visceral\organellium'
$res = Join-Path $raiz 'organellium-neoforge\src\main\resources'
$configJava = Join-Path $src 'mixin\MixinConfig.java'

if (-not (Test-Path $configJava)) {
    Write-Host "ERROR: no encuentro $configJava" -ForegroundColor Red
    exit 1
}

# ---- 1. Leer las reglas de cada dominio desde MixinConfig.java -------------------------------
$texto = [System.IO.File]::ReadAllText($configJava)

function Leer-Reglas($nombre) {
    $m = [regex]::Match($texto, "static final String\[\] $nombre\s*=\s*\{(?<cuerpo>[\s\S]*?)\};")
    if (-not $m.Success) { return @() }
    $cuerpo = $m.Groups['cuerpo'].Value
    $cuerpo = [regex]::Replace($cuerpo, '//[^\r\n]*', '')
    [regex]::Matches($cuerpo, '"([^"]+)"') | ForEach-Object { $_.Groups[1].Value }
}

$dominios = @{
    'render'   = @{ reglas = (Leer-Reglas 'RENDER_RULES');   json = 'organellium-render.mixins.json' }
    'worldgen' = @{ reglas = (Leer-Reglas 'WORLDGEN_RULES'); json = 'organellium-worldgen.mixins.json' }
    'glue'     = @{ reglas = (Leer-Reglas 'GLUE_RULES');     json = 'organellium-glue.mixins.json' }
}

# Reglas desactivadas a proposito (addMixinRule("x", false)): NO son huerfanas, estan apagadas.
$apagadas = [regex]::Matches($texto, 'addMixinRule\("([^"]+)",\s*false\)') | ForEach-Object { $_.Groups[1].Value }

# ---- 2. Recorrer el arbol de mixins ----------------------------------------------------------
$huerfanos = @()
$porClase = @{}
$total = 0

foreach ($dominio in $dominios.Keys) {
    $cfg = $dominios[$dominio]
    $dir = Join-Path $src "$dominio\mixin"
    if (-not (Test-Path $dir)) { continue }

    $jsonPath = Join-Path $res $cfg.json
    $json = if (Test-Path $jsonPath) { [System.IO.File]::ReadAllText($jsonPath) } else { '' }

    $base = (Resolve-Path $dir).Path + '\'
    Get-ChildItem -Path $dir -Recurse -Filter '*.java' | ForEach-Object {
        $rel = $_.FullName.Replace($base, '').Replace('\', '.').Replace('.java', '')
        $total++

        $enJson = $json.Contains($rel)
        $porRegla = $false
        foreach ($r in $cfg.reglas) {
            if ($rel -eq $r -or $rel.StartsWith($r + '.')) { $porRegla = $true; break }
        }
        $apagado = $false
        foreach ($r in $apagadas) {
            if ($rel -eq $r -or $rel.StartsWith($r + '.')) { $apagado = $true; break }
        }

        if (-not $enJson -and -not $porRegla -and -not $apagado) {
            $huerfanos += [pscustomobject]@{ Dominio = $dominio; Mixin = $rel }
        }

        # Target de la clase (para agrupar por clase de vanilla).
        # OJO: se lee el fichero ENTERO y no las primeras N lineas. Los mixins de este repo llevan
        # cabeceras de 40-120 lineas contando landmines, y cortar a 40 hacia que el script SUBCONTARA
        # (medido: decia 4 mixins sobre NoiseChunk cuando hay 9). Un instrumento que miente es peor
        # que no tenerlo. (x_x)
        $lineas = [System.IO.File]::ReadAllLines($_.FullName)
        $lineaMixin = $null
        foreach ($ln in $lineas) {
            if ($ln -match '@Mixin\(') { $lineaMixin = $ln; break }
        }
        if ($lineaMixin) {
            $target = [regex]::Match($lineaMixin, '@Mixin\(\s*(?:value\s*=\s*)?\{?\s*([A-Za-z0-9_.]+)\.class').Groups[1].Value
            if ($target) {
                $declaraPrio = $false
                foreach ($ln in $lineas) {
                    if ($ln -match '@Mixin\(' -and $ln -match 'priority') { $declaraPrio = $true; break }
                    if ($ln -match '^\s*@Mixin\(' ) { break }
                }
                if (-not $porClase.ContainsKey($target)) { $porClase[$target] = @() }
                $porClase[$target] += [pscustomobject]@{ Mixin = $rel; Prioridad = $declaraPrio; Dominio = $dominio }
            }
        }
    }
}

# ---- 3. Informe ------------------------------------------------------------------------------
Write-Host ""
Write-Host "=== CHECK DE MIXINS ===" -ForegroundColor Cyan
Write-Host "clases revisadas: $total"

if ($apagadas.Count -gt 0) {
    Write-Host ""
    Write-Host "apagadas a proposito (regla con false): $($apagadas.Count)" -ForegroundColor DarkGray
    $apagadas | ForEach-Object { Write-Host "  - $_" -ForegroundColor DarkGray }
}

if ($huerfanos.Count -eq 0) {
    Write-Host "huerfanos (sin regla y sin JSON): 0" -ForegroundColor Green
} else {
    Write-Host ""
    Write-Host "HUERFANOS: $($huerfanos.Count)  <- NO SE APLICAN" -ForegroundColor Red
    $huerfanos | ForEach-Object { Write-Host ("  {0,-10} {1}" -f $_.Dominio, $_.Mixin) -ForegroundColor Red }
    Write-Host ""
    Write-Host "Arreglo: anadir la regla en MixinConfig.java (o la entrada en el .mixins.json)," -ForegroundColor Yellow
    Write-Host "o declararla apagada con addMixinRule(`"paquete`", false). Ver docs/architecture/mixins.md" -ForegroundColor Yellow
}

# ---- 4. Clases con varios mixins sin priority ------------------------------------------------
$multi = $porClase.GetEnumerator() | Where-Object { $_.Value.Count -gt 1 } | Sort-Object { $_.Value.Count } -Descending
$sinPrio = @()
foreach ($e in $multi) {
    $faltan = @($e.Value | Where-Object { -not $_.Prioridad })
    if ($faltan.Count -gt 0) {
        $sinPrio += [pscustomobject]@{ Target = $e.Key; Total = $e.Value.Count; SinPrioridad = $faltan.Count }
    }
}

Write-Host ""
if ($sinPrio.Count -eq 0) {
    Write-Host "clases con >1 mixin y priority declarada: todas" -ForegroundColor Green
} else {
    Write-Host "CLASES CON >1 MIXIN Y SIN priority: $($sinPrio.Count)" -ForegroundColor Yellow
    $sinPrio | ForEach-Object {
        Write-Host ("  {0,-40} {1} mixins, {2} sin priority" -f $_.Target, $_.Total, $_.SinPrioridad) -ForegroundColor Yellow
    }
}

if ($Verbose) {
    Write-Host ""
    Write-Host "=== todas las clases con >1 mixin ===" -ForegroundColor DarkGray
    foreach ($e in $multi) { Write-Host ("  {0,-40} {1}" -f $e.Key, $e.Value.Count) -ForegroundColor DarkGray }
}

Write-Host ""
if ($huerfanos.Count -gt 0) { exit 1 } else { exit 0 }
