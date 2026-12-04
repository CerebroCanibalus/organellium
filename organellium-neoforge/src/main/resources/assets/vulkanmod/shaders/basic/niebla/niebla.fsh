#version 450

// [DELTA] (2026-10-30) - Module: neoforge
//
// EL PASE DE LA NIEBLA (la niebla evaluada en la GPU, una sola vez, sobre TODA la imagen).
// Ver docs/plans/niebla-gpu.md.
//
// QUE HACE: lee el color del mundo y la profundidad, reconstruye el punto del mundo de cada
// pixel, y compone con el PERFIL de la niebla:
//     banda     = smoothstep(inicio, fin, distancia)
//     altura(y) = min(1, exp(-(y - ref)/H))      (ref = el ojo o la capa = el suelo)
//     densidad  = banda · altura(y)
//     out       = scene · (1 - densidad) + aire · densidad
//
// Y LA LUZ (N3-SIMPLE): el color del aire lleva la luz que irradia la niebla (el campo de luz de
// nuestro motor, el near tier). La niebla que te rodea se tiñe con la luz de donde estas.
//
// EL MODELO (el MISMO que el de `Niebla.perfil` en Java: dos formulas = dos sitios donde
// equivocarse). OJO: la banda es un SMOOTHSTEP, no una integral fisica. MEDIDO 30-10: la
// exponencial (T = exp(-tau)) es muchisimo mas empinada al principio (llega al 50 % de niebla en
// el 15 % de la banda) y con ella NO SE PUEDE tener a la vez "el campo de juego limpio" y "el muro
// de niebla al borde de la vista". El plan (6.2) lo dice: "T = 1 - densidad (el perfil, no un sigma
// fisico)"; la parte fisica es la del VOLUMEN (la luz dentro de la niebla).
//
// POR QUE EL INTEGRAL Y NO "la distancia" (la version anterior): con la distancia sola, el CIELO
// (que esta en el plano lejano) recibiria la densidad a ras de suelo => el cielo entero seria un
// muro de niebla. Aqui la caida por altura se aplica al PUNTO (el pixel), no a la direccion.
//
// EL RAYO, SIN MATRICES (MEDIDO 30-10): la inversa de la vista-proyeccion NO esta disponible en el
// pase (`VRenderSystem.getMVP()` sale en CERO ahi y su inversa en NaN => el pase fallaba y no habia
// niebla). Con los ANGULOS de la camara (yaw/pitch) y el FOV, el rayo sale del NDC; y la DISTANCIA
// sale de la linealizacion estandar de la profundidad (los mismos numeros A/B que usa el AA del
// vendor). Sin matrices => no hay nada que pueda llegar a cero.

layout(binding = 0) uniform UBO {
    // x = enabled (1 = el pase aplica la niebla), y = `inicio` (bloques), z = `fin` (bloques),
    // w = `H` (la escala de la caida por altura en bloques; 0 = sin caida).
    vec4 NieblaParams;
    // rgb = el color del aire (la niebla ya oscurecida por el dial de "ominoso"),
    // a = el modo de depuracion (0 = normal).
    vec4 NieblaAire;
    // xyz = la posicion de la camara (mundo), w = la REFERENCIA de la caida por altura (el ojo o la
    // capa = el suelo).
    vec4 NieblaCamara;
    // x = yaw, y = pitch (radianes), z = tan(FOV/2), w = el aspecto (ancho/alto).
    vec4 NieblaRayo;
    // x = A, y = B: la linealizacion (dist = B/(d - A)). z = el plano lejano.
    vec4 NieblaAB;
    // [DELTA] (2026-10-30) N3-SIMPLE: EL CAMPO DE LUZ (el near tier de nuestro motor). Los MISMOS
    // nombres que usa el terreno => los resuelve `Uniforms` por nombre. `u_OrgField.xyz` es el
    // origen de la caja RELATIVO A LA CAMARA (por eso el punto que se le pasa al campo es relativo
    // tambien) y `u_OrgField.w` es el flag de habilitado.
    vec4 u_OrgField;
    vec4 u_OrgFieldSec;
    // [DELTA] (2026-10-30) N3-SIMPLE: LA LUZ QUE IRRADIA LA NIEBLA. x = la FUERZA (0 = apagada =>
    // la niebla sale exactamente como sin luz), y = el ALCANCE (bloques).
    vec4 NieblaLuz;
    // [DELTA] (2026-11-01) FASE 3: LA DISPERSION SOLAR (Henyey-Greenstein). NieblaSol = xyz = la
    // direccion AL sol (mundo, Y arriba), w = la anisotropia (g). NieblaSolColor = rgb = el color
    // del sol, w = la fuerza (0 = de noche). AL FINAL, en el MISMO orden que el espejo del UBO
    // (`NieblaPipeline$FragUbo`): los dos tienen que coincidir al byte.
    vec4 NieblaSol;
    vec4 NieblaSolColor;
};

