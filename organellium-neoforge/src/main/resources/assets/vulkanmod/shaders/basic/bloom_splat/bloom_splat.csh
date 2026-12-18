#version 450

// [DELTA] S4-decies-octies (2026-11-22) **EL SPLAT: los emisores, proyectados a la pantalla.**
//
// POR QUE ESTE ES EL BLOOM "EN LAS LUCES": la fuente no es la IMAGEN (que difumina tambien las
// texturas y necesita un umbral ciego), son los EMISORES: su posicion exacta, su color, su nivel.
// El halo nace donde esta la fuente, asi que de dia no se enciende el cielo ni la nieve, y una
// antorcha detras de una pared no se inventa un resplandor sobre el muro visible... salvo por la
// oclusion, que TODAVIA NO SE PRUEBA aqui (se dice en la telemetria y en el commit). (^o^)
//
// ES UN GATHER, NO UN SCATTER: cada texel del buffer recorre la lista y suma. Un scatter con
// blending aditivo necesitaria atomics sobre float (`VK_EXT_shader_atomic_float`, que no esta
// garantizada), y ademas dos emisores vecinos se pisarian. El gather no necesita atomics: cada
// texel escribe el suyo. (o_-)
//
// LA PROYECCION: `mvp` es proyeccion x model-view (la camara esta en el ORIGEN de `rel`, que es
// como este motor pasa las posiciones al terreno). `rel` ya viene relativo a la camara desde la
// lista. La Y se puede VOLTEAR en caliente (`voltearY`): la convencion de clip-Y de este motor no
// se adivina, se mide con `forma=1` (disco duro) y una foto. (x_x)

layout (local_size_x = 8, local_size_y = 8) in;

// binding 0 = la lista compacta del pase anterior (ver bloom_list.csh).
layout (std430, binding = 0) readonly buffer ListData {
    uint lista[];
};

// binding 1 = el atlas del bloom. rgba16f: la suma de varios emisores puede pasar de 1 y el
// recorte a 1 aqui seria el mismo error que el `clampColor` del lightmap (landmine 130). (o_-)
layout (binding = 1, rgba16f) writeonly uniform image2D bloomDest;

// [DELTA] S5-V3 (2026-11-23) **LA PROFUNDIDAD DE LA ESCENA (la oclusion que faltaba).**
//
// Sin esto el halo se pintaba encima de lo que hubiera delante: con 3.153 emisores (lava/incendio)
// la foto del General salio llena de manchas sobre el pasto. `centro` es el UV de ESTE texel del
// atlas, y la profundidad es la del mundo a resolucion completa en el mismo espacio de pantalla.
layout (binding = 2) uniform sampler2D escenaDepth;

layout (push_constant) uniform SplatPush {
    mat4 mvp;               // 64 B, columna mayor (JOML)
    vec2 tam;               // resolucion del buffer del bloom
    float radio;            // radio base del halo, en BLOQUES del mundo (se proyecta)
    float radioNivel;       // bloques de radio por nivel de luz
    uint tope;              // emisores que se recorren como maximo
    uint forma;             // 0 = gaussiana, 1 = disco duro (PRUEBA de proyeccion),
                            // 2 = NUCLEO + FALDA (la forma de un bloom de lente)
    uint voltearY;          // 1 = invertir la Y de la proyeccion
    float projY;            // P[1][1] de la proyeccion (1/tan(fovY/2)): pasa bloques a texeles
    // [DELTA] S5-V3: x/y = P[2][2]/P[3][2] (depth -> bloques de vista), z = 1 si hay profundidad,
    // w reservado (el bloque tiene que seguir siendo multiplo de vec4). (o_-)
    vec4 prof;
} pc;

const uint ENTRADA = 8u;

