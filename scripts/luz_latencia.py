# [DELTA] LUMINA 2.0 (2026-11-18) - LA LATENCIA DE LA LUZ, AGREGADA DE UN LOG.
#
# POR QUE EXISTE: "lava y fuego cambian la luz muy rapido y en areas grandes" es un requisito, y el
# mod ya imprime el dato por cambio de bloque:
#
#   [OrganelliumField] cambio de bloque en (x,y,z) horneado en N frame(s) (mismoFrame=a/b)
#   [OrganelliumField] emisores=E ... hornados=H pendientes=P ...
#
# Pero nadie los agrega, asi que la respuesta a "se ve rapido?" era una impresion. Esto lo convierte
# en mediana, p95 y maximo, y ademas dice si la COLA se vacia o se atasca (que es lo que se ve como
# "la luz tarda" cuando hay mucha lava cambiando a la vez).
#
# USO:  python scripts/luz_latencia.py build/shots/lava-on.log
# ASCII puro.

import argparse
import re
import sys
import statistics as st

CAMPO = re.compile(r'cambio de bloque en \((-?\d+),(-?\d+),(-?\d+)\) horneado en (\d+) frame')
TELEM = re.compile(r'emisores=(\d+).*hornados=(\d+) pendientes=(\d+).*dormidos=(\d+)')


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('log')
    ap.add_argument('--fps', type=float, default=60.0,
                    help='para pasar frames a ms (la mediana de [draw] del mismo log)')
    args = ap.parse_args()

    frames = []
    cola = []
    dormidos = []
    hornados = []
    try:
        with open(args.log, encoding='utf-8', errors='replace') as f:
            for linea in f:
                m = CAMPO.search(linea)
                if m:
                    frames.append(int(m.group(4)))
                m = TELEM.search(linea)
                if m:
                    hornados.append(int(m.group(2)))
                    cola.append(int(m.group(3)))
                    dormidos.append(int(m.group(4)))
    except OSError as e:
        sys.exit('no pude leer %s: %s' % (args.log, e))

    if not frames:
        print('SIN DATO: el log no tiene lineas "cambio de bloque ... horneado en N frame(s)".')
        print('(el contador solo se imprime en los primeros 20 cambios y luego cada 50)')
    else:
        frames.sort()
        ms = [f / args.fps * 1000.0 for f in frames]
        print('cambios de bloque medidos : %d' % len(frames))
        print('latencia en frames        : mediana=%.1f  p95=%.1f  max=%d' % (
            st.median(frames), frames[int(0.95 * (len(frames) - 1))], frames[-1]))
        print('latencia en ms (%.0f fps)  : mediana=%.0f  p95=%.0f  max=%.0f' % (
            args.fps, st.median(ms), ms[int(0.95 * (len(ms) - 1))], ms[-1]))
        mismo = sum(1 for f in frames if f == 0)
        print('visto en el MISMO frame   : %d/%d (%.0f %%)' % (
            mismo, len(frames), 100.0 * mismo / len(frames)))

    if cola:
        print()
        print('telemetria                : %d muestras (una cada 3 s)' % len(cola))
        print('  pendientes              : mediana=%.0f  max=%d  ultima=%d' % (
            st.median(cola), max(cola), cola[-1]))
        print('  hornados (acumulado)    : %d -> %d  (+%d en la ventana)' % (
            hornados[0], hornados[-1], hornados[-1] - hornados[0]))
        print('  dormidos (ahorro)       : max=%d' % max(dormidos))
        # La cola se vacia si la ultima muestra esta por debajo del pico: eso es "se pone al dia".
        if max(cola) > 0:
            print('  veredicto de la COLA    : %s' % (
                'SE VACIA (pico %d -> final %d)' % (max(cola), cola[-1]) if cola[-1] < max(cola) / 2
                else 'NO SE VACIA (pico %d -> final %d): la luz va por detras' % (max(cola), cola[-1])))


if __name__ == '__main__':
    main()