// El COLOR del mundo (la copia del frame) y la PROFUNDIDAD (la copia).
layout(binding = 1) uniform sampler2D Sampler0;
layout(binding = 2) uniform sampler2D Sampler1;
// [DELTA] (2026-10-30) N3-SIMPLE: el ATLAS DEL CAMPO DE LUZ (el near tier), en el slot 6 (el mismo
// que usa el terreno => el include se usa tal cual).
layout(binding = 6) uniform usampler2D Sampler6;

// [DELTA] (2026-10-30) N3-SIMPLE: el camino de lectura del campo de luz (el MISMO include que el
// terreno: el anillo del atlas y la mascara de la caja estan aqui, no duplicados).
#include "organellium_field.glsl"

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

/**
 * El NDC DE PANTALLA: `+1` ARRIBA, `-1` ABAJO, `-1` izquierda, `+1` derecha.
 *
 * <p>[DELTA] (2026-10-30) OJO: el quad del pase es `uv = {(0,1),(2,1),(0,-1)}` con
 * `pos = {(-1,-1),(3,-1),(-1,3)}` =&gt; uv.y = 1 en el clip y = -1 =&gt; **uv.y crece HACIA ABAJO**
 * (la convencion de Vulkan). Con `ndc = uv*2-1` el ndc.y = -1 queda ARRIBA =&gt; el rayo apuntaba al
 * reves y la niebla se aplicaba AL CIELO (MEDIDO 30-10 con el modo debug 2: el cielo salia CYAN =
 * niebla opaca y el suelo ROJO = sin niebla).</p>
 */
/**
 * [DELTA] (2026-11-01) LA INTEGRAL DE UNA DENSIDAD EXPONENCIAL EN LA ALTURA, EN FORMA CERRADA.
 *
 * <p>EL MODELO (docs/plans/niebla-gpu.md 5c): la densidad del aire a la altura y es
 * {@code D * exp2(-k * (y - h))}; la niebla de un pixel es la INTEGRAL de esa densidad a lo largo
 * del rayo. Esa integral tiene forma cerrada (la matematica es publica: iq,
 * `iquilezles.org/articles/fog/`; la tecnica de dos capas, la de Community Shaders, GPL-3.0 => aqui
 * se reimplementa la MATEMATICA, no se copia el codigo).</p>
 *
 * <p>{@code lineIntegral(x)} = el PROMEDIO de {@code exp2(-x*t)} en t de 0 a 1 = (1-exp2(-x))/x.
 * Cerca de x = 0 (los rayos horizontales) se pierde precision => el fallback es la serie de
 * Taylor (0,693147 - 0,240227*x).</p>
 */
float lineIntegral(float x) {
    return abs(x) > 0.01 ? (1.0 - exp2(-x)) / x : 0.69314718 - 0.24022651 * x;
}

/**
 * [DELTA] (2026-11-01) LA FASE DE HENYEY-GREENSTEIN (la dispersion hacia el sol).
 *
 * <p>La niebla BRILLA hacia el sol y se apaga a contraluz: es lo que hace que la bruma tenga
 * cuerpo y no sea un velo plano. `g` = la anisotropia (0 = isotropo, 1 = solo hacia delante).</p>
 */
float henyeyGreenstein(float cosTheta, float g) {
    float g2 = g * g;
    float denom = 1.0 + g2 - 2.0 * g * cosTheta;
    return (1.0 - g2) / (4.0 * 3.14159265 * pow(max(denom, 1e-4), 1.5));
}

vec2 ndcPantalla(vec2 uv) {
    return vec2(uv.x * 2.0 - 1.0, 1.0 - uv.y * 2.0);
}

