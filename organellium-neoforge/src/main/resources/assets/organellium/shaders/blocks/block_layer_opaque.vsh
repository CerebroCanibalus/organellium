#version 430 core

#extension GL_ARB_shader_draw_parameters : require

#import <organellium:include/fog.glsl>
#import <organellium:include/chunk_vertex.glsl>
#import <organellium:include/chunk_matrices.glsl>
#import <organellium:include/chunk_material.glsl>

out vec4 v_Color;
out vec2 v_TexCoord;

#ifdef USE_LIGHTMAP_DEBUG
out vec4 v_LightDebugColor;
#endif

out float v_MaterialMipBias;
#ifdef USE_FRAGMENT_DISCARD
out float v_MaterialAlphaCutoff;
#endif

#ifdef USE_SUN_DIRECTIONAL
// Q-1: posicion en espacio de vista (la normal por cara se deriva con dFdx/dFdy).
out vec3 v_FragViewPos;
#endif

#ifdef USE_FOG
out float v_FragDistance;
#endif

uniform int u_FogShape;

#ifdef USE_INDIRECT_DRAW
// Indirect draw: region offset is encoded in baseInstance of the DrawElementsIndirectCommand.
// gl_BaseInstanceARB (from GL_ARB_shader_draw_parameters) carries the correct value;
// gl_InstanceID does NOT include baseInstance per the OpenGL spec.
// Camera fractional part is sent via u_CameraFrac uniform.
// u_CameraFrac carries the sub-block camera position for smooth translation.
// No SSBO, no gl_DrawID needed — pure GL 4.3+ multiDrawElementsIndirect.
// Encoding per-axis: X=11 bits (±1024), Y=10 bits (±512), Z=11 bits (±1024).
uniform vec3 u_CameraFrac;
#else
// Legacy path: camera-relative region offset per draw call, set via uniform.
uniform vec3 u_RegionOffset;
#endif

uniform sampler2D u_LightTex; // The light map texture sampler

vec4 _sample_lightmap(sampler2D lightMap, ivec2 uv) {
    // Embeddium stores light coords scaled by 16 (0-240, where 0-15 is the actual light level).
    // Divide by 256.0 to normalize to 0-0.9375, then clamp to valid texel centers within [0.5/16, 15.5/16].
    // WARNING: (uv + 0.5) / 16.0 is WRONG here because uv is in 0-240 range, not 0-15!
    return texture(lightMap, clamp(uv / 256.0, vec2(0.5 / 16.0), vec2(15.5 / 16.0)));
}

uvec3 _get_relative_chunk_coord(uint pos) {
    // Packing scheme is defined by LocalSectionIndex
    return uvec3(pos) >> uvec3(5u, 0u, 2u) & uvec3(7u, 3u, 7u);
}

vec3 _get_draw_translation(uint pos) {
    return _get_relative_chunk_coord(pos) * vec3(16.0);
}

void main() {
    _vert_init();

    // Transform the chunk-local vertex position into world model space.
    // Indirect path: decode integer region offset from gl_BaseInstanceARB, add fractional via uniform.
    // Legacy path: u_RegionOffset carries the full camera-relative offset.
#ifdef USE_INDIRECT_DRAW
    int _enc = gl_BaseInstanceARB;
    int _dx = (_enc & 0x7FF) - 1024;
    int _dy = ((_enc >> 11) & 0x3FF) - 512;
    int _dz = ((_enc >> 21) & 0x7FF) - 1024;
    vec3 translation = vec3(_dx, _dy, _dz) + u_CameraFrac + _get_draw_translation(_draw_id);
#else
    vec3 translation = u_RegionOffset + _get_draw_translation(_draw_id);
#endif
    vec3 position = _vert_position + translation;

#ifdef USE_FOG
    v_FragDistance = getFragDistance(u_FogShape, position);
#endif

    // Transform the vertex position into model-view-projection space
    gl_Position = u_ProjectionMatrix * u_ModelViewMatrix * vec4(position, 1.0);

#ifdef USE_SUN_DIRECTIONAL
    v_FragViewPos = (u_ModelViewMatrix * vec4(position, 1.0)).xyz;
#endif

    // Add the light color to the vertex color, and pass the texture coordinates to the fragment shader
    v_Color = _vert_color * _sample_lightmap(u_LightTex, _vert_tex_light_coord);
    v_TexCoord = _vert_tex_diffuse_coord;

#ifdef USE_LIGHTMAP_DEBUG
    // Diagnostic: red = block light, green = sky light. No block texture influence.
    // Light coords are stored scaled by 16 (0-240), so divide by 240 for 0-1 range.
    v_LightDebugColor = vec4(_vert_tex_light_coord.x / 240.0, _vert_tex_light_coord.y / 240.0, 0.0, 1.0);
#endif

    v_MaterialMipBias = _material_mip_bias(_material_params);
#ifdef USE_FRAGMENT_DISCARD
    v_MaterialAlphaCutoff = _material_alpha_cutoff(_material_params);
#endif
}
