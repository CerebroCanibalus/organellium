#!/usr/bin/env python3
# [DELTA] (2026-10-30) Medidor de pregen FULL VANILLA en servidor dedicado.
#
# Por que existe: toda la campana se midio en el banco integrado (~4,2 TPS, runClient
# con render). La pregunta abierta es si el techo de ~60 ch/s es del PIPELINE o del
# METRONOMO. Este script contesta con vanilla puro: sin mods, sin mixins, servidor
# dedicado real.
#
# Como mide:
#   1. arranca el servidor vanilla (jar de Mojang, checksum verificado aparte)
#   2. espera "Done ("
#   3. cuenta los chunks que ya existen en disco (spawn)
#   4. manda /forceload add en baldosas de 16x16 (el limite de vanilla es 256 chunks)
#   5. cada --flush-sec hace "save-all flush" y vuelve a contar los .mca
#   6. termina cuando estan TODOS (o vence --max-sec)
#
# El flush no es adorno: un chunk forceloaded NO se descarga, asi que sin flush vive en
# RAM y el disco no lo ve hasta el autosave (6000 ticks). Contar sin flush miente.
#
# Salida: una linea JSON con el veredicto + resumen humano.

import argparse
import json
import os
import shutil
import struct
import subprocess
import sys
import time

REGION_DIR = os.path.join("world", "region")


def count_chunks(root):
    """Chunks presentes en los .mca: cabecera de 4096 B, 1024 entradas de 4 B.
    Entrada i = 3 bytes de offset + 1 byte de sectores; offset 0 = chunk ausente."""
    total = 0
    rdir = os.path.join(root, REGION_DIR)
    if not os.path.isdir(rdir):
        return 0
    for name in os.listdir(rdir):
        if not name.endswith(".mca"):
            continue
        path = os.path.join(rdir, name)
        try:
            with open(path, "rb") as fh:
                head = fh.read(4096)
        except OSError:
            continue
        if len(head) < 4096:
            continue
        for i in range(1024):
            off = head[i * 4] << 16 | head[i * 4 + 1] << 8 | head[i * 4 + 2]
            if off != 0:
                total += 1
    return total


def wait_for(log_path, needle, timeout, proc):
    t0 = time.time()
    while time.time() - t0 < timeout:
        if proc.poll() is not None:
            raise RuntimeError("el servidor murio antes de '%s' (exit %s)" % (needle, proc.returncode))
        try:
            with open(log_path, "r", encoding="utf-8", errors="replace") as fh:
                if needle in fh.read():
                    return time.time() - t0
        except OSError:
            pass
        time.sleep(0.5)
    raise RuntimeError("timeout esperando '%s' tras %ds" % (needle, timeout))