/**
 * El rayo del mundo para un pixel, a partir de los angulos de la camara.
 *
 * <p>[DELTA] (2026-10-30) La convencion de Minecraft, EXPLICITA (sin ambiguedad de signos):
 * el eje Z de Minecraft va HACIA DELANTE (= +Z, no -Z como en OpenGL) y el pitch positivo es
 * ABAJO. La formula anterior (rotaciones encadenadas con -Z) tenia el yaw y el pitch invertidos
 * =&gt; el rayo no miraba donde miraba la camara (y con el NDC invertido, la niebla iba al cielo).</p>
 *
 * <p>adelante = (-sin(yaw)cos(pitch), -sin(pitch), cos(yaw)cos(pitch))</p>
 * <p>derecha  = (-cos(yaw), 0, -sin(yaw))</p>
 * <p>arriba   = cross(derecha, adelante)</p>
 */
vec3 rayoMundo(vec2 ndc) {
    float tanFov = NieblaRayo.z;
    float aspecto = NieblaRayo.w;
    float yaw = NieblaRayo.x;
    float pitch = NieblaRayo.y;
    float cy = cos(yaw);
    float sy = sin(yaw);
    float cp = cos(pitch);
    float sp = sin(pitch);
    vec3 adelante = vec3(-sy * cp, -sp, cy * cp);
    vec3 derecha = vec3(-cy, 0.0, -sy);
    vec3 arriba = cross(derecha, adelante);
    float x = ndc.x * tanFov * aspecto;
    float y = ndc.y * tanFov;
    return normalize(adelante + derecha * x + arriba * y);
}

