#version 450
#include "organellium_layout.glsl"

// [DELTA] (2026-11-14, noche): EL DIFUMINADO DEL COMPOSITO (la sombra suave que NO se filtra).
//
// QUE HACE: una pasada de caja 3x3x3 sobre las 256 tiles del campo, en DOS PASADAS separables
// (horizontal y vertical). Lo que se difumina es el COMPOSITO (B) = el campo horneado + la luz
// dinamica, o sea exactamente lo que lee el vertex del terreno.
//
// POR QUE ESTA ES LA VIA (y no las dos que se retiraron, ver landmine 113):
//   - La cobertura analitica hacia SEMITRANSPARENTE al oclusor => la luz se filtraba por los muros.
//   - Los taps de 1 bloque no llegaban a desviarse en el oclusor => no ablandaban nada.
//   Un BLUR es un filtro: la intensidad del interior de la sombra NO cambia (sigue a 0), solo se
//   reparte el BORDE. Es imposible que "se filtre" mas alla del radio del kernel (1 muestra = 1
//   bloque), y ablanda a la vez el borde de la SOMBRA y el del CHARCO de luz, que era el otro
//   "entrecortado" del reporte.
//
// POR QUE DOS PASADAS: una caja 3x3x3 completa serian 27 lecturas por texel. Separada en ejes son
// 3 + 3 = 6 (y la de Z no hace falta: la tercera dimension del atlas esta DENTRO del tile, en las
// filas, asi que la pasada "vertical" cubre lz).
//
// EL LAYOUT DEL ATLAS MANDA (aqui esta el detalle que hay que hacer bien): un tile es
// TILE_W x TILE_H = 256 x 16, y las muestras se empaquetan como (ly*LATTICE + lx, lz). O sea que
// avanzar UN texel en X en el borde de una fila (lx = 15 -> 0, ly+1) cae en una muestra que esta a
// 16 bloques en X y 1 en Y: NO es un vecino. Por eso los dos vecinos se recortan al rango
// [0, LATTICE-1] de SU fila (y en Y al [0, TILE_H-1] del tile). Sin ese recorte, el blur sangraria
// 16 bloques y se veria como una barra de luz cruzando el mundo (landmine 111 de nuevo: la rejilla
// con dos consumidores).
//
// EL ALFA NO SE TOCA: el `.a` es la COBERTURA del near tier (una marca 0/255 que decide quien manda,
// el near o el far). Difuminarla la volveria fraccionaria y el composito empezaria a mezclar capas
// en el borde. Se copia la del centro, sin filtrar. (o_O)

layout (local_size_x = 64) in;

// La fuente y el destino. En la pasada 1 (B -> T) y en la 2 (T -> B): el mismo par de imagenes,
// alternando (por eso el push constant dice el eje, no la direccion).
layout (binding = 0, rgba8ui) uniform readonly uimage2D srcField;
layout (binding = 1, rgba8ui) uniform writeonly uimage2D dstField;

layout (push_constant) uniform BlurPush {
    uint axis;            // 0 = horizontal (lx dentro de la fila), 1 = vertical (lz dentro del tile)
    uint primerasFilas;   // cuantas filas del atlas son CAMPO (las de abajo son la ESCALERA: no se tocan)
    uint base;            // [DELTA] MEMORIA (2026-12-10): primer tile de esta OLA en la lista (o_-)
} pc;

// [DELTA] LUMINA PERF (2026-12-02): **LA MASCARA SALE DEL PUSH CONSTANT Y VIVE EN UN BUFFER.**
//
// POR QUE (medido en el codigo, y es un fallo latente que ya estaba aqui): la mascara son
// ceil(SLOTS/32) = 250 uints (1.000 B) y viajaba en el push junto a los dos parametros, o sea 1.008 B
// por comando. El minimo que la API obliga a soportar son 128 B (en escritorio casi todas dan 256) y
// el codigo NO comprobaba el limite en ningun sitio: en una tarjeta que no lo acepte, el pipeline no
// se crea y el campo se queda muerto. Y habia un desajuste peor: ESTE shader declaraba `mask[32]`
// (128 B) mientras Java empujaba 250 uints, asi que leia fuera de su propio array declarado (el
// indice llega a 249). Aqui no reventaba; en otro driver no esta medido.
//
// Y es el PRERREQUISITO de la caja configurable: la mascara crece con la caja (24^3 => 1.728 B,
// 32^3 => 4.096 B), asi que ninguna caja mayor que la de hoy cabe en el push. Un buffer no tiene ese
// techo y su tamano lo deriva Java de SLOTS. (^_^)
// [DELTA] LUMINA PERF (2026-12-02): **LA LISTA DE TILES SUCIOS, NO LA MASCARA DE BITS.**
//
// QUE CAMBIA: era `uint sucios[]` (un bit por tile) y el despacho recorria el atlas ENTERO
// (64 x 8.000 = 512.000 grupos por pasada, dos pasadas por frame) para acabar trabajando en los
// tiles que el splat habia tocado: en regimen, OCHO. Ahora la CPU escribe la lista compacta y el
// despacho es (64, nTiles) = 512 grupos. El trabajo util es el mismo; el lanzamiento, 1.000 veces
// menor. Con la caja de 24 el atlas crece a 13.824 filas y la cuenta vieja era 1,77 millones.
//
// OJO: la lista la escribe `subirMascaraSucia` en el MISMO frame que el splat, y esta pasada corre
// despues en el mismo command buffer, asi que no puede estar desfasada. (o_-)
layout (std430, binding = 2) readonly buffer TilesSucios {
    uint tiles[];         // el slot del atlas de cada tile a difuminar, en orden
};

