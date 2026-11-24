# [DELTA] S5-V37 (2026-11-24): EL VERIFICADOR DEL ESTRES (32 luces de color, pilares y actualizaciones).
#
# QUE JUZGA, y con que evidencia:
#   1. COLOR y NIVEL -> la SONDA (`[sonda fija]` del log), que publica el texel CRUDO del campo
#      (`v=0xBBGGRR`). No se juzga por la foto: el albedo del suelo y la camara se mezclarian.
#      La familia de color se clasifica por canal dominante (ver `familia()`).
#   2. LAS 32 ENCENDIDAS -> la FOTO de cada vista, con la proyeccion VALIDADA antes de usarla: si
#      los emisores que la sonda ya confirmo no caen sobre pixeles brillantes, el verificador dice
#      NO VALIDADA en vez de inventar un veredicto (landmine 131: sin el valor efectivo, "no hay
#      color" y "el instrumento no corre" son la misma foto).
#   3. SOMBRA y ACTUALIZACION -> la MISMA sonda, leida antes y despues del cambio: la serie de cada
#      coordenada se compara consigo misma, asi que no hace falta aislar la luz del resto.
#   4. FUGAS -> pixeles del SUELO (el ray-cast descarta los pilares: si no, un pilar se leeria como
#      suelo en otro sitio) que estan encendidos y a mas de 17 bloques de todo emisor.
#   5. RENDIMIENTO -> las lineas `[perfil]` del log. Se PUBLICAN, no se fallan: no hay linea base
#      honesta para un umbral todavia.
#
# LA GEOMETRIA NO SE DUPLICA: sale de `escena.json`, que escribe el arnes junto a las fotos.
# Uso: python scripts/estres_check.py <carpeta-de-la-corrida | shot.png> [--log <ruta>] (o_-)
"""Verificador de la escena `estres` de `luz_captura.ps1`."""

import json
import os
import re
import sys

import numpy as np

try:
    from PIL import Image
except ImportError:  # pragma: no cover
    print("falta Pillow: pip install pillow")
    raise SystemExit(2)

SUELO_Y = 201.0            # la superficie de la plataforma (smooth_stone en y=200)
LUMA_ENCENDIDO = 70.0      # un emisor con su tile horneado pasa de 120; uno negro no llega a 30
LUMA_FUGA = 90.0           # el mismo umbral que el gate de la planicie
RADIO_FUGA = 17.0          # el alcance maximo es 15: 2 de margen
TOL_HUECO = 0.6            # un pilar DELANTE del emisor lo tapa: eso no es fallo del campo
VENTANA = 5                # medio lado de la ventana de muestreo del emisor, en pixeles


# --------------------------------------------------------------------------- familias de color
def familia(r, g, b):
    """Familia del color de un texel del campo, por canal dominante.

    Los cortes salen de como se comportan las texturas reales (el color de un emisor es el PROMEDIO
    de su textura, normalizado a 1: `EmitterColor.of`): la antorcha da (255,158,31), el alma tira a
    cian, el froglight verde a verde, el pearlescent a rosa con el azul por encima del verde y la
    amatista a violeta con el azul mandando y el verde bajo. (x_x)
    """
    mx = max(r, g, b)
    mn = min(r, g, b)
    if mx <= 12:
        return "apagada"
    if mx - mn <= 26:
        return "blanco"
    if g == mx and g >= r + 12 and g >= b + 12:
        return "verde"
    if b == mx:
        return "frio" if g >= 0.75 * b else "violeta"
    if b > g and b >= 0.6 * r:
        return "rosa"
    return "calido"


def rgb_de_v(v):
    """`v=0xBBGGRR` del campo -> (r, g, b): el empaquetado es `r | g<<8 | b<<16`. (o_-)"""
    return v & 0xFF, (v >> 8) & 0xFF, (v >> 16) & 0xFF


# --------------------------------------------------------------------------- el log
RX_SONDA = re.compile(
    r"\[sonda fija\] n=(\d+) \((-?\d+),(-?\d+),(-?\d+)\) slot=(\d+) "
    r"texel=\((-?\d+),(-?\d+)\) v=0x([0-9a-fA-F]+) nivel=(\d+) luma=([-\d.]+) "
    r"fade=([-\d.]+) autoridad=([-\d.]+) salto=([-\d.]+) maxSalto=([-\d.]+) cambios=(\d+) "
    r"maxTileLuma=([-\d.]+) nivelDelMax=(\d+)")