void main() {
    // [DELTA] (2026-10-31) EL CAMINO CON BLEND (docs/plans/multipass.md, Ruta B).
    //
    // EL MODO -1 EN `NieblaAire.w` = "MEZCLA EN SITIO": el pase NO lee el color del mundo (el
    // BLEND hace la mezcla) => no hace falta la COPIA de pantalla completa del color (~8,3 MB por
    // frame a 1080p) ni su paso por la GPU.
    //
    // POR QUE ES MATEMATICAMENTE LO MISMO: el camino viejo escribe
    //     out = escena*(1-densidad) + aire*densidad
    // y un alpha blend con src=aire y srcAlpha=densidad escribe exactamente eso:
    //     out = src*srcAlpha + dst*(1-srcAlpha) = aire*densidad + escena*(1-densidad)
    // (T = 1-densidad, asi que `escena*T + aire*(1-T)` es lo mismo). O sea: la niebla NO necesita
    // leer el color, y con el blend se puede escribir encima del attachment del mundo.
    //
    // EL ALPHA: el camino viejo escribe `escena.a` (intacto). Con el blend hay que poner los
    // FACTORES DE ALPHA a ZERO/ONE (el alpha del destino no se toca) => igual. Y el shader, en
    // este camino, no escribe el alpha de la fuente con el de la niebla: escribe la DENSIDAD (que
    // es el srcAlpha del blend).
    bool conBlend = NieblaAire.w < -0.5;

    vec4 escena = vec4(0.0);
    if (!conBlend) {
        escena = texture(Sampler0, texCoord);
    }

    // [DELTA] (2026-10-30) EL MODO DE DEPURACION: una sola captura dice TODO lo que hay que
    // saber del pase (si el UBO se sube, si la profundidad llega, si la distancia sale).
    //   R = (1 - profundidad) * 1000  (el relieve; si sale TODO blanco => la profundidad es 0)
    //   G = el flag de "enabled" del UBO (1 = el pase aplica la niebla)
    //   B = la distancia reconstruida / 1000
    if (NieblaAire.w > 0.5) {
        // [DELTA] (2026-11-01) MODO 4: UN COLOR **CONSTANTE** (magenta). No calcula nada: solo
        // pinta. Sirve para responder a la pregunta que el modo 1 no pudo responder (MEDIDO
        // 01-11: el modo 1 NO cambiaba la captura, y no se sabia si era porque el modo esta roto o
        // porque la captura del banco se toma **ANTES** del pase de la niebla). Con el modo 4 la
        // pregunta es de una vez: si la captura sale MAGENTA, la captura incluye el pase (y el modo
        // 1 esta roto); si no sale, la captura se toma antes (y entonces la puerta de imagen del
        // banco no puede juzgar la niebla).
        if (NieblaAire.w > 3.5) {
            fragColor = vec4(1.0, 0.0, 1.0, 1.0);
            return;
        }
        float dd = texture(Sampler1, texCoord).r;
        float dA = NieblaAB.x;
        float dB = NieblaAB.y;
        float dDen = dd - dA;
        float dDist = (abs(dDen) > 1.0e-7) ? (dB / dDen) : 0.0;
        if (NieblaAire.w > 1.5) {
            // [DELTA] (2026-10-30) MODO 2: LA DENSIDAD Y LA ALTURA, pixel a pixel.
            // R = T (1 = sin niebla), G = la densidad, B = la altura de la caida por altura.
            // POR QUE: con la luz el CIELO entero sale naranja y el terreno lejano tambien => hace
            // falta ver si el cielo es niebla (densidad 1) o si lo que se tiñe es otra cosa.
            float dd2 = (dd >= 0.9999) ? NieblaAB.z : dDist;
            vec3 mundo2 = NieblaCamara.xyz + rayoMundo(ndcPantalla(texCoord)) * dd2;
            float banda2 = smoothstep(NieblaParams.y, NieblaParams.z, dd2);
            float altura2 = 1.0;
            if (NieblaParams.w > 0.0) {
                altura2 = min(1.0, exp(-(mundo2.y - NieblaCamara.w) / NieblaParams.w));
            }
            float densidad2 = banda2 * altura2;
            if (NieblaAire.w > 2.5) {
                // [DELTA] (2026-10-30) MODO 3: EL CAMPO DE LUZ EN LA CAMARA (rgb). Si sale negro, el
                // campo no tiene luz ahi (el DATO, no el peso); si sale de color, la luz llega.
                vec3 ext3 = vec3(float(ORG_BOX_X * 16), float(ORG_BOX_Y * 16), float(ORG_BOX_Z * 16));
                vec3 relCam3 = -u_OrgField.xyz;
                vec3 punto3 = u_OrgField.xyz + clamp(relCam3, vec3(8.0), ext3 - vec3(8.0));
                vec4 campo3 = orgFieldMask(punto3);
                fragColor = vec4(campo3.rgb, 1.0);
                return;
            }
            fragColor = vec4(1.0 - densidad2, densidad2, altura2, 1.0);
            return;
        }
        fragColor = vec4(clamp((1.0 - dd) * 1000.0, 0.0, 1.0), NieblaParams.x,
                         clamp(dDist / 1000.0, 0.0, 1.0), 1.0);
        return;
    }

    if (NieblaParams.x < 0.5) {
        // [DELTA] (2026-10-31) Con blend: el srcAlpha = 0 => el destino NO cambia (el mismo
        // "passthrough" que `escena` en el camino viejo).
        fragColor = conBlend ? vec4(0.0) : escena;
        return;
    }

    float d = texture(Sampler1, texCoord).r;

    // La distancia: la linealizacion estandar (los mismos numeros que el AA del vendor).
    //
    // OJO EL SIGNO: `A` es MAYOR que 1 (A = (2·far-near)/(2·(far-near)) => ~1.00001) y `B` es
    // NEGATIVO => `d - A` es NEGATIVO para cualquier profundidad valida => el cociente sale
    // POSITIVO. MEDIDO 30-10: con un `max(d - A, 1e-6)` el signo se rompia (el max lo volvia
    // positivo) => distancia negativa => tau = NaN => el pase fallaba a ratos (la niebla
    // "parpadeaba" a unos metros del jugador). NADA de max aqui: solo se protege el denominador
    // cuando es de verdad cero (el cielo).
    float A = NieblaAB.x;
    float B = NieblaAB.y;
    float dist = 4096.0;
    float denom = d - A;
    if (abs(denom) > 1.0e-7) {
        dist = B / denom;
    }
    // El cielo (d = 1.0) no tiene geometria: su "distancia" es el plano lejano.
    // [DELTA] (2026-11-01) `esCielo`: el cielo tiene SU PROPIO PERFIL (abajo): sin esta marca, el
    // cielo no lleva niebla y sale un corte duro en el horizonte (MEDIDO 01-11).
    bool esCielo = d >= 0.9999;
    if (esCielo) {
        dist = NieblaAB.z;
    }

    // El rayo y el punto del mundo.
    vec2 ndc = ndcPantalla(texCoord);
    vec3 dir = rayoMundo(ndc);
    vec3 mundo = NieblaCamara.xyz + dir * dist;

    // EL PERFIL (docs/plans/niebla-gpu.md, 6.1): la banda en la distancia.
    float banda = smoothstep(NieblaParams.y, NieblaParams.z, dist);
    if (banda <= 0.0) {
        // [DELTA] (2026-10-31) Con blend: srcAlpha = 0 => el destino no cambia.
        fragColor = conBlend ? vec4(0.0) : escena;
        return;
    }

    // LA CAIDA POR ALTURA: la REFERENCIA (el ojo o la capa = el suelo), no el ojo. MEDIDO 30-10: con
    // la referencia en el ojo, la caida era un artefacto de la altura de la camara (el terreno salia
    // 3,5x mas denso y el paisaje era un muro blanco). El `min(1, ...)` hace que POR DEBAJO de la
    // referencia la niebla sea la de diseno (ni mas densa: si lo fuera, `T` saldria negativo).
    float H = NieblaParams.w;
    float altura = 1.0;
    if (H > 0.0) {
        altura = min(1.0, exp(-(mundo.y - NieblaCamara.w) / H));
    }

    // LA DENSIDAD Y SU TRANSMITANCIA (antes de la luz: la luz los usa).
    float densidad = banda * altura;
    float T = 1.0 - densidad;

    // [DELTA] (2026-11-01) FASE 2: LA NIEBLA DE ALTURA (el modelo de Community Shaders: dos capas
    // exponenciales integradas en forma cerrada). El perfil viejo de arriba (la densidad evaluada
    // SOLO en el punto del pixel) daba un MURO plano: todo lo que apunta hacia abajo, a cualquier
    // distancia, tenia la misma densidad => un velo uniforme, no una atmosfera.
    //
    // EL MODELO NUEVO: la niebla de un pixel es la INTEGRAL de la densidad del aire a lo largo del
    // rayo (`lineIntegral`): un rayo que mira hacia el valle acumula mas niebla que uno que mira al
    // cénit, y el gradiente sale SOLO (no hace falta el factor por altura del perfil viejo).
    //
    // LAS DOS CAPAS (los dos "estratos"): la capa 1 tiene la base en la REFERENCIA (el suelo: el
    // mar de niebla en el valle) y la capa 2 en el OJO (la niebla que te sigue). Los dos son los
    // dos looks del dial `organellium.fog.capa`, pero como ESTRATOS superpuestos (no como un
    // interruptor). Sus densidades van en `NieblaLuz.z` y `.w` (el N3 solo usa `.x` e `.y`).
    // CON D1 = 0 (el dial `organellium.fog.densidad` a 0) => el perfil VIEJO (para el A/B).
    float D1 = NieblaLuz.z;
    float D2 = NieblaLuz.w;
    if (D1 > 0.0 || D2 > 0.0) {
        // El tramo con niebla: **DESDE LA CAMARA** (no desde `inicio`). MEDIDO 01-11: con la capa
        // atada a `inicio` (la puerta de DISTANCIA de la banda) el efecto salia SOLO en las nubes
        // (a miles de bloques) y en ningun bloque: los de menos de `inicio` no acumulaban nada y
        // los de mas ya estaban saturados por la banda. La capa de altura es una DENSIDAD DEL AIRE
        // (no un filtro de distancia): su puerta es la ALTURA, no la distancia => el "mar de niebla"
        // tiene que poder verse en el valle que tienes delante.
        float lenNiebla = dist;
        // La altura del ORIGEN del tramo (la camara), no la del pixel: la niebla se acumula desde
        // donde empieza el rayo, no desde donde acaba.
        float y0 = NieblaCamara.y;
        float k = 1.0 / max(H, 1.0e-3);     // la escala de la caida (1/H)
        float integral = 0.0;
        if (D1 > 0.0) {
            // La capa de la CAPA (la base = la referencia: el suelo bajo la camara).
            float o1 = D1 * exp2(-k * max(y0 - NieblaCamara.w, 0.0));
            integral += o1 * lineIntegral(k * dir.y) * lenNiebla;
        }
        if (D2 > 0.0) {
            // La capa del OJO (la base = la altura de la camara: la niebla que te sigue).
            float o2 = D2 * exp2(-k * max(y0 - NieblaCamara.y, 0.0));
            integral += o2 * lineIntegral(k * dir.y) * lenNiebla;
        }
        // LA UNION con la banda de distancia (la que esconde el borde del mundo): las dos
        // atenuaciones se multiplican (la luz que llega pasa por las dos).
        float TAltura = exp2(-integral);
        T = (1.0 - banda) * TAltura;
        densidad = 1.0 - T;
    }

    // [DELTA] (2026-11-01) EL CIELO CON SU PROPIO PERFIL (docs/plans/niebla-gpu.md 5b).
    //
    // EL PROBLEMA (MEDIDO 01-11): el cielo NO tiene geometria => su profundidad es 1.0 => el punto
    // reconstruido cae al PLANO LEJANO, muy por debajo del suelo => `altura` se satura a 1 para
    // los rayos que miran hacia abajo y cae a ~0 para los que miran hacia arriba => **la densidad
    // salta de 1 a 0 justo en el horizonte** => un CORTE DURO (el cielo salia (126,165,252) y la
    // banda de niebla (148,171,226), justo una encima de otra).
    //
    // EL ARREGLO: el cielo lleva un perfil PROPIO, POR ELEVACION (como el FOG_SKY de vanilla): la
    // densidad es 1 EN EL HORIZONTE (continuo con el terreno ya velado => sin corte) y cae a 0 en el
    // cenit. `NieblaAB.w` = K = el seno de la elevacion al que el cielo queda limpio (0 = el cielo
    // lleva niebla siempre; 0,5 = limpio a ~30 grados).
    //
    // OJO: el vacio POR DEBAJO del horizonte (donde no hay geometria) tambien es "cielo" (d = 1.0)
    // => con `dir.y < 0` la elevacion es 0 => densidad 1 => ese muro sigue velando el borde del
    // mundo (que es lo que tiene que hacer).
    //
    // Y EL CIELO SUSTITUYE a la banda (no compite con ella): la banda es la que esconde el BORDE
    // DEL MUNDO (la geometria), y el cielo no tiene borde => si se combinaran, el cielo saldría
    // totalmente velado (la banda llega a 1 en el plano lejano). MEDIDO 01-11: con la combinacion
    // por `max`, el 73 % de los pixeles cambiaba (el cielo entero era el color del aire).
    if (esCielo) {
        // [DELTA] (2026-11-01) EL PERFIL DEL CIELO, **LINEAL** (no un smoothstep): MEDIDO 01-11
        // con un smoothstep salia una BANDA BLANCA dura en el horizonte (el color del aire de la
        // nieve es blanco) y con un rayo ROSA encima (la dispersion solar, que aqui no toca: el
        // resplandor del cielo es del shader del cielo, no de la niebla). Un lineal desde el
        // horizonte (1) al cenit (0) es el degradado CONTINUO de vanilla (su FOG_SKY es
        // cilindrico => la niebla del cielo cae despacio hacia arriba).
        float elev = max(dir.y, 0.0);
        float kCielo = max(NieblaAB.w, 0.01);
        float dCielo = clamp(1.0 - elev / kCielo, 0.0, 1.0);
        densidad = dCielo;
        T = 1.0 - densidad;
    }

    // [DELTA] (2026-10-30) N3-SIMPLE: LA LUZ QUE IRRADIA LA NIEBLA (nuestro motor, el near tier).
    vec3 aire = NieblaAire.rgb;
    if (NieblaLuz.x > 0.0 && u_OrgField.w > 0.0) {
        // LA DISPERSION: la luz que llega al ojo POR la niebla es la que hay por dispersar, y la
        // dispersa la niebla => el peso es la PROPIA NIEBLA (su opacidad, 1-T). Sin niebla no hay
        // luz dispersada (por eso el termino va con (1-T) y no con la distancia).
        //
        // OJO (MEDIDO 30-10, lo reporto el General): con el peso (1-T) el tinte era MAXIMO donde
        // la niebla es opaca (el horizonte) => "el suelo se ilumina de naranja al acercarme a las
        // antorchas". Lo pedido es que la LUMINA irradie el FOG CERCANO (la niebla que te
        // envuelve). El peso `densidad * T` es maximo en densidad 0,5 (la BANDA) y CERO en la
        // niebla opaca (alla ya no hay nada que disperse la luz de tu antorcha: la ilumina el
        // cielo). El tinte total sale multiplicado otra vez por (1-T) en el mix de abajo => el
        // maximo acaba en la banda.
        //
        // LA LUZ ES LA DE DONDE ESTAS: el near tier en el punto de la camara (relativo a la camara
        // = el origen; el box del campo tambien es relativo a la camara). Asi la niebla que te
        // envuelve se ve iluminada con la luz de tu sitio (una antorcha al lado => la niebla de al
        // lado se ve naranja) sin que el horizonte se pinte (alla ya no hay niebla que disperse).
        //
        // EL PUNTO DE MUESTREO: la CAMARA, proyectada al interior de la caja del campo.
        //
        // POR QUE NO EL (0,0,0) DE TRAS: `blockWorld` es la posicion RELATIVA A LA CAMARA => el
        // (0,0,0) es la camara. Y la caja del campo esta anclada a la SECCION DEL JUGADOR, no a la
        // camara => si la camara esta muy por encima del jugador (espectador en vuelo) puede quedar
        // FUERA de la caja => `orgFieldMask` devolveria CERO (rel < 0) y la luz de la niebla seria
        // exactamente 0, sin ningun aviso.
        //
        // EL CLAMP (MEDIDO 30-10, un bucle entero): clampear el (0,0,0) => `u_OrgField.xyz + (8,8,8)`
        // => un punto en la ESQUINA de la caja, a ~70 bloques de la camara (la camara esta en el
        // centro) => ahi no hay luz de las antorchas (su alcance es 15) => el campo sale NEGRO.
        // Lo que hay que clampear es la POSICION RELATIVA DE LA CAMARA: si esta dentro de la caja
        // (el caso normal) el punto ES la camara (la identidad => se lee la luz de donde estas); si
        // esta fuera, se lee la muestra del borde mas cercano. El margen de 8 bloques es la longitud
        // del fade del borde => fade = 1 (sin el, el borde attenuaria la luz a la mitad).
        vec3 ext = vec3(float(ORG_BOX_X * 16), float(ORG_BOX_Y * 16), float(ORG_BOX_Z * 16));
        vec3 relCam = -u_OrgField.xyz;
        vec3 punto = u_OrgField.xyz + clamp(relCam, vec3(8.0), ext - vec3(8.0));
        vec4 campo = orgFieldMask(punto);
        aire += campo.rgb * campo.a * (densidad * T) * NieblaLuz.x;
    }

    // [DELTA] (2026-11-01) FASE 3: LA DISPERSION SOLAR (Henyey-Greenstein). La niebla BRILLA hacia
    // el sol y se apaga a contraluz: es lo que le da cuerpo a la bruma (sin esto es un velo plano).
    // La direccion y el color son LOS DEL MOTOR (`SunDirectional`, el mismo sol que el terreno) y la
    // fuerza es 0 de noche. La fase HG se normaliza con 1/(4*pi): el pico (hacia el sol) es ~0,8
    // con g = 0,6 => con la fuerza por defecto (0,3) el resplandor llega a ~0,24 del color del aire.
    // [DELTA] (2026-11-01) **NO AL CIELO**: MEDIDO 01-11, la dispersion sobre el cielo pintaba una
    // FRANJA ROSA (el color del sol sobre la banda blanca del aire). El resplandor del sol en el
    // cielo es del shader del cielo (el `FogSunDir` del vendor), no de la niebla => aqui solo se
    // aplica a la niebla del TERRENO.
    if (!esCielo && NieblaSolColor.w > 0.0 && NieblaSol.w > 0.0) {
        float cosTheta = dot(dir, normalize(NieblaSol.xyz));
        float fase = henyeyGreenstein(cosTheta, NieblaSol.w);
        aire += NieblaSolColor.rgb * fase * NieblaSolColor.w;
    }

    // [DELTA] (2026-10-31) EL CAMINO CON BLEND (docs/plans/multipass.md, Ruta B): con blend, la
    // salida es la FUENTE del blend (el aire y la densidad como srcAlpha) y no la mezcla; el
    // hardware hace la mezcla con el attachment del mundo (que ya esta ahi).
    fragColor = conBlend
        ? vec4(aire, densidad)
        : vec4(escena.rgb * T + aire * (1.0 - T), escena.a);
}
