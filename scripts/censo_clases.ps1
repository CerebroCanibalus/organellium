# [DELTA] MEMORIA (2026-12-12): censo por CLASE del cliente (histograma de jcmd).
# Arranca el cliente dev, espera a que cargue recursos (menu), toma GC.class_histogram y lo guarda.
# Mata SOLO el arbol del cliente por PID (nunca java a lo bruto).
$ErrorActionPreference = 'Continue'
$root = 'D:\Modding\Neoforge\organellium'
Set-Location $root
$log = "$root\run-client-hist.log"
$out = "$root\build\histograma.txt"
Remove-Item $log, $out -ErrorAction SilentlyContinue

$cmd = Start-Process -FilePath 'cmd.exe' -ArgumentList '/c .\gradlew.bat --offline --no-daemon :organellium-neoforge:runClient > run-client-hist.log 2>&1' -WorkingDirectory $root -PassThru -WindowStyle Hidden

# espera a que exista el proceso del cliente (marker fml.modFolders / runClient)
$cliente = $null
for ($i = 0; $i -lt 180 -and -not $cliente; $i++) {
    Start-Sleep -Seconds 3
    $cliente = Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" | Where-Object { $_.CommandLine -match 'fml\.modFolders' } | Select-Object -First 1
}
if (-not $cliente) { "SIN CLIENTE"; exit 2 }
"cliente PID=" + $cliente.ProcessId

# espera a que el log diga que el menu esta listo (recursos cargados)
for ($i = 0; $i -lt 240; $i++) {
    Start-Sleep -Seconds 3
    if (Test-Path $log) {
        $t = Get-Content $log -Raw -ErrorAction SilentlyContinue
        if ($t -match 'Backend: Vulkan|Sound engine started|\[ram\] medidor enganchado') { break }
    }
}
# margen para que termine de hornear modelos
Start-Sleep -Seconds 45

$jcmd = (Get-Command jcmd -ErrorAction SilentlyContinue).Source
if (-not $jcmd) { $jcmd = Join-Path $env:JAVA_HOME 'bin\jcmd.exe' }
& $jcmd $cliente.ProcessId GC.class_histogram | Out-File -Encoding UTF8 $out
"histograma lineas=" + (Get-Content $out | Measure-Object -Line).Lines

# mata el arbol del cliente y el cmd lanzador
function Kill-Tree([int]$pid0) {
    $hijos = Get-CimInstance Win32_Process -Filter "ParentProcessId = $pid0" -ErrorAction SilentlyContinue
    foreach ($h in $hijos) { Kill-Tree $h.ProcessId }
    Stop-Process -Id $pid0 -Force -ErrorAction SilentlyContinue
}
Kill-Tree $cliente.ProcessId
Kill-Tree $cmd.Id
"FIN"
