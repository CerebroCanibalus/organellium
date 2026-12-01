"""Compara los p99 de dos logs del banco (G11: 64 luces dinamicas vs 8).

Uso:  python scripts/p99_ab.py <log-a> <log-b>

Lee las lineas `[perfil] Xs frames=N ... p50 p95 p99 max ms | tirones=N` y las de reparto
(`[perfil] PEOR ... campo= splat= ...`) y compara las MEDIANAS.

Se usa la MEDIANA y no la media porque un solo tiron de 300 ms mueve la media y no es "el frame
tipico"; y se comparan brazos DENTRO de la misma sesion/mundo (regla L6 del proyecto). El reparto
por pieza dice si el coste de las 64 luces se paga donde se cree: en el SPLAT del campo, que ilumina
el TERRENO (todos los pixeles) y no en el fragment (que se queda en 8 a proposito).

Las claves del reparto se leen GENERICAS (`clave=valor`): el reparto ya cambio de campos una vez y
un regex con el orden clavado habria dado "sin datos" en silencio (landmine 151). (o_-)

ASCII puro. (o_-)
"""
import re
import statistics
import sys

PAT = re.compile(
    r'\[perfil\]\s+[\d.]+s\s+frames=(\d+)\s+fps=([\d.]+)\s*\|\s*'
    r'p50=([\d.]+)\s+p95=([\d.]+)\s+p99=([\d.]+)\s+max=([\d.]+)\s*ms\s*\|\s*tirones=(\d+)')

PAT_PEOR = re.compile(r'\[perfil\]\s+PEOR\s+([\d.]+)ms\s*\|(.*)')
PAT_PAR = re.compile(r'([a-z]+)=([\d.]+)')

# Las primeras lineas son el arranque (chunks entrando, campo a medio hornear): no son regimen.
CALENTAMIENTO = 4


def leer(ruta):
    frames, peor = [], []
    with open(ruta, encoding='utf-8', errors='replace') as f:
        for linea in f:
            m = PAT.search(linea)
            if m:
                frames.append([float(m.group(i)) for i in range(2, 8)])
                continue
            m = PAT_PEOR.search(linea)
            if m:
                partes = {k: float(v) for k, v in PAT_PAR.findall(m.group(2))}
                partes['peor'] = float(m.group(1))
                peor.append(partes)
    return frames[CALENTAMIENTO:], peor[CALENTAMIENTO:]


def resumen(ruta):
    frames, peor = leer(ruta)
    if not frames:
        return None
    r = {
        'n': len(frames),
        'fps': statistics.median(x[0] for x in frames),
        'p50': statistics.median(x[1] for x in frames),
        'p95': statistics.median(x[2] for x in frames),
        'p99': statistics.median(x[3] for x in frames),
        'max': statistics.median(x[4] for x in frames),
        'tirones': statistics.median(x[5] for x in frames),
    }
    if peor:
        claves = set()
        for d in peor:
            claves |= set(d)
        for k in sorted(claves):
            r[k] = statistics.median(d.get(k, 0.0) for d in peor)
    return r


def main():
    if len(sys.argv) < 3:
        print(__doc__)
        return 2
    ra, rb = resumen(sys.argv[1]), resumen(sys.argv[2])
    if not ra or not rb:
        print('sin lineas [perfil] suficientes en alguno de los dos logs')
        return 1

    claves = ['n', 'fps', 'p50', 'p95', 'p99', 'max', 'tirones']
    reparto = [k for k in ('campo', 'splat', 'blur', 'horneado', 'terreno', 'resto')
               if k in ra and k in rb]
    claves += reparto

    print('%-10s %10s %10s %10s' % ('', 'A (8)', 'B (64)', 'delta'))
    for k in claves:
        va, vb = ra[k], rb[k]
        d = vb - va
        pct = (100.0 * d / va) if va else 0.0
        print('%-10s %10.2f %10.2f %+9.2f (%+.1f %%)' % (k, va, vb, d, pct))

    limite = ra['p99'] * 1.05
    veredicto = 'PASA' if rb['p99'] <= limite else 'NO PASA'
    print('\nG11: p99(64)=%.2f ms  <=  p99(8)*1,05=%.2f ms  =>  %s'
          % (rb['p99'], limite, veredicto))
    return 0


if __name__ == '__main__':
    sys.exit(main())
