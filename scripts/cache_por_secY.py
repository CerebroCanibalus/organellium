# -*- coding: utf-8 -*-
"""Cuenta las entradas del cache de luz POR secY (que secciones verticales se guardaron de verdad).

POR QUE: `sinEntrada` en la telemetria dice "el fichero esta, la seccion no", y sin saber QUE secY se
guardaron no se puede distinguir "el barrido no llego" de "el barrido guardo OTRA caja".
"""
import io
import os
import struct
import sys
import collections

c = sys.argv[1]
cuenta = collections.Counter()
ficheros = 0
for n in sorted(os.listdir(c)):
    if not n.endswith('.bin'):
        continue
    ficheros += 1
    with io.open(os.path.join(c, n), 'rb') as f:
        head = f.read(500)
    if len(head) < 500:
        continue
    for i in range(24):
        off = 20 + i * 20
        sec_y, h, d, ln = struct.unpack_from('<iqii', head, off)
        if ln > 0:
            cuenta[sec_y] += 1
print('ficheros:', ficheros)
print('entradas por secY:', dict(sorted(cuenta.items())))
print('total entradas:', sum(cuenta.values()))