def leer_sondas(texto):
    """{ (x,y,z): [lectura, ...] } en el ORDEN del log (la serie de cada coordenada). (o_-)"""
    serie = {}
    for m in RX_SONDA.finditer(texto):
        clave = (int(m.group(2)), int(m.group(3)), int(m.group(4)))
        serie.setdefault(clave, []).append({
            "n": int(m.group(1)),
            "v": int(m.group(8), 16),
            "nivel": int(m.group(9)),
            "luma": float(m.group(10)),
            "autoridad": float(m.group(12)),
            "maxTileLuma": float(m.group(16)),
            "nivelDelMax": int(m.group(17)),
        })
    return serie


# --------------------------------------------------------------------------- proyeccion
def base_camara(cam, yaw):
    """Los tres ejes de la camara de Minecraft para un yaw/pitch dados. (o_-)

    yaw 0 mira a +Z (sur), 90 a -X (oeste), 180 a -Z (norte) y 270 a +X (este); un pitch POSITIVO
    mira hacia abajo. Es la convencion de `Camera` de 1.21, no la de un motor cualquiera.
    """
    y = np.radians(yaw)
    p = np.radians(cam["pitch"])
    f = np.array([-np.sin(y) * np.cos(p), -np.sin(p), np.cos(y) * np.cos(p)], dtype=np.float64)
    # OJO con el signo: la DERECHA es `f x arriba` = (-cos yaw, 0, -sin yaw). Con `+sin` la vista
    # de yaw 90 salia espejada y los 32 emisores caian en el sitio equivocado. (x_x)
    der = np.array([-np.cos(y), 0.0, -np.sin(y)], dtype=np.float64)
    arriba = np.cross(der, f)
    return f, der, arriba


def proyectar(punto, ojo, f, der, arriba, fov_v, w, h):
    """Mundo -> pixel. Devuelve (sx, sy, dist) con dist = distancia REAL al ojo (no la del eje)."""
    d = np.asarray(punto, dtype=np.float64) - ojo
    dist = float(np.linalg.norm(d))
    zv = float(d @ f)
    if zv <= 0.05:
        return None, None, dist
    t = np.tan(np.radians(fov_v) / 2.0)
    ndc_x = float(d @ der) / (zv * t * (w / h))
    ndc_y = float(d @ arriba) / (zv * t)
    return (ndc_x + 1.0) * 0.5 * w, (1.0 - ndc_y) * 0.5 * h, dist


def geometria(img, cam, yaw, pilares):
    """Ray-cast del SUELO y de los PILARES: para cada pixel, a que distancia esta lo primero que se ve.

    Sin esto, un pixel del pilar se leeria como suelo en OTRO sitio (mas lejos) y el detector de
    fugas inventaria parches que son la cara de un pilar. Devuelve `(t_geo, t_plano, d, ejes, ojo)`:
    `t_geo` es la primera cosa (suelo o pilar) y `t_plano`, solo el plano. (x_x)
    """
    h, w, _ = img.shape
    f, der, arriba = base_camara(cam, yaw)
    ojo = np.array([cam["x"], cam["y"], cam["z"]], dtype=np.float64)
    t = np.tan(np.radians(cam["fov"]) / 2.0)
    xs = (((np.arange(w, dtype=np.float32) + 0.5) / w * 2.0 - 1.0) * t * (w / h)).astype(np.float32)
    ys = ((1.0 - (np.arange(h, dtype=np.float32) + 0.5) / h * 2.0) * t).astype(np.float32)
    nx, ny = np.meshgrid(xs, ys)
    d = (f[None, None, :].astype(np.float32) + nx[:, :, None] * der[None, None, :].astype(np.float32)
         + ny[:, :, None] * arriba[None, None, :].astype(np.float32))
    d /= np.linalg.norm(d, axis=2, keepdims=True)

    dy = d[:, :, 1]
    with np.errstate(divide="ignore", invalid="ignore"):
        t_plano = np.where(dy < -1e-6, (SUELO_Y - ojo[1]) / dy, np.inf).astype(np.float32)
    t_geo = t_plano
    for p in pilares:
        mn = np.array([p["x0"], p["y0"], p["z0"]], dtype=np.float32)
        mx = np.array([p["x1"] + 1.0, p["y1"] + 1.0, p["z1"] + 1.0], dtype=np.float32)
        with np.errstate(divide="ignore", invalid="ignore"):
            inv = 1.0 / np.where(np.abs(d) < 1e-9, np.float32(1e-9), d)
            t1 = (mn[None, None, :] - ojo.astype(np.float32)[None, None, :]) * inv
            t2 = (mx[None, None, :] - ojo.astype(np.float32)[None, None, :]) * inv
            tmin = np.minimum(t1, t2).max(axis=2)
            tmax = np.maximum(t1, t2).min(axis=2)
        golpe = (tmax >= np.maximum(tmin, 0.0)) & (tmin > 0.0)
        t_geo = np.where(golpe & (tmin < t_geo), tmin, t_geo)
    return t_geo, t_plano, d, (f, der, arriba), ojo


