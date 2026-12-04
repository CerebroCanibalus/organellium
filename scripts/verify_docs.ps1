# verify_docs.ps1 - Anti-ficcion para AGENTS.md
#
# Comprueba que todo path de codigo mencionado en AGENTS.md existe en el repo.
# Fuente de verdad capa 2: docs <-> codigo.
#
# Uso:
#   powershell -ExecutionPolicy Bypass -File scripts\verify_docs.ps1
#
# Salida: lista de paths rotos (o "OK: 0 broken paths").
# Exit code: 0 = OK, 1 = hay paths rotos.

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot
$agentsMd = Join-Path $repoRoot "AGENTS.md"
# [DELTA] 2026-12-04 (REGLA: SOLO DOCS PUBLICAS): MODULES.md es documentacion INTERNA y vive en
# _privado/. Un clon publico no trae ni AGENTS.md ni MODULES.md, y eso NO es un error del gate.
$modulesMd = Join-Path $repoRoot "_privado\MODULES.md"
if (-not (Test-Path $modulesMd)) { $modulesMd = Join-Path $repoRoot "MODULES.md" }

$docs = @()
foreach ($doc in @($agentsMd, $modulesMd)) {
    if (-not (Test-Path $doc)) {
        Write-Host "Aviso: no existe $doc (se omite)"
        continue
    }
    $docs += Get-Content $doc -Raw
}
$content = $docs -join "`n"

# Extrae paths con separador / o \ dentro de bloques de codigo o menciones.
# Patrones soportados:
#   scripts\build.bat
#   organellium-neoforge/src/main/java/...
#   impl/render/...
#   net/minecraft/...
# Ignora URLs (http/https), anchor tags (#...), y palabras sueltas.
$pattern = '(?<![A-Za-z0-9])((?:scripts|organellium-api|organellium-neoforge|vanilla-baseline|net|impl|src|assets|run|\.github|gradle|idea)[\\/][A-Za-z0-9_\-\\/\.]+\.(?:java|kts|kt|json|properties|bat|ps1|py|toml|yml|yaml|md|vsh|fsh|glsl|xml|cfg|txt|jar))'

$rawMatches = [regex]::Matches($content, $pattern, [System.Text.RegularExpressions.RegexOptions]::IgnoreCase)

$foundPaths = @()
foreach ($m in $rawMatches) {
    $value = $m.Value.Trim()
    $start = $m.Index
    $end = $m.Index + $m.Length

    # Salta paths que viven dentro de URLs (https://...) -> referencias externas.
    $lineStart = $content.LastIndexOf("`n", [Math]::Max(0, $start - 1))
    if ($lineStart -lt 0) { $lineStart = 0 }
    $lineEnd = $content.IndexOf("`n", $end)
    if ($lineEnd -lt 0) { $lineEnd = $content.Length }
    $line = $content.Substring($lineStart, $lineEnd - $lineStart)

    $ctxStart = [Math]::Max(0, $start - 300)
    $ctxLen = $start - $ctxStart
    $context = $content.Substring($ctxStart, $ctxLen)
    if ($context -match 'https?://[^ \t\r\n]*$') { continue }
    if ($line -match 'https?://') { continue }

    # Salta paths marcados como aspiracionales (no deben existir aun).
    if ($line -match 'PROPUESTO|a crear|por crear|\[no implementado[^\]]*\]|\[roto\]') { continue }

    $foundPaths += $value
}

$foundPaths = $foundPaths | Sort-Object -Unique

if ($foundPaths.Count -eq 0) {
    Write-Host "No code paths found in AGENTS.md - nothing to verify."
    exit 0
}

$broken = @()

foreach ($m in $foundPaths) {
    # Normaliza a ruta de Windows y resuelve contra el root del repo.
    $norm = $m -replace '/', '\'
    # Quita prefijos de paquete que no son carpetas reales (impl/... esta bajo organellium-neoforge/src/main/java/...).
    $candidates = @()

    $full = Join-Path $repoRoot $norm
    $candidates += $full

    # impl/... -> organellium-neoforge/src/main/java/team/visceral/organellium/impl/...
    if ($norm -match '^impl\\') {
        $base = Join-Path $repoRoot "organellium-neoforge\src\main\java\team\visceral\organellium"
        $candidates += (Join-Path $base $norm)
    }
    # assets/... -> organellium-neoforge/src/main/resources/assets/...
    if ($norm -match '^assets\\') {
        $base = Join-Path $repoRoot "organellium-neoforge\src\main\resources"
        $candidates += (Join-Path $base $norm)
    }
    # net/... -> root net/... (archivos muertos de referencia) o organellium-neoforge/src/main/net/...
    if ($norm -match '^net\\') {
        $candidates += (Join-Path $repoRoot "organellium-neoforge\src\main\$norm")
    }

    # Si arranca por 'src' -> puede ser organellium-neoforge/src o organellium-api/src
    if ($norm -match '^src\\') {
        $candidates += Join-Path $repoRoot "organellium-neoforge\$norm"
        $candidates += Join-Path $repoRoot "organellium-api\$norm"
        $candidates += Join-Path $repoRoot "vanilla-baseline\$norm"
    }

    $exists = $false
    foreach ($c in $candidates) {
        if (Test-Path $c) { $exists = $true; break }
    }

    if (-not $exists) {
        $broken += "$m  (looked in: $($candidates -join ', '))"
    }
}

if ($broken.Count -gt 0) {
    Write-Host "=== BROKEN PATHS ($($broken.Count)) ===" -ForegroundColor Red
    $broken | ForEach-Object { Write-Host "  $_" -ForegroundColor Yellow }
    Write-Host "Fix AGENTS.md: remove or correct these references."
    exit 1
} else {
    Write-Host "OK: verified $($foundPaths.Count) unique code paths, 0 broken."
    exit 0
}