void main() {
    ivec2 px = ivec2(gl_GlobalInvocationID.xy);
    ivec2 tam = ivec2(pc.tam);
    if (px.x >= tam.x || px.y >= tam.y) {
        return;
    }

    vec2 centro = (vec2(px) + 0.5) / pc.tam;
    vec3 acc = vec3(0.0);
    float mejor = 0.0;
    uint n = min(lista[0], pc.tope);
    vec3 diag = vec3(-1.0);

    // [DELTA] S5-V3f (2026-11-23) **EL INSTRUMENTO DE LA LISTA (`forma = 4`).**
    //
    // POR QUE EXISTE: con el bloom ENCENDIDO la foto salia IDENTICA a la del bloom apagado, pixel a
    // pixel, y no habia un solo error. Este modo pinta un color PLANO sobre toda la pantalla (el pase
    // aditivo lo suma) y separa los escalones con UNA corrida:
    //   AZUL    = la CENTINELA no llego => el dispatch de `bloom_list` NO corrio
    //   CIAN    = corrio y NINGUN slot tiene emisores (validez / registro vacio)
    //   VERDE   = hay emisores y NINGUNO pasa el ALCANCE
    //   ROJO    = pasan el alcance y NINGUNO pasa la OCLUSION
    //   MAGENTA = al menos uno entra en la lista
    // Es la leccion de la landmine 202. (o_-)
    if (pc.forma == 4u) {
        // [DELTA] S5-V3g (2026-11-23) **LOS DOS NUMEROS QUE DECIDEN, EN UNA CORRIDA.**
        //   R = `lista[0]` (cuantos emisores entraron; 0 = la lista se vacio)
        //   G = `pc.tope`  (el tope del push; 0 = el push constant no llego al splat)
        //   B = 255 si la CENTINELA de `bloom_list` llego (el dispatch corrio)
        // Con la escala del pase aditivo a 1.0 se leen directos del PNG sobre el cielo. (x_x)
        imageStore(bloomDest, px, vec4(float(min(lista[0], 255u)) / 255.0,
                float(min(pc.tope, 255u)) / 255.0,
                lista[1024] == 0xBEEFu ? 1.0 : 0.0, 1.0));
        return;
    }

    // [DELTA] S5-V3 (2026-11-23) **LA DISTANCIA DE LA ESCENA EN ESTE TEXEL, UNA VEZ.**
    //
    // [DELTA] S5-V3d (2026-11-23) **Y CON LA CONVENCION DEL CLIP, QUE ERA EL FALLO.** El valor
    // muestreado esta en [0,1] y el clip z de una proyeccion de convencion GL esta en [-1,1]: hay que
    // hacer `2*d - 1`. Sin eso la distancia sale **al doble**, `prof > dEscena + margen` casi nunca se
    // cumple y la oclusion NO culea nada — mientras el log dice que esta activa. `prof.w` lo dice el
    // Java, deducido del propio matrix (`ProfundidadVista.zCeroAUno`), asi que tambien vale si algun
    // dia la proyeccion pasa a ser nativa de Vulkan.
    //
    // `dist = P32 / (d_clip + P22)` sale de despejar la z de vista en el clip. Es la MISMA cantidad
    // que `clip.w` de un emisor (distancia sobre el eje de la vista, en bloques), asi que se comparan
    // directamente. Si el denominador se va a cero (pixel sin geometria) no se ocluye nada. (x_x)
    float dEscena = 1.0e30;
    if (pc.prof.z > 0.5) {
        float d = texture(escenaDepth, centro).r;
        if (pc.prof.w < 0.5) {
            d = d * 2.0 - 1.0;              // [0,1] del buffer -> [-1,1] del clip (convencion GL)
        }
        float den = d + pc.prof.x;
        if (den < -1.0e-6) {
            // [DELTA] S5-V3e (2026-11-23) **LA RED DE SEGURIDAD.** Si la muestra cae en el plano de
            // recorte cercano (<= 6 cm, que en Minecraft no existe: no puedes estar DENTRO de un
            // bloque) es que el dato NO es de fiar. Se trata como "sin dato" y NO se culea: un fallo
            // de la profundidad tiene que degradar a "sin oclusion", NUNCA a "sin bloom". Ese fue el
            // sintoma del 23-11: los halos desaparecieron de las antorchas. (x_x)
            float dist = pc.prof.y / den;
            if (dist > 0.06) {
                dEscena = clamp(dist, 0.0, 1.0e5);
            }
        }
    }

    for (uint i = 0u; i < n; i++) {
        uint b = 1u + i * ENTRADA;
        vec3 rel = vec3(uintBitsToFloat(lista[b + 0u]), uintBitsToFloat(lista[b + 1u]),
                        uintBitsToFloat(lista[b + 2u]));
        uint col = lista[b + 3u];
        float level = float(lista[b + 4u]);
        // [DELTA] 2026-11-22: LA VISIBILIDAD del emisor (la midio la lista con la MISMA rejilla de
        // oclusion que usa la luz). 1 = se ve, 0 = tapado (esos ni entran). (o_-)
        float vis = uintBitsToFloat(lista[b + 5u]);

        vec4 clip = pc.mvp * vec4(rel, 1.0);
        // [DELTA] S5-V3g (2026-11-23) **EL INSTRUMENTO DE DENTRO DEL BUCLE (`forma = 5`).**
        // Con `lista[0] = 1` y el atlas VACIO, el que lo tira es una de las tres condiciones de aqui.
        // Se guarda del PRIMER emisor: R = clip.w/64 (0 = detras de la camara), G = vis (la
        // transmitancia de la linea de vista), B = nivel/15. (x_x)
        if (i == 0u) {
            diag = vec3(clamp(clip.w / 64.0, 0.0, 1.0), clamp(vis, 0.0, 1.0),
                    clamp(level / 15.0, 0.0, 1.0));
        }
        if (clip.w <= 0.05) {
            continue;                       // detras de la camara
        }
        vec2 ndc = clip.xy / clip.w;
        float y = (pc.voltearY == 1u) ? (0.5 + ndc.y * 0.5) : (0.5 - ndc.y * 0.5);
        vec2 uv = vec2(ndc.x * 0.5 + 0.5, y);
        vec2 d = (uv - centro) * pc.tam;    // distancia en TEXELES de este buffer
        // [DELTA] S4-undecies (2026-11-22) **EL RADIO ES DEL MUNDO, NO DE LA PANTALLA.**
        //
        // MEDIDO con la foto del General de una piscina de lava: el halo era un ORIBE por bloque de
        // lava, en cuadricula. La causa: `radio` estaba en TEXELES (4,5 + 0,35*nivel ~ medio bloque
        // a 10 bloques), asi que cada emisor pintaba su propia cuspide y los bloques de una masa
        // (lava: TODOS son nivel 15 y estan a 1 bloque) se veian uno a uno. Un rayo de dispersion
        // tiene un radio en BLOQUES: se proyecta con la profundidad y entonces una masa se solapa.
        //
        // La escala: `clip.w` es la profundidad de vista, `projY = 1/tan(fovY/2)`, y un bloque a
        // profundidad w ocupa `projY * 0.5 * tam.y / w` texeles (ndc = projY/w, y el buffer cubre
        // 2 unidades de ndc). Se acota por abajo para que una fuente lejana no desaparezca y por
        // arriba para que un bloque pegado a la camara no se coma la pantalla. (x_x)
        float prof = max(clip.w, 0.5);
        // [DELTA] S5-V3 (2026-11-23) **LA OCLUSION: si la geometria esta DELANTE del emisor, este
        // texel no recibe su halo.**
        // [DELTA] (2026-12-17) **EL BORDE ES SUAVE, NO UN CORTE.** Un escalon en la silueta del
        // bloque se lee como "el bloom atraviesa" o como un borde duro; una rampa dice lo que pasa
        // de verdad (el oclusor tapa una PARTE del halo). Dos tramos con su razon:
        //   1 hasta 0,75 bloques por delante: el emisor viaja en el CENTRO de su bloque y la lava es
        //     solida EMISIVA - su propia cara no puede apagar su halo.
        //   0 a los 2 bloques: ahi la geometria tapa la linea de vista de sobra.
        // Entre medias el peso baja lineal: el halo se ve a medias en vez de desaparecer en seco.
        float oclus = 1.0;
        if (pc.prof.z > 0.5) {
            oclus = clamp((dEscena + 2.0 - prof) / 1.25, 0.0, 1.0);
            if (oclus <= 0.0) {
                continue;
            }
        }
        float txPorBloque = pc.projY * 0.5 * pc.tam.y / prof;
        float r = clamp((pc.radio + pc.radioNivel * level) * txPorBloque, 2.0, 160.0);
        float d2 = dot(d, d);
        // EL CORTE DEPENDE DE LA FORMA. Con la gaussiana, R ya es el borde visible. Con la
        // Lorentziana el corte tiene que ser MUCHO mas lejos o el halo no tiene cola: y una cola
        // cortada en seco es exactamente el "borde duro de bola" que se vio en la foto. (x_x)
        float corte = (pc.forma == 3u) ? (3.5 * r) : r;
        if (d2 > corte * corte) {
            continue;
        }

        // EL COLOR DEL EMISOR: 0x00RRGGBB, el mismo empaquetado que el far tier. (o_-)
        vec3 c = vec3(float(col & 255u), float((col >> 8u) & 255u), float((col >> 16u) & 255u))
                / 255.0;
        float w;
        if (pc.forma == 1u) {
            w = 1.0;                                    // disco duro: PRUEBA de la proyeccion
        } else if (pc.forma == 3u) {
            // [DELTA] S4-decies-nonies (2026-11-22) **LA LEY DEL BLOOM DE LENTE: LORENTZIANA^2.**
            //
            // MEDIDO en la foto de `bloom-suave-gauss`: el halo era un DISCO con borde duro en `r`
            // (el `if (d2 > r*r) continue`) y se leia como una bola de color pegada al suelo. Un
            // bloom no termina: decae. `1/(1+q)^2` con q = (d/R)^2 da 1 en el centro, 0,25 en R y
            // 0,04 en 2R; con el corte a 3,5R el borde vale 0,006 => invisible. Es la forma de una
            // dispersion real (una cola de ley de potencias) y no necesita piramide ni blur: el
            // kernel ya es ancho. (^o^)
            float q = d2 / (r * r);
            float s = 1.0 / (1.0 + q);
            w = s * s;
        } else if (pc.forma == 2u) {
            // NUCLEO + FALDA con dos gaussianas. Se queda como instrumento: MEDIDO el 22-11, con
            // el corte en `r` esta forma sale MAS ESTRECHA que la gaussiana sola (0,41 contra 0,47
            // a media distancia) porque la falda no puede pasar del corte. (o_-)
            w = 0.55 * exp(-7.0 * d2 / (r * r)) + 0.45 * exp(-1.4 * d2 / (r * r));
        } else {
            w = exp(-3.0 * d2 / (r * r));
        }
        // La ENERGIA por nivel: un nivel 15 (lava) pesa 1 y uno de 7 (redstone) 0,47. Es la misma
        // idea que el alcance `level*2` del far tier: lo debil no puede tener un halo de lava. (o_-)
        //
        // [DELTA] S4-undecies (2026-11-22) **SE COMBINA POR MAXIMO, NO POR SUMA.**
        //
        // Una masa de emisores (lava, un incendio) suma decenas de halos en el mismo texel: con la
        // suma el interior se va a 8 y el recorte lo aplana, y en los BORDES de la masa quedan
        // festones (los halos que sobresalen uno a uno). Con el maximo, la masa da UNA meseta del
        // color del emisor mas fuerte y el borde lo redondea el propio kernel: es la misma politica
        // que la ley de la luz (landmine 144: manda la fuente que MAS aporta). (o_-)
        //
        // [DELTA] S5-V3c (2026-11-23) **PERO POR ENERGIA, NO POR CANAL.** El maximo por canal NO es
        // "el color de la fuente que mas aporta": es el maximo de CADA canal por separado, asi que una
        // antorcha naranja y un alma cian que se solapan dan (1,1,0,5) = AMARILLO-BLANCO, y con tres
        // colores distintos sale GRIS. Es exactamente la landmine 144 ("ambar+azul+rojo = GRIS") otra
        // vez, esta vez en el bloom: en la foto del General los halos salian grises sin fuente gris
        // ninguna. Ahora se elige por ENERGIA escalar y el color viaja ENTERO. (x_x)
        // La energia: kernel x nivel x visibilidad de la lista x la visibilidad del CENTRO (pre-pase)
        // x la oclusion suave por texel. El color viaja entero.
        float visCentro = uintBitsToFloat(lista[b + 6u]);
        // [DELTA] (2026-12-17) INSTRUMENTO (`forma = 6`): pinta el MAXIMO `visCentro` de la lista.
        // Gris a 0,2 = el pre-pase midio el emisor tapado; blanco = llega 1,0 (no lo midio).
        if (pc.forma == 6u) {
            mejor = max(mejor, visCentro);
        }
        float energia = w * (level / 15.0) * vis * visCentro * oclus;
        if (energia > mejor) {
            mejor = energia;
            acc = c * energia;
        }
    }

    imageStore(bloomDest, px, vec4(clamp(acc, 0.0, 8.0), 1.0));
    if (pc.forma == 6u) {
        // [DELTA] (2026-12-17) el instrumento: la profundidad de la ESCENA en este texel, en bloques
        // (x16 para que quepa en 0..1: 16 bloques ya saturan). En el texel del centro es la del emisor.
        imageStore(bloomDest, px, vec4(vec3(clamp(dEscena / 16.0, 0.0, 1.0)), 1.0));
    }
    if (pc.forma == 5u) {
        // [DELTA] S5-V3h: EL BISECTO. R = slots validos (x16, se satura), G = emisores del registro
        // (x4), B = `pc.camY` tal como llega al shader (252 => llego; 0 => el push no llego). (x_x)
        imageStore(bloomDest, px, vec4(clamp(float(lista[1020]) * 16.0 / 255.0, 0.0, 1.0),
                clamp(float(lista[1021]) * 4.0 / 255.0, 0.0, 1.0),
                clamp(float(lista[1023]) / 255.0, 0.0, 1.0), 1.0));
    }
}
