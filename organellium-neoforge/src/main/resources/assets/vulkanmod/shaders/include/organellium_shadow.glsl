// [DELTA] Organellium (2026-10-19): SOMBRA DE LA LUZ DINAMICA por pixel (la antorcha EN LA MANO y
// la luz de las entidades) -- DDA EXACTO (Amanatides-Woo) + PENUMBRA.
//
// POR QUE ESTE ARCHIVO (y no el codigo duplicado en cada .fsh): los DOS shaders del terreno
// (`terrain.fsh` y `terrain_fade.fsh`) TIENEN que hacer EXACTAMENTE la misma sombra. Si divergen,
// la luz se ve distinta segun el camino que se dibuja: es la landmine de "la feature implementada
// en el camino que NO se dibuja" (costo una corrida entera del General).
//
// OJO: este include USA `orgSolid`, que tiene que estar DEFINIDO ANTES (los dos .fsh lo definen
// justo arriba). GLSL no tiene forward declaration.
//
// EL PROBLEMA QUE RESUELVE (reportado por el General con captura): "circulos cortados", "sombras
// radiales duras", "todo parece proyectar sombras, sobre todo lo que esta a nivel del suelo, es como
// que proyecta una sombra hacia fuera muy pronunciada" y "un efecto grisaceo feo".
//
// LAS DOS CAUSAS (y las dos estan en el MISMO codigo que se cambia aca):
//   1. El paso FIJO de 1 bloque. Las muestras del rayo caen a 1 bloque de distancia entre si, asi que
//      un bloqueador puede sombrear un fragmento que esta un bloque MAS ALLA del rayo => la sombra se
//      EXPANDE hacia fuera y su arista cae en la REJILLA DE BLOQUES (los "circulos cortados"). Con el
//      DDA se visitan EXACTAMENTE las celdas que el rayo atraviesa => la arista es por pixel.
//   2. La sombra BINARIA ("ocluido => k = 0"). El borde de la sombra es un ESCALON: en la sombra la
//      fuente no aporta NADA y el pixel se queda con la luz del lightmap (que es NEUTRA => se lee
//      como una mancha GRIS) y el paso de "luz" a "sombra" es un radio duro. Con la PENUMBRA el aporte
//      se escala de forma CONTINUA => el borde es un GRADIENTE y la mancha gris se disuelve.
//
// EL MODELO (todo con constantes con nombre; no hay numeros magicos):
//   Para cada celda SOLIDA que el rayo atraviesa, la marcha mide:
//     d   = la distancia PERPENDICULAR del rayo al CENTRO de la celda.
//     sil = la distancia del CENTRO de la celda hasta su SILUETA en la direccion de ese desfase.
//   Para un cubo de media arista 0.5, `sil = 0.5 * (|ux| + |uy| + |uz|)` (0.5 en los ejes, 0.71 en la
//   diagonal de una cara, 0.87 en la esquina). Un rayo que cruza la celda SIEMPRE tiene d <= sil.
//   Y la sombra de esa celda es  1 - smoothstep(sil - PENUMBRA, sil, d): es TOTAL mientras el rayo
//   pasa por el interior y se ABRE en los ultimos PENUMBRA bloques antes de la silueta => el borde de
//   la sombra es un GRADIENTE que se cierra JUSTO en el borde del bloque.
//
// POR QUE LA SILUETA Y NO EL CENTRO (que era la primera version, y estaba MAL): con la distancia al
//   CENTRO, la sombra se abre en una banda que NO llega a la silueta => al borde del bloque el
//   escalon se queda (la sombra pasa de 18% a 0 de golpe) => el "radio duro" seguia. Con la SILUETA,
//   el gradiente se cierra exactamente en el borde. Se puede ver en el gate
//   `DynamicLightShadowDdaTest.theShadowEdgeIsAGradientNotAStep`.
//
// LO QUE ESTE MODELO NO PUEDE HACER (y es el precio de la penumbra): un rayo que atraviesa un bloque
//   por una ESQUINA queda con sombra parcial, porque la esquina ESTA en la silueta (ahi el borde de
//   la sombra es, por definicion, blando). Es el precio de que el borde sea un GRADIENTE: con la
//   sombra binaria esa esquina seria DURA y la luz se cortaria con un escalon (el "grisaceo" y el
//   "radio duro" reportados). La perilla (PENUMBRA) esta aqui, en UN solo lugar, para calibrarla
//   mirando la captura.
//
// LOS ESPEJOS EN LA CPU (NO se tocan: son OTRO camino, el horneado del campo):
//   `OrganelliumField.occluded` (Java) y `field_bake.csh` (compute) hacen el MISMO recorrido, en
//   ENTEROS (un acumulador por eje: cruzar celdas de bloque en bloque) y con la MISMA regla de la
//   ESQUINA (dos celdas rozadas solidas => la luz no pasa por la diagonal). Aca el DDA es EXACTO
//   (Amanatides-Woo) y en FLOAT: la unica diferencia intentional es que conserva la posicion
//   SUB-BLOQUE del rayo => por eso la arista de la sombra es por pixel y no por bloque.

