# [DELTA] LUMINA PERF (2026-12-03): LA PUERTA VISUAL DE LA LUZ DE BLOQUE.
#
# QUE MIDE, SOBRE LA ESCENA `caida` (sala sellada de 43x43, noche, UNA antorcha en el centro,
# camara a 8 bloques mirando a la antorcha):
#   cerca = el charco de la antorcha (centro del suelo)  -> tiene que haber LUZ y COLOR
#   lejos = el fondo (pared/techo a ~30 bloques)         -> tiene que ser OSCURO
#
# POR QUE ASI Y NO A OJO: el 03-12 el reporte fue "la luz de bloque perdio color y no emite nada" y
# no habia NI UN numero que lo contestara. Un charco que se apaga o una rejilla vieja que inunda la
# sala se ven igual de "raro"; esto los separa y ademas canta cuando el cambio es del render y no de
# la luz.
#
# UMBRALES (medidos el 03-12 en el build sano: cerca 72.7 / +59.6, lejos 28.9 / +26.3):
#   cerca: luma >= 55 y R-B >= 20   (hay luz y es calida)
#   lejos: luma <= 45 y R-B <= 38   (se apaga; si el fondo brilla, la sala se inundo)
import sys
from PIL import Image

CERCA = (860, 380, 200, 200)
LEJOS = (860, 60, 200, 120)

def medir(im, caja):
    r = im.crop((caja[0], caja[1], caja[0] + caja[2], caja[1] + caja[3]))
    px = list(r.getdata())
    n = len(px)
    rr = sum(p[0] for p in px) / n
    gg = sum(p[1] for p in px) / n
    bb = sum(p[2] for p in px) / n
    luma = sum(0.2126 * p[0] + 0.7152 * p[1] + 0.0722 * p[2] for p in px) / n
    return rr, gg, bb, luma, rr - bb

im = Image.open(sys.argv[1]).convert('RGB')
r1, g1, b1, l1, rb1 = medir(im, CERCA)
r2, g2, b2, l2, rb2 = medir(im, LEJOS)
print('cerca: luma=%.1f  R-B=%+.1f  (R=%.0f G=%.0f B=%.0f)' % (l1, rb1, r1, g1, b1))
print('lejos: luma=%.1f  R-B=%+.1f  (R=%.0f G=%.0f B=%.0f)' % (l2, rb2, r2, g2, b2))

fallos = []
if l1 < 55:
    fallos.append('SIN LUZ: el charco de la antorcha esta a oscuras (luma %.1f < 55)' % l1)
if rb1 < 20:
    fallos.append('SIN COLOR: la luz del charco es gris (R-B %+.1f < 20)' % rb1)
if l2 > 45:
    fallos.append('INUNDACION: el fondo brilla (luma %.1f > 45) -- rejilla que no ocluye' % l2)
if rb2 > 38:
    fallos.append('INUNDACION DE COLOR: el fondo esta tenido (R-B %+.1f > 38)' % rb2)

if fallos:
    for f in fallos:
        print('FALLA: ' + f)
    sys.exit(1)
print('PASA: charco con luz y color, fondo a oscuras')
