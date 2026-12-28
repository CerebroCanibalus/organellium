#version 460

// [DELTA] TAMIZ T2 MESH (2026-12-25): FRAGMENT de contrato del pipeline task/mesh del terreno.
// Consume las salidas por vertice del mesh shader (`vColor`, `vUv`, `vLight`) sin recursos
// externos para que el pipeline TASK+MESH+FRAGMENT se pueda crear/validar aislado; cuando haya
// hardware con VK_EXT_mesh_shader se sustituye por la integracion con terrain.fsh/LUMINA. (o_-)

layout (location = 0) in vec4 vColor;
layout (location = 1) in vec2 vUv;
layout (location = 2) in vec2 vLight;

layout (location = 0) out vec4 fragColor;

void main() {
    float luz = clamp(vLight.x, 0.0, 1.0);
    fragColor = vec4(vColor.rgb * luz, vColor.a); // (o_-)
}