// MARGEN de los extremos, en BLOQUES. Los extremos del rayo NO se muestrean: el fragmento y la fuente
// quedan a 1 bloque de distancia => un bloque solido no se sombrea a si mismo (el fragmento esta
// SOBRE un bloque solido: sin el margen, TODO el suelo estaria en sombra).
const float ORG_SHADOW_MARGIN = 1.0;
// El ANCHO de la PENUMBRA (en bloques): la sombra pasa de total a cero a lo largo de esta banda
// medida HACIA ATRAS desde la silueta del bloque. 0.15 => a 5 bloques de distancia son ~15 px de
// gradiente en pantalla (visible) y una pared deja pasar luz solo en su ultimo 15% (la penumbra).
const float ORG_SHADOW_PENUMBRA = 0.15;
// Tope de celdas por rayo de sombra. El DDA visita hasta 1.73 celdas por bloque de recorrido (la
// diagonal) => sin tope, un rayo de 50 bloques visita 86 celdas x 8 fuentes = 688 texelFetch por
// fragmento. El tope corta lo que la luz ya no distingue (con radio 32 el aporte es (1-d/radio)^4 =>
// a la mitad del radio vale 0.06).
const int ORG_SHADOW_MAX_CELLS = 96;
// EPSILON de EMPATE (relativo): dos bordes de celda a menos de esto son "el MISMO instante" => la
// recta pasa por una ARISTA (o por un PUNTO). Es el equivalente en float del "el walk avanza dos
// ejes en el MISMO paso" del espejo de CPU. Relativo porque el error de coma flotante de `tMax` crece
// con la distancia recorrida.
const float ORG_SHADOW_TIE_EPS = 1.0e-5;

// La sombra de UNA celda solida: 1 = sombra total, 0 = sin sombra.
//   `rayDir` tiene que venir NORMALIZADO y `rayLen` es la longitud del segmento del rayo.
float orgShadowCellBlock(vec3 rayOrigin, vec3 rayDir, float rayLen, vec3 cellCenter) {
    vec3 v = cellCenter - rayOrigin;
    float t = clamp(dot(v, rayDir), 0.0, rayLen);
    vec3 perp = cellCenter - (rayOrigin + rayDir * t);
    float d = length(perp);
    if (d < 1.0e-4) {
        return 1.0;                       // el rayo pasa por el centro del bloque
    }
    // La SILUETA: la distancia del centro del cubo hasta su borde en la direccion del desfase.
    // El soporte de un cubo de media arista 0.5 en la direccion u es 0.5 * (|ux|+|uy|+|uz|).
    vec3 u = perp / d;
    float sil = 0.5 * (abs(u.x) + abs(u.y) + abs(u.z));
    // El borde de la sombra se ABRE en los ultimos PENUMBRA bloques antes de la silueta.
    return 1.0 - smoothstep(sil - ORG_SHADOW_PENUMBRA, sil, d);
}

