# [DELTA] Organellium (2026-10-08) - Atribucion JFR de luz (gate G1, W4.1).
#
# Agrega los jdk.ExecutionSample de un .jfr y responde las preguntas de diseno
# de docs/architecture/light.md:
#   Q1: que domina la propagacion (shape/opacity vs almacen vs getState vs enqueue)
#   Q2: composicion del batch: BFS (runLightUpdates) vs tareas PRE/POST
#   Q3: en que hilos corre la luz
#
# Uso:
#   python scripts/jfr_light_frames.py build/jfr/<label>.jfr
#   (usa jfr del JDK activo o $JAVA_HOME; --stack-depth 200 para no truncar ancestros)
import collections
import os
import shutil
import subprocess
import sys

LIGHT_MARKERS = (
    # jfr print imprime nombres de clase con PUNTOS (net.minecraft.world.level.lighting.*)
    "world.level.lighting.",
    "server.level.ThreadedLevelLightEngine",
)

# Categorias mutuamente excluyentes por FRAME (una muestra puede caer en varias;
# se reportan ambas vistas: leaf = donde se quema la CPU, subtree = que fase).
CATEGORIES = (
    ("shape/opacity", ("Shapes.", "VoxelShape", "BlockBehaviour", "getLightBlock",
                       "getOcclusionShape", "shapeOccludes", "mergedFaceOccludes")),
    ("almacen(DataLayer/storage)", ("DataLayer", "DataLayerStorageMap", "SectionLightSectionStorage",
                                    "LayerLightSectionStorage", "SkyLightSectionStorage",
                                    "BlockLightSectionStorage", "swapSectionMap", "getStoredLevel",
                                    "setStoredLevel", "getLightValue")),
    ("getState/chunk", ("getState", "LightChunk", "LevelChunk", "ChunkSkyLightSources",
                        "getSection", "PalettedContainer", "PalettedContainerRO",
                        "BlockStateList", "getChunkIfPresent", "ProtoChunk")),
    ("enqueue/colas", ("QueueEntry", "enqueue", "LongArrayFIFOQueue", "blockNodesToCheck",
                       "checkNode", "LeveledPriorityQueue")),
    ("seeding(PRE)", ("propagateLightSources", "setLightEnabled", "updateChunkStatus",
                      "queueSectionData", "initializeLight", "retainData")),
    ("BFS(runLightUpdates)", ("runLightUpdates", "propagateIncrease", "propagateDecrease",
                              "propagateFromEmptySections", "updateSourcesInColumn",
                              "removeSourcesBelow", "addSourcesAbove")),
)


def find_jfr():
    for cand in (os.path.join(os.environ.get("JAVA_HOME", ""), "bin", "jfr.exe"),
                 shutil.which("jfr")):
        if cand and os.path.exists(cand):
            return cand
    local = os.path.expandvars(
        r"<home>\.gradle\jdks\eclipse_adoptium-21-amd64-windows.2\bin\jfr.exe")
    if os.path.exists(local):
        return local
    sys.exit("[ERR] jfr no encontrado (JAVA_HOME o PATH)")


def is_light(frame):
    return any(m in frame for m in LIGHT_MARKERS)


def method_of(frame):
    # "net.minecraft...SkyLightEngine.propagateIncrease(long, long, int) line: 139"
    f = frame.strip()
    if " line: " in f:
        f = f.split(" line: ")[0]
    # cortar parametros
    if f.endswith(")"):
        i = f.find("(")
        if i > 0:
            f = f[:i]
    return f


def main():
    if len(sys.argv) < 2:
        sys.exit("uso: python scripts/jfr_light_frames.py <archivo.jfr>")
    jfr_bin = find_jfr()
    proc = subprocess.Popen(
        [jfr_bin, "print", "--events", "jdk.ExecutionSample",
         "--stack-depth", "200", sys.argv[1]],
        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, encoding="utf-8",
        errors="replace")

    total = 0
    light_total = 0
    thread_of_light = collections.Counter()
    leaf_of_light = collections.Counter()
    subtree = collections.Counter()   # categorias por subarbol (todas las que aplican)
    leaf_category = collections.Counter()  # categoria del leaf (excluyente por prioridad)

    in_stack = False
    stack = []
    thread = ""

    def flush():
        nonlocal total, light_total, in_stack, stack, thread
        if not stack:
            in_stack = False
            return
        total += 1
        if any(is_light(f) for f in stack):
            light_total += 1
            thread_of_light[thread] += 1
            leaf_of_light[method_of(stack[0])] += 1
            for name, keys in CATEGORIES:
                if any(k in f for f in stack for k in keys):
                    subtree[name] += 1
            for name, keys in CATEGORIES:
                if any(k in method_of(stack[0]) for k in keys):
                    leaf_category[name] += 1
                    break
        in_stack = False
        stack = []

    for line in proc.stdout:
        line = line.rstrip("\n")
        if line.startswith("jdk.ExecutionSample"):
            flush()
            in_stack = False
            stack = []
            thread = ""
            continue
        if "sampledThread = " in line:
            thread = line.split("sampledThread = ")[1].split(" (")[0].strip('"')
            continue
        if "stackTrace = [" in line:
            in_stack = True
            continue
        if in_stack:
            s = line.strip()
            if s in ("]", "...", "]}"):
                if s == "...":
                    continue  # truncacion de la cola; el leaf ya esta
                flush()
                continue
            if s:
                stack.append(s)
    flush()
    if proc.wait() != 0:
        sys.exit("[ERR] jfr print fallo")

    print(f"samples totales     : {total}")
    print(f"samples con luz     : {light_total} ({100.0 * light_total / max(total, 1):.2f}%)")
    if light_total == 0:
        print("[WARN] sin samples de luz: el .jfr no capturo la actividad (ver flag/tiempo)")
        return

    print("\n--- HILOS (donde corre la luz) ---")
    for t, n in thread_of_light.most_common(10):
        print(f"  {t:<28} {n:>7} ({100.0 * n / light_total:.1f}%)")

    print("\n--- LEAF (frame mas interno: donde se quema la CPU) ---")
    for m, n in leaf_of_light.most_common(25):
        print(f"  {n:>7} ({100.0 * n / light_total:5.1f}%)  {m}")

    print("\n--- CATEGORIA DEL LEAF (excluyente) ---")
    for name, _ in CATEGORIES:
        n = leaf_category.get(name, 0)
        if n:
            print(f"  {name:<30} {n:>7} ({100.0 * n / light_total:.1f}%)")

    print("\n--- SUBARBOL (todas las categorias presentes en el stack; no suma 100%) ---")
    for name, _ in CATEGORIES:
        n = subtree.get(name, 0)
        if n:
            print(f"  {name:<30} {n:>7} ({100.0 * n / light_total:.1f}%)")

    bfs = subtree.get("BFS(runLightUpdates)", 0)
    seeding = subtree.get("seeding(PRE)", 0)
    print(f"\nQ2: BFS={100.0 * bfs / light_total:.1f}%  seeding/tasks(PRE)={100.0 * seeding / light_total:.1f}%")


if __name__ == "__main__":
    main()
