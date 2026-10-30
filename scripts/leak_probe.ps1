param(
    [string]$Tag = "base",
    [string]$Flags = "",
    [int]$Duracion = 300
)

# [DELTA] (2026-10-30) Muestreo de fuga con flags: lanza el cliente y mide cada 10 s.
#
# POR QUE: el sintoma es "el servidor se muere / va lageadisimo tras unos segundos de juego".
# Un bench de 6 s no lo reproduce. Lo que hay que ver es la CURVA de memoria e hilos.
#
# USO:  powershell -File scripts\leak_probe.ps1 -Tag sin_lod -Flags "-Dorganellium.lod.enabled=false ..."
# SALIDA: build/leak_<tag>.csv  ->  t_s,pid,ws_mb,priv_mb,hilos,handles

$ErrorActionPreference = "Continue"
$raiz = "<neoforge-workspace>\organellium"
$csv = Join-Path $raiz "build\leak_$Tag.csv"
$duracion = $Duracion

"t_s,pid,ws_mb,priv_mb,hilos,handles" | Set-Content -Path $csv -Encoding ascii

$t0 = Get-Date

if ($Flags -ne "") {
    $argv = @("--offline", ":organellium-neoforge:runClient") + $Flags.Split(" ")
    $cliente = Start-Process -FilePath (Join-Path $raiz "gradlew.bat") -ArgumentList $argv `
        -WorkingDirectory $raiz -PassThru -WindowStyle Minimized
} else {
    $cliente = Start-Process -FilePath (Join-Path $raiz "run-client-normal.bat") `
        -WorkingDirectory $raiz -PassThru -WindowStyle Minimized
}

Write-Output "tag=$Tag flags=$Flags consola=$($cliente.Id)"

while (((Get-Date) - $t0).TotalSeconds -lt $duracion) {
    Start-Sleep -Seconds 10
    $t = [int]((Get-Date) - $t0).TotalSeconds

    $procs = Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" |
        Where-Object { $_.CommandLine -like "*fml.modFolders*" }

    if (-not $procs) {
        "$t,0,0,0,0,0" | Add-Content -Path $csv -Encoding ascii
        Write-Output "[$t s] sin cliente java vivo"
        continue
    }

    foreach ($p in $procs) {
        $ps = Get-Process -Id $p.ProcessId -ErrorAction SilentlyContinue
        if (-not $ps) { continue }
        "{0},{1},{2},{3},{4},{5}" -f $t, $p.ProcessId,
            [int]($ps.WorkingSet64 / 1MB), [int]($ps.PrivateMemorySize64 / 1MB),
            $ps.Threads.Count, $ps.HandleCount | Add-Content -Path $csv -Encoding ascii
        Write-Output "[$t s] pid=$($p.ProcessId) ws=$([int]($ps.WorkingSet64/1MB))MB priv=$([int]($ps.PrivateMemorySize64/1MB))MB hilos=$($ps.Threads.Count)"
    }
}

Write-Output "fin: $csv"
