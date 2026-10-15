#!/usr/bin/env python3
"""
mixin_gating_check.py - Gate de gating de mixins.

POR QUE EXISTE: la ruta de un mixin bajo `mixin/` es SEMANTICA, no cosmetica. El
MixinPlugin (organellium-neoforge/.../mixin/MixinPlugin.java) decide con ella:
  - isRenderOnlyMixin : prefijos core/render/, features/render/, core/gui/, features/gui/
                        -> NO cargan en server dedicado.
  - isGlPathMixin     : VULKAN_OFF_PREFIXES -> NO cargan con backend=vulkan.
  - isMixinEnabled    : MixinConfig.addMixinRule("<pkg>", true); sin regla que cubra el
                        paquete, el mixin se DESACTIVA con ERROR "No rules matched mixin".
Mover una clase de carpeta puede por tanto CAMBIAR que mixins se aplican sin romper el
build ni los gametests (medido: el gametest pasa 27/27 igual con mixins muertos).

USO:
    python scripts/mixin_gating_check.py                 # tabla de conteos por configuracion
    python scripts/mixin_gating_check.py --save base.json
    python scripts/mixin_gating_check.py --baseline base.json   # falla si el conjunto cambio
"""
import argparse
import json
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JAVA = os.path.join(ROOT, "organellium-neoforge", "src", "main", "java")
ORG = os.path.join(JAVA, "team", "visceral", "organellium")
MIXIN = os.path.join(ORG, "mixin")
PLUGIN = os.path.join(MIXIN, "MixinPlugin.java")
CONFIG = os.path.join(MIXIN, "MixinConfig.java")
ROOTS = ("core", "features", "modcompat", "workarounds")

RENDER_ONLY = ["core/render/", "features/render/", "core/gui/", "features/gui/"]
VULKAN_OFF = ["core/render/", "core/gui/", "core/model/", "core/postprocess/",
              "features/render/", "features/gui/", "features/model/", "features/options/",
              "features/post/", "features/shader/", "features/textures/",
              "workarounds/context_creation/", "workarounds/event_loop/"]


def read(path):
    with open(path, "rb") as fh:
        return fh.read().decode("utf-8", "surrogateescape")


def parse_flag_gated():
    """FLAG_GATED_MIXINS: FQN -> flag. Devuelve {relative_name: flag}."""
    text = read(PLUGIN)
    block = re.search(r"FLAG_GATED_MIXINS\s*=\s*Map\.of\((.*?)\);", text, re.S)
    if not block:
        return {}
    out = {}
    for fqn, flag in re.findall(r'"(team\.visceral\.organellium\.mixin\.[^"]+)"\s*,\s*"([^"]+)"', block.group(1)):
        out[fqn[len("team.visceral.organellium.mixin."):]] = flag
    return out


def parse_rules():
    """Reglas de MixinConfig: los paquetes que el plugin reconoce."""
    text = read(CONFIG)
    return set(re.findall(r'addMixinRule\("([^"]+)"', text))


def collect():
    """Todas las clases @Mixin bajo los 4 roots, como nombre relativo."""
    out = []
    for root in ROOTS:
        d = os.path.join(MIXIN, root)
        if not os.path.isdir(d):
            continue
        for dirpath, _dirs, files in os.walk(d):
            for fn in files:
                if not fn.endswith(".java"):
                    continue
                p = os.path.join(dirpath, fn)
                if b"@Mixin(" not in open(p, "rb").read():
                    continue
                rel = os.path.relpath(p, MIXIN).replace("\\", "/")[:-5].replace("/", ".")
                out.append(rel)
    return sorted(out)


def apply_filters(names, is_client, is_vulkan, flag_off, rules):
    kept, no_rule = [], []
    for n in names:
        rel = n.replace(".", "/") + "/"
        if not is_client and any(rel.startswith(p) for p in RENDER_ONLY):
            continue
        if is_vulkan and any(rel.startswith(p) for p in VULKAN_OFF):
            continue
        # regla que cubre: el prefijo mas profundo con regla
        covered = False
        parts = n.split(".")
        for i in range(1, len(parts)):
            if ".".join(parts[:i]) in rules:
                covered = True
        if not covered:
            no_rule.append(n)
            continue
        if n in flag_off:
            continue
        kept.append(n)
    return sorted(kept), no_rule


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--save")
    ap.add_argument("--baseline")
    args = ap.parse_args()

    names = collect()
    rules = parse_rules()
    flag_gated = parse_flag_gated()

    configs = {}
    all_no_rule = set()
    for label, is_client, is_vulkan in [
        ("server + gl", False, False),
        ("server + vulkan", False, True),
        ("client + gl", True, False),
        ("client + vulkan", True, True),
    ]:
        kept, no_rule = apply_filters(names, is_client, is_vulkan, flag_gated, rules)
        configs[label] = kept
        all_no_rule.update(no_rule)

    print("=== mixins @Mixin bajo mixin/{%s}: %d ===" % (",".join(ROOTS), len(names)))
    print("=== reglas en MixinConfig: %d   mixins gateados por flag: %d ===" % (len(rules), len(flag_gated)))
    print()
    for label in ("server + gl", "server + vulkan", "client + gl", "client + vulkan"):
        print("  %-18s %3d clase(s) en la lista" % (label, len(configs[label])))
    print()
    if all_no_rule:
        print("  !! %d mixin(s) SIN regla que los cubra (el plugin los DESACTIVA con ERROR):" % len(all_no_rule))
        for n in sorted(all_no_rule)[:12]:
            print("       " + n)
    else:
        print("  OK: todo mixin tiene una regla que lo cubre (no habra 'No rules matched mixin')")

    # reglas HUERFANAS: existen en MixinConfig pero ningun mixin las usa
    used = set()
    for n in names:
        parts = n.split(".")
        for i in range(1, len(parts)):
            used.add(".".join(parts[:i]))
    orphan = sorted(rules - used)
    print()
    if orphan:
        print("  AVISO: %d regla(s) HUERFANA(S) en MixinConfig (paquete ya no existe):" % len(orphan))
        for o in orphan:
            print("       " + o)
    else:
        print("  OK: ninguna regla huerfana en MixinConfig")

    if args.save:
        with open(args.save, "w", encoding="utf-8") as fh:
            json.dump(configs, fh, indent=1)
        print("\n  baseline guardada: %s" % args.save)

    if args.baseline:
        with open(args.baseline, encoding="utf-8") as fh:
            base = json.load(fh)
        bad = False
        for label, kept in configs.items():
            b = base.get(label, [])
            if b != kept:
                bad = True
                print("\n  !! GATING CAMBIO en '%s': antes %d, ahora %d" % (label, len(b), len(kept)))
                for x in sorted(set(b) - set(kept)):
                    print("       se PERDIO: " + x)
                for x in sorted(set(kept) - set(b)):
                    print("       se AGREGO: " + x)
        if bad:
            print("\n  GATE FAIL: el conjunto de mixins aplicados cambio.")
            return 1
        print("\n  GATE OK: el conjunto de mixins aplicados es identico al baseline.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