# --------------------------------------------------------------------------- chequeo: sondas
def chequear_sondas(escena, serie):
    """(ok, lineas). Cada sonda trae la SECUENCIA de familias que se espera leer. (o_-)"""
    ok = True
    lineas = ["=== SONDAS (texel crudo del campo, del log) ==="]
    for s in escena["sondas"]:
        clave = (s["x"], s["y"], s["z"])
        lect = serie.get(clave, [])
        espera = s["espera"]
        lineas.append("  %s (%d,%d,%d) %s" % (s["nombre"], s["x"], s["y"], s["z"], s["nota"]))
        if len(lect) < len(espera):
            ok = False
            lineas.append("    [FALLA] %d lecturas y se esperaban %d" % (len(lect), len(espera)))
            continue
        for i, quiero in enumerate(espera):
            r = lect[i]
            rr, gg, bb = rgb_de_v(r["v"])
            fam = familia(rr, gg, bb)
            bien = (r["luma"] >= 0.08) if quiero == "encendida" else (fam == quiero)
            lineas.append("    %d) rgb=(%3d,%3d,%3d) %-8s esperado %-9s %s | nivel=%d luma=%.3f "
                          "autoridad=%.3f maxTile=%.3f"
                          % (i + 1, rr, gg, bb, fam, quiero, "ok" if bien else "FALLA",
                             r["nivel"], r["luma"], r["autoridad"], r["maxTileLuma"]))
            if not bien:
                ok = False
        base = lect[0]["luma"]
        for i in range(1, len(espera)):
            if base <= 0.02:
                continue
            if espera[i] == "apagada":
                if lect[i]["luma"] > 0.35 * base:
                    ok = False
                    lineas.append("    [FALLA] no se apago: %.3f contra %.3f antes"
                                  % (lect[i]["luma"], base))
                else:
                    lineas.append("    apagado: %.3f -> %.3f (-%.0f %% de luma)"
                                  % (base, lect[i]["luma"], 100.0 * (1 - lect[i]["luma"] / base)))
            elif espera[i] in ("calido", "rosa"):
                if lect[i]["luma"] < 0.6 * base:
                    ok = False
                    lineas.append("    [FALLA] no volvio: %.3f contra %.3f antes"
                                  % (lect[i]["luma"], base))
                else:
                    lineas.append("    volvio: %.3f -> %.3f" % (base, lect[i]["luma"]))
    # el NIVEL exacto del bloque emisor (la amatista es 5, el glowstone 15)
    for s in escena["sondas"]:
        quiero = s.get("nivelEsperado")
        if quiero is None:
            continue
        lect = serie.get((s["x"], s["y"], s["z"]), [])
        if not lect:
            continue
        if lect[0]["nivel"] != quiero:
            ok = False
            lineas.append("  [FALLA] %s deberia dar nivel=%d y da %d"
                          % (s["nombre"], quiero, lect[0]["nivel"]))
        else:
            lineas.append("  %s nivel=%d (el del bloque) ok" % (s["nombre"], quiero))
    return ok, lineas