// La SOMBRA de la fuente `to` sobre el fragmento `from`.
//   .x = la sombra (0 = sin sombra, 1 = sombra total)
//   .y = la longitud TOTAL del rayo (fragmento -> fuente), en bloques
vec2 orgShadowTrace(vec3 from, vec3 to) {
    vec3 delta = to - from;
    float len = length(delta);
    if (len <= 2.0 * ORG_SHADOW_MARGIN) {
        return vec2(0.0, len);          // demasiado cerca: no hay nada que se interponga
    }
    vec3 dir = delta / len;

    // EL SEGMENTO QUE SE RECORRE: 1 bloque desde cada extremo (los extremos NO se muestrean => un
    // bloque solido no se sombrea a si mismo). Es el MISMO criterio que el paso fijo de antes.
    vec3 p0 = from + dir * ORG_SHADOW_MARGIN;
    float segLen = len - 2.0 * ORG_SHADOW_MARGIN;

    // EL DDA (Amanatides-Woo): la celda actual y el borde de celda mas proximo por eje.
    vec3 cell = floor(p0);
    vec3 sgn = sign(dir);
    vec3 tDelta = vec3(1.0e30);       // un eje sin movimiento no se avanza nunca
    vec3 tMax = vec3(1.0e30);
    if (abs(dir.x) > 1.0e-8) {
        tDelta.x = 1.0 / abs(dir.x);
        tMax.x = ((cell.x + (sgn.x > 0.0 ? 1.0 : 0.0)) - p0.x) / dir.x;
    }
    if (abs(dir.y) > 1.0e-8) {
        tDelta.y = 1.0 / abs(dir.y);
        tMax.y = ((cell.y + (sgn.y > 0.0 ? 1.0 : 0.0)) - p0.y) / dir.y;
    }
    if (abs(dir.z) > 1.0e-8) {
        tDelta.z = 1.0 / abs(dir.z);
        tMax.z = ((cell.z + (sgn.z > 0.0 ? 1.0 : 0.0)) - p0.z) / dir.z;
    }

    float blocked = 0.0;
    float tCur = 0.0;
    for (int i = 0; i < ORG_SHADOW_MAX_CELLS; i++) {
        float tEdge = min(tMax.x, min(tMax.y, tMax.z));    // el borde real mas proximo
        float tNext = min(tEdge, segLen);
        if (tCur >= segLen) {
            break;
        }
        // Una celda que se cruza en el instante justo (el rayo va POR SU BORDE) no se cuenta: no entra
        // al bloque. Sin esta regla, un rayo pegado a una cara sombrearia media pared.
        if (tNext > tCur && orgSolid(cell)) {
            float b = orgShadowCellBlock(from, dir, len, cell + 0.5);
            if (b > blocked) {
                blocked = b;
                if (blocked >= 1.0) {
                    break;              // sombra total: seguir no cambia nada
                }
            }
        }
        if (tNext >= segLen) {
            break;
        }
        // LA ESQUINA (ESPEJO DE CPU): si DOS bordes caen en el MISMO instante, la recta pasa por una
        // ARISTA y hay celdas que SOLO roza. Si DOS de las rozadas estan solidas, la luz NO pasa (la
        // regla de vanilla para la diagonal): si no, la luz se cuela por la esquina de dos paredes y
        // el bloque de al otro lado queda iluminado (el reporte del General: "no produce sombra
        // incluso si la encierro en bloques"). Es la MISMA regla que `OrganelliumField.occluded`
        // (Java) y que `field_bake.csh` (el horneado): los tres caminos tienen que coincidir.
        bool tieX = (tMax.x - tEdge) <= ORG_SHADOW_TIE_EPS * max(1.0, tEdge);
        bool tieY = (tMax.y - tEdge) <= ORG_SHADOW_TIE_EPS * max(1.0, tEdge);
        bool tieZ = (tMax.z - tEdge) <= ORG_SHADOW_TIE_EPS * max(1.0, tEdge);
        if ((tieX ? 1 : 0) + (tieY ? 1 : 0) + (tieZ ? 1 : 0) >= 2) {
            bool gx = false;
            bool gy = false;
            bool gz = false;
            if (tieX) {
                gx = orgSolid(cell + vec3(sgn.x, 0.0, 0.0));
            }
            if (tieY) {
                gy = orgSolid(cell + vec3(0.0, sgn.y, 0.0));
            }
            if (tieZ) {
                gz = orgSolid(cell + vec3(0.0, 0.0, sgn.z));
            }
            if ((gx && gy) || (gx && gz) || (gy && gz)) {
                return vec2(1.0, len);  // la luz no se cuela por la esquina
            }
        }
        // Se avanza UN eje: el del borde mas proximo (Amanatides-Woo).
        if (tMax.x <= tMax.y && tMax.x <= tMax.z) {
            cell.x += sgn.x;
            tMax.x += tDelta.x;
        } else if (tMax.y <= tMax.z) {
            cell.y += sgn.y;
            tMax.y += tDelta.y;
        } else {
            cell.z += sgn.z;
            tMax.z += tDelta.z;
        }
        tCur = tNext;
    }
    return vec2(blocked, len);
}

// La visibilidad de la fuente `to` sobre el fragmento `from`: 1.0 = sin sombra, 0.0 = sombra total.
float orgShadowVisibility(vec3 from, vec3 to) {
    return 1.0 - orgShadowTrace(from, to).x;
}
