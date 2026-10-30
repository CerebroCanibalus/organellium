# [DELTA] (2026-10-30) Muestreo de fuga: lanza el cliente y mide cada 10 s.
#
# POR QUE: el sintoma es "el servidor se muere tras unos minutos de juego". Un bench de 6 s no lo
# reproduce. Lo que hay que ver es la CURVA de memoria e hilos, no un promedio.
#
# SALIDA: build/leak.csv  ->  t_s,pid,ws_mb,priv_mb,hilos,handles
#
# Se mata solo el proceso que lanza este script (guarda su PID). Nunca killall java.

$ErrorActionPreference = "Continue"
$raiz = "<neoforge-workspace>\organellium"
$csv = Join-Path $raiz "build\leak.csv"
$duracion = 420

"t_s,pid,ws_mb,priv_mb,hilos,handles" | Set-Content -Path $csv -Encoding ascii

$t0 = Get-Date
$cliente = Start-Process -FilePath (Join-Path $raiz "run-client-normal.bat") `
    -WorkingDirectory $raiz -PassThru -WindowStyle Minimized

Write-Output "cliente lanzado, PID de la consola: $($cliente.Id)"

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
        $linea = "{0},{1},{2},{3},{4},{5}" -f $t, $p.ProcessId,
            [int]($ps.WorkingSet64 / 1MB), [int]($ps.PrivateMemorySize64 / 1MB),
            $ps.Threads.Count, $ps.HandleCount
        $linea | Add-Content -Path $csv -Encoding ascii
        Write-Output "[$t s] pid=$($p.ProcessId) ws=$([int]($ps.WorkingSet64/1MB))MB priv=$([int]($ps.PrivateMemorySize64/1MB))MB hilos=$($ps.Threads.Count) handles=$($ps.HandleCount)"
    }
}

Write-Output "muestreo terminado: $csv"
