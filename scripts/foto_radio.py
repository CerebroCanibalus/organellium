"""Perfil RADIAL de una foto: la forma de un charco de luz, en numeros.

Uso:
  python scripts/foto_radio.py <foto.png> --centro cx cy --radios r1 r2 r3 [--puntos 12]

POR QUE EXISTE (reporte del General, 20-11): *"el lago de lava deja un cuadro de oscuridad raro y un
campo de irradiancia cuadrado feo; si es intencional la irradiancia, debe ser esferico como la luz"*.
Un cuadro y un circulo se distinguen con un numero, no con el ojo: se muestrean N puntos sobre un
circulo de radio fijo alrededor de la fuente y se publica max/min de la luma. Un charco circular da
~1,0-1,1 (lo que varia es el SUELO, no la luz); un cuadrado da 2-3 y el lado del escalon se queda a
menos de la mitad del otro.

QUE PUBLICA: por cada radio, min / mediana / max de la luma Rec.709 y el cociente max/min. Tambien
la direccion del minimo, que es la que dice hacia donde se cae la luz.

OJO: el radio es en PIXELES de la foto, no en bloques: la relacion depende de la camara. Se elige
midiendo el tamano aparente de la fuente en la imagen.

ASCII puro. (o_-)
"""
import argparse
import math

import numpy as np
from PIL import Image


def luma(rgb):
    return 0.2126 * rgb[..., 0] + 0.7152 * rgb[..., 1] + 0.0722 * rgb[..., 2]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("foto")
    ap.add_argument("--centro", nargs=2, type=float, required=True)
    ap.add_argument("--radios", nargs="+", type=float, required=True)
    ap.add_argument("--puntos", type=int, default=12)
    args = ap.parse_args()

    img = np.asarray(Image.open(args.foto).convert("RGB"), dtype=np.float64) / 255.0
    lum = luma(img)
    alto, ancho = lum.shape
    cx, cy = args.centro

    for r in args.radios:
        vals = []
        for i in range(args.puntos):
            ang = 2.0 * math.pi * i / args.puntos
            x = int(round(cx + r * math.cos(ang)))
            y = int(round(cy + r * math.sin(ang)))
            # una ventana de 5x5 por punto: el ruido de la textura no puede decidir el perfil
            x0 = max(0, min(ancho - 5, x - 2))
            y0 = max(0, min(alto - 5, y - 2))
            vals.append((float(np.median(lum[y0:y0 + 5, x0:x0 + 5])), i))
        nums = [v for v, _ in vals]
        imin = min(range(len(vals)), key=lambda k: vals[k][0])
        imax = max(range(len(vals)), key=lambda k: vals[k][0])
        cociente = (nums[imax] / nums[imin]) if nums[imin] > 1e-6 else float("inf")
        ang_min = 360.0 * imin / args.puntos
        ang_max = 360.0 * imax / args.puntos
        print("r=%4d px  min=%.4f (%.0f grados)  mediana=%.4f  max=%.4f (%.0f grados)  max/min=%.3f"
              % (r, nums[imin], ang_min, float(np.median(nums)), nums[imax], ang_max, cociente))


if __name__ == "__main__":
    main()
