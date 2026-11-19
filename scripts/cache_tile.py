"""Saca un tile del cache y lo describe: cuantas muestras con nivel, max, y un mapa ASCII.

Uso:  python scripts/cache_tile.py <fichero.bin> [indice]

POR QUE: el 19-11 el General reporto "la luz trozeada, cuadrada y parpadeante" con el cache
sirviendo ~1200 secciones. Un tile guardado con basura (VRAM sin limpiar) se ve exactamente asi.
Este script dice si el tile es PLAUSIBLE (a cero en las esquinas, valores ordenados alrededor de las
fuentes) o BASURA (valores al azar por toda la seccion).

ASCII puro. (o_-)
"""
import struct
import sys
import zlib

HEADER = 20
ENTRY = 20
ENTRIES = 24


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    ruta = sys.argv[1]
    datos = open(ruta, 'rb').read()
    magic, version, cx, cz, huella = struct.unpack_from('<IIiii', datos, 0)
    print('fichero=%s magic=%08x version=%d sec=(%d,%d) huella=%08x'
          % (ruta.split('\\')[-1].split('/')[-1], magic & 0xFFFFFFFF, version, cx, cz,
             huella & 0xFFFFFFFF))
    idx = int(sys.argv[2]) if len(sys.argv) > 2 else -1
    for i in range(ENTRIES):
        off = HEADER + i * ENTRY
        sy, h, doff, dlen = struct.unpack_from('<iqii', datos, off)
        if dlen <= 0:
            continue
        if idx >= 0 and i != idx:
            continue
        crudo = zlib.decompress(datos[doff:doff + dlen])
        muestras = struct.unpack_from('<%dI' % (len(crudo) // 4), crudo, 0)
        con_nivel = 0
        maxn = 0
        mx = (0, 0, 0)
        for s, v in enumerate(muestras):
            n = (v >> 24) & 255
            if n:
                con_nivel += 1
                if n > maxn:
                    maxn = n
                    mx = (s & 15, (s >> 8) & 15, (s >> 4) & 15)
        print('  entrada[%2d] secY=%2d bytes=%-5d muestras=%d conNivel=%-4d maxNivel=%3d en(lx,ly,lz)=%s'
              % (i, sy, dlen, len(muestras), con_nivel, maxn, mx))
        if con_nivel and i == (idx if idx >= 0 else i):
            # mapa ASCII del plano y=0 (lx en X, lz en Y)
            print('    plano y=0 (nivel/16 en hex):')
            for lz in range(16):
                fila = ''
                for lx in range(16):
                    v = muestras[lx | (0 << 8) | (lz << 4)]
                    n = (v >> 24) & 255
                    fila += ('.' if n == 0 else '%x' % min(15, n // 16))
                print('      ' + fila)
    return 0


if __name__ == '__main__':
    sys.exit(main())
