# tinte_ab.py - EL A/B DEL TINTE DEL CRISTAL (G15), en un solo comando.
#
# QUE MIDE: dos capturas de LA MISMA escena (una con el tinte encendido y otra apagado) y devuelve,
# por imagen, la luma, el croma y la DOMINANCIA de cada canal: `R - (G + B)/2`, `B - (R + G)/2`. La
# dominancia es lo que distingue "mas oscuro" de "de otro color": una version simplemente mas oscura
# deja las dos iguales. Y se dan las DOS porque el color del cristal se elige para que se vea: el azul
# sobre una antorcha ambar (la idea del General) sube la dominancia AZUL; el rojo sobre ambar no cambia
# casi nada y ese A/B no mide el tinte, mide si el tinte es naranja sobre naranja.
#
# POR QUE NO BASTA EL CROMA: el croma mide saturacion, y un ambar tambien es saturado.
#
# USO:
#   python scripts/tinte_ab.py <png-on> <png-bg-off> [--region x0,y0,x1,y1] [--mapa out.png]
#
# ASCII puro. (o_-)
import sys

import numpy as np
from PIL import Image


def leer(ruta, region=None):
    a = np.asarray(Image.open(ruta).convert('RGB'), dtype=np.float32) / 255.0
    if region is not None:
        # [DELTA] (2026-11-19) las esquinas se ORDENAN: pasar (x0,y0,x1,y1) con la Y invertida daba
        # un recorte VACIO y el script imprimia `nan` como si fuera una medida. Un instrumento que
        # devuelve nan cuando la region esta al reves es peor que uno que se queja. (o_-)
        x0, y0, x1, y1 = region
        x0, x1 = min(x0, x1), max(x0, x1)
        y0, y1 = min(y0, y1), max(y0, y1)
        a = a[y0:y1, x0:x1]
    return a


def mapa(on, off, salida, escala=8.0, celda=16):
    # [DELTA] (2026-11-19) **DONDE cae el cambio, no solo cuanto.** Dos corridas de la misma escena se
    # parecen tanto que un numero global esconde el sitio: si el tinte solo mueve la pared de cristal y
    # el suelo no se entera, el veredicto tiene que decirlo. Se promedia la diferencia absoluta por
    # celdas de 16x16 px, se amplifica por `escala` y se pinta en escala de grises. (o_-)
    d = np.abs(on - off).mean(axis=2)
    h, w = d.shape
    filas = h // celda
    cols = w // celda
    if filas == 0 or cols == 0:
        raise SystemExit('la imagen es mas pequena que la celda del mapa')
    d = d[:filas * celda, :cols * celda].reshape(filas, celda, cols, celda).mean(axis=(1, 3))
    img = np.clip(d * 255.0 * escala, 0, 255).astype(np.uint8)
    img = np.repeat(np.repeat(img, celda, axis=0), celda, axis=1)
    Image.fromarray(img, mode='L').save(salida)
    return float(d.max())


def medidas(a):
    if a.size == 0:
        raise SystemExit('la region no tiene pixeles: revisa las coordenadas')
    luma = 0.299 * a[:, :, 0] + 0.587 * a[:, :, 1] + 0.114 * a[:, :, 2]
    mx = a.max(axis=2)
    mn = a.min(axis=2)
    croma = np.where(mx > 1e-6, (mx - mn) / np.maximum(mx, 1e-6), 0.0)
    rojo = a[:, :, 0] - 0.5 * (a[:, :, 1] + a[:, :, 2])
    azul = a[:, :, 2] - 0.5 * (a[:, :, 0] + a[:, :, 1])
    return float(luma.mean()), float(croma.mean()), float(rojo.mean()), float(azul.mean())


def main():
    if len(sys.argv) < 3:
        print(__doc__ or 'uso: tinte_ab.py <on.png> <off.png> [--region x0,y0,x1,y1]')
        return 2
    region = None
    if '--region' in sys.argv:
        i = sys.argv.index('--region')
        region = tuple(int(v) for v in sys.argv[i + 1].split(','))
    mapa_out = None
    if '--mapa' in sys.argv:
        j = sys.argv.index('--mapa')
        mapa_out = sys.argv[j + 1]
    on_full = leer(sys.argv[1], None)
    off_full = leer(sys.argv[2], None)
    on = leer(sys.argv[1], region)
    off = leer(sys.argv[2], region)
    if on.shape != off.shape:
        print('las dos imagenes no miden lo mismo: %s vs %s' % (on.shape, off.shape))
        return 1
    lon, con, ron, aon = medidas(on)
    loff, coff, roff, aoff = medidas(off)
    print('region: %s' % ('completa' if region is None else str(region)))
    if mapa_out:
        peor = mapa(on_full, off_full, mapa_out)
        print('mapa: %s (diferencia maxima por celda de 16 px: %.4f)' % (mapa_out, peor))
    print('%-22s %8s %8s %10s %10s' % ('imagen', 'luma', 'croma', 'rojo', 'azul'))
    print('%-22s %8.5f %8.4f %10.5f %10.5f' % ('tinte ON', lon, con, ron, aon))
    print('%-22s %8.5f %8.4f %10.5f %10.5f' % ('tinte OFF', loff, coff, roff, aoff))
    dl = (lon - loff) / max(loff, 1e-6) * 100.0
    print('vs OFF: luma %+.2f %%  croma %+.4f  rojo %+.5f  azul %+.5f'
          % (dl, con - coff, ron - roff, aon - aoff))
    # El veredicto NO supone el color del cristal: se pregunta que canal se movio mas, y en que
    # direccion. Un cristal rojo sube el rojo; uno azul sube el azul; y un cambio de luma sin color
    # (el cristal solo atenuando) no mueve ninguna de las dos.
    if abs(aon - aoff) > abs(ron - roff) and aon > aoff:
        print('VEREDICTO: el cristal TINE hacia el AZUL (la luz que lo cruza pierde ambar)')
    elif ron > roff and abs(ron - roff) >= abs(aon - aoff):
        print('VEREDICTO: el cristal TINE hacia el ROJO')
    elif lon < loff * 0.98 and abs(aon - aoff) < 0.004 and abs(ron - roff) < 0.004:
        print('VEREDICTO: el cristal solo ATENUA (mas oscuro y del MISMO color): el tinte NO se aplica')
    else:
        print('VEREDICTO: sin efecto claro: revisar la escena (una segunda fuente lo tapa) o el flag')
    return 0


if __name__ == '__main__':
    sys.exit(main())
