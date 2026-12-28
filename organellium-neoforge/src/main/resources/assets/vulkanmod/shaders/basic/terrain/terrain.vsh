#version 460

#include "light.glsl"
#include "fog.glsl"
#include "wave.glsl"

layout (binding = 0) uniform UniformBufferObject {
    mat4 MVP;
    float WindTime;
    float WindStrength;
    vec3 CameraWorldPos;
    // [DELTA] C2-fix (2026-10-19): 1 = el CAMPO es dueno del nivel de bloque => este shader muestrea
    // la COLUMNA DE CIELO (si no, la misma luz entraria dos veces). 0 = el campo no corre => se vuelve
    // a la lectura de vanilla (bloque + cielo) para que el kill-switch `organellium.light.field=false`
    // deje el mundo como estaba.
    // std140: `vec3 CameraWorldPos` va en la ranura 80..92 y este `float` cae en 92 (el bloque pasa de
    // 92 a 96 bytes) => el espejo Java (`TerrainPipelineBase.VertexUbo`) tiene que declararlo IGUAL y
    // AL FINAL. Los DOS lados o ninguno.
    float u_FieldSky;
    // [DELTA] C2c (2026-10-19): ORIGEN de la caja del CAMPO, en bloques y RELATIVO A LA CAMARA (xyz) +
    // flag (w). Va AL FINAL: std140 deja `u_FieldSky` en 92 y este vec4 cae en 96 (el bloque pasa de 96
    // a 112 bytes). El GLSL tiene que declararlo IGUAL y AL FINAL, y el espejo Java es
    // `TerrainPipelineBase.VertexUbo` (los DOS lados o ninguno).
    vec4 u_OrgField;
    // [DELTA] F0 (2026-10-19): la MISMA origen de la caja, en SECCIONES DE MUNDO (xyz) + 0 (w). Va AL
    // FINAL: el bloque pasa de 112 a 128 bytes (el vec4 cae en la ranura 28). El espejo Java es
    // `TerrainPipelineBase.VertexUbo` (los DOS lados o ninguno).
    // POR QUE: el muestreo del campo usa el ANILLO del atlas (el slot depende de la seccion de MUNDO
    // de la muestra). Con esta origen (entera y exacta) no hace falta la camara => la luz no se corre un
    // bloque en el borde de seccion.
    vec4 u_OrgFieldSec;
    // [DELTA] D0 (2026-11-24): LAS CUATRO PERILLAS DE OSCURIDAD, como `float` AL FINAL del bloque
    // (std140 las apila en 128, 132, 136 y 140 => el bloque pasa de 128 a 144 bytes). Ver
    // `Oscuridad.java` y `TerrainPipelineBase.VertexUbo`: los TRES lugares o ninguno. (o_-)
    float u_OrgNoche;      // escala de la luz de cielo nocturna (0..1.5)
    float u_OrgCuevas;     // fondo del ambiente donde no hay fuente (0..1)
    float u_OrgGamma;      // curva del extremo oscuro (0.7..1.6)
    float u_OrgOscuridad;  // 0 = identidad (ni se entra), 1 = aplicar
    // [DELTA] LUMINA (2026-11-30): CUANTOS TAPS LEE EL VERTICE (x = 8 = identidad, 4, 1; yzw libres).
    // AL FINAL del bloque como `vec4` (cae en 144; el bloque pasa de 144 a 160 en los DOS lados: ver
    // el comentario del espejo Java `TerrainPipelineBase.VertexUbo`). (o_-)
    vec4 u_OrgTaps;
};

layout (push_constant) uniform pushConstant {
    vec3 ChunkOffset;
};

layout (binding = 3) uniform sampler2D Sampler2;
// [DELTA] C2c (2026-10-19): el CAMPO, en la etapa VERTEX. El descriptor del sampler es visible en
// TODAS las etapas graficas (`ImageDescriptor.getStages` = ALL_GRAPHICS) => el mismo binding 6 sirve
// para el vertex y para el fragment.
layout (binding = 6) uniform usampler2D Sampler6;
// [DELTA] P8-bis (2026-10-21): LA SOMBRA DE LAS ENTIDADES, A RESOLUCION DE BLOQUE (1 byte por
// bloque). La escribe el compute `basic/field_shadow/field_shadow` y la lee el VERTEX (la sombra se
// aplica a la luz del CAMPO, que es la que la compone; el cielo no se sombrea).
// OJO: el binding (10) y el indice de textura (10, por el NOMBRE `Sampler10`) son cosas distintas:
// el binding es el hueco del descriptor set y el indice lo resuelve `SamplerTextureSlot`.
// El slot 10 estaba libre (5 = la grilla de ocupacion, 6 = el campo, 7/8/9 = las cascadas del sol).
layout (binding = 10) uniform sampler2D Sampler10;
// [DELTA] LUMINA PERF (2026-12-21): EL ATLAS DE ESQUINAS (el promedio 2x2x2 del composito ya
// precalculado en 1 texel por esquina de bloque). Se lee SOLO por `orgCampoTerreno` y SOLO si el
// tira `z` de `u_OrgTaps` vale 1 (atlas fresco); si no, camino de siempre. (o_-)
layout (binding = 12) uniform usampler2D Sampler12;

