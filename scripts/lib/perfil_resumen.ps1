# perfil_resumen.ps1 - LEE LAS LINEAS `[perfil]` Y DICE QUE SE LLEVA EL TIEMPO.
#
# POR QUE ES UNA LIBRERIA Y NO DOS COPIAS: el modo `perfil` del master-test y la sesion larga
# (`scripts/perfil_sesion.ps1`) tienen que contestar la MISMA pregunta con la MISMA aritmetica. Dos
# copias se separan a la primera de cambio y entonces los dos numeros no se pueden comparar, que es
# justo lo unico que se pide de un medidor (landmine 16: dos brazos que corren el mismo camino).
#
# QUE HACE CON UNA SESION LARGA: la primera version solo miraba la ULTIMA muestra (3 s). Una sesion de
# 2-3 minutos son 40-60 muestras y la ultima puede ser la mejor de todas; aqui se agregan TODAS,
# ponderando por frames, para que la tabla hable de la sesion y no de un instante. (o_-)
#
# ASCII puro.

# Marca que escribe el modo `perfil` del autopiloto al empezar el barrido (justo despues de reiniciar
# la sonda), asi que las lineas de la carga del mundo NO entran en la tabla.
$PerfilMarcaInicio = 'BARRIDO INICIO'
$PerfilMarcaFin = 'BARRIDO FIN'

function Get-PerfilMuestras {
    param([string[]]$Lineas)

    # [DELTA] (2026-11-14) DOS PASADAS a proposito. En una sola pasada, las ventanas de la CARGA DEL
    # MUNDO (que van ANTES de la marca) entraban en la tabla: `$tieneMarcas` todavia es falso cuando se
    # leen, asi que el filtro no las ve. Primero se mira si la corrida trae marcas; despues se filtra.
    $tieneMarcas = $false
    foreach ($l in $Lineas) {
        if ($l -match $PerfilMarcaInicio) { $tieneMarcas = $true; break }
    }

    $vistas = New-Object System.Collections.Generic.List[string]
    $peores = New-Object System.Collections.Generic.List[string]
    if (-not $tieneMarcas) {
        # Una sesion de juego normal (sin autopiloto) no tiene marcas: se usan todas las muestras.
        foreach ($l in $Lineas) {
            if ($l -match '\[perfil\] [\d.]+s frames=') { $vistas.Add($l) }
            if ($l -match '\[perfil\] PEOR ') { $peores.Add($l) }
        }
    } else {
        $dentro = $false
        foreach ($l in $Lineas) {
            if ($l -match $PerfilMarcaInicio) { $dentro = $true; continue }
            if ($l -match $PerfilMarcaFin) { $dentro = $false; continue }
            if (-not $dentro) { continue }
            if ($l -match '\[perfil\] [\d.]+s frames=') { $vistas.Add($l) }
            if ($l -match '\[perfil\] PEOR ') { $peores.Add($l) }
        }
    }
    # [DELTA] (2026-11-14) LOS `PEOR` TAMBIEN VAN EN EL OBJETO. Antes se buscaban en TODO el log y el
    # "peor frame de la sesion" salia ser el de la CARGA DEL MUNDO (415 ms con `campo=110`), o sea: se
    # publicaba como defecto de la escena un tiron que ocurre ANTES de empezar a medir.
    return [pscustomobject]@{ Muestras = $vistas; Peores = $peores }
}

function Get-PerfilResumen {
    param([string[]]$Lineas)

    $m = Get-PerfilMuestras -Lineas $Lineas
    $muestras = $m.Muestras
    $res = [ordered]@{
        Ventanas   = $muestras.Count
        Segundos   = 0.0
        Frames     = 0
        P50        = 0.0
        P95        = 0.0
        P99        = 0.0
        Max        = 0.0
        Tirones    = 0
        Piezas     = @{}
        PeorLinea  = ''
    }
    if ($muestras.Count -eq 0) { return $res }

    $sumaPiezas = @{}
    foreach ($l in $muestras) {
        $frames = 0
        if ($l -match 'frames=(\d+)') { $frames = [int]$Matches[1] }
        if ($l -match '\[perfil\] ([\d.]+)s') {
            $res.Segundos += [double]::Parse($Matches[1], [Globalization.CultureInfo]::InvariantCulture)
        }
        $res.Frames += $frames
        foreach ($par in @(@('P50', 'p50'), @('P95', 'p95'), @('P99', 'p99'))) {
            if ($l -match ($par[1] + '=([\d.]+)')) {
                $v = [double]::Parse($Matches[1], [Globalization.CultureInfo]::InvariantCulture)
                $res[$par[0]] += $v * $frames
            }
        }
        if ($l -match 'max=([\d.]+)') {
            $v = [double]::Parse($Matches[1], [Globalization.CultureInfo]::InvariantCulture)
            if ($v -gt $res.Max) { $res.Max = $v }
        }
        if ($l -match 'tirones=(\d+)') { $res.Tirones += [int]$Matches[1] }

        # Las PIEZAS son el 4.o trozo (`... | p50=... | tirones=... | campo=... | resto=...`). Sin
        # acotar el trozo, `max=153.19` entraba como si fuera una pieza: medido en la primera corrida.
        $trozos = $l -split '\|'
        if ($trozos.Count -ge 4) {
            foreach ($m in [regex]::Matches($trozos[3], '([a-z]+)=([\d.]+)')) {
                $nombre = $m.Groups[1].Value
                $v = [double]::Parse($m.Groups[2].Value, [Globalization.CultureInfo]::InvariantCulture)
                if (-not $sumaPiezas.ContainsKey($nombre)) { $sumaPiezas[$nombre] = 0.0 }
                $sumaPiezas[$nombre] += $v * $frames
            }
        }
    }

    if ($res.Frames -gt 0) {
        $res.P50 /= $res.Frames
        $res.P95 /= $res.Frames
        $res.P99 /= $res.Frames
        foreach ($k in $sumaPiezas.Keys) {
            $res.Piezas[$k] = $sumaPiezas[$k] / $res.Frames
        }
    }

    # El PEOR frame DE LA SESION (no del log entero), con su desglose: es lo que convierte un tiron en
    # un diagnostico.
    $peor = 0.0
    foreach ($l in $m.Peores) {
        if ($l -match '\[perfil\] PEOR ([\d.]+)ms') {
            $v = [double]::Parse($Matches[1], [Globalization.CultureInfo]::InvariantCulture)
            if ($v -ge $peor) { $peor = $v; $res.PeorLinea = ($l -replace '^.*?(?=\[perfil\] PEOR)', '').Trim() }
        }
    }
    return $res
}

