# -*- coding: utf-8 -*-
"""EL CACHE, MEDIDO EN UNA SOLA SESION (la escena `visita`).

POR QUE EXISTE: el G12 compara DOS corridas y esa vara mete una varianza que resulto ser el mensaje
entero (el frio anclaba la caja en sy 12..15 y el caliente en sy 10..13 => el caliente pedia secciones
que el frio nunca horneo y el 0 % era de ESCENARIO, no de cache). Aqui se lee UN log de UNA sesion en
la que el jugador entra, se va y vuelve: la caja es la misma por construccion, asi que no hay dos
corridas que comparar ni cajas que cuadrar.

QUE MIDE: la progresion de `servidas=` / `horneadas=` de la telemetria periodica. Si al volver las
secciones se sirven del disco, `servidas` CRECE; si no crece, el trabajo del barrido se tira y "ya
esta en cache" es mentira.

USO:
    python scripts/cache_revisita.py <log> [--gate 512]

El veredicto imprime, cuando falla, QUE RAMA se comio las consultas (sinEntrada / fueraRango /
corrupto / aplazados): un "servidas=0" sin rama es una opinion.
"""
import io
import re
import sys

PAT = re.compile(
    r'cache=servidas=(\d+) horneadas=(\d+) hit=(\S+) \((\d+)/(\d+)\) guardadas=(\d+)'
    r' rechazadas=(\d+) indecidibles=(\d+)')
OPT = re.compile(r'\b(sinEntrada|fueraRango|corrupto|aplazados|sinDato)=(\d+)')
TS = re.compile(r'\[(\d\d:\d\d:\d\d)\]')


def main(argv):
    if len(argv) < 2:
        print('uso: python scripts/cache_revisita.py <log> [--gate N]')
        return 2
    ruta = argv[1]
    gate = 512
    if '--gate' in argv:
        gate = int(argv[argv.index('--gate') + 1])

    filas = []
    ultimo = {}
    with io.open(ruta, encoding='utf-8', errors='replace') as f:
        for linea in f:
            m = PAT.search(linea)
            if not m:
                continue
            t = TS.search(linea)
            fila = {
                'hora': t.group(1) if t else '',
                'servidas': int(m.group(1)),
                'horneadas': int(m.group(2)),
                'guardadas': int(m.group(6)),
                'rechazadas': int(m.group(7)),
                'indecidibles': int(m.group(8)),
            }
            for k, v in OPT.findall(linea):
                fila[k] = int(v)
            filas.append(fila)
            ultimo = fila

    if not filas:
        print('SIN TELEMETRIA: el log no tiene ni una linea con cache=servidas= (no hubo medida)')
        return 2

    print('== PROGRESION (solo cuando cambia algo) ==')
    print('  hora      servidas  horneadas  guardadas  rechaz  indec  sinEnt  fueraR  corrupto  aplaz')
    prev = None
    for f in filas:
        firma = (f['servidas'], f['horneadas'], f['guardadas'], f['rechazadas'],
                 f['indecidibles'], f.get('sinEntrada'), f.get('fueraRango'),
                 f.get('corrupto'), f.get('aplazados'))
        if firma == prev:
            continue
        prev = firma
        print('  %-8s  %8d  %9d  %9d  %6d  %5d  %6s  %6s  %8s  %5s' % (
            f['hora'], f['servidas'], f['horneadas'], f['guardadas'], f['rechazadas'],
            f['indecidibles'],
            f.get('sinEntrada', '-'), f.get('fueraRango', '-'), f.get('corrupto', '-'),
            f.get('aplazados', '-')))

    final = filas[-1]
    print('')
    print('== VEREDICTO ==')
    hit = 100.0 * final['servidas'] / max(1, final['servidas'] + final['horneadas'])
    print('  servidas=%d  horneadas=%d  guardadas=%d  (hit %.1f%%)' % (
        final['servidas'], final['horneadas'], final['guardadas'], hit))
    ok = final['servidas'] >= gate
    if ok:
        print('  PASA (gate %d): la revisita sirvio %d secciones del disco' % (gate, final['servidas']))
        return 0

    print('  NO PASA (gate %d): la revisita sirvio %d secciones' % (gate, final['servidas']))
    ramas = [(final.get('sinEntrada', 0), 'SIN-ENTRADA (el fichero esta, la seccion no)'),
             (final.get('fueraRango', 0), 'FUERA DE RANGO (la seccion no cabe en el fichero)'),
             (final.get('corrupto', 0), 'CORRUPTO (los bytes de la entrada no valen)'),
             (final['rechazadas'], 'OTRO-HASH (el mundo cambio bajo la seccion)'),
             (final.get('sinDato', 0), 'SIN DATO (la rejilla nunca leyo esas secciones)'),
             (final.get('aplazados', 0), 'APLAZADOS (la rejilla no llego a tiempo)'),
             (final['indecidibles'], 'INDECIDIBLES (el halo no se pudo hashear)')]
    ramas.sort(reverse=True)
    print('  rama dominante: %s = %d' % (ramas[0][1], ramas[0][0]))
    for n, nombre in ramas[1:]:
        if n > 0:
            print('                 %s = %d' % (nombre, n))
    if final['guardadas'] <= 0:
        print('  ADEMAS: no se guardo NADA (el barrido no llego a escribir)')
    return 1


if __name__ == '__main__':
    sys.exit(main(sys.argv))
