#!/usr/bin/env python3
"""
mixin_gating_check.py - Gate de gating de mixins (layout R3: 3 configs por dominio).

POR QUE EXISTE: la RUTA/packete de un mixin es SEMANTICA. Lo decide el MixinPlugin:
  - dominio `render` -> CLIENTE: sus targets (net.minecraft.client.*) no existen en un server
    dedicado; ahi el config entero aporta 0.
  - GL_PATH_PREFIXES -> no cargan con backend=vulkan (pelean con el renderer de Volcanic).
    Solo aplica al dominio render.
  - MixinConfig.addMixinRule(<pkg>) -> sin regla que cubra el paquete, el mixin se DESACTIVA
    con ERROR "No rules matched mixin". Las reglas son POR DOMINIO (el nombre que llega es
    relativo al `package` del config).
Mover una clase o cambiar el gating puede alterar QUE MIXINS SE APLICAN sin romper el build ni
los gametests (medido: el gametest pasa 27/27 igual con mixins muertos).

USO:
    python scripts/mixin_gating_check.py [--save base.json] [--baseline base.json]
"""
import argparse
import json
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ORG = os.path.join(ROOT, "organellium-neoforge", "src", "main", "java", "team", "visceral", "organellium")
PLUGIN = os.path.join(ORG, "mixin", "MixinPlugin.java")
CONFIG = os.path.join(ORG, "mixin", "MixinConfig.java")
DOMAINS = ("render", "worldgen", "glue")
CLIENT_DOMAIN = "render"
GL_PATH = ("render/", "gui/", "model/", "postprocess/", "options/", "post/", "shader/",
           "textures/", "workarounds/context_creation/", "workarounds/event_loop/")
FQN_PREFIX = "team.visceral.organellium."


def read(p):
    with open(p, "rb") as fh:
        return fh.read().decode("utf-8", "surrogateescape")


def parse_rules_by_domain():
    text = read(CONFIG)
    out = {}
    for const, dom in (("RENDER_RULES", "render"), ("WORLDGEN_RULES", "worldgen"), ("GLUE_RULES", "glue")):
        m = re.search(const + r"\s*=\s*\{(.*?)\};", text, re.S)
        out[dom] = set(re.findall(r'"([^"]+)"', m.group(1))) if m else set()
    return out


def parse_flag_gated():
    """FQN -> (dominio, nombre relativo, flag)."""
    text = read(PLUGIN)
    block = re.search(r"FLAG_GATED_MIXINS\s*=\s*Map\.of\((.*?)\);", text, re.S)
    out = {}
    if not block:
        return out
    for fqn, flag in re.findall(r'"(team\.visceral\.organellium\.[^"]+)"\s*,\s*"([^"]+)"', block.group(1)):
        rest = fqn[len(FQN_PREFIX):]
        parts = rest.split(".")
        if len(parts) >= 3 and parts[1] == "mixin":
            out[fqn] = (parts[0], ".".join(parts[2:]), flag)
    return out


def collect():
    """{dominio: [nombres relativos al paquete del config]}"""
    out = {d: [] for d in DOMAINS}
    for dom in DOMAINS:
        base = os.path.join(ORG, dom, "mixin")
        if not os.path.isdir(base):
            continue
        for dirpath, _dirs, files in os.walk(base):
            for fn in files:
                if not fn.endswith(".java"):
                    continue
                p = os.path.join(dirpath, fn)
                if b"@Mixin(" not in open(p, "rb").read():
                    continue
                out[dom].append(os.path.relpath(p, base).replace("\\", "/")[:-5].replace("/", "."))
    return {k: sorted(v) for k, v in out.items()}


def covered(name, rules):
    parts = name.split(".")
    return any(".".join(parts[:i]) in rules for i in range(1, len(parts)))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--save")
    ap.add_argument("--baseline")
    args = ap.parse_args()

    names = collect()
    rules = parse_rules_by_domain()
    flags = parse_flag_gated()
    flag_by_dom = {}
    for _fqn, (dom, rel, _flag) in flags.items():
        flag_by_dom.setdefault(dom, set()).add(rel)

    configs, all_no_rule = {}, set()
    for label, is_client, is_vulkan in [("server + gl", False, False), ("server + vulkan", False, True),
                                        ("client + gl", True, False), ("client + vulkan", True, True)]:
        kept = []
        for dom in DOMAINS:
            if dom == CLIENT_DOMAIN and not is_client:
                continue
            for n in names[dom]:
                if is_vulkan and dom == CLIENT_DOMAIN and any(n.replace(".", "/").startswith(p) for p in GL_PATH):
                    continue
                if not covered(n, rules[dom]):
                    all_no_rule.add(dom + "." + n)
                    continue
                if n in flag_by_dom.get(dom, set()):
                    continue
                kept.append(dom + ":" + n)
        configs[label] = sorted(kept)

    print("=== mixins @Mixin: %s (total %d) ===" % ({d: len(names[d]) for d in DOMAINS}, sum(len(names[d]) for d in DOMAINS)))
    print("=== reglas por dominio: %s | gateados por flag: %d ===" % ({d: len(rules[d]) for d in DOMAINS}, len(flags)))
    print()
    for label in ("server + gl", "server + vulkan", "client + gl", "client + vulkan"):
        print("  %-18s %3d clase(s)" % (label, len(configs[label])))
    print()
    print("  esperado R3: server+gl=31  server+vulkan=31  client+gl=118  client+vulkan=35")
    print()
    if all_no_rule:
        print("  !! %d mixin(s) SIN regla (el plugin los DESACTIVA):" % len(all_no_rule))
        for n in sorted(all_no_rule)[:10]:
            print("       " + n)
    else:
        print("  OK: todo mixin tiene regla")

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
                for x in sorted(set(b) - set(kept))[:20]:
                    print("       se PERDIO: " + x)
                for x in sorted(set(kept) - set(b))[:20]:
                    print("       se AGREGO: " + x)
        if bad:
            print("\n  GATE FAIL: cambio el conjunto aplicado (revisar si es el cambio buscado).")
            return 1
        print("\n  GATE OK: conjunto identico al baseline.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
