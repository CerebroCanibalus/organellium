#version 450

// [DELTA] MEMORIA (2026-12-10): SIEMBRA DE LA IMAGEN DE COLOR DEL ALBEDO DESDE LA R8.
//
// QUE HACE: por texel, copia la MARCA de la R8 al canal r de la RGBA8 y pone el NEUTRO en gba -
// EXACTAMENTE lo que `SectionAlbedo.activarColor` siembra en la CPU-. Un texel sin marca de subido
// (0, o basura de una imagen que nacio sin limpiar) se deja a CERO: no se inventa color ni se
// convierte el aire en superficie que refleja.
//
// POR QUE EXISTE: al encender la GI/rebote en caliente la RGBA8 nace vacia; sin sembrarla, el tinte
// y la GI leerian "sin subir" hasta que cada seccion se rebarrera (miles de frames).
//
// ASCII puro. (^_^)

layout (local_size_x = 64) in;

// La R8 que era la activa (solo la marca).
layout (binding = 0, r8ui) readonly uniform uimage2D origen;

// La RGBA8 nueva (marca en r, color en gba).
layout (binding = 1, rgba8ui) uniform writeonly uimage2D destino;

layout (push_constant) uniform ExpandPush {
    uint ancho;
    uint alto;
} pc;

void main() {
    uint i = gl_GlobalInvocationID.x;
    if (i >= pc.ancho * pc.alto) {
        return;
    }
    ivec2 xy = ivec2(int(i % pc.ancho), int(i / pc.ancho));
    uint marca = imageLoad(origen, xy).r;
    // 224..239 = tine con color ; 240..255 = subido y neutro. Fuera de ahi no hay dato.
    // El destino es ARGB como el de siempre: rgb = NEUTRO (lo que `activarColor` siembra en la
    // CPU), alfa = la marca.
    imageStore(destino, xy, marca >= 224u ? uvec4(127u, 127u, 127u, marca) : uvec4(0u));
}
