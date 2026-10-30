#version 450

// [DELTA] (2026-10-30) - Module: neoforge
//
// EL PASE DE LA NIEBLA (la niebla evaluada en la GPU, una sola vez, sobre TODA la imagen).
// Ver docs/plans/niebla-gpu.md.
//
// QUE HACE: lee el color del mundo y la profundidad, reconstruye el punto del mundo de cada
// pixel, integra la densidad de la niebla A LO LARGO DEL RAYO y compone:
//     out = scene * T + aire * (1 - T)
//
// EL MODELO (el MISMO que el de `Niebla.perfil` en Java: dos formulas = dos sitios donde
// equivocarse):
//     sigma(y) = sigma0 * exp(-(y - y0) / H)          (la niebla se acumula en los valles)
//     tau(L)   = integral de sigma a lo largo del rayo (la formula exacta, no una aproximacion)
//     tau      = max(0, tau(distancia) - tau(inicio))  (la zona clara de cerca)
//     T        = exp(-tau)
//
// POR QUE EL INTEGRAL Y NO "la distancia": con la distancia sola, el CIELO (que esta en el plano
// lejano) recibiria la densidad a ras de suelo => el cielo entero seria un muro de niebla.
//
// EL RAYO, SIN MATRICES (MEDIDO 30-10): la inversa de la vista-proyeccion NO esta disponible en el
// pase (`VRenderSystem.getMVP()` sale en CERO ahi y su inversa en NaN => el pase fallaba y no habia
// niebla). Con los ANGULOS de la camara (yaw/pitch) y el FOV, el rayo sale del NDC; y la DISTANCIA
// sale de la linealizacion estandar de la profundidad (los mismos numeros A/B que usa el AA del
// vendor). Sin matrices => no hay nada que pueda llegar a cero.

layout(binding = 0) uniform UBO {
    // x = enabled (1 = el pase aplica la niebla), y = `inicio` (bloques), z = `sigma0` (1/bloque),
    // w = `H` (la escala de la caida por altura en bloques; 0 = sin caida).
    vec4 NieblaParams;
    // rgb = el color del aire (la niebla ya oscurecida por el dial de "ominoso").
    vec4 NieblaAire;
    // xyz = la posicion de la camara (mundo), w = la altura de los ojos (y0).
    vec4 NieblaCamara;
    // x = yaw, y = pitch (radianes), z = tan(FOV/2), w = el aspecto (ancho/alto).
    vec4 NieblaRayo;
    // x = A, y = B: la linealizacion (dist = B/(d - A)).
    vec4 NieblaAB;
};

// El COLOR del mundo (la copia del frame) y la PROFUNDIDAD (la copia).
layout(binding = 1) uniform sampler2D Sampler0;
layout(binding = 2) uniform sampler2D Sampler1;

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

/**
 * El rayo del mundo para un pixel, a partir de los angulos de la camara.
 *
 * <p>El espacio de la camara de Minecraft: X a la derecha, Y arriba, Z hacia delante (el vector
 * "hacia donde mira" es -Z en el espacio de la camara). El yaw gira alrededor de Y y el pitch
 * alrededor de X (con el signo de Minecraft: el pitch positivo mira hacia abajo).</p>
 */
vec3 rayoMundo(vec2 ndc) {
    float tanFov = NieblaRayo.z;
    float aspecto = NieblaRayo.w;
    // El rayo en el espacio de la camara (con -Z hacia delante).
    vec3 dir = normalize(vec3(ndc.x * tanFov * aspecto, ndc.y * tanFov, -1.0));
    float yaw = NieblaRayo.x;
    float pitch = NieblaRayo.y;
    // Minecraft: yaw alrededor de Y (el sentido del giro es el inverso al de la vista), pitch
    // alrededor de X con el mismo signo que la rotacion de la camara.
    float cy = cos(yaw);
    float sy = sin(yaw);
    float cp = cos(pitch);
    float sp = sin(pitch);
    // Primero el pitch (en torno a X) y luego el yaw (en torno a Y).
    vec3 r = vec3(dir.x, dir.y * cp - dir.z * sp, dir.y * sp + dir.z * cp);
    return vec3(r.x * cy - r.z * sy, r.y, r.x * sy + r.z * cy);
}

/**
 * La profundidad optica acumulada desde la camara hasta una distancia L, por un rayo cuya
 * componente vertical es `dirY` (bloques por bloque).
 *
 * sigma(y) = sigma0 * exp(-(y - y0)/H)  con  y(t) = y0 + dirY*t
 *   => integral = sigma0 * (1 - exp(-dirY*L/H)) / (dirY/H)     [dirY != 0]
 *   => integral = sigma0 * L                                   [dirY == 0]
 */
float tauHasta(float L, float dirY) {
    if (L <= 0.0) {
        return 0.0;
    }
    float H = NieblaParams.w;
    float sigma0 = NieblaParams.z;
    if (H <= 0.0) {
        return sigma0 * L;                       // sin caida por altura
    }
    float k = dirY / H;
    if (abs(k) < 1.0e-5) {
        return sigma0 * L;                       // rayo horizontal: la densidad es constante
    }
    return sigma0 * (1.0 - exp(-k * L)) / k;
}

void main() {
    vec4 escena = texture(Sampler0, texCoord);

    // [DELTA] (2026-10-30) EL MODO DE DEPURACION: una sola captura dice TODO lo que hay que
    // saber del pase (si el UBO se sube, si la profundidad llega, si la distancia sale).
    //   R = (1 - profundidad) * 1000  (el relieve; si sale TODO blanco => la profundidad es 0)
    //   G = el flag de "enabled" del UBO (1 = el pase aplica la niebla)
    //   B = la distancia reconstruida / 1000
    if (NieblaAire.w > 0.5) {
        float dd = texture(Sampler1, texCoord).r;
        float dA = NieblaAB.x;
        float dB = NieblaAB.y;
        float dDen = dd - dA;
        float dDist = (abs(dDen) > 1.0e-7) ? (dB / dDen) : 0.0;
        fragColor = vec4(clamp((1.0 - dd) * 1000.0, 0.0, 1.0), NieblaParams.x,
                         clamp(dDist / 1000.0, 0.0, 1.0), 1.0);
        return;
    }

    if (NieblaParams.x < 0.5) {
        fragColor = escena;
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
    if (d >= 0.9999) {
        dist = NieblaAB.z;
    }

    // El rayo y el punto del mundo.
    vec2 ndc = texCoord * 2.0 - 1.0;
    vec3 dir = rayoMundo(ndc);
    vec3 mundo = NieblaCamara.xyz + dir * dist;

    // La componente vertical del rayo (bloques por bloque) y la altura del punto.
    float dirY = dir.y;
    float y = mundo.y;

    // La zona clara de cerca: se resta la integral del primer tramo.
    float inicio = NieblaParams.y;
    float tau = max(0.0, tauHasta(dist, dirY) - tauHasta(inicio, dirY));
    float T = exp(-tau);

    vec3 aire = NieblaAire.rgb;
    fragColor = vec4(escena.rgb * T + aire * (1.0 - T), escena.a);
}
