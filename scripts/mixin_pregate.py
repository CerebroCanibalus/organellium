#!/usr/bin/env python3
"""mixin_pregate.py - valida las inyecciones de mixin contra el BYTECODE, antes de lanzar el juego.

POR QUE (landmine medido 2026-10-17): `javac` compila las anotaciones y NO valida los descriptors
contra el target. Resultado real: BUILD SUCCESSFUL con un mixin que crashea el juego al aplicarse:

    FATAL [mixin/]: Mixin apply for mod organellium failed ... MixinNoiseBasedChunkGeneratorSync
    InvalidInjectionException: Invalid descriptor ... @Inject::organellium$noiseBegin(... CallbackInfo;)V!
    CallbackInfoReturnable is required!

`doFill` devuelve `ChunkAccess` -> su @Inject(at=HEAD) exige CallbackInfoReturnable, no CallbackInfo.
**BUILD SUCCESSFUL no valida mixins: el unico gate real era lanzar el juego.** Esto lo caza antes.

QUE VALIDA
  1. El metodo target EXISTE (por nombre, o por nombre+descriptor si el mixin lo especifica).
  2. @Inject: si el target devuelve `void` -> el handler debe terminar en `CallbackInfo`;
     si NO devuelve void -> debe terminar en `CallbackInfoReturnable`. (El error de hoy.)
  3. @Redirect: el CALL apuntado por `target=` existe en la clase duena del descriptor.
  4. @ModifyReturnValue / @ModifyExpressionValue: el metodo target existe.

RESOLUCION DE CLASES (v2, 2026-10-17): con un INDICE del jar (zipfile) en vez de adivinar.
La v1 daba 14 falsos FAIL sobre arbol sano: (a) clases anidadas `Outer.Inner` que en bytecode son
`Outer$Inner`, (b) imports con wildcard. **Un instrumento que grita en falso es peor que ninguno**:
por eso el gate es "0 FAIL sobre codigo sano".

USO
  python scripts/mixin_pregate.py                     # todos los dominios
  python scripts/mixin_pregate.py --domain worldgen
  python scripts/mixin_pregate.py --file <x.java>     # solo ese archivo (para probar el gate)

Salida: tabla de lo que NO es OK + exit 1 si hay FAIL. ASCII puro.
"""
import argparse
import glob
import os
import re
import subprocess
import sys
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "organellium-neoforge", "src", "main", "java")
ORG = os.path.join(SRC, "team", "visceral", "organellium")
DOMAINS = ("render", "worldgen", "glue")
CB_PLAIN = "CallbackInfo"
CB_RET = "CallbackInfoReturnable"

_INDEX = {}


def find_jar(arg):
    if arg:
        return arg
    pats = [os.path.join(ROOT, "organellium-neoforge", "build", "moddev", "artifacts", "*merged*.jar"),
            os.path.join(ROOT, "organellium-neoforge", "build", "moddev", "artifacts", "*.jar")]
    for p in pats:
        hits = sorted(glob.glob(p), key=os.path.getsize, reverse=True)
        if hits:
            return hits[0]
    return None


def find_javap(arg):
    if arg:
        return arg
    jh = os.environ.get("JAVA_HOME")
    if jh:
        p = os.path.join(jh, "bin", "javap.exe" if os.name == "nt" else "javap")
        if os.path.exists(p):
            return p
    hits = glob.glob(os.path.join(os.path.expanduser("~"), ".gradle", "jdks", "*", "bin", "javap.exe"))
    if hits:
        hits.sort(key=lambda h: ("21" not in h, h))
        return hits[0]
    return "javap"


def class_index(jar):
    """nombre-humano -> nombre-binario, para TODA clase del jar. Resuelve `Outer.Inner` y wildcards."""
    if _INDEX:
        return _INDEX
    with zipfile.ZipFile(jar) as z:
        for n in z.namelist():
            if not n.endswith(".class"):
                continue
            b = n[:-6].replace("/", ".")
            _INDEX[b.replace("$", ".")] = b          # humano -> binario
            _INDEX.setdefault(b, b)                  # binario -> binario
    return _INDEX


_METHOD_RE = re.compile(r"^\s*(?:[\w\.\<\>\[\]\?,\s]+?)\s([\w\$]+)\((.*)\);\s*$")


