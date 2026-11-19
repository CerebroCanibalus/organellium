"""Lee el HIT del cache de un log del banco (G12) y lo publica con su denominador.

Uso:  python scripts/cache_hit.py <log> [<log> ...]

QUE BUSCA: la telemetria del campo publica `cache=servidas=N horneadas=M hit=P%` una vez por
segundo. Se toma la ULTIMA de cada log (la sesion acaba de calentarse o de servirse) y se publica
junto con el estado del cache (`cache: ON guardadas=... cargadas=... rechazadas=...`).

POR QUE NO VALE EL NUMERADOR SOLO: "cargadas=413" no dice si el cache acierta -hay que ver cuantas
secciones se hornearon para el mismo trabajo-. El 16-11 ya se publico un 72 % de ahorro que era, en su
mayoria, el mundo ya generado (landmine 135). El HIT es servidas/(servidas+horneadas).

ASCII puro. (o_-)
"""
import re
import sys

SERV = re.compile(r'cache=servidas=(\d+) horneadas=(\d+) hit=(s/d|[\d.]+%)'
                   r'(?: guardadas=(\d+) rechazadas=(\d+))?')
ESTADO = re.compile(r'cache: (ON|OFF) guardadas=(\d+) cargadas=(\d+) rechazadas=(\d+)')


def leer(ruta):
    ultimo = None
    estado = None
    with open(ruta, encoding='utf-8', errors='replace') as f:
        for linea in f:
            m = SERV.search(linea)
            if m:
                ultimo = (int(m.group(1)), int(m.group(2)), m.group(3),
                          int(m.group(4) or -1), int(m.group(5) or -1))
            m = ESTADO.search(linea)
            if m:
                estado = m.groups()
    return ultimo, estado


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    for ruta in sys.argv[1:]:
        ultimo, estado = leer(ruta)
        nombre = ruta.replace('\\', '/').split('/')[-1]
        if ultimo is None:
            print('%-24s SIN LINEA DE CACHE (el campo no llego a telemetria)' % nombre)
            continue
        servidas, horneadas, hit, guardadas, rechazadas = ultimo
        print('%-24s servidas=%-5d horneadas=%-5d hit=%-9s guardadas=%-5d rechazadas=%-4d cache=%s'
              % (nombre, servidas, horneadas, hit, guardadas, rechazadas,
                 estado[0] if estado else '?'))
    return 0


if __name__ == '__main__':
    sys.exit(main())
