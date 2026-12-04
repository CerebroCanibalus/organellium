# gen_lang_es.py - genera las variantes regionales de espanol a partir de es_es.
#
# POR QUE EXISTE: Minecraft (Java, 1.21.1) trae SIETE locales de espanol y el jugador elige el suyo
# en el menu de idioma. Si un namespace solo tiene `es_es`, el que juega en `es_mx` cae a `en_us` y
# ve medio mod en ingles. Mantener siete copias a mano es garantizar que se separen: aqui `es_es` es
# la UNICA fuente y las otras seis se DERIVAN con una tabla de diferencias por region.
#
# La tabla es CORTA a proposito y solo toca lo que de verdad cambia:
#   - "video" sin tilde en toda America (en Espana se escribe con tilde).
#   - voseo (vos) en Argentina y Uruguay: las formas de segunda persona de los textos del menu.
# Si algun dia hace falta otra diferencia, se anade AQUI y se regenera; nunca se edita a mano un
# archivo regional (la puerta `--check` lo caza).
#
# ASCII PURO (regla del proyecto): los textos acentuados van como escapes \uXXXX, asi el fichero no
# depende de la codificacion con la que se guarde ni con la que se lea.
#
# Uso:
#   python scripts/gen_lang_es.py            # escribe las 6 variantes
#   python scripts/gen_lang_es.py --check    # exit 1 si alguna variante esta desincronizada
import io
import json
import os
import sys

RAIZ = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
NAMESPACES = ["organellium", "vulkanmod"]
FUENTE = "es_es"

# --- tablas de diferencias -------------------------------------------------------------------
# America: "video" no lleva tilde.
VIDEO = [("v\u00eddeo", "video"), ("V\u00eddeo", "Video")]

# Argentina y Uruguay: voseo. SOLO las formas de segunda persona que aparecen en los textos del
# menu; las de tercera persona ("el juego vuelve a...") NO se tocan.
VOSEO = [
    ("que tienes mods", "que ten\u00e9s mods"),
    ("Quita ese flag (o ponlo en vulkan) y reinicia el juego",
     "Quit\u00e1 ese flag (o ponelo en vulkan) y reinici\u00e1 el juego"),
    ("cuando mueves la c\u00e1mara", "cuando mov\u00e9s la c\u00e1mara"),
    ("Si notas algo raro, vuelve a MARX", "Si not\u00e1s algo raro, volv\u00e9 a MARX"),
    ("mientras exploras", "mientras explor\u00e1s"),
    ("Actualiza los drivers", "Actualiz\u00e1 los drivers"),
    ("Si decides seguir", "Si decid\u00eds seguir"),
    ("Mira el registro del juego", "Mir\u00e1 el registro del juego"),
    ("\u00dasalo solo en port\u00e1tiles", "Usalo solo en port\u00e1tiles"),
    ("usa el ajuste de escalado de arriba", "us\u00e1 el ajuste de escalado de arriba"),
    ("Ponlo al 0 % para apagarlo", "Ponelo al 0 % para apagarlo"),
]

VARIANTES = {
    "es_ar": VIDEO + VOSEO,
    "es_cl": VIDEO,
    "es_ec": VIDEO,
    "es_mx": VIDEO,
    "es_uy": VIDEO + VOSEO,
    "es_ve": VIDEO,
}


def ruta(namespace, locale):
    return os.path.join(RAIZ, "organellium-neoforge", "src", "main", "resources",
                        "assets", namespace, "lang", locale + ".json")


def cargar(path):
    return json.loads(io.open(path, encoding="utf-8").read())


def derivar(base, tabla):
    salida = {}
    for clave, valor in base.items():
        if isinstance(valor, str):
            for viejo, nuevo in tabla:
                valor = valor.replace(viejo, nuevo)
        salida[clave] = valor
    return salida


def serializar(datos):
    return json.dumps(datos, ensure_ascii=False, indent=2) + "\n"


def main(argv):
    comprobar = "--check" in argv
    problemas = 0
    escritos = 0

    for namespace in NAMESPACES:
        origen = ruta(namespace, FUENTE)
        if not os.path.exists(origen):
            print("[gen_lang_es] FALTA la fuente: %s" % origen)
            return 2

        base = cargar(origen)

        for locale, tabla in VARIANTES.items():
            destino = ruta(namespace, locale)
            esperado = serializar(derivar(base, tabla))

            if comprobar:
                if not os.path.exists(destino):
                    print("[gen_lang_es] FALTA %s (no se ha generado nunca)" % destino)
                    problemas += 1
                    continue
                actual = io.open(destino, encoding="utf-8").read()
                if actual != esperado:
                    print("[gen_lang_es] DESINCRONIZADO %s: es_es cambio y esta variante no"
                          % destino)
                    problemas += 1
            else:
                io.open(destino, "w", encoding="utf-8", newline="\n").write(esperado)
                escritos += 1
                print("[gen_lang_es] %s: %d claves" % (destino.replace(RAIZ + os.sep, ""),
                                                       len(base)))

    if comprobar:
        if problemas:
            print("[gen_lang_es] FAIL: %d variante(s) sin regenerar. Ejecuta: "
                  "python scripts/gen_lang_es.py" % problemas)
            return 1
        print("[gen_lang_es] OK: %d namespace(s) x %d variantes al dia"
              % (len(NAMESPACES), len(VARIANTES)))
        return 0

    print("[gen_lang_es] %d archivos escritos" % escritos)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))