// [DELTA] LUMINA (2026-11-30): EL MUESTREO DEL CAMPO SE PUEDE LEER CON MENOS TAPS (`u_OrgTaps`). Solo
// el VERTICE del terreno (que es quien paga los 8 texeles por vertice); el fragment lo deja en 8.
#define ORG_ESQUINAS
#define ORG_TAPS_VERTICE
// [DELTA] C2c (2026-10-19): el muestreo del campo (compartido con el fragment). Va DESPUES del UBO
// porque usa `u_OrgField` y `Sampler6`.
#include "organellium_field.glsl"
#include "organellium_ley.glsl"
// [DELTA] P8-bis (2026-10-21): la sombra de las entidades (1 byte por BLOQUE). Despues del UBO
// porque usa `u_OrgField`/`u_OrgFieldSec`, y despues de `Sampler10`.
#include "organellium_shadow.glsl"
// [DELTA] (2026-11-15) LUMINA DISPERSA: EL ATLAS DE BRICKS EN EL SLOT 11.
//
// POR QUE EL 11: el dibujo del terreno tiene 12 slots y los 12 estan ocupados (0/2/5/6/7/8/9/10/11 los
// declara el pipeline, y 1, 3 y 4 los bindea el vendor justo antes). Aqui vivia la TABLA de paginas, que
// se elimino: con el slot calculado por hash el atlas es autodescriptivo y basta con UN sampler.
//
// EL ORDEN DE LOS INCLUDE IMPORTA: `organellium_brick.glsl` usa `orgBrickTagTexel`/`orgBrickTagDe` del
// atlas, y GLSL exige declaracion antes de uso (lo cazo `terrainShadersCompileToSpirv` el 2026-11-15, con
// siete errores en cascada y el primero inutil).
//
// EL ATLAS GUARDA LA LUZ, NO EL INDICE: cada brick tiene su etiqueta al lado (franja de tags) y el vertice
// comprueba que el slot es de SU clave antes de leerlo. Si no casa, cae al compósito del `Sampler6`.
layout (binding = 11) uniform usampler2D Sampler11;
#include "organellium_brick_atlas.glsl"
#include "organellium_brick.glsl"


layout (location = 0) out float vertexDistance;
layout (location = 1) out vec4 vertexColor;
layout (location = 2) out vec2 texCoord0;
layout (location = 3) out vec3 worldPos;
layout (location = 4) flat out vec4 tileAM;
// [DELTA] F-SUN (2026-10-19): la parte de CIELO de la luz (ya multiplicada por el tinte del vertice),
// para que el FRAGMENT pueda multiplicarla por la sombra del sol (que es POR PIXEL) sin tocar el
// termino de bloque. OJO: en `terrain_fade.vsh` esta varying va en el location 6 (el 5 es `fadeAlpha`).
layout (location = 5) out vec3 vSkyPart;
// [DELTA] FASE A TAMIZ (2026-12-24): repeticion (U,V) de los quads greedy de seccion (1,1 en los
// quads normales). Sale de los bits 25..31 de la palabra UV2: bit 25 = flag greedy, 26..28 =
// repU-1, 29..31 = repV-1 (ver `GreedySeccion` en Java y `orgUvGreedy` en el fragment). (o_-)
layout (location = 6) flat out vec2 vTileRepeat;

#ifdef ORG_TERRAIN16
#include "vertice16.glsl"
#else
layout (location = 0) in ivec4 Position;
layout (location = 1) in vec4 Color;
layout (location = 2) in uvec2 UV0;
layout (location = 3) in ivec2 UV2;
#endif

const float UV_INV = 1.0 / 32768.0;
const vec3 POSITION_INV = vec3(1.0 / 2048.0);