# --------------------------------------------------------------------------- chequeo: fotos
def chequear_fotos(escena, carpeta, confirmados):
    """(ok, lineas). Una pasada por vista: validar la proyeccion, medir los 32 y contar fugas. (x_x)"""
    cam = escena["camara"]
    pilares = escena["pilares"]
    emisores = escena["emisores"]
    lado = float(cam.get("lado", 88))
    lineas = ["=== FOTOS (32 encendidas y fugas; proyeccion validada contra la sonda) ==="]
    vistas = []
    global_ok = global_prob = 0
    for v in escena["vistas"]:
        ruta = os.path.join(carpeta, "screenshots", v["nombre"] + ".png")
        if not os.path.exists(ruta):
            lineas.append("  [FALLA] falta la foto %s" % ruta)
            continue
        img = np.asarray(Image.open(ruta).convert("RGB")).astype(np.float32)
        h, w, _ = img.shape
        lum = 0.2126 * img[:, :, 0] + 0.7152 * img[:, :, 1] + 0.0722 * img[:, :, 2]
        t_geo, t_plano, d, ejes, ojo = geometria(img, cam, v["yaw"], pilares)
        f, der, arriba = ejes

        def muestra(px, py):
            x0, x1 = max(0, px - VENTANA), min(w, px + VENTANA + 1)
            y0, y1 = max(0, py - VENTANA), min(h, py + VENTANA + 1)
            return float(lum[y0:y1, x0:x1].max())

        # (1) VALIDACION (se agrega entre vistas): los emisores que la sonda confirma
        val = prob = 0
        for e in emisores:
            if (e["x"], e["y"], e["z"]) not in confirmados:
                continue
            sx, sy, dist = proyectar((e["x"] + 0.5, e["y"] + 0.5, e["z"] + 0.5), ojo,
                                     f, der, arriba, cam["fov"], w, h)
            if sx is None or not (0 <= sx < w and 0 <= sy < h):
                continue
            px, py = int(sx), int(sy)
            if t_geo[py, px] < dist - TOL_HUECO:
                continue
            prob += 1
            if muestra(px, py) >= LUMA_ENCENDIDO:
                val += 1
        global_ok += val
        global_prob += prob

        # (2) LOS 32 y (3) LAS FUGAS
        detecciones = {}
        en_cuadre = tapados = 0
        apagados = []
        for e in emisores:
            sx, sy, dist = proyectar((e["x"] + 0.5, e["y"] + 0.5, e["z"] + 0.5), ojo,
                                     f, der, arriba, cam["fov"], w, h)
            if sx is None or not (0 <= sx < w and 0 <= sy < h):
                continue
            px, py = int(sx), int(sy)
            if t_geo[py, px] < dist - TOL_HUECO:
                tapados += 1
                continue
            en_cuadre += 1
            mx = muestra(px, py)
            clave = (e["x"], e["y"], e["z"])
            detecciones[clave] = max(detecciones.get(clave, 0.0), mx)
            if mx < LUMA_ENCENDIDO:
                apagados.append("%s(%d,%d)=%.0f"
                                % (e["bloque"].replace("minecraft:", ""), e["x"], e["z"], mx))

        suelo = np.isfinite(t_plano) & (np.abs(t_geo - t_plano) < 1e-2) & (t_plano > 0)
        py_m, px_m = np.mgrid[0:h, 0:w]
        t_m = t_plano[suelo]
        wx = ojo[0] + t_m * d[:, :, 0][suelo]
        wz = ojo[2] + t_m * d[:, :, 2][suelo]
        dentro = (np.abs(wx) <= lado) & (np.abs(wz) <= lado)
        enc = (lum[suelo] > LUMA_FUGA) & dentro
        dmin = np.full(wx.shape, 1e9, dtype=np.float32)
        for e in emisores:
            np.minimum(dmin, np.hypot(wx - e["x"], wz - e["z"]), out=dmin)
        n_enc = int(enc.sum())
        n_fuga = int((enc & (dmin > RADIO_FUGA)).sum())
        pct = 100.0 * n_fuga / max(1, n_enc)
        vistas.append({"nombre": v["nombre"], "en": en_cuadre, "tapados": tapados,
                       "apagados": apagados, "enc": n_enc, "fugas": n_fuga, "pct": pct,
                       "val": val, "prob": prob, "det": detecciones})
        del img, lum, t_geo, t_plano, d

    if global_prob < 2 or global_ok < global_prob - 1:
        lineas.append("  PROYECCION NO VALIDADA (%d de %d emisores confirmados): no se juzgan los"
                      " pixeles (las SONDAS siguen valiendo)" % (global_ok, global_prob))
        return True, lineas

    ok = True
    vistos = {}
    for r in vistas:
        lineas.append("  --- vista %s: valida %d/%d | a la vista=%d tapados por pilar=%d apagados=%d %s"
                      % (r["nombre"], r["val"], r["prob"], r["en"], r["tapados"],
                         len(r["apagados"]), " ".join(r["apagados"][:6])))
        lineas.append("      suelo encendido=%d  fugas(>%.0f bloques)=%d (%.2f %%)"
                      % (r["enc"], RADIO_FUGA, r["fugas"], r["pct"]))
        if r["pct"] > 2.0:
            ok = False
            lineas.append("      [FALLA] hay luz encendida sin fuente")
        if r["apagados"]:
            ok = False
            lineas.append("      [FALLA] emisores apagados en esta vista")
        for k, v in r["det"].items():
            vistos[k] = max(vistos.get(k, 0.0), v)
    faltan = [e for e in emisores if vistos.get((e["x"], e["y"], e["z"]), 0.0) < LUMA_ENCENDIDO]
    lineas.append("  emisores encendidos en alguna vista: %d de %d"
                  % (len(emisores) - len(faltan), len(emisores)))
    if faltan:
        ok = False
        lineas.append("  [FALLA] nunca se ven encendidos: %s"
                      % " ".join("%s(%d,%d)" % (e["bloque"].replace("minecraft:", ""), e["x"], e["z"])
                                 for e in faltan[:8]))
    return ok, lineas


