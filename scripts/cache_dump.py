"""Volcado de un fichero del cache de luz (`.bin`): cabecera + entradas. Diagnostico, solo lectura.

Uso: python scripts/cache_dump.py <fichero.bin> [<fichero.bin> ...]

QUE DICE Y POR QUE: el cache se invalida ENTERO si la huella de la ley de la cabecera no coincide con
la de ahora, y ademas cada entrada lleva `secY = sy & 15` -- que COLISIONA para secciones con sy
fuera de 0..15 (un mundo de -64 a 320 tiene sy -4..19). Sin este volcado, "el cache no sirve nada" se
puede atribuir a la huella, al hash de contenido o a las colisiones, y las tres se arreglan distinto.
ASCII puro. (o_-)
"""
import struct
import sys

MAGIC = 0x4C47424F
HEADER = 20
ENTRY = 20
# [DELTA] 2026-11-22: 24 slots, NO 16 (`ENTRIES_Y` del Java, landmine 171). Con 16 el volcado
# OCULTABA las secciones de la mitad alta del rango (-4..19), o sea justo la caja de la camara
# (sy=12 -> secY=16) y hacia creer que el cache no las tenia. (x_x)
SLOTS = 24


def dump(ruta):
    print('== ' + ruta)
    with open(ruta, 'rb') as f:
        datos = f.read()
    if len(datos) < HEADER + SLOTS * ENTRY:
        print('   corto: %d bytes' % len(datos))
        return
    magic, version, cx, cz, huella = struct.unpack('<IIIIi', datos[:HEADER])
    print('   magic=%s version=%d chunk=(%d,%d) huella=%s'
          % (hex(magic) if magic != MAGIC else 'ORGL', version, cx, cz, hex(huella & 0xFFFFFFFF)))
    usadas = 0
    for i in range(SLOTS):
        base = HEADER + i * ENTRY
        sec_y, h, off, largo = struct.unpack('<IqIi', datos[base:base + ENTRY])
        if largo > 0:
            usadas += 1
            print('   entrada[%2d] secY=%d hash=%s off=%d bytes=%d'
                  % (i, sec_y, hex(h & 0xFFFFFFFFFFFFFFFF), off, largo))
    print('   entradas usadas: %d/%d  tamano=%d B' % (usadas, SLOTS, len(datos)))


if __name__ == '__main__':
    if len(sys.argv) < 2:
        print(__doc__)
        sys.exit(2)
    for r in sys.argv[1:]:
        dump(r)