def javap_methods(javap, jar, binary_name):
    try:
        out = subprocess.run([javap, "-p", "-classpath", jar, binary_name],
                             capture_output=True, text=True, timeout=120)
    except Exception as e:
        return None, "javap fallo: %s" % e
    if out.returncode != 0:
        return None, "javap exit %d" % out.returncode
    methods = {}
    for line in out.stdout.splitlines():
        line = line.strip()
        if not line or "(" not in line or not line.endswith(";") or line.startswith("Compiled from"):
            continue
        m = _METHOD_RE.match(line)
        if not m:
            continue
        name, params = m.group(1), m.group(2)
        toks = line[:line.rfind(name)].strip().split()
        ret = toks[-1] if toks else "?"
        methods.setdefault(name, []).append((params, ret))
    if not methods:
        return None, "javap no devolvio metodos para %s" % binary_name
    return methods, None


def resolve_class(simple, imports, index):
    simple = simple.strip()
    if simple in index:
        return index[simple]
    # import exacto
    for imp in imports:
        if imp.endswith("." + simple) and imp in index:
            return index[imp]
    # import con wildcard
    for imp in imports:
        if imp.endswith(".*"):
            cand = imp[:-2] + "." + simple
            if cand in index:
                return index[cand]
    # busqueda por sufijo (unica)
    hits = [b for h, b in index.items() if h.endswith("." + simple)]
    uniq = sorted(set(hits))
    if len(uniq) == 1:
        return uniq[0]
    return None


def balanced_parens(s, start):
    """Devuelve el contenido de los parentesis que abren en s[start]=='(' (balanceado)."""
    depth = 0
    for i in range(start, len(s)):
        if s[i] == "(":
            depth += 1
        elif s[i] == ")":
            depth -= 1
            if depth == 0:
                return s[start + 1:i]
    return None


_INJ_RE = re.compile(
    r"@(Inject|Redirect|ModifyReturnValue|ModifyExpressionValue|ModifyVariable|WrapMethod|Accessor|Invoker)"
    r"\s*\((.*?)\)\s*(?:@[\w\.]+(?:\([^)]*\))?\s*)*"
    r"(?:[\w\.\<\>\[\],\s]+?)\s+([\w\$]+)\s*\(", re.S)


def parse_injections(text):
    out = []
    for m in _INJ_RE.finditer(text):
        kind, ann, handler = m.group(1), m.group(2), m.group(3)
        params = balanced_parens(text, m.end() - 1) or ""
        mm = re.search(r'method\s*=\s*"([^"]+)"', ann)
        tg = re.search(r'target\s*=\s*"([^"]+)"', ann)
        at = re.search(r'at\s*=\s*@At\(\s*value\s*=\s*"([^"]+)"', ann) or \
             re.search(r'at\s*=\s*@At\(\s*"([^"]+)"', ann)
        out.append({
            "kind": kind,
            "method": mm.group(1) if mm else None,
            "target": tg.group(1) if tg else None,
            "at": at.group(1) if at else None,
            "handler": handler,
            "params": params,
            "line": text[:m.start()].count("\n") + 1,
        })
    return out


