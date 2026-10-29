"""Resumen de la sonda [draw] POR PASE y POR FRAME. (o_o)

POR QUE POR FRAME: al minimizar el cliente, Minecraft baja los FPS o pausa. Una cifra en ms/s se
desploma con eso y se lee como "el codigo se hizo mas barato". Por frame, el coste de construir los
comandos de UN frame es el mismo numero mire donde mire la ventana.

POR QUE POR PASE: el principal y el de sombras son trabajos distintos. F4-B solo sustituye el
principal (opacos). Sumarlos da un numero en el que el ahorro desaparece.

Se toma la MEDIANA de los ultimos segundos (estado estable, no el arranque del mundo).
"""
import io
import re
import sys
import statistics

TAIL = 15

LINE = re.compile(
    r"\[draw\] fps=([\d.]+) n=([\d.]+)/s cmds=([\d.]+)/s ms_media=([\d.]+) p50=([\d.]+) p99=([\d.]+) "
    r"max=([\d.]+) ns_por_comando=(\d+) total=([\d.]+)ms/s tabla=([\d.]+)ms/s "
    r"ms_frame=([\d.]+) cmds_frame=([\d.]+) tabla_frame=([\d.]+) "
    r"main_ms_frame=([\d.]+) main_cmds_frame=([\d.]+) main_calls_frame=([\d.]+) "
    r"sombra_ms_frame=([\d.]+) sombra_cmds_frame=([\d.]+) sombra_calls_frame=([\d.]+) "
    r"tabla_ok_frame=([\d.]+) tabla_intentos_frame=([\d.]+)")

KEYS = ["fps", "n", "cmds", "media", "p50", "p99", "max", "ns_cmd", "total", "tabla",
        "ms_frame", "cmds_frame", "tabla_frame",
        "main_ms", "main_cmds", "main_calls", "sombra_ms", "sombra_cmds", "sombra_calls",
        "tabla_ok", "tabla_intentos"]


def parse(path):
    rows = []

    with io.open(path, "r", encoding="utf-8", errors="replace") as fh:
        for line in fh:
            m = LINE.search(line)

            if m:
                rows.append({k: float(m.group(i + 1)) for i, k in enumerate(KEYS)})

    return rows


def med(rows, key):
    return statistics.median(r[key] for r in rows) if rows else 0.0


def show(path, name):
    rows = parse(path)
    tail = rows[-TAIL:] if len(rows) >= TAIL else rows

    print("== %s" % name)
    print("   fichero        : %s" % path)
    print("   ventanas 1 Hz  : %d (medianas de las ultimas %d)" % (len(rows), len(tail)))

    if not tail:
        print("   SIN LINEAS [draw]: este brazo no midio nada\n")

        return None

    print("   fps            : %.0f        <- contexto; no se usa para comparar" % med(tail, "fps"))
    print("   --- PASE PRINCIPAL (lo que F4-B sustituye en opacos)")
    print("       llamadas/frame : %.1f" % med(tail, "main_calls"))
    print("       comandos/frame : %.1f" % med(tail, "main_cmds"))
    print("       BUCLE          : %.3f ms de CPU por frame" % med(tail, "main_ms"))
    print("       TABLA          : %.3f ms de CPU por frame" % med(tail, "tabla_frame"))
    print("       atendidas por la tabla: %.1f de %.1f intentos" % (
        med(tail, "tabla_ok"), med(tail, "tabla_intentos")))
    print("   --- PASE DE SOMBRAS (sigue en CPU a proposito: MVP de la LUZ)")
    print("       llamadas/frame : %.1f" % med(tail, "sombra_calls"))
    print("       comandos/frame : %.1f" % med(tail, "sombra_cmds"))
    print("       BUCLE          : %.3f ms de CPU por frame" % med(tail, "sombra_ms"))
    print("   --- coste por unidad")
    print("       ms por llamada : %.4f  p50=%.4f  p99=%.4f" % (
        med(tail, "media"), med(tail, "p50"), med(tail, "p99")))
    print("       ns por comando : %.0f" % med(tail, "ns_cmd"))
    print()

    return tail


def main():
    if len(sys.argv) < 3:
        print("uso: resumen_draw.py <log-bucle> <log-tabla>")
        return 1

    left = show(sys.argv[1], "BUCLE (F4-B apagado)")
    right = show(sys.argv[2], "TABLA (F4-B encendido)")

    if not left or not right:
        return 0

    main_off = med(left, "main_ms")
    main_on = med(right, "main_ms")
    tabla_on = med(right, "tabla_frame")
    neto = main_off - (main_on + tabla_on)

    print("== AHORRO NETO, PASE PRINCIPAL, POR FRAME")
    print("   bucle de comandos, apagado            : %.3f ms" % main_off)
    print("   bucle residual (translucido), encendido: %.3f ms" % main_on)
    print("   camino de la tabla, encendido         : %.3f ms" % tabla_on)
    print("   --------------------------------------------------------")
    print("   AHORRO                                : %.3f ms por frame" % neto)

    if main_off > 0:
        print("   reduccion del bucle                   : %.0f %%" % (100.0 * neto / main_off))

    print()
    print("   El pase de SOMBRAS (%.3f ms/frame) no entra en la resta: B no lo toca." % med(right, "sombra_ms"))
    print("   El residual del brazo TABLA es el TRANSLUCIDO, que necesita orden atras->delante.")

    return 0


if __name__ == "__main__":
    sys.exit(main())