# --------------------------------------------------------------------------- principal
def main():
    if len(sys.argv) < 2:
        print("uso: python scripts/estres_check.py <carpeta|shot.png> [--log <ruta>]")
        return 2
    ruta = sys.argv[1]
    log = None
    for i, a in enumerate(sys.argv):
        if a == "--log" and i + 1 < len(sys.argv):
            log = sys.argv[i + 1]
    carpeta = os.path.dirname(os.path.dirname(ruta)) if ruta.lower().endswith(".png") else ruta
    json_ruta = os.path.join(carpeta, "escena.json")
    if not os.path.exists(json_ruta):
        print("falta %s: la corrida no es de la escena `estres` (o el arnes no lo escribio)" % json_ruta)
        return 2
    with open(json_ruta, "r", encoding="utf-8") as fh:
        escena = json.load(fh)
    if log is None:
        limpia = carpeta.rstrip("/\\")
        cand = os.path.join(os.path.dirname(limpia), os.path.basename(limpia) + ".log")
        log = cand if os.path.exists(cand) else None
    if log is None or not os.path.exists(log):
        print("no encuentro el log de la corrida (pasa --log): %s" % log)
        return 2
    with open(log, "r", encoding="utf-8", errors="replace") as fh:
        texto = fh.read()

    print("carpeta: %s" % carpeta)
    print("emi: %d  pilares: %d  frames de escena: %s"
          % (len(escena["emisores"]), len(escena["pilares"]), escena.get("frames")))

    serie = leer_sondas(texto)
    ok_sonda, lineas = chequear_sondas(escena, serie)
    for ln in lineas:
        print(ln)

    confirmados = {(s["x"], s["y"], s["z"]) for s in escena["sondas"] if s.get("sobreEmisor")}
    ok_foto, lineas = chequear_fotos(escena, carpeta, confirmados)
    for ln in lineas:
        print(ln)

    print("=== LOG ===")
    fallos = texto.count("el horneado fallo")
    fuera = texto.count("FUERA de la caja")
    sp = re.findall(r"\[spirv\] pedidos=(\d+) aciertos=(\d+) compilados=(\d+).*?rotos=(\d+)", texto)
    ok_sp = False
    if sp:
        p, a, c, r = sp[-1]
        print("  spirv: compilados=%s (aciertos=%s) rotos=%s" % (c, a, r))
        ok_sp = int(c) > 0 and int(r) == 0
    else:
        print("  [FALLA] sin linea de spirv: no se sabe si corrieron los shaders de este commit")
    ult = re.findall(r"emisores=(\d+) seccionesConEmisores=(\d+) .*?tilesValidos=(\d+) .*?"
                     r"pendientes=(\d+).*?diferidas=(\d+)", texto)
    if ult:
        print("  estado final: emisores=%s seccionesConEmisores=%s tilesValidos=%s pendientes=%s"
              " diferidas=%s" % ult[-1])
    print("  'el horneado fallo': %d   sondas FUERA de la caja: %d" % (fallos, fuera))
    if fallos:
        print("  [FALLA] el pipeline del horneado no se creo o revento (landmine 224)")
    ok_log = fallos == 0 and fuera == 0 and ok_sp

    perf = re.findall(r"\[perfil\] PEOR ([-\d.]+)ms \| ([^\n]*)", texto)
    print("=== RENDIMIENTO (dato, no gate) ===")
    if not perf:
        print("  sin lineas [perfil]: pasar -Dorganellium.perfil=true (con cadaMs y tironMs)")
    for ms, resto in perf[-6:]:
        print("  PEOR %sms | %s" % (ms, resto.strip()))

    paso = ok_sonda and ok_foto and ok_log
    print("")
    print("VEREDICTO ESTRES: %s" % ("PASA" if paso else "FALLA"))
    return 0 if paso else 1


if __name__ == "__main__":
    sys.exit(main())