void main() {

#ifdef ORG_TERRAIN16
    ivec4 Position;
    vec4 Color;
    uvec2 UV0;
    ivec2 UV2;
    org16Decodificar(V16, Position, Color, UV0, UV2);
#endif
    // [DELTA] LUMINA 2.0 P2 (2026-11-18): la cobertura del brick, para el instrumento `w = 6`.
    // Vive en `main` (y no dentro de la rama del cielo) porque el instrumento se pinta AL FINAL, despues
    // de la composicion.
    bool brickUsado = false;
    // [DELTA] TAMIZ T3 (2026-12-21): EL VERTEX BUFFER ES UNO SOLO. `baseInstance` ya no es la
    // posicion dentro del area sino el INDICE DE SECCION ABSOLUTO modulo 256 (8 bits/eje = 4096
    // bloques); la seccion relativa a la camara se reconstruye con modulo 4096 a partir de
    // ChunkOffset (camara modulo 4096: un push para todo el pase). El +4 es el POS_OFFSET del
    // formato comprimido (el vertex guarda `pos - 4`). Misma cuenta que el kernel de tabla. (o_-)
    const vec3 baseOffset = bitfieldExtract(ivec3(gl_InstanceIndex) >> ivec3(0, 16, 8), 0, 8);
    vec3 relSec = mod(baseOffset * 16.0 - ChunkOffset + 2048.0, 4096.0) - 2048.0;
    vec4 pos = vec4(fma(Position.xyz, POSITION_INV, relSec + 4.0), 1.0);

    int waveCode = int(Position.a) & 0xF;
    float heightWeight = float((int(Position.a) >> 8) & 0xF) / 15.0;
    vec3 wavePos = pos.xyz + CameraWorldPos;
    vec3 preWavePos = pos.xyz;   // [DELTA] P8 (2026-10-21): la posicion SIN desplazar por el viento.
    // El campo se muestrea en la posicion real del bloque; si se muestrea en la posicion desplazada
    // por el viento, la luz parpadea en los bloques 2D (plantas, antorchas) que se mueven.
    pos.xyz = volcanic_wave(wavePos, pos.xyz, waveCode, heightWeight, WindTime, WindStrength);

    gl_Position = MVP * pos;

    vertexDistance = fog_distance(pos.xyz, 0);
    // [DELTA] C2c (2026-10-19): LA LUZ SE COMPONE EN EL VERTICE (como el smooth lighting de vanilla).
    //
    // POR QUE (el reporte del General: "la luz se ve cuadrada como en bloques" + "fluctua"):
    //  - Antes el campo se muestreaba POR FRAGMENT: el valor del campo (grilla de 2 bloques, oclusion
    //    binaria) se veía entero en la pantalla => los bordes de sombra quantizados a 2 bloques.
    //  - Y la composicion era `min(campo, 1 - vertexColor)`, con `vertexColor` = AO x cielo POR VERTICE:
    //    el presupuesto de luz se recortaba en escalones de 1 bloque => parches con forma de bloque.
    //
    // AHORA: el campo se muestrea en el vertice (una vez por vertice, interpolado en la cara => suave,
    // como el smooth lighting de vanilla), el AO NO recorta la luz del campo, y FUERA de la caja se usa
    // el eje de bloque de vanilla (fallback) => no hay agujeros ni cortes.
    vec3 lightCol;
    vSkyPart = vec3(0.0);
    // [DELTA] 2026-10-19 (noche): MODO DEBUG DEL CAMPO, EN EL VERTEX (el camino que CUENTA).
    // POR QUE: el debug estaba en el FRAGMENT y ahi volvia a leer el campo por su cuenta
    // (`orgFieldMaskTerreno(worldPos)`) => instrumentaba un CAMINO DISTINTO al que aplica la luz (este
    // vertex, con `pos.xyz`). Con eso se podia ver "el campo llega" y "el terreno sale negro" a
    // la vez, sin poder decir cual de los dos mentia (costo: horas).
    // AHORA: el vertex pinta el MISMO valor que aplica (el `fld` de la rama normal) y el fragment
    // lo muestra tal cual => lo que se ve ES la luz que se va a aplicar.
    if (u_OrgField.w > 10.5) {
        // [DELTA] (2026-12-16) **EL INSTRUMENTO DE LA IDENTIDAD.** R = el alfa que entrega el CAMINO
        // del vertice (`orgFieldMaskTerreno`), G = el alfa de un `texelFetch` DIRECTO al bloque
        // exacto (seccion y ls calculados desde la posicion de mundo, recuperando la camara de los
        // uniformes), B = la luma del directo. Si G se enciende donde R no, el camino esta corrido;
        // si los dos se apagan, el vertex no ve el atlas que la sonda si lee. (o_-)
        vec4 porCamino = orgFieldMaskTerreno(preWavePos);
        ivec3 oSecId = ivec3(u_OrgFieldSec.xyz);
        vec3 camId = vec3(oSecId) * 16.0 - u_OrgField.xyz;
        ivec3 blk = ivec3(floor(preWavePos + camId));
        ivec3 secV = blk >> 4;
        ivec3 lsV = blk & 15;
        int slotV = orgRingSlot(secV);
        ivec2 texelV = ivec2(orgTileX(slotV, TILES_PER_ROW) * TILE_W + lsV.y * FIELD_LATTICE + lsV.x,
                orgTileY(slotV, TILES_PER_ROW) * TILE_H + lsV.z);
        uvec4 directo = texelFetch(Sampler6, texelV, 0);
        lightCol = vec3(porCamino.a, float(directo.a) / 255.0,
                dot(vec3(directo.rgb) / 255.0, vec3(0.299, 0.587, 0.114)));
    } else if (u_OrgField.w > 9.5) {
        // [DELTA] (2026-12-16) **EL INSTRUMENTO DE LA PARIDAD DE SECCION.** R, G, B = la paridad de
        // la seccion de mundo que el VERTICE acaba de leer por cada eje. Se lee como un tablero de
        // 16 bloques alineado con la plataforma de la foto: si el tablero esta DESPLAZADO una
        // seccion respecto a los bloques, el mapeo seccion->slot del vertice esta corrido (y con
        // el, la luz). Se calcula llamando al camino real, no copiando la formula. (o_-)
        orgFieldMaskTerreno(preWavePos);
        lightCol = vec3(float(orgSeccionMuestra.x & 1),
                float(orgSeccionMuestra.y & 1),
                float(orgSeccionMuestra.z & 1));
    } else if (u_OrgField.w > 7.5) {
        // [DELTA] LUMINA 2.0 (2026-11-19, T9) **EL INSTRUMENTO DE LA COLA: DONDE SE ROMPE EL CAMINO.**
        //
        // POR QUE EXISTE: la escalera corre (`[escalera] n=16 arbol maxI=102`), y sin embargo la ganancia
        // de 4x y la rejilla de 8 bloques no cambiaron la escena `borde` (diferencia media 0,00001). Desde
        // fuera los TRES candidatos se ven identicos y se arreglan en ficheros distintos:
        //   (a) el muestreo devuelve magnitud 0  -> la SUMA del kernel (hoja/resto);
        //   (b) la fila de DIRECCIONES esta vacia -> el kernel no escribe donde el muestreo lee;
        //   (c) el vertex esta bien -> el fallo es el varying `flat` o el `N.L` del fragment.
        // Un alfabeto de tres canales lo dice en UNA corrida. Se calcula TODO aqui (landmine 134: un
        // instrumento que lee variables que su propia rama desvia miente).
        //
        //   R = el MUESTREO devuelve magnitud (`colaLuz.a > 0.004`, o sea mas de 1/255 de aporte)
        //   G = la AUTORIDAD de la caja ya no manda aqui (`< 0.5`): donde la cola DEBE verse
        //   B = la CELDA tiene direccion escrita (el kernel llego a ella)
        //
        // LECTURA: AZUL/CIAN = el atlas y la direccion estan bien y la magnitud viene 0 => falla la SUMA
        // del kernel. VERDE = el kernel no escribio esa celda (rejilla mal colocada, o sin barrer).
        // BLANCO = todo bien en el vertex => mirar el fragment. NEGRO = nada de nada. (o_-)
        // [DELTA] S3 (2026-11-20): sin cola. R y B quedan a 0 (no hay cola ni
        // direccion de celda); G sigue diciendo si manda vanilla (< 0,5) o el volumen.
        float aut9 = smoothstep(0.0, 0.10, clamp(orgFieldMaskTerreno(preWavePos).a, 0.0, 1.0));
        lightCol = vec3(0.0, aut9 < 0.5 ? 1.0 : 0.0, 0.0);
    } else if (u_OrgField.w > 6.5) {
        // [DELTA] (2026-11-19) **EL INSTRUMENTO DEL COLOR: LOS TRES TERMINOS DE LA COMPOSICION.**
        //
        // QUE SEPARA: el tinte ya esta en el horneado (el color del campo cambia con el flag, medido) y
        // sin embargo la imagen compuesta no se mueve. Hay tres candidatos y los tres se pintan a la vez:
        //   R = AUTORIDAD       (0 = manda vanilla, 1 = manda nuestro volumen)
        //   G = AZUL DEL TONO   (0,5 = tono NEUTRO/BLANCO ; >0,5 = el tono es azul)
        //   B = LUMA DE PROPIO  (0 = nuestro aporte es nulo aqui)
        // Un tono en 0,5 con autoridad alta dice que el fallo NO es la normalizacion: el campo no esta
        // llegando al tono. Un tono azul con el resultado gris acusa a `orgTinte`. (o_-)
        //
        // Se calculan las tres AQUI, no se leen de la composicion: un instrumento que depende de una
        // variable que su propio modo desvia miente (landmine 134).
        vec4 fldCol = orgFieldMaskTerreno(preWavePos);
        float autCol = smoothstep(0.0, 0.10, clamp(fldCol.a, 0.0, 1.0));
        vec3 tonoCol = orgTinte(orgTonoLuz(fldCol), ORG_TONO_FUERZA);
        vec3 proCol = orgPropio(fldCol.rgb);
        // [DELTA] (2026-11-19, T1-bis) **CRUDOS, SIN RAMPAS.** La version anterior pintaba la
        // AUTORIDAD (smoothstep(0, 0.10, fld.a)), que satura a 0,1: con 0,95 en R no se podia
        // distinguir un nivel de 1,5 de uno de 15, y el tono salia neutro precisamente porque el
        // peso del mix era 0,1. Ahora R es el ALFA TAL CUAL (nivel/15), G la CROMATICIDAD del
        // propio campo (0,5 = blanco, >0,5 = azul) y B el aporte propio. (x_x)
        vec3 cromaCampo = orgTonoDe(fldCol.rgb);
        lightCol = vec3(clamp(fldCol.a, 0.0, 1.0),
                clamp(0.5 + 0.5 * (cromaCampo.b - cromaCampo.r), 0.0, 1.0),
                clamp(dot(proCol, ORG_LUM), 0.0, 1.0));
    } else if (u_OrgField.w > 4.5) {
        // [DELTA] LUMINA 2.0 (2026-11-18) **EL INSTRUMENTO DE LOS TRES TERMINOS, REHECHO: SE LEE.**
        //
        // ANTES era `vec3(aut, cola*4, propio)` y pintaba **MAGENTA en todo el charco** (autoridad 1 +
        // propio 1, cola 0): tres cantidades en tres canales crudos se SUMAN en el ojo y no se puede
        // decir cual es cual. Medido el 18-11: inutilizable para diagnosticar.
        //
        // AHORA es un alfabeto, no una suma (un color = un estado, nada se mezcla salvo la cola, que va
        // con intensidad):
        //   ROJO  = el VOLUMEN, con INTENSIDAD = lo que aporta (`propio`). Un rojo PLANO no dice nada:
        //           en una sala cerrada la cobertura cubre todo y la pantalla sale roja entera (medido).
        //           Con el gradiente se ve donde la luz es nuestra y donde se apaga.
        //   VERDE = manda vanilla (el volumen no llega) -> la geometria, para situarse
        //   GRIS  = manda el volumen con poco aporte
        // [DELTA] S3 (2026-11-20): sin cola, el canal de la cola de este instrumento ya no existe.
        // Si sale un color que no sea rojo/verde/gris, el instrumento esta mal, no la luz. (o_-)
        vec4 fldC = orgFieldMaskTerreno(preWavePos);
        float autC = smoothstep(0.0, 0.10, clamp(fldC.a, 0.0, 1.0));
        float colaC1 = 0.0;             // [DELTA] S3: la cola no existe
        float vanC = dot(sample_lightmap2(Sampler2, Position.a).rgb, vec3(0.299, 0.587, 0.114));
        vec3 grisC = vec3(vanC * 0.6);
        float proC = clamp(dot(fldC.rgb, ORG_LUM) * ORG_LEY_GANANCIA, 0.0, 1.0);
        lightCol = (autC > 0.5)
                ? vec3(0.08 + 0.92 * proC, 0.0, 0.0)
                : (colaC1 > 0.02 ? mix(grisC, vec3(0.0, 1.0, 0.0), colaC1) : grisC);
    } else if (u_OrgField.w > 3.5) {
        // [DELTA] LUMINA 2.0 P1 (2026-11-18): LOS TRES CRUDOS, EN LOS TRES CANALES.
        //   R = el alfa del COMPOSITO (nivel/15)  -> 0 = el nivel no llega
        //   G = la LUMA del rgb del campo        -> 0 = el composito esta vacio
        //   B = el nivel de `Position.a` / 15    -> 0 = el vertice no lleva la luz de vanilla
        // El fragment (w > 1.5) los pinta CRUDOS (sin textura ni tinte): lo que se ve ES el dato. (o_-)
        vec4 fldCrudo = orgFieldMaskTerreno(preWavePos);
        float lumaCruda = dot(fldCrudo.rgb, vec3(0.299, 0.587, 0.114));
        float nivelVa = float(bitfieldExtract(uint(Position.a), 4, 4)) / 15.0;
        lightCol = vec3(fldCrudo.a, lumaCruda, nivelVa);
    } else if (u_OrgField.w > 2.5) {
        // [DELTA] P8-bis (2026-10-21): EL MODO DEBUG DE LA SOMBRA: la MASCARA (1 = sin sombra;
        // 0,35 = en la sombra). Es un INSTRUMENTO (off por defecto): dice donde esta la silueta
        // proyectada sin el ruido de la luz. Lo enciende `-Dorganellium.light.shadow.debug=true`.
        lightCol = vec3(orgEntityShadow(preWavePos));
    } else if (u_OrgField.w > 1.5) {
        vec4 fldDbg = orgFieldMaskTerreno(preWavePos);
        lightCol = fldDbg.rgb * 3.0 + vec3(0.0, 0.0, 0.2);
    } else if (u_FieldSky > 0.5) {
        vec3 skyTerm = sample_lightmap_sky(Sampler2, Position.a).rgb;
        // [DELTA] LUMINA PERF (2026-12-21): 1 texel del atlas de ESQUINAS cuando esta fresco (el
        // camino de 8 taps queda como respaldo, identico a ayer). (o_-)
        vec4 fld = orgCampoTerreno(preWavePos);
        // [DELTA] (2026-11-15) LUMINA DISPERSA: SI EL BRICK DE ESTE BLOQUE ESTA AL DIA, SU LUZ MANDA.
        //
        // POR QUE ASI Y NO UN FLAG EN EL UBO: `Uniforms.java` es un fichero COMPARTIDO con otro track y
        // anadirle una entrada obligaba a commitear trabajo ajeno. La garantia la da la aritmetica: con la
        // feature apagada el slot 11 lleva BLANCO, el tag leido es `0xFFFFF`, que es el valor RESERVADO y
        // ninguna clave produce => `orgBrickTiene` devuelve false y esta rama NO se toma. La escena queda
        // exactamente como hoy.
        //
        // LO QUE CAMBIA CUANDO SI CASA: solo el RGB. El `fade`/cobertura (el `.a`) se queda el del campo,
        // porque el brick solo existe DENTRO de la caja y el borde lo sigue resolviendo `orgFieldMaskTerreno`.
        // Si se tomara tambien el alfa, el borde de la caja perderia el degradado y volveria el corte.
        //
        // LA CLAVE ES DE MUNDO, igual que en la CPU (`BrickPool.claveDe` recibe bricks de mundo): un brick
        // son 8 bloques, y el indice local es el bloque modulo 8 con `floor` (las coordenadas negativas
        // tienen que caer en 0..7, no en -1..6, o la mitad del mundo leería el brick de al lado).
        // [DELTA] LUMINA 2.0 P2 (2026-11-18): el instrumento de la COBERTURA.
        //   `u_OrgField.w = 6` pinta VERDE donde el vertice leyo el BRICK y ROJO donde cayo al atlas
        //   de secciones. Sin esto, "el camino de bricks funciona" no distingue "los lee todos" de
        //   "cae al atlas en el 90 % y no se nota" (que es exactamente la landmine 102).
        brickUsado = false;
        // [DELTA] LUMINA PERF (2026-12-21): EL BRICK SE APAGA EN EL VERTEX. Apagado por defecto
        // (`organellium.light.brick.enabled=false`), pero la rama se ejecutaba igual: hash FNV + un
        // `texelFetch` de tag contra Sampler11 (blanco) por VERTICE para nada. `u_OrgTaps.y` lleva
        // `BrickAtlasGpu.activo() ? 1 : 0`: con 0 la rama ni se entra y el campo sale identico
        // (con el atlas blanco `orgBrickTiene` era siempre false). (o_-)
        if (u_OrgTaps.y > 0.5) {
            // [DELTA] LUMINA 2.0 P2-fix (2026-11-18): **LA CLAVE ES DE MUNDO, Y `preWavePos` NO LO ES.**
            //
            // MEDIDO con el instrumento w=6: cobertura de bricks **0 %** con la feature encendida y
            // `paquetes=1.073.664` (los bricks se estaban escribiendo). La causa: aqui se calculaba la
            // clave con `preWavePos`, que es la posicion RELATIVA A LA CAMARA (linea de arriba:
            // `preWavePos = pos.xyz`), mientras `BrickPool.claveDe` recibe bricks DE MUNDO. Con la
            // camara en (0,226,0) el vertice pedia el brick de `floor(-x/8)`, o sea el de otro sitio:
            // el tag nunca casaba y TODO caia al atlas. La imagen salia identica (era el atlas) y sin
            // el instrumento esto se habria dado por bueno: "los bricks funcionan".
            //
            // El camino del atlas NO cambia: `orgFieldMaskCaja` trabaja relativo a `u_OrgField` (que
            // tambien es relativo a la camara). Solo el brick necesita el mundo.
            vec3 mundoP = preWavePos + CameraWorldPos;
            ivec3 bpos = ivec3(floor(mundoP / 8.0));
            uint bslot;
            if (orgBrickDentro(bpos)
                    && orgBrickTiene(Sampler11, orgBrickClave(bpos), bslot)) {
                // [DELTA] LUMINA 2.0 P6-quater (2026-11-18): **EL BRICK SE INTERPOLA DENTRO DE SI MISMO.**
                //
                // EL DEFECTO QUE CIERRA: aqui se leia UN texel (`orgBrickLocal(floor(mundoP) & 7)`), o
                // sea NEAREST. El brick cubre el 62,5 % de la superficie (P2), asi que el suavizado que
                // gano la rejilla centrada del campo (P5-bis) NO llegaba a la mayor parte del terreno:
                // el borde del charco seguia siendo un escalon justo donde mas se ve.
                //
                // LA MUESTRA DESCRIBE EL BLOQUE (su centro), igual que el campo: el vertice cae en
                // coordenadas ENTERAS (las esquinas de los bloques), asi que `rel - 0,5` deja la
                // fraccion en 0,5 por eje y los 8 taps pesan 1/8. Es la MISMA convencion que
                // `orgCampoGrad`; si aqui se usara `floor(mundoP)` a secas, `fr` valdria 0 y esto
                // volveria a ser nearest (el defecto que costo una corrida en P5).
                //
                // EL BORDE ENTRE DOS BRICKS ES CONTINUO: cuando la muestra se sale del brick (l = -1 o
                // 8) se resuelve el brick del BLOQUE vecino con su etiqueta (`orgBrickTiene`). Extender
                // la muestra del borde (clamp) seria mas barato y dejaria un escalon cada 8 bloques,
                // que es exactamente lo que esta pieza viene a quitar. Si el vecino no esta (nunca se
                // horneo, o el hash lo desplazo), ese corner no aporta y el peso se reparte en los
                // otros (renormalizacion al final).
                //
                // COSTE: 8 lecturas del atlas + la etiqueta de los bricks vecinos que hagan falta (en el
                // interior del brick, NINGUNA: se reusa el `bslot` ya verificado).
                vec3 rel = mundoP - vec3(bpos * 8);
                vec3 fv = rel - vec3(0.5);
                ivec3 i0 = ivec3(floor(fv));
                vec3 fr = clamp(fv - vec3(i0), 0.0, 1.0);
                vec3 luzBrick = vec3(0.0);
                float wsum = 0.0;
                for (int dz = 0; dz < 2; dz++) {
                    for (int dy = 0; dy < 2; dy++) {
                        for (int dx = 0; dx < 2; dx++) {
                            float w = (dx == 0 ? 1.0 - fr.x : fr.x)
                                    * (dy == 0 ? 1.0 - fr.y : fr.y)
                                    * (dz == 0 ? 1.0 - fr.z : fr.z);
                            if (w <= 0.0) {
                                continue;
                            }
                            ivec3 l = i0 + ivec3(dx, dy, dz);
                            ivec3 sm = bpos * 8 + l;      // el BLOQUE de esta muestra
                            ivec3 sb = ivec3(orgBrickDiv(sm.x), orgBrickDiv(sm.y),
                                    orgBrickDiv(sm.z));
                            uint s2 = bslot;
                            if (any(notEqual(sb, bpos))
                                    && !orgBrickTiene(Sampler11, orgBrickClave(sb), s2)) {
                                continue;             // ese brick no esta: este corner no aporta
                            }
                            uvec3 m = uvec3(uint(orgBrickMod(sm.x)), uint(orgBrickMod(sm.y)),
                                    uint(orgBrickMod(sm.z)));
                            uvec4 t = texelFetch(Sampler11, orgBrickAtlasTexel(s2, orgBrickLocal(m)), 0);
                            luzBrick += (vec3(t.rgb) / 255.0) * w;
                            wsum += w;
                        }
                    }
                }
                if (wsum > 0.0) {
                    fld = vec4(luzBrick / wsum, fld.a);
                    brickUsado = true;
                }
            }
        }
        // EL INSTRUMENTO NO VA AQUI: la composicion de abajo SOBRESCRIBE `lightCol` (linea del
        // `min(total, 1)`). Se aplica al final, justo antes de `vertexColor` (si no, se pinta la luz
        // normal y el modo 6 parece no hacer nada: costo una corrida).
        // El termino de BLOQUE de vanilla: `full - sky` es EXACTAMENTE la parte de bloque (la tabla es
        // max(bloque, cielo) + ambiente, asi que la diferencia es la de bloque, con su acabado y su
        // opcion de brillo ya aplicados). [DELTA] R2 (2026-11-24): ya NO es una tercera ley que se
        // mezcla con la nuestra; se entrega TAL CUAL en las muestras donde el campo no manda. (o_-)
        vec3 full = sample_lightmap2(Sampler2, Position.a).rgb;
        vec3 blockTerm = max(vec3(0.0), full - skyTerm);
        // [DELTA] R0 (2026-11-24) **EL INSTRUMENTO DEL REEMPLAZO (`u_OrgField.w = 0.5`).**
        // Con `organellium.light.sinVanilla=true` la pata de BLOQUE de vanilla vale cero y el pixel
        // solo recibe nuestro campo (+ el cielo): la foto dice QUE CUBRE. Se mide a MEDIANOCHE; de
        // dia el cielo tapa el hueco y la medida mentiria. Coste con el flag apagado: una
        // comparacion. Plan: `docs/plans/luz-estado-unico.md` 8.
        // [DELTA] LUMINA (2026-12-01) OJO CON LA BANDA: en el ultimo tramo del alcance (nivel 3 y
        // por debajo) el aporte es `peso * nuestro` porque el otro extremo de la mezcla es la ley de
        // vanilla, que este instrumento acaba de poner a cero. O sea: con `sinVanilla` la cobertura
        // medida cae en los 3 ultimos bloques del charco por construccion, no por un defecto. (o_-)
        if (u_OrgField.w > 0.25 && u_OrgField.w < 0.75) {
            blockTerm = vec3(0.0);
        }
        // ============ [DELTA] R2 (2026-11-24) LA LUZ DE BLOQUE TIENE UN DUENO ============
        //
        // QUE HABIA AQUI: tres leyes y dos mezclas en el mismo pixel.
        //   compuesto = suyo * (1 - autoridad) + propio      (autoridad = smoothstep(0, 0.10, fld.a))
        //   brillo    = mix(suyo, compuesto, orgFieldFade(pos))
        //   suyo      = (lightmap(bloque, cielo) - lightmap(0, cielo)) * tono
        // Con `autoridad` cerca de 0 esa formula **SUMA** `propio` ENCIMA de la luz de vanilla, y el
        // `fade` del borde volvia a mezclar las mismas dos cosas: es el "la luz se ve sobrepuesta" del
        // reporte. Y obliga a que dos leyes coincidan en cada borde, en las mismas unidades y con el
        // mismo acabado: de ahi la clase entera de las landmines 193/194/199/200/142.
        //
        // QUE HAY AHORA: UNA composicion de la luz de bloque con DUENO. `fld.a` es la cobertura del
        // horneado multiplicada por el `fade` del borde (ver `orgCampoGrad`), o sea el NIVEL de
        // nuestro campo donde un emisor alcanza esta muestra y estamos dentro de la caja. Con
        // cobertura >= 0,2 (nivel 3) manda LUMINA (su color, su oclusion, su sombra) y vanilla no
        // aporta NADA. Con cobertura 0 (sin emisor que alcance, ultimos bloques del borde de la caja,
        // o seccion sin dato) manda VANILLA, con su termino de bloque EXACTO (`Color.rgb *
        // blockTerm`): sin `tono` nuestro, sin `fade` y sin sumar nada encima. En medio, la BANDA de
        // 3 bloques que reparte el traspaso (2026-12-01, ver `ORG_DUENO_BANDA`).
        //
        // EL CIELO NO CAMBIA DE DUENO: sigue siendo `Color.rgb * skyTerm` de vanilla (hora, luna,
        // tormenta, vision nocturna, ceguera, gamma), que es lo que hace que de dia el pixel sea
        // identico a vanilla con o sin nuestro campo: la puerta de R2. (o_-)
        vec3 cielo = Color.rgb * skyTerm;
        // [DELTA] LUMINA (2026-12-01): **EL TRASPASO A VANILLA ES UNA BANDA, NO UN CORTE SECO.** Ver el
        // bloque de `ORG_DUENO_BANDA` en `organellium_ley.glsl` (medido: 35 de luma en UN bloque en el
        // corte de nivel 7,5). `aporte` sigue siendo UNA cifra por muestra; lo que cambia es que en el
        // ultimo tramo del alcance (nivel 3 y por debajo) se entrega la mezcla CONVEXA de las dos leyes
        // -nunca la suma- y el escalon se reparte en 3 bloques.
        //
        // LA RAMA: `orgPropio` solo se calcula si HAY campo que componer. La composicion por vertice es
        // el coste conocido de LUMINA (~10 ms/frame medidos) y sumarle `orgPropio` a los vertices que
        // hoy ni la tocan (todo el mundo a oscuras) seria pagar por nada. (o_-)
        // DE VANILLA: su parte de bloque, con el color del vertice UNA vez (como vanilla). (o_-)
        vec3 suyo = Color.rgb * blockTerm;
        vec3 aporte = suyo;   // la luz de bloque ENTREGADA: una sola cifra por muestra
        if (fld.a > 0.0) {
            // NUESTRO: la irradiancia del horneado (color de la fuente dominante + oclusion + sombra
            // de entidades), tenida a MEDIA FUERZA con el color del bloque para que el agua y la
            // hierba conserven su tinte (ver "EL TINTE DEL BLOQUE", mas abajo).
            vec3 propio = orgPropio(fld.rgb) * orgEntityShadow(preWavePos);
            aporte = mix(suyo, propio * mix(vec3(1.0), Color.rgb, 0.5), orgPesoDueno(fld.a));
        }
        vec3 total = cielo + aporte;
        // [DELTA] D0 (2026-11-24) LOS NIVELES DE OSCURIDAD (la ley esta en `Oscuridad.java`).
        //
        // QUE HACE: re-parametriza LA LEY QUE YA MANDA; no suma otra luz. Tres perillas:
        //   noche  -> la parte de CIELO se multiplica por `noche` donde NO hay sol;
        //   cuevas -> el fondo del ambiente (donde ningun emisor llega) se lleva a `cuevas`;
        //   gamma  -> curva del extremo OSCURO, con el extremo brillante INTACTO.
        // LAS TRES SE APAGAN CON EL SOL, no solo `noche`. Con la aritmetica VIEJA y `extrema`, a
        // mediodia (sol = 1): `cuevas` solo miraba la luz de BLOQUE, asi que el ANILLO de un charco
        // (bloque 0,1 => su factor era 0,198) perdia 20,4/255, y `gamma` curvaba los medios tonos del
        // cielo compuesto (0,6 -> 0,5429, -14,6/255). Dos violaciones de "el dia no se toca" que una
        // foto diurna habria destapado DESPUES de dar la ley por buena. Gate:
        // `elDiaNoSeTocaConEmisoresAlLado`. La compuerta es UNA: `dia = max(fuente, sol)`.
        // EL DETECTOR DE SOL ES LA PROPIA LUZ DE CIELO (`skyTerm` crudo): con el sol arriba vale ~1
        // => factor 1,0 EXACTO y el dia no se toca ni con `extrema`. OJO: se usa `skyTerm` y NO
        // `cielo`, porque `cielo` ya lleva el color del vertice (AO y tinte) y con AO alto un dia
        // soleado se leeria como noche.
        // CON `u_OrgOscuridad = 0` (preset `vanilla`) este bloque NO se ejecuta: identidad bit a bit,
        // que es la puerta "vanilla => identico al lightCol de hoy".
        // El exponente NO se aplica al vector: se calcula sobre la LUMA y se escala el vector por el
        // cociente, asi el MATIZ no se mueve (landmine 142: un termino que se suma sobre luz
        // saturada desatura por tono; y una potencia POR CANAL cambia la cromaticidad). (o_-)
        if (u_OrgOscuridad > 0.5) {
            float sol = smoothstep(0.55, 0.95, dot(skyTerm, ORG_LUM));
            float fuente = smoothstep(0.0, 0.35, dot(aporte, ORG_LUM));
            float dia = max(fuente, sol);
            vec3 tOsc = cielo * mix(u_OrgNoche, 1.0, sol)
                    + aporte * mix(u_OrgCuevas, 1.0, dia);
            float lum = dot(tOsc, ORG_LUM);
            float lumOsc = mix(pow(max(lum, 0.0), u_OrgGamma), lum,
                               max(smoothstep(0.35, 1.0, lum), sol));
            total = (lum > 1.0e-5) ? tOsc * (lumOsc / lum) : tOsc;
        }
        // [DELTA] LUMINA 2.0 P1-fix (2026-11-18): **EL RECORTE VA AQUI, NO EN EL FRAMEBUFFER.**
        //
        // Vanilla recorta el LIGHTMAP a 1 (`clampColor` en `LightTexture.updateLightTexture`) y
        // despues el fragment multiplica por la textura. Nosotros devolviamos `lightCol` sin recortar,
        // asi que la textura multiplicaba un 1,4 y el resultado salia un 40 % mas claro. MEDIDO en la
        // escena de 49 antorchas: luma media 0,717 contra 0,499 de vanilla (1,44x), y 24 % de la
        // plataforma saturada. El factor es exactamente el exceso, y por eso el defecto solo aparecia
        // con MUCHAS luces: con una, `lightCol` pasa de 1 en un charco pequeno.
        // `min` canal a canal es el MISMO `clampColor` de vanilla (que tambien recorta por canal y
        // despues pasa a gris al 4 %). (o_-)
        lightCol = min(total, vec3(1.0));
        // [DELTA] R0 (2026-11-24) **LOS TRES SUMANDOS DEL PIXEL, EN LOS TRES CANALES.**
        // R = el CIELO (Color * skyTerm), G = el APORTE de bloque ENTREGADO (nuestro o de vanilla),
        // B = el total entregado. Se aplica AL FINAL de la composicion (dentro de la rama de
        // `u_FieldSky`), asi que lo que se ve ES el pixel real, no otra rama. (x_x)
        if (u_OrgField.w > 0.2 && u_OrgField.w < 0.3) {
            lightCol = vec3(dot(cielo, ORG_LUM), dot(aporte, ORG_LUM), dot(total, ORG_LUM));
        }


        // [DELTA] LUMINA (2026-10-21): EL TINTE DEL BLOQUE.
//
// EL BUG (reportado por el General): 'el agua, iluminada solo por nuestras luces, se pone GRIS; no
// adquiere el color de nuestras luces ni lo combina con su color azulado'.
//
// LA CAUSA (una linea): el sprite del AGUA es GRIS a proposito (en vanilla el tinte del bioma lo
// colorea: la luz de vanilla es BLANCA, asi que el agua sale azul). En nuestro camino, cuando manda
// el CAMPO, el termino de bloque de vanilla (que lleva el tinte: Color.rgb * blockTerm) se
// REEMPLAZA por nuestra irradiancia SIN el tinte => el agua se queda con su sprite gris => GRIS. Y el
// mismo bug afecta a cualquier bloque con tinte (la hierba, las hojas).
//
// EL ARREGLO: la irradiancia del campo se tiñe con el color del bloque, A MEDIA FUERZA
// (mix(1, tint, 0.5)). Al 100% (el producto puro) el agua se apagaria muchisimo (su tinte es
// 0,2/0,4/0,9) y la hierba con una antorcha quedaria verde sucio. Al 50% el agua COMBINA el color de
// nuestras luces con su azulado (que es lo que pidio el General) sin perder brillo, y la hierba
// recupera su verde. Los bloques SIN tinte (la piedra) no cambian: su tint es blanco. La luz de
// VANILLA va teñida al 100 %, que es como es vanilla.
        // [DELTA] (2026-11-17, noche 3) OJO: aqui habia `lightCol = ... + max(Color.rgb*blockTerm*tono,
        // propio)` DESPUES de la composicion nueva. Se quito: la autoridad la decide la cobertura
        // (arriba) y dos asignaciones seguidas dejaban la segunda mandando (y con `max`, que es
        // justo lo que mata la sombra). (x_x)
        // [DELTA] F-SUN (2026-10-19): la parte de CIELO, suelta, para el fragment. Es la UNICA parte
        // de la luz que la sombra del sol puede apagar (el termino de bloque es de las antorchas y no
        // le importa el sol). Con el campo apagado (`u_FieldSky <= 0.5`) no hay separacion => 0 =>
        // la sombra del sol no se aplica (el kill-switch deja el mundo como estaba).
        vSkyPart = Color.rgb * skyTerm;
    } else {
        lightCol = Color.rgb * sample_lightmap2(Sampler2, Position.a).rgb;
    }
    // [DELTA] LUMINA 2.0 P2 (2026-11-18): EL INSTRUMENTO DE LA COBERTURA, AL FINAL.
    //
    // POR QUE AQUI Y NO JUNTO AL BRICK: la composicion reescribe `lightCol` (`min(total, 1)`), asi que
    // pintarlo antes dejaba la luz normal y el modo 6 parecia no hacer nada. Costo una corrida.
    //
    // COLORES INEQUIVOCOS (la version anterior mezclaba el brillo y se confundia con los modos 4 y 5):
    //   VERDE PURO = el vertice leyo el BRICK.
    //   AZUL PURO  = cayo al ATLAS de secciones.
    if (u_OrgField.w > 5.5 && u_OrgField.w < 6.5) {
        // [DELTA] LUMINA 2.0 P2 (2026-11-18): EL INSTRUMENTO QUE DISTINGUE LOS DOS FALLOS.
        //
        // "Todo azul" (no hay cobertura) tiene DOS causas posibles y se ven identicas:
        //   (a) la franja de etiquetas esta VACIA (las escrituras del compute no llegan) => R = 0;
        //   (b) las etiquetas estan escritas y NO casan (la clave esta mal)            => R = 1, G = 0;
        //   (c) todo bien                                                              => R = 1, G = 1.
        // Sin separarlas se persigue el bug equivocado (ya paso dos veces).
        ivec3 bp = ivec3(floor((preWavePos + CameraWorldPos) / 8.0));
        uint clave = orgBrickClave(bp);
        uint bslot = orgBrickSlotDe(clave);
        uint leido = orgBrickTagDe(texelFetch(Sampler11, orgBrickTagTexel(bslot), 0));
        uint esperado = orgBrickEtiqueta(clave);
        lightCol = vec3(leido != 0u ? 1.0 : 0.0, leido == esperado ? 1.0 : 0.0, 0.0);
    }
    vertexColor = vec4(lightCol, Color.a);
    texCoord0 = UV0 * UV_INV;
    worldPos = pos.xyz;

    uint packed = (uint(UV2.y) << 16) | (uint(UV2.x) & 0xFFFFu);
    // [DELTA] FASE A TAMIZ (2026-12-24): repeticion del quad greedy (ver `GreedySeccion`). (o_-)
    vTileRepeat = ((packed & 0x02000000u) != 0u)
            ? vec2(float((packed >> 26u) & 7u) + 1.0, float((packed >> 29u) & 7u) + 1.0)
            : vec2(1.0);
    vec2 midCoord = vec2(float(packed & 0xFFFu), float((packed >> 12u) & 0xFFFu)) / 4095.0;
    vec2 texMinMid = texCoord0 - midCoord;
    tileAM.zw = abs(texMinMid) * 2.0;
    tileAM.xy = min(texCoord0, midCoord - texMinMid);
}