#include "organellium_atlas.glsl"
// [DELTA] F1 del rediseno del atlas (2026-12-16): LA MASCARA DE VALIDEZ. El blur escribe B y no
// la miraba: si un slot se suelta (su pagina vuelve a la cero COMPARTIDA), escribir su tile
// corromperia todos sus alias. Con este corte, un slot sin dato no se lee ni se escribe. (x_x)
#define ORG_MASK_BINDING 3
#include "organellium_mask.glsl"

void main() {
    // [DELTA] LUMINA PERF (2026-12-02): **EL TILE SALE DE LA LISTA, NO DE LA COORDENADA.**
    //
    // El trabajo por invocacion es EXACTAMENTE el de antes (un texel, el kernel de siempre): lo unico
    // que cambia es como se llega a el. `gl_WorkGroupID.y` es el indice en la lista y
    // `gl_WorkGroupID.x` es el trozo de 64 pixeles dentro del tile (TILE_W / ancho de grupo trozos
    // por fila, TILE_H filas).
    uint slot = tiles[pc.base + gl_WorkGroupID.y];
    // [DELTA] F1: sin dato valido no se toca el tile (puede estar atado a la pagina cero compartida).
    if (!tileValido(int(slot))) {
        return;
    }
    int tileX = orgTileX(int(slot), TILES_PER_ROW);
    int tileY = orgTileY(int(slot), TILES_PER_ROW);
    int porFila = TILE_W / int(gl_WorkGroupSize.x);
    uint trozo = gl_WorkGroupID.x;
    ivec2 p = ivec2(tileX * TILE_W + int(trozo % uint(porFila)) * int(gl_WorkGroupSize.x)
                            + int(gl_LocalInvocationID.x),
                    tileY * TILE_H + int(trozo / uint(porFila)));
    if (p.y >= int(pc.primerasFilas)) {
        return;                       // la escalera por profundidad no se difumina (es otra rejilla)
    }

    // El tile y la muestra dentro de el (el decode espejo del horneado).
    int remX = p.x - tileX * TILE_W;
    int remY = p.y - tileY * TILE_H;
    int lx = remX % LATTICE;
    int ly = remX / LATTICE;

    // [DELTA] MEMORIA (2026-12-10): LA COORDENADA EN EL TEMPORAL.
    //
    // El temporal ya no es el atlas (125 MiB): es una franja de BLUR_FRANJA_TILES tiles, uno detras
    // de otro EN EL ORDEN DE LA LISTA. La columna es la misma que en el tile (0..TILE_W) y la fila es
    // (indice en la ola) * TILE_H + fila dentro del tile. El kernel no cambia: se recorta dentro del
    // tile igual que antes; solo cambia DONDE se guarda. (o_-)
    ivec2 tp = ivec2(remX, int(gl_WorkGroupID.y) * TILE_H + remY);

    uvec4 centro = imageLoad(srcField, pc.axis == 0u ? p : tp);

    // [DELTA] (2026-11-15) EL BLUR ES B -> T -> B Y SOLO TOCA LO QUE RECOMPUSO EL SPLAT.
    // Si tocara un tile que no se recompuso, lo difuminaria SOBRE SU PROPIO resultado y el suavizado
    // se acumularia frame a frame (la luz se desparrama sola). Eso ahora lo garantiza la LISTA: el
    // despacho no llega a ningun tile que no este en ella. (o_-)

    ivec2 origen = pc.axis == 0u ? p : tp;
    ivec2 a = origen;
    ivec2 b = origen;
    // [DELTA] LUMINA (2026-11-30): el SEGUNDO anillo del kernel (+-2). Ver el comentario de `radio2`.
    ivec2 a2 = origen;
    ivec2 b2 = origen;
    // [DELTA] (2026-11-15) CONTACT HARDENING POR ENERGIA: EL RADIO DEPENDE DE LO QUE HAY AQUI.
    //
    // QUE HACE: con radio fijo (1 muestra = 1 bloque) la sombra se ablandaba IGUAL al lado de la
    // antorcha que a 12 bloques de ella, y eso es lo que hace que todo se vea "de plastico". Ahora el
    // radio va de 1 (muestra BRILLANTE: pegada a la luz, el borde queda nitido) a 3 (muestra casi
    // apagada: penumbra ancha). El efecto que busca el jugador es ese: el borde de la sombra se
    // ENDURECE al contacto con la fuente y se abre con la distancia.
    //
    // QUE NO ES (declarado): no es PCSS. El PCSS de verdad escala la penumbra con la distancia al
    // OCLUSOR, y ese dato no existe aqui: la marcha vive dentro de `orgTransmitencia255`, un include
    // COMPARTIDO con el espejo de CPU (`VoxelOcclusion`), asi que exponerla obliga a tocar los dos
    // lados a la vez o `[FieldProbe]` empieza a reportar desajustes que no son de transporte. Este es
    // el camino barato y monotono: energia baja => penumbra ancha. (o_-)
    //
    // NOTA DE ORDEN: `centro` ya esta leido arriba y es el MISMO texel que se va a componer, asi que
    // el radio no cuesta ni una lectura.
    // [DELTA] (2026-11-17, noche 5) **RADIO FIJO 1: FUERA EL "CONTACT HARDENING" POR BANDAS.**
    //
    // Aqui el radio del kernel SALTABA por bandas de energia (1 si >= 200, 2 si >= 96, 3 si no) y con
    // radio 2 o 3 los taps caian en +-2 o +-3, o sea que el kernel **se saltaba las muestras contiguas**
    // (no era un kernel continuo: era "el promedio de un punto a 3 bloques en cada direccion"). Eso deja
    // dientes y moteado en la penumbra -el "es muy caotico, en los bordes tiene mas intensidad de forma
    // desorganizada" del General- y ademas el radio cambiaba a saltos, que se ve como anillos.
    //
    // Ahora: radio 1 CONTIGUO (taps en +-1, todos los vecinos inmediatos) y los mismos pesos 4/1/1. La
    // penumbra queda de 1 bloque por muestra, que con 1 muestra/bloque y la interpolacion del vertex es
    // lo mas suave que se puede pedir sin inventar datos. (x_x)
    int radio = 1;

    // [DELTA] LUMINA (2026-11-30): **RADIO 2, KERNEL CONTIGUO 1/4/6/4/1, PEDIDO DEL GENERAL.**
    //
    // "necesitan mucha mas difuminacion de los bordes, practicamente puedes contar los bloques sobre
    // los que iluminan". MEDIDO en la foto `lagK-plan8-fabrica` (planicie con gain=4, la config del
    // juego): el perfil radial de un pozo cae 242 -> 78 en r=7 y **42 en r=8**, o sea 35 de luma en UN
    // bloque. Con radio 1 la rampa del borde son 2 bloques y a 1 muestra/bloque el escalon se cuenta.
    //
    // Ahora los taps son CONTIGUOS (+-2) con los pesos binomiales 1/4/6/4/1 (suma 16). Contiguos y no
    // "el de +-2 a secas": saltarse el vecino inmediato deja DIENTES en la penumbra -medido el
    // 2026-11-17, "es muy caotico, en los bordes tiene mas intensidad de forma desorganizada"- y
    // ademas el radio cambiaba a saltos, que se ve como anillos. Con las dos pasadas la rampa del
    // borde pasa de 2 a 4 bloques.
    //
    // SIGUE SIENDO MONOTONO (`max` con el centro): el kernel solo puede SUBIR un texel, nunca bajarlo
    // (el -56 % del pico era el reporte del 19-11) y el interior de la sombra sigue a 0. Coste: 5
    // lecturas por pasada en vez de 3, y SOLO en los tiles de la mascara (el early-out va antes). (x_x)
    int radio2 = 2;

    if (pc.axis == 0u) {
        // HORIZONTAL: los vecinos son lx +- radio DENTRO DE LA MISMA FILA (ly fijo).
        int l0 = max(lx - radio, 0);
        int l1 = min(lx + radio, LATTICE - 1);
        a.x = tileX * TILE_W + ly * LATTICE + l0;
        b.x = tileX * TILE_W + ly * LATTICE + l1;
        a2.x = tileX * TILE_W + ly * LATTICE + max(lx - radio2, 0);
        b2.x = tileX * TILE_W + ly * LATTICE + min(lx + radio2, LATTICE - 1);
    } else {
        // VERTICAL: los vecinos son lz +- radio DENTRO DEL MISMO TILE (en el TEMPORAL: (o_-)
        // fila = indice de la ola * TILE_H + lz).
        int l0 = max(remY - radio, 0);
        int l1 = min(remY + radio, TILE_H - 1);
        a.y = int(gl_WorkGroupID.y) * TILE_H + l0;
        b.y = int(gl_WorkGroupID.y) * TILE_H + l1;
        a2.y = int(gl_WorkGroupID.y) * TILE_H + max(remY - radio2, 0);
        b2.y = int(gl_WorkGroupID.y) * TILE_H + min(remY + radio2, TILE_H - 1);
    }

    uvec4 va = imageLoad(srcField, a);
    uvec4 vb = imageLoad(srcField, b);
    // [DELTA] LUMINA (2026-11-30): el anillo exterior del kernel (peso 1 de 16 cada uno).
    uvec4 va2 = imageLoad(srcField, a2);
    uvec4 vb2 = imageLoad(srcField, b2);
    // [DELTA] (2026-11-14) PESOS 4/1/1, NO UNA MEDIA PLANA. MEDIDO: con (1/3,1/3,1/3) el pico de una luz
    // COMPACTA (la antorcha en la mano, alcance de 4-6 bloques) perdia un tercio => "la luz se ve mucho
    // menos potente" (reportado). Con 4/1/1 el centro se queda con dos tercios y el borde se sigue
    // ablandando (que es lo unico que se busca). Division entera: el campo es de bytes.
    //
    // [DELTA] (2026-11-19, T4-b) **EL DIFUMINADO NO PUEDE RESTAR AL PICO: `max(centro, difuminado)`.**
    //
    // El defecto que quedaba del reporte -"cerca del bloque antes iluminaba bastante mas; ahora es mas
    // uniforme"- era la ARITMETICA del kernel, no la curva del horneado: 4/1/1 deja el centro en 4/6 =
    // 0,667 por pasada y el difuminado son DOS pasadas, asi que un pico aislado (una muestra brillante
    // con las vecinas casi apagadas -el centro del charco de una antorcha, la superficie de un charco de
    // lava-) llega al vertex con 0,444 de su valor: **-56 %**, y la caida se reparte en 2 bloques, que es
    // exactamente "mas uniforme". El kernel no puede devolver el pico porque promedia; lo que SI puede es
    // no restarlo. `max` por canal conserva el valor del texel y deja que el difuminado solo ANADA en los
    // vecinos: el borde de la sombra se sigue ablandando (el vecino oscuro sube igual que antes) y el
    // interior de la sombra sigue a 0 (ahi no hay vecino brillante que sumar). Es monotono: el blur
    // unicamente puede subir un texel, nunca bajarlo, asi que no hay halo negativo. (⌒‿⌒)
    // [DELTA] LUMINA (2026-11-30): KERNEL 1/4/6/4/1 (suma 16) en vez de 0/1/4/1/0. El centro lleva 6/16
    // (antes 4/6 = 0,667; ahora 6/16 = 0,375 por pasada, pero el `max` de abajo conserva el pico) y el
    // reparto llega a DOS bloques de distancia con los pesos del binomio, que es lo que convierte el
    // escalon de 35 de luma en una rampa. Redondeo entero: el campo es de bytes.
    uint r = max(centro.r, (va2.r + 4u * va.r + 6u * centro.r + 4u * vb.r + vb2.r + 8u) / 16u);
    uint g = max(centro.g, (va2.g + 4u * va.g + 6u * centro.g + 4u * vb.g + vb2.g + 8u) / 16u);
    uint bch = max(centro.b, (va2.b + 4u * va.b + 6u * centro.b + 4u * vb.b + vb2.b + 8u) / 16u);
    // El ALFA (la cobertura) NO se filtra: se copia el del centro.
    imageStore(dstField, pc.axis == 0u ? tp : p, uvec4(r, g, bch, centro.a));
}