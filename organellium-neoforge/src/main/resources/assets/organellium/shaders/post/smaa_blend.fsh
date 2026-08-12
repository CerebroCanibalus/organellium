#version 330 core

// SMAA Neighborhood Blending pass — combines the original color with blend weights
// Based on "Enhanced Subpixel Morphological Antialiasing" (Jimenez et al., 2012)
// Adapted to GLSL 330 for Organellium's post-processing pipeline.

#define SMAA_GLSL_4_1
#define SMAA_RT_METRICS u_RenderTargetMetrics

uniform vec4 u_RenderTargetMetrics; // (1/width, 1/height, width, height)

in vec2 v_TexCoord;
out vec4 f_FragColor;

uniform sampler2D u_ColorTex;      // Original scene color
uniform sampler2D u_BlendWeightsTex; // Per-pixel blend weights (RGBA)

void main() {
    vec4 color = texture(u_ColorTex, v_TexCoord);
    vec4 weights = texture(u_BlendWeightsTex, v_TexCoord);

    // Fetch neighbor colors in 4 directions
    vec4 colorLeft  = texture(u_ColorTex, v_TexCoord + vec2(-u_RenderTargetMetrics.x, 0.0));
    vec4 colorRight = texture(u_ColorTex, v_TexCoord + vec2( u_RenderTargetMetrics.x, 0.0));
    vec4 colorUp    = texture(u_ColorTex, v_TexCoord + vec2(0.0, -u_RenderTargetMetrics.y));
    vec4 colorDown  = texture(u_ColorTex, v_TexCoord + vec2(0.0,  u_RenderTargetMetrics.y));

    // Blend horizontally using R and G weights
    vec4 blended = color * (1.0 - weights.r - weights.g)
                 + colorLeft  * weights.r
                 + colorRight * weights.g;

    // Blend vertically using B and A weights
    vec4 colorUpBlended   = texture(u_ColorTex, v_TexCoord + vec2(0.0, -u_RenderTargetMetrics.y));
    vec4 colorDownBlended = texture(u_ColorTex, v_TexCoord + vec2(0.0,  u_RenderTargetMetrics.y));

    // Re-blend with vertical neighbors (simplified SMAA neighborhood blend)
    blended += colorUpBlended   * weights.b * 0.5
            +  colorDownBlended * weights.a * 0.5;

    f_FragColor = vec4(blended.rgb, color.a); // Preserve original alpha
}
