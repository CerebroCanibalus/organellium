#version 450

layout(location = 0) in vec3 Position;
layout(location = 1) in vec4 Color;
layout(location = 2) in vec2 UV0;

layout(binding = 0) uniform UniformBufferObject {
   mat4 MVP;
};

layout(location = 0) out vec4 vertexColor;
layout(location = 1) out vec2 texCoord0;
// [DELTA] L2-Vulkan: posicion del fragmento relativa a la camara. En este backend `Position` ya
// viene relativa a la camara (el vertex la transforma con MVP; NO hay ModelViewMat en el UBO)
// => se pasa tal cual, y el uploader Java sube u_DynLight como (src - cam) SIN rotar.
layout(location = 2) out vec3 v_FragViewPos;

void main() {
    gl_Position = MVP * vec4(Position, 1.0);

    vertexColor = Color;
    texCoord0 = UV0;
    v_FragViewPos = Position;
}