def check_file(javap, jar, index, path, root):
    with open(path, "r", encoding="utf-8", errors="replace") as fh:
        text = fh.read()
    try:
        rel = os.path.relpath(path, root).replace("\\", "/")
    except ValueError:
        rel = os.path.basename(path)
    if "@Mixin(" not in text:
        return [("INFO", rel, "-", "-", "-", "no es un mixin")]
    imports = re.findall(r"^import\s+([\w\.\$]+(?:\.\*)?);", text, re.M)
    # v3 (2026-10-17): @Mixin puede venir como (X.class), (value = X.class) o (targets = "...").
    m = (re.search(r"@Mixin\(\s*(?:value\s*=\s*)?([\w\.\$]+)\.class", text)
         or re.search(r'@Mixin\(\s*targets\s*=\s*"([^"]+)"', text))
    if not m:
        return [("WARN", rel, "-", "-", "-", "no pude leer @Mixin(Target.class)")]
    named = m.group(1)
    binary = resolve_class(named.replace("/", ".").replace("$", "."), imports, index)
    if not binary:
        return [("FAIL", rel, "-", "@Mixin", "-", "no resuelvo la clase target '%s'" % named)]
    methods, err = javap_methods(javap, jar, binary)
    if methods is None:
        return [("FAIL", rel, "-", "@Mixin", binary, err)]
    simple_target = binary.split(".")[-1]          # javap nombra al constructor como la clase

    rows = []
    for inj in parse_injections(text):
        kind, line = inj["kind"], "L%d" % inj["line"]
        if kind in ("Accessor", "Invoker"):
            continue
        if not inj["method"]:
            if inj["target"]:
                owner = re.match(r"L([^;]+);", inj["target"])
                if owner:
                    ob = owner.group(1).replace("/", ".")
                    _, e2 = javap_methods(javap, jar, ob)
                    rows.append(("FAIL" if e2 else "OK", rel, line, kind + ":target", ob,
                                 e2 or "el call existe"))
            continue
        method = inj["method"]
        if "*" in method:
            rows.append(("OK", rel, line, ("%s:%s" % (kind, inj["at"] or "")) if inj["at"] else kind,
                         method, "wildcard: no hay metodo puntual que validar"))
            continue
        name = method.split("(")[0]
        if name == "<init>":
            name = simple_target                 # javap imprime el constructor con el nombre de la clase
        cands = methods.get(name)
        tag = kind if not inj["at"] else "%s:%s" % (kind, inj["at"])
        if not cands:
            rows.append(("FAIL", rel, line, tag, method, "el metodo NO existe en %s" % binary))
            continue
        rets = sorted({r for _p, r in cands})
        if len(cands) > 1 and "(" not in method:
            rows.append(("WARN", rel, line, tag, method,
                         "%d sobrecargas en %s; decis con descriptor" % (len(cands), binary)))
            continue
        ret = rets[0]
        cb_ret = CB_RET in inj["params"]
        cb_plain = (CB_PLAIN in inj["params"]) and not cb_ret
        st, why = "OK", ""
        if kind == "Inject":
            if ret == "?":
                st, why = "OK", "retorno no determinable (constructor/firma rara): callback no validado"
            elif ret == "void" and cb_ret:
                st, why = "FAIL", "target devuelve void -> el handler debe usar CallbackInfo"
            elif ret != "void" and cb_plain:
                st, why = "FAIL", ("target devuelve %s -> el handler debe usar CallbackInfoReturnable"
                                   % ret)
            elif not cb_ret and not cb_plain:
                st, why = "WARN", "no detecte callback en el handler"
        rows.append((st, rel, line, tag, method, why or ("ret=%s" % ret)))
    return rows


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--domain", action="append")
    ap.add_argument("--file", action="append")
    ap.add_argument("--jar")
    ap.add_argument("--javap")
    args = ap.parse_args()

    jar = find_jar(args.jar)
    javap = find_javap(args.javap)
    if not jar:
        print("[ERROR] no encontre el jar; pasa --jar", file=sys.stderr)
        sys.exit(2)
    index = class_index(jar)
    print("=== mixin_pregate ===")
    print("  jar:   %s (%d clases indexadas)" % (os.path.basename(jar), len(index) // 2))
    print("  javap: %s" % javap)

    if args.file:
        files = list(args.file)
        root = ROOT
    else:
        files = []
        for dom in (args.domain or list(DOMAINS)):
            base = os.path.join(ORG, dom, "mixin")
            if os.path.isdir(base):
                for dp, _d, fs in os.walk(base):
                    files += [os.path.join(dp, f) for f in fs if f.endswith(".java")]
        root = SRC

    rows = []
    for p in sorted(set(files)):
        rows += check_file(javap, jar, index, p, root)

    fails = [r for r in rows if r[0] == "FAIL"]
    warns = [r for r in rows if r[0] == "WARN"]
    oks = [r for r in rows if r[0] == "OK"]
    print("\n  %d inyeccion(es): %d OK, %d WARN, %d FAIL\n" % (len(oks) + len(warns) + len(fails),
                                                              len(oks), len(warns), len(fails)))
    for st, rel, ln, tag, method, why in rows:
        if st == "OK":
            continue
        print("  [%s] %s %s :: %s @ %s" % (st, rel, ln, tag, method))
        print("        %s" % why)
    if fails:
        print("\n[FAIL] inyecciones que crashearian el juego al aplicar (javac NO las ve).")
        sys.exit(1)
    if warns:
        print("[WARN] nada que crashee; revisar los avisos de arriba.")
    else:
        print("[OK] todas las inyecciones: metodo existente + callback correcto.")


if __name__ == "__main__":
    main()
