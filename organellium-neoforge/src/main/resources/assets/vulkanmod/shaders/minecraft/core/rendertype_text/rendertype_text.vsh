#version 450

#include "fog.glsl"

layout(location = 0) in vec3 Position;
layout(location = 1) in vec4 Color;
layout(location = 2) in vec2 UV0;
layout(location = 3) in ivec2 UV2;

layout(binding = 0) uniform UniformBufferObject {
   mat4 MVP;
};

layout(binding = 3) uniform sampler2D Sampler2;

layout(location = 0) out vec4 vertexColor;
layout(location = 1) out vec2 texCoord0;
layout(location = 2) out float vertexDistance;
// [DELTA] LUMINA (2026-10-21): EL LIGHTMAP APARTE.
// ANTES: `vertexColor = Color * lightmap` (el lightmap dentro del color del vertice) => el fragment
// no puede distinguir el TONO de la textura de la LUZ que la apagaba. Con el item en la mano eso
// daba un GRIS en la oscuridad (el pixel llegaba al modelo HSV casi negro). Ahora el lightmap viaja
// en su propia salida y el fragment compone los dos.
layout(location = 3) out vec4 lightMapColor;

void main() {
    gl_Position = MVP * vec4(Position, 1.0);

    vertexDistance = fog_distance(Position.xyz, 0);
    lightMapColor = texelFetch(Sampler2, UV2 / 16, 0);
    vertexColor = Color;
    texCoord0 = UV0;
}