function Format-PerfilResumen {
    param($Resumen, [string]$Titulo = 'PERFIL DE FRAME')

    if ($Resumen.Ventanas -le 0) {
        return "[perfil] SIN MUESTRAS: la sonda no publico (revisar -Dorganellium.perfil=true)."
    }
    $p50 = $Resumen.P50
    $fps = if ($p50 -gt 0) { 1000.0 / $p50 } else { 0.0 }
    $seg = [Math]::Max(0.001, $Resumen.Segundos)
    $md = ""
    Write-Host ""
    Write-Host ("  {0}  (SESION: {1:N1} s, {2} ventanas, {3} frames)" -f $Titulo, $Resumen.Segundos, $Resumen.Ventanas, $Resumen.Frames) -ForegroundColor Cyan
    Write-Host ("  fps={0:N0} (1000/p50)  p50={1:N2}  p95={2:N2}  p99={3:N2}  max={4:N2} ms  tirones={5} ({6:N2}/s)" -f `
        $fps, $p50, $Resumen.P95, $Resumen.P99, $Resumen.Max, $Resumen.Tirones, ($Resumen.Tirones / $seg)) -ForegroundColor Cyan
    Write-Host "  ---------------------------------------------------------------------" -ForegroundColor DarkGray
    Write-Host ("  {0,-12} {1,10} {2,10}" -f "pieza", "ms/frame", "% p50") -ForegroundColor DarkGray

    $md += "# $Titulo`n`n"
    $md += ("- Sesion medida: {0:N1} s ({1} ventanas, {2} frames)" -f $Resumen.Segundos, $Resumen.Ventanas, $Resumen.Frames) + "`n"
    $md += ("- fps (1000/p50): {0:N0} | p50 {1:N2} ms | p95 {2:N2} ms | p99 {3:N2} ms | max {4:N2} ms`n" -f $fps, $p50, $Resumen.P95, $Resumen.P99, $Resumen.Max)
    $md += ("- tirones (>25 ms): {0} ({1:N2}/s)`n`n" -f $Resumen.Tirones, ($Resumen.Tirones / $seg))
    $md += "| pieza | ms/frame | % del p50 |`n|---|---|---|`n"

    $suma = 0.0
    $orden = $Resumen.Piezas.GetEnumerator() | Sort-Object Value -Descending
    foreach ($e in $orden) {
        $suma += $e.Value
        $pct = if ($p50 -gt 0) { 100.0 * $e.Value / $p50 } else { 0.0 }
        Write-Host ("  {0,-12} {1,10:N2} {2,9:N1}%" -f $e.Key, $e.Value, $pct)
        $md += ("| {0} | {1:N2} | {2:N1}% |`n" -f $e.Key, $e.Value, $pct)
    }
    $resto = [Math]::Max(0.0, $p50 - $suma)
    $pctResto = if ($p50 -gt 0) { 100.0 * $resto / $p50 } else { 0.0 }
    Write-Host ("  {0,-12} {1,10:N2} {2,9:N1}%" -f "resto", $resto, $pctResto) -ForegroundColor DarkYellow
    Write-Host "  (resto = p50 - piezas: GPU esperando, GC y trabajo de vanilla que no instrumentamos)" -ForegroundColor DarkGray
    $md += '| resto | ' + ("{0:N2} | {1:N1}% |" -f $resto, $pctResto) + "`n" + "`n"
    # Comillas SIMPLES: los backticks de Markdown son escapes de PowerShell en cadenas dobles.
    $md += '> `campo` CONTIENE a `splat`, `blur`, `escalera` y `horneado`: no se suman entre si. (campo ya cuenta todo)' + "`n"
    $md += '> Las piezas son tiempo de CPU DENTRO del frame: un dispatch que solo encola cuenta ~0.' + "`n"

    if ($Resumen.PeorLinea -ne '') {
        Write-Host ""
        Write-Host ("  PEOR FRAME DE LA SESION: {0}" -f $Resumen.PeorLinea) -ForegroundColor Yellow
        # OJO con los backticks de Markdown en PowerShell: dentro de una cadena con comillas dobles
        # son el caracter de ESCAPE (`b = retroceso) y el bloque de codigo salia como "```n". Aqui van
        # con comillas simples y el salto se concatena. (medido: la primera version imprimia "lur")
        $valla = '```'
        $salto = "`n"
        $md += $salto + '## Peor frame de la sesion' + $salto + $salto + $valla + $salto + $Resumen.PeorLinea + $salto + $valla + $salto
    }
    Write-Host ""
    return $md
}