def send(proc, line):
    """Escribe una linea a la consola del servidor. Si el proceso murio, avisa claro."""
    if proc.poll() is not None:
        raise RuntimeError("el servidor murio (exit %s) antes de procesar '%s'" % (proc.returncode, line))
    try:
        proc.stdin.write(line + "\n")
        proc.stdin.flush()
    except OSError as exc:
        raise RuntimeError("stdin roto al enviar '%s' (exit %s): %s"
                           % (line, proc.poll(), exc))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dir", default="test-vanilla")
    ap.add_argument("--side", type=int, default=64, help="chunks por lado (64 => 4096)")
    ap.add_argument("--seed", type=int, default=1024)
    ap.add_argument("--mem", default="6G")
    # Mismo tope de nucleos que el harness (L3: la perilla real es ActiveProcessorCount).
    # Sin esto vanilla usaria los 12 logicos y la comparacion seria tramposa.
    ap.add_argument("--apc", type=int, default=6, help="ActiveProcessorCount (default 6, igual que el harness)")
    ap.add_argument("--flush-sec", dest="flush_sec", type=float, default=5.0)
    ap.add_argument("--max-sec", dest="max_sec", type=int, default=900)
    ap.add_argument("--keep-world", action="store_true")
    ap.add_argument("--tag", default="vanilla")
    ap.add_argument("--drip", action="store_true", help="una baldosa a la vez (pregen real)")
    args = ap.parse_args()

    root = os.path.abspath(args.dir)
    jar = os.path.join(root, "server.jar")
    if not os.path.isfile(jar):
        sys.exit("[FAIL] falta %s (descargar el jar de Mojang)" % jar)

    world = os.path.join(root, "world")
    if os.path.isdir(world) and not args.keep_world:
        shutil.rmtree(world)
        print("[INFO] mundo borrado (corrida limpia)", flush=True)

    with open(os.path.join(root, "eula.txt"), "w", encoding="ascii") as fh:
        fh.write("eula=true\n")

    props = [
        "level-seed=%d" % args.seed,
        "level-name=world",
        "online-mode=false",
        "max-players=1",
        "view-distance=10",
        "simulation-distance=10",
        "spawn-protection=0",
        "sync-chunk-writes=false",
        "enable-command-block=false",
        # El watchdog mata el servidor si un tick pasa de 60 s, y un forceload grande lo pasa.
        # -1 lo desactiva: sin esto la corrida muere a los 6 s con "Watching Server".
        "max-tick-time=-1",
        "motd=vanilla-pregen",
    ]
    with open(os.path.join(root, "server.properties"), "w", encoding="ascii") as fh:
        fh.write("\n".join(props) + "\n")

    log_path = os.path.join(root, "vanilla-%s.log" % args.tag)
    log = open(log_path, "w", encoding="utf-8", errors="replace")

    cmd = ["java", "-Xmx" + args.mem, "-Xms" + args.mem,
           "-XX:ActiveProcessorCount=%d" % args.apc, "-jar", "server.jar", "nogui"]
    print("[INFO] arrancando: %s" % " ".join(cmd), flush=True)
    t_start = time.time()
    proc = subprocess.Popen(cmd, cwd=root, stdin=subprocess.PIPE, stdout=log,
                            stderr=subprocess.STDOUT, text=True, bufsize=1)

    try:
        dt = wait_for(log_path, "Done (", 420, proc)
        print("[INFO] servidor listo en %.1fs" % dt, flush=True)
        time.sleep(3.0)  # el spawn sigue generando un momento

        base = count_chunks(root)
        print("[INFO] chunks de spawn ya en disco: %d" % base, flush=True)

        side = args.side
        half = side // 2
        tiles = (side + 15) // 16
        commands = []
        for tz in range(tiles):
            for tx in range(tiles):
                cx0 = -half + tx * 16
                cz0 = -half + tz * 16
                cx1 = min(cx0 + 15, -half + side - 1)
                cz1 = min(cz0 + 15, -half + side - 1)
                commands.append("forceload add %d %d %d %d"
                                % (cx0 * 16, cz0 * 16, cx1 * 16 + 15, cz1 * 16 + 15))
        objetivo = side * side
        print("[INFO] forceload de %d chunks en %d comandos" % (objetivo, len(commands)), flush=True)

        t0 = time.time()
        if args.drip:
            # GOTEO: una baldosa, esperar a que este EN DISCO, siguiente. Es lo que hace un
            # pregen de verdad (anade poco a poco). El tiron de 16 comandos a la vez bloquea el
            # hilo principal propagando 4096 tickets y sale mas lento que la realidad. (o_-)
            meta_drip = base
            for idx, c in enumerate(commands):
                send(proc, c)
                meta_drip += 256 if idx < len(commands) - 1 else (objetivo - 256 * (len(commands) - 1))
                t_tile = time.time()
                while time.time() - t_tile < 180:
                    time.sleep(1.0)
                    if proc.poll() is not None:
                        raise RuntimeError("el servidor murio en la baldosa %d" % idx)
                    send(proc, "save-all flush")
                    time.sleep(0.8)
                    if count_chunks(root) >= meta_drip:
                        break
                dt = time.time() - t_tile
                print("[INFO] baldosa %2d/%d  %.1fs  (%d acumulados)"
                      % (idx + 1, len(commands), dt, count_chunks(root)), flush=True)
        else:
            for c in commands:
                send(proc, c)
                time.sleep(0.35)  # el forceload de vanilla bloquea el hilo principal: dar aire

        meta = base + objetivo
        flushes = 0
        last = base
        muestras = []
        while time.time() - t0 < args.max_sec:
            time.sleep(args.flush_sec)
            if proc.poll() is not None:
                print("[FAIL] el servidor murio a los %.1fs (exit %s)" % (time.time() - t0, proc.returncode), flush=True)
                break
            send(proc, "save-all flush")
            flushes += 1
            time.sleep(1.2)  # que el flush termine de escribir
            now = count_chunks(root)
            elapsed = time.time() - t0
            muestras.append({"t": round(elapsed, 2), "chunks": now})
            if now != last:
                print("[INFO] t=%6.1fs  chunks=%6d  (%.1f ch/s)"
                      % (elapsed, now, (now - base) / elapsed if elapsed > 0 else 0), flush=True)
                last = now
            if now >= meta:
                break

        elapsed = time.time() - t0
        generados = max(0, last - base)
        cps = generados / elapsed if elapsed > 0 else 0.0

        # "Can't keep up" = el servidor NO estaba a 20 TPS durante la ventana
        with open(log_path, "r", encoding="utf-8", errors="replace") as fh:
            txt = fh.read()
        lag = txt.count("Can't keep up")
        done = last >= meta

        res = {
            "tag": args.tag,
            "side": side,
            "objetivo": objetivo,
            "base": base,
            "generados": generados,
            "elapsed_s": round(elapsed, 2),
            "ch_per_s": round(cps, 2),
            "flushes": flushes,
            "completo": done,
            "cant_keep_up": lag,
            "seed": args.seed,
            "mem": args.mem,
            "apc": args.apc,
        }
        print("\n[RESULT] " + json.dumps(res, ensure_ascii=True), flush=True)
        if not done:
            print("[WARN] no se completaron los %d chunks en %ds (generados %d)"
                  % (objetivo, args.max_sec, generados), flush=True)
        if lag > 0:
            print("[INFO] %d lineas 'Can't keep up' => el servidor NO sostuvo 20 TPS" % lag, flush=True)
        else:
            print("[INFO] 0 lineas 'Can't keep up' => el servidor sostuvo 20 TPS", flush=True)

        try:
            send(proc, "stop")
        except RuntimeError:
            pass
        try:
            proc.wait(timeout=120)
        except subprocess.TimeoutExpired:
            proc.kill()
    finally:
        if proc.poll() is None:
            proc.kill()
        log.close()


if __name__ == "__main__":
    main()
