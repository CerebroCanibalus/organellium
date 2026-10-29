"""Resumen de la sonda [draw] de dos brazos: mediana de la cola del log (estado estable). (o_o)

POR QUE LA MEDIANA DE LA COLA: en el arranque del banco el mundo se esta cargando y el trabajo por
frame sube; mezclar esos segundos con el estado estable da una media que no describe nada. Se usan los
ultimos N segundos, que es cuando la escena ya esta servida.

Se imprime, por brazo, la MEDIANA (robusta a picos) y el MAXIMO de:
  total     ms de CPU por segundo gastados en el bucle de comandos   <- el ahorro
  cmds/s    comandos que escribe la CPU (0 = el bucle no corre)
  ms_media  coste medio por llamada (area x tipo)
  n/s       llamadas por segundo
Y el ahorro directo entre brazos.
"""
import io
import re
import sys
import statistics

TAIL = 15

LINE = re.compile(
    r"\[draw\] n=([\d.]+)/s cmds=([\d.]+)/s ms_media=([\d.]+) p50=([\d.]+) p99=([\d.]+) "
    r"max=([\d.]+) ns_por_comando=(\d+) total=([\d.]+)ms/s")


def parse(path):
    rows = []

    with io.open(path, "r", encoding="utf-8", errors="replace") as fh:
        for line in fh:
            m = LINE.search(line)

            if m:
                rows.append({
                    "n": float(m.group(1)),
                    "cmds": float(m.group(2)),
                    "media": float(m.group(3)),
                    "p50": float(m.group(4)),
                    "p99": float(m.group(5)),
                    "max": float(m.group(6)),
                    "ns_cmd": float(m.group(7)),
                    "total": float(m.group(8)),
                })

    return rows


def med(rows, key):
    return statistics.median(r[key] for r in rows) if rows else 0.0


def main():
    if len(sys.argv) < 3:
        print("uso: resumen_draw.py <log-izq> <log-der>")
        return 1

    arms = [(sys.argv[1], "BUCLE (F4-B apagado)"), (sys.argv[2], "TABLA (F4-B encendido)")]
    results = []

    for path, name in arms:
        rows = parse(path)
        tail = rows[-TAIL:] if len(rows) >= TAIL else rows

        print("== %s" % name)
        print("   fichero      : %s" % path)
        print("   ventanas 1 Hz: %d (se usan las ultimas %d)" % (len(rows), len(tail)))

        if not tail:
            print("   SIN LINEAS [draw]: la sonda no llego al cliente (revisar L9)\n")
            results.append(None)
            continue

        print("   llamadas/s   : %.0f        (medianas)" % med(tail, "n"))
        print("   comandos/s   : %.0f" % med(tail, "cmds"))
        print("   ms por llamada: %.3f  p50=%.3f  p99=%.3f  max=%.3f" % (
            med(tail, "media"), med(tail, "p50"), med(tail, "p99"), max(r["max"] for r in tail)))
        print("   ns/comando   : %.0f" % med(tail, "ns_cmd"))
        print("   TOTAL        : %.1f ms de CPU por segundo  (max %.1f)" % (
            med(tail, "total"), max(r["total"] for r in tail)))
        print()

        results.append(tail)

    left, right = results

    if left and right:
        a = med(left, "total")
        b = med(right, "total")
        ca = med(left, "cmds")
        cb = med(right, "cmds")

        print("== AHORRO (el bucle de comandos desaparece)")
        print("   ms de CPU por segundo : %.1f  ->  %.1f   (-%.1f ms/s)" % (a, b, a - b))

        if a > 0:
            print("   reduccion             : %.0f %%" % (100.0 * (a - b) / a))

        print("   comandos/s            : %.0f  ->  %.0f" % (ca, cb))

        if a > 0 and b > 0:
            print("   coste por llamada     : %.3f ms  ->  %.3f ms" % (med(left, "media"), med(right, "media")))

        print()
        print("   NOTA: lo que queda en el brazo TABLA es el TRANSLUCIDO y el pase de sombras, que")
        print("         siguen siendo de CPU a proposito (orden atras->delante y MVP de la luz).")

    return 0


if __name__ == "__main__":
    sys.exit(main())
