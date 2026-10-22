#!/usr/bin/env python3
# [DELTA] LUMINA (2026-10-21): el modelo de luz de las ENTIDADES, aplicado a la textura CON TONO.
#
# QUE HACE (un solo uso, idempotente):
#   En los shaders de entidad que reciben el LIGHTMAP 2D (`color *= lightMapColor;`), el termino
#   de luz dinamica se aplicaba sobre `color`, que ya venia APAGADO por el lightmap => en una cueva
#   el pixel llega al modelo HSV casi NEGRO => sin tono que mover y sin saturacion que empujar
#   => la entidad sale GRIS y con menos luz que el bloque (reportado por el General con captura).
#
#   Aqui: (1) se guarda la textura CON su tono (`orgBaseRgb`) y la luz de bloque (`orgBlockLit`);
#         (2) el modelo se aplica a `orgBaseRgb` y su resultado se MEZCLA con la luz de bloque segun
#         el aporte => la entidad recibe el COLOR de la fuente y un brillo comparable al terreno.
#
# POR QUE EN BYTES Y NO EN TEXTO: la regla del proyecto (los acentos/emoji de estos ficheros se
# corrompen en silencio si se reescriben con un encoding explicito). Se lee y se escribe en bytes.
#
# LOS SHADERS QUE NO TIENEN `color *= lightMapColor;` NO SE TOCAN: ahi el modelo ya se aplica a la
# textura con tono (no hay luz de bloque 2D que la apague) => su comportamiento es el correcto.

import pathlib
import sys

ROOT = pathlib.Path(sys.argv[1]) if len(sys.argv) > 1 else pathlib.Path(
    r"<neoforge-workspace>\organellium\organellium-neoforge\src\main\resources\assets\vulkanmod\shaders")

OLD_CALL = b"""            vec3 lightColor = bestColor;
            color.rgb = organellium_apply_light(color.rgb, lightColor, min(kSum, 1.0), emitterHit);
"""

NEW_CALL = b"""            vec3 lightColor = bestColor;
            // [DELTA] LUMINA (2026-10-21): EL MODELO SE APLICA A LA TEXTURA **CON TONO**, NO AL
            // COLOR YA APAGADO POR EL LIGHTMAP (=> la entidad salia GRIS, reportado con captura).
            //
            // LA CAUSA: el terreno paso en P2 a leer el CAMPO (que lleva la luz dinamica splateada,
            // con su color y su alcance) y las ENTIDADES se quedaron en el camino viejo (un termino
            // PLANO del fragment). Y este termino se aplicaba sobre `color`, que ya venia
            // multiplicado por el lightmap 2D => en una cueva el pixel llega al modelo HSV casi
            // NEGRO => sin tono que mover y sin saturacion que empujar => GRIS, y sin el aporte real
            // de la fuente => menos brillo que el bloque (que va por el campo).
            //
            // EL ARREGLO: el modelo se aplica a la textura CON su tono y su resultado se MEZCLA con
            // la luz de bloque (2D) segun el aporte => la entidad recibe el COLOR de la antorcha y
            // un brillo comparable al del terreno. (El arreglo de RAIZ seria que la entidad lea el
            // campo; eso toca 17 pipelines del vendor: UBO + sampler + include. Pendiente.)
            vec3 dynLit = organellium_apply_light(orgBaseRgb, lightColor, min(kSum, 1.0), emitterHit);
            color.rgb = mix(orgBlockLit, dynLit, clamp(kSum, 0.0, 1.0));
"""

OLD_LIGHTMAP = b"""    color *= lightMapColor;
"""

NEW_LIGHTMAP = b"""    // [DELTA] LUMINA (2026-10-21): LA LUZ DE BLOQUE (2D) SE GUARDA APARTE, porque el modelo de
    // luz tiene que aplicarse a la TEXTURA CON TONO (si no, la entidad sale gris: el pixel llega al
    // modelo HSV casi negro y no hay ni tono que mover ni saturacion que empujar).
    vec3 orgBaseRgb = color.rgb;                 // la textura con su tono
    vec3 orgBlockLit = orgBaseRgb * lightMapColor.rgb;   // la luz de bloque (2D)
    color.rgb = orgBlockLit;
"""


def main() -> int:
    changed = []
    for path in sorted(ROOT.rglob("*.fsh")):
        data = path.read_bytes()
        if OLD_CALL not in data or OLD_LIGHTMAP not in data:
            continue
        if b"orgBaseRgb" in data:
            continue                      # ya aplicado (idempotente)
        out = data.replace(OLD_LIGHTMAP, NEW_LIGHTMAP, 1)
        out = out.replace(OLD_CALL, NEW_CALL, 1)
        path.write_bytes(out)
        changed.append(str(path.relative_to(ROOT)))
    print("ficheros tocados: %d" % len(changed))
    for c in changed:
        print("  " + c)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
