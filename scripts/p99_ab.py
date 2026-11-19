"""Compara los p99 de dos logs del banco (G11: 64 luces vs 8).

Uso:  python scripts/p99_ab.py <log-a> <log-b> [--desde-frame N]

Lee TODAS las lineas `[perfil]` con `frames=` y `p99=`, descarta el arranque (las primeras 240
lineas de perfil, que son el mundo cargando) y compara las MEDIANAS de p50/p95/p99/max y los
tirones. Se usa la mediana y no la media porque un solo tiron de 300 ms mueve la media y no es
"el frame tipico": la puerta G11 habla del p99, que ya es un percentil, y se compara su mediana
entre brazos (regla L7 del proyecto: no sumar medianas de ventanas distintas). (o_-)
"""
import re
import statistics
import sys

PAT = re.compile(
    r'\[perfil\]\s+[\d.]+s\s+frames=(\d+)\s+fps=([\d.]+)\s*\|\s*'
    r'p50=([\d.]+)\s+p95=([\d.]+)\s+p99=([\d.]+)\s+max=([\d.]+)\s*ms\s*\|\s*tirones=(\d+)')

# cuantas lineas del principio se tiran (el arranque: chunks entrando, campo a medio hornear)
CALENTAMIENTO = 40


def leer(ruta):
    filas = []
    with open(ruta, encoding='utf-8', errors='replace') as f:
        for linea in f:
            m = PAT.search(linea)
            if m:
                filas.append([float(m.group(i)) for i in range(2, 8)])
    return filas[CALENTAMIENTO:]


def resumen(ruta):
    f = leer(ruta)
    if not f:
        return None
    return {
        'n': len(f),
        'fps': statistics.median(x[0] for x in f),
        'p50': statistics.median(x[1] for x in f),
        'p95': statistics.median(x[2] for x in f),
        'p99': statistics.median(x[3] for x in f),
        'max': statistics.median(x[4] for x in f),
        'tirones': statistics.median(x[5] for x in f),
    }


def main():
    a, b = sys.argv[1], sys.argv[2]
    ra, rb = resumen(a), resumen(b)
    if not ra or not rb:
        print('sin lineas [perfil] suficientes')
        return 1
    print('%-28s %10s %10s %10s' % ('', 'A(8)', 'B(64)', 'delta'))
    for k in ('n', 'fps', 'p50', 'p95', 'p99', 'max', 'tirones'):
        va, vb = ra[k], rb[k]
        d = vb - va
        pct = (100.0 * d / va) if va else 0.0
        print('%-28s %10.2f %10.2f %+9.2f (%+.1f %%)' % (k, va, vb, d, pct))
    limite = ra['p99'] * 1.05
    veredicto = 'PASA' if rb['p99'] <= limite else 'NO PASA'
    print('\nG11: p99(64)=%.2f ms  <=  p99(8)*1.05=%.2f ms  =>  %s'
          % (rb['p99'], limite, veredicto))
    return 0


if __name__ == '__main__':
    sys.exit(main())
