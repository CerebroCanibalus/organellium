"""Lee el HIT del cache de un log del banco (G12) y lo publica con su denominador.

Uso:  python scripts/cache_hit.py <log> [<log> ...] [--gate PCT]

QUE BUSCA: la telemetria del campo publica `cache=servidas=N horneadas=M hit=P%` una vez por
segundo. Se toma la ULTIMA de cada log (la sesion acaba de calentarse o de servirse) y se publica
junto con el estado del cache (`cache: ON guardadas=... cargadas=... rechazadas=...`).

POR QUE NO VALE EL NUMERADOR SOLO: "cargadas=413" no dice si el cache acierta -hay que ver cuantas
secciones se hornearon para el mismo trabajo-. El 16-11 ya se publico un 72 % de ahorro que era, en su
mayoria, el mundo ya generado (landmine 135). El HIT es servidas/(servidas+horneadas).

[DELTA] LUMINA 2.0 P2b-1 (2026-11-19): **`indecidibles` ES UNA TERCERA CAUSA.**
Un intento que no se pudo decidir (el staging no tenia el halo de esa seccion) NO es un fallo del
cache: es "todavia no se sabe". Sin este numero, "el cache no acierta" y "la clave no se pudo
calcular" son la misma foto y se arreglan distinto (G12 medido: servidas=12 horneadas=894). Si
`indecidibles` es comparable a `horneadas`, el problema es el MOMENTO del intento, no el disco.

`--gate PCT` devuelve exit 2 si el hit de ALGUN log queda por debajo de PCT (para encadenar la
puerta en un script). Sin --gate, exit 0 si hay linea de cache.

ASCII puro. (o_-)
"""
import re
import sys

SERV = re.compile(r'cache=servidas=(\d+) horneadas=(\d+) hit=(s/d|[\d.]+%)'
                  r'(?:\s*\(\d+/\d+\))?'
                  r'(?: guardadas=(\d+) rechazadas=(\d+))?'
                  r'(?: indecidibles=(\d+))?'
                  r'(?: sinGuardar=(\d+))?')
ESTADO = re.compile(r'cache: (ON|OFF) guardadas=(\d+) cargadas=(\d+) rechazadas=(\d+)'
                    r'(?: sinClave=(\d+) indecidibles=(\d+))?')


def leer(ruta):
    ultimo = None
    estado = None
    with open(ruta, encoding='utf-8', errors='replace') as f:
        for linea in f:
            m = SERV.search(linea)
            if m:
                ultimo = (int(m.group(1)), int(m.group(2)), m.group(3),
                          int(m.group(4) or -1), int(m.group(5) or -1),
                          int(m.group(6) or -1))
            m = ESTADO.search(linea)
            if m:
                estado = m.groups()
    return ultimo, estado


def pct(texto):
    """'73.5%' -> 73.5 ; 's/d' -> None (sin datos, no un cero)."""
    if texto == 's/d' or not texto.endswith('%'):
        return None
    return float(texto[:-1])


def main():
    args = [a for a in sys.argv[1:]]
    gate = None
    if '--gate' in args:
        i = args.index('--gate')
        gate = float(args[i + 1])
        del args[i:i + 2]
    if not args:
        print(__doc__)
        return 2
    peor = None
    for ruta in args:
        ultimo, estado = leer(ruta)
        nombre = ruta.replace('\\', '/').split('/')[-1]
        if ultimo is None:
            print('%-24s SIN LINEA DE CACHE (el campo no llego a telemetria)' % nombre)
            peor = -1.0
            continue
        servidas, horneadas, hit, guardadas, rechazadas, indecidibles = ultimo
        h = pct(hit)
        if h is not None and (peor is None or h < peor):
            peor = h
        print('%-24s servidas=%-5d horneadas=%-5d hit=%-9s guardadas=%-5d rechazadas=%-4d '
              'indecidibles=%-5d cache=%s'
              % (nombre, servidas, horneadas, hit, guardadas, rechazadas, indecidibles,
                 estado[0] if estado else '?'))
    if gate is not None:
        if peor is None:
            print('GATE: sin datos (no hay hit que comparar)')
            return 2
        veredicto = 'PASA' if peor >= gate else 'NO PASA'
        print('GATE %s%%: peor=%.1f%% => %s' % (gate, peor, veredicto))
        return 0 if peor >= gate else 2
    return 0


if __name__ == '__main__':
    sys.exit(main())
