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

layout (location = 0) in ivec4 Position;
layout (location = 1) in vec4 Color;
layout (location = 2) in uvec2 UV0;
layout (location = 3) in ivec2 UV2;

const float UV_INV = 1.0 / 32768.0;
const vec3 POSITION_INV = vec3(1.0 / 2048.0);

void main() {
    // [DELTA] LUMINA 2.0 P2 (2026-11-18): la cobertura del brick, para el instrumento `w = 6`.
    // Vive en `main` (y no dentro de la rama del cielo) porque el instrumento se pinta AL FINAL, despues
    // de la composicion.
    bool brickUsado = false;
    const vec3 baseOffset = bitfieldExtract(ivec3(gl_InstanceIndex) >> ivec3(0, 16, 8), 0, 8);
    vec4 pos = vec4(fma(Position.xyz, POSITION_INV, ChunkOffset + baseOffset), 1.0);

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
    if (u_OrgField.w > 7.5) {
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
        vec4 fld = orgFieldMaskTerreno(preWavePos);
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
        {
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
        // El termino de BLOQUE de vanilla (el fallback fuera de la caja): `full - sky` es exactamente la
        // parte de bloque (la tabla es max(bloque, cielo) + ambiente => la diferencia es la de bloque).
        vec3 full = sample_lightmap2(Sampler2, Position.a).rgb;
        vec3 blockTerm = max(vec3(0.0), full - skyTerm);
        // [DELTA] R0 (2026-11-24) **EL INSTRUMENTO DEL REEMPLAZO (`u_OrgField.w = 0.5`).**
        // Con `organellium.light.sinVanilla=true` la pata de BLOQUE de vanilla vale cero y el pixel
        // solo recibe nuestro campo (+ el cielo): la foto dice QUE CUBRE. Se mide a MEDIANOCHE; de
        // dia el cielo tapa el hueco y la medida mentiria. Coste con el flag apagado: una
        // comparacion. Plan: `docs/plans/luz-estado-unico.md` 8. (o_-)
        if (u_OrgField.w > 0.25 && u_OrgField.w < 0.75) {
            blockTerm = vec3(0.0);
        }
        // [DELTA] (2026-11-17, noche 8) **AQUI ESTABA `room = 1 - skyTerm` Y YA NO.**
        //
        // MEDIDO (arnes, ON contra OFF en la misma escena): nuestro charco daba 0,721 donde vanilla
        // 0,976, un 26 % menos EN EL CENTRO, y por debajo en todo el radio. La causa eran dos cosas y
        // esta era la grande: `orgPropio` recortaba nuestro aporte a "lo que cabe hasta blanco"
        // (`room = 1 - cielo`) y **vanilla no recorta: SUMA el cielo y satura al final**
        // (`LightTexture.updateLightTexture`: `vector3f1.add(cielo)` y despues `clampColor`). Con la
        // luna a 0,40 el recorte se comia el 40 % del charco. El comentario anterior -"el presupuesto
        // que deja el CIELO"- describia una regla que NO es la de vanilla.
        // Gate: `ComposicionCharcoTest` (el charco no entrega menos luz que el de vanilla). (x_x)
        // [DELTA] (2026-11-16) LA LEY EN DOS PIEZAS (nucleo + cola). Ver `PaseLuz`.
        //
        //   NUCLEO: el circulo de vanilla. La caja (1 muestra por bloque) donde llega, y el lightmap de
        //           vanilla en el resto. La cola NO entra aqui: es de otra frecuencia.
        //   COLA:   lo que pasa de `nivel` bloques. Se SUMA (es aditiva por fisica) y el kernel la acota
        //           (`COLA_MAX`), asi que no puede pintar blanco.
        //
        // LA COMPOSICION ES `mix(vanillaTENIDO, propio, COBERTURA) + cola` (ver el bloque de abajo).
        // El `mix` respeta la autoridad por muestra; la cobertura es 0 donde no hay emisor que alcance
        // (o fuera de la caja) y ahi manda vanilla, que es exacta a 1 bloque y no se degrada.
        vec4 colaLuz = vec4(1.0, 1.0, 1.0, 0.0);   // [DELTA] S3: sin cola (tono neutro)
        // [DELTA] (2026-11-16, tarde) EL TONO: la luz de bloque de vanilla tenida con el COLOR de las
        // fuentes que hay aqui. Es lo que mantiene el color a la distancia sin necesitar un campo fino
        // hasta el horizonte: la FORMA y el detalle son de vanilla (1 bloque, exactos), el COLOR es
        // nuestro. Y como el termino tenido es el mismo dentro y fuera de la caja, no hay costura.
        vec3 tono = orgTinte(orgTonoLuz(fld), ORG_TONO_FUERZA);
        // [DELTA] (2026-11-17, noche 8) **SIN RECORTE: VANILLA SUMA Y SATURA.** Aqui estaba
        // `orgScaleToBudget(nucleo * ORG_GANANCIA, room)` y era el "el charco se ve apagado": recortaba
        // el aporte a `1 - cielo` ANTES de sumarle el cielo, mientras vanilla suma los dos y deja que
        // el `clampColor` del lightmap lo recorte al final. Medido en el arnes: de 0,721 a 0,976 el
        // centro (vanilla), o sea que nos faltaba un 26 % SOLO por el recorte. (o_-)
        // ============ [DELTA] LUMINA 2.0 P1 (2026-11-18) LA LEY MANDA ============
        //
        // El volumen aporta TRES cosas y ninguna es una magnitud inventada:
        //   (1) el NIVEL del emisor dominante  -> `fld.a` (0..1 == nivel 0..15, ver `fieldSample`);
        //   (2) su COLOR (el `tono`) y (3) su SOMBRA, que YA vienen aplicados en `fld.rgb` porque el
        //       horneado escribe `curva(nivel/15) * transmitancia` (`i255` en `field_bake.csh`).
        //
        // UNIDADES (esto costo tres corridas): `fieldSample` YA devuelve el alfa normalizado a 0..1,
        // o sea `nivel/15`. NO se divide otra vez por 255. La version que fallo hacia `fld.a*15/255`
        // => nivel falso de 0,055 => `curva()` ~0,014 => el charco entero a negro (medido: max 0,292
        // y el suelo PLANO a 0,125 con 43 shaders compilados y el cache de SPIR-V limpio). (x_x)
        float nivelN = clamp(fld.a, 0.0, 1.0);                 // nivel/15 del emisor dominante
        // LA AUTORIDAD ES CONTINUA: una rampa de dos niveles evita el canto de un bloque en el borde
        // euclidiano del alcance (el "parche" con la forma del radio del emisor). En nivel 0, nada.
        float autoridad = smoothstep(0.0, 0.10, nivelN);
        // NUESTRA LUZ, en las MISMAS unidades que el TEXEL de vanilla (`orgPropio`: curva + ganancia
        // 1,5 + acabado, menos el suelo). [DELTA] 2026-11-18: antes esto era
        // `luma(fld.rgb) * 1.5`, o sea la tabla PURA: 2,9x menos que lo que vanilla renderiza en los
        // niveles bajos (medido en `sala` con la GI apagada), y el motivo de que el charco muriera a
        // 4-5 bloques. El COLOR ya viene dentro de `fld.rgb` (es el de la fuente dominante del
        // horneado), asi que ahora se conserva el vector entero y no solo su luma.
        vec3 propio = orgPropio(fld.rgb);
        // LA SOMBRA DE LAS ENTIDADES: solo a nuestro aporte (el cielo no lo tapa un mob).
        propio *= orgEntityShadow(preWavePos);
        // LA LEY DE VANILLA LEIDA DEL VERTICE, SIN RECONSTRUIRLA: `blockTerm` es
        // `lightmap(bloque,cielo) - lightmap(0,cielo)`, o sea EXACTAMENTE la parte de bloque del texel
        // con su acabado y su opcion de brillo ya aplicados. Antes se reconstruia con
        // `orgBloqueAmbar(curva(nivel) * 1,5)` y se dejaba fuera el acabado: con `autoridad = 0` el
        // vertice NO daba lo que daba vanilla. Ahora `Color*skyTerm + blockTerm*tono` = vanilla al bit.
        vec3 leyVanilla = blockTerm;
        // EL AMBAR/COLOR SOLO DONDE NO HAY COLOR PROPIO: dentro del volumen manda el color de la
        // FUENTE (una llama de alma es azul, y el ambar de vanilla la volveria violeta); fuera,
        // `leyVanilla` es la tabla de vanilla tal cual, tenida con el tono de las fuentes de aqui.
        vec3 brillo = mix(leyVanilla * tono, propio, autoridad);
        // [DELTA] S5-P1a/P1b (2026-11-22) **LA COMPOSICION CONTINUA: NUESTRA LUZ SIEMPRE, VANILLA
        // SOLO DONDE NO MANDAMOS, Y EL BORDE DE LA CAJA ENTREGA A VANILLA.**
        //
        // EL DEFECTO QUE CIERRA (medido en `halos` y en `lejos-*`): la cola del far tier tenia que
        // GANAR el maximo Y RECLAMAR autoridad para verse, porque esta composicion SUSTITUYE la luz de
        // vanilla. Con ese contrato una cola de 2/255 no se ve; subir la ganancia para que se vea
        // vuelve a pintar el anillo alrededor del pozo (landmine 200); y bajar el umbral de autoridad
        // (3/255) hace que la fuga del gather a traves de un muro reclame autoridad ENTERA y el REBOTE
        // se pinte como luz directa: la sombra desaparece (landmine 195).
        //
        // LA FORMA (y el anillo que evita): la version anterior sumaba `propio` SOLO donde el alfa era
        // exactamente 0. MEDIDO (A/B del charco cenital): eso dejaba un **anillo oscuro** en la
        // transicion del alfa (donde `autoridad` pasa de 1 a 0 el `mix` recorta nuestro aporte y el
        // sumando todavia no entra). Ahora el aporte propio NO se recorta en la transicion:
        //
        //     compuesto = suyo * (1 - autoridad) + propio
        //     brillo    = mix(suyo, compuesto, fade)      // fade: 1 dentro de la caja, 0 en el borde
        //
        //   * donde mandamos (autoridad 1): `propio` (igual que antes, el pozo no se mueve);
        //   * donde no hay emisor que alcance: `suyo + propio` (la cola se SUMA, sin umbral);
        //   * en la transicion: el termino propio es el MISMO a los dos lados => no hay anillo;
        //   * en el borde de la caja: `fade` entrega TODO a vanilla, asi que no hay doble cuenta ni
        //     corte (el `fade` es `orgFieldFade`, la misma formula que el alfa del campo).
        // El contenido de este RGB sin alfa es SOLO la luz directa del far tier (`field_splat.csh`),
        // no el rebote ni la GI. (⌒‿⌒)
        vec3 suyo = leyVanilla * tono;
        vec3 compuesto = suyo * (1.0 - autoridad) + propio;
        brillo = mix(suyo, compuesto, orgFieldFade(preWavePos));
        // EL TINTE DEL BLOQUE, con la misma fuerza de siempre en el campo (50 %: al 100 % el agua se
        // apagaba, ver el comentario de abajo) y al 100 % donde manda vanilla. Continuo en el borde.
        vec3 tinte = mix(vec3(1.0), Color.rgb, mix(1.0, 0.5, autoridad));
        // [DELTA] LUMINA 2.0 P1-fix (2026-11-18): **EL RECORTE VA AQUI, NO EN EL FRAMEBUFFER.**
        //
        // Vanilla recorta el LIGHTMAP a 1 (`clampColor` en `LightTexture.updateLightTexture`) y
        // despues el fragment multiplica por la textura. Nosotros devolviamos `lightCol` sin recortar,
        // asi que la textura multiplicaba un 1,4 y el resultado salia un 40 % mas claro. MEDIDO en la
        // escena de 49 antorchas: luma media 0,717 contra 0,499 de vanilla (1,44x), y 24 % de la
        // plataforma saturada. El factor es exactamente el exceso, y por eso el defecto solo aparecia
        // con MUCHAS luces: con una, `lightCol` pasa de 1 en un charco pequeno.
        // OJO: `tono` ya va dentro de `brillo` (en la pata de vanilla). Multiplicarlo otra vez aqui
        // teñia dos veces nuestro aporte, que ya trae su color del horneado.
        vec3 total = Color.rgb * skyTerm + brillo * tinte;
        // [DELTA] LUMINA 2.0 (2026-11-19, T7) **LA COLA YA NO SE SUMA AQUI: VIAJA AL FRAGMENT CON SU
        // DIRECCION.** Como escalar uniforme no podia sombrear nada (dos caras opuestas recibian lo
        // mismo); en el fragment se aplica contra la normal geometrica del pixel y la cara que mira a
        // la fuente se enciende. La magnitud ya lleva el `(1 - autoridad)` para que el traspaso a
        // vanilla en el borde de la caja siga siendo continuo. (o_-)
        // `min` canal a canal es el MISMO `clampColor` de vanilla (que tambien recorta por canal y
        // despues pasa a gris al 4 %, cosa que `orgAcabado` haria y aqui no hace falta: `leyVanilla`
        // YA viene del lightmap con su acabado hecho).
        lightCol = min(total, vec3(1.0));
        // [DELTA] R0 (2026-11-24) **LOS TRES SUMANDOS DEL PIXEL, EN LOS TRES CANALES.**
        // R = el CIELO (Color * skyTerm), G = NUESTRO brillo (brillo * tinte), B = el total
        // entregado. Se aplica AL FINAL de la composicion (dentro de la rama de `u_FieldSky`), asi
        // que lo que se ve ES el pixel real, no otra rama. Es el instrumento que separa "vale 0,71"
        // de "vale 0". (x_x)
        if (u_OrgField.w > 0.2 && u_OrgField.w < 0.3) {
            // [DELTA] R0 (2026-11-24) **EL SLOT QUE EL VERTICE MUESTREA, Y SU `rel`.** Es el
            // ultimo eslabon: si el slot no es el que calcula la sonda, el dato existe y se lee de
            // otra seccion (por eso la luz no depende del emisor y aparece un resplandor calido de
            // una lava que esta a 150 bloques por debajo).
            //   R = slot / 8000   (el de la seccion de ESTE vertice, el que el muestreo usa)
            //   G = (rel.y) / 320  (el bloque dentro de la caja en Y)
            //   B = (rel.z) / 320
            vec3 relV = preWavePos - u_OrgField.xyz;
            ivec3 secV = ivec3(floor(relV * (1.0 / 16.0))) + ivec3(u_OrgFieldSec.xyz);
            lightCol = vec3(float(orgRingSlot(secV)) / 8000.0,
                    relV.y / float(ORG_BOX_Y * 16), relV.z / float(ORG_BOX_Z * 16));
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
    vec2 midCoord = vec2(float(packed & 0xFFFu), float((packed >> 12u) & 0xFFFu)) / 4095.0;
    vec2 texMinMid = texCoord0 - midCoord;
    tileAM.zw = abs(texMinMid) * 2.0;
    tileAM.xy = min(texCoord0, midCoord - texMinMid);
}
