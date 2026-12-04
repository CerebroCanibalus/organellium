# verificar_docs_publicas.ps1 - REGLA CRITICA: el usuario del mod solo ve documentacion publica.
#
# [DELTA] 2026-12-04. Un .md trackeado (o cualquier fichero bajo docs/) que no este en la lista
# blanca es documentacion INTERNA filtrada: planes, landmines, ADRs, auditorias, memoria de
# agentes, skills, changelog interno, logs. Debe vivir en _privado/ (ignorado por git).
#
# Lista BLANCA (lo unico publico):
#   README.md
#   CONTRIBUTING.md
#   docs/licenses/**            (obligacion legal: licencias y avisos de upstream)
#   .github/**/*.md             (plantillas del repo)
#   references/**               (codigo de terceros vendorizado, con su propia licencia)
#
# Uso:  powershell -ExecutionPolicy Bypass -File scripts\verificar_docs_publicas.ps1
# Exit: 0 = solo docs publicas; 1 = hay documentacion interna trackeada.

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot
Push-Location $repoRoot
try {
    $tracked = git ls-files
    if ($LASTEXITCODE -ne 0) { throw "git ls-files fallo" }

    $permitido = @(
        '^README\.md$',
        '^CONTRIBUTING\.md$',
        '^docs/licenses/',
        '^\.github/.*\.md$',
        '^references/'
    )

    $fugas = @()
    foreach ($f in $tracked) {
        # Solo miramos .md y todo lo que cuelga de docs/ (ahi vive la documentacion). (^-^)
        if ($f -notmatch '\.md$' -and $f -notmatch '^docs/') { continue }
        $ok = $false
        foreach ($pat in $permitido) {
            if ($f -match $pat) { $ok = $true; break }
        }
        if (-not $ok) { $fugas += $f }
    }

    if ($fugas.Count -eq 0) {
        Write-Host "OK: 0 docs internas publicadas."
        exit 0
    }

    Write-Host "FALLO: $($fugas.Count) ficheros de documentacion interna estan trackeados." (o_o)
    Write-Host "Muevelos a _privado/ (ignorado) o anade su excepcion JUSTIFICADA aqui:"
    $fugas | Sort-Object | ForEach-Object { Write-Host ("  " + $_) }
    exit 1
}
finally {
    Pop-Location
}
