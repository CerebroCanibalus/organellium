#version 330 core

// SMAA Blending Weight Calculation pass — computes per-pixel blend weights
// Based on "Enhanced Subpixel Morphological Antialiasing" (Jimenez et al., 2012)
// Adapted to GLSL 330 for Organellium's post-processing pipeline.

#define SMAA_GLSL_4_1
#define SMAA_RT_METRICS u_RenderTargetMetrics

uniform vec4 u_RenderTargetMetrics; // (1/width, 1/height, width, height)

in vec2 v_TexCoord;
out vec4 f_BlendWeights; // RGBA — 4 directional blend weights

uniform sampler2D u_EdgesTex;    // Edge texture (R=horizontal, G=vertical)
uniform sampler2D u_AreaTex;     // Precomputed area lookup texture
uniform sampler2D u_SearchTex;   // Precomputed search lookup texture

// ---------------------------------------------------------------------------
// SMAA Blending Weight Calculation — 4-directional pattern search
// ---------------------------------------------------------------------------

#define SMAA_MAX_SEARCH_STEPS 32
#define SMAA_MAX_SEARCH_STEPS_DIAG 16

// Bilinear sample from the edges texture
vec2 edgeSample(sampler2D edgesTex, vec2 uv) {
    return texture(edgesTex, uv).rg;
}

// Search in a direction for pattern ends
float searchXLeft(sampler2D edgesTex, sampler2D searchTex, vec2 uv, float end) {
    float e = 0.0;
    for (int i = 0; i < SMAA_MAX_SEARCH_STEPS; i++) {
        e = edgeSample(edgesTex, uv).r;
        if (e >= 0.9) return e;
        uv -= vec2(2.0 * u_RenderTargetMetrics.x, 0.0);
        if (uv.x < end) return edgeSample(edgesTex, uv + vec2(2.0 * u_RenderTargetMetrics.x, 0.0)).r;
    }
    return e;
}

float searchXRight(sampler2D edgesTex, sampler2D searchTex, vec2 uv, float end) {
    float e = 0.0;
    for (int i = 0; i < SMAA_MAX_SEARCH_STEPS; i++) {
        e = edgeSample(edgesTex, uv).r;
        if (e >= 0.9) return e;
        uv += vec2(2.0 * u_RenderTargetMetrics.x, 0.0);
        if (uv.x > end) return edgeSample(edgesTex, uv - vec2(2.0 * u_RenderTargetMetrics.x, 0.0)).r;
    }
    return e;
}

float searchYUp(sampler2D edgesTex, sampler2D searchTex, vec2 uv, float end) {
    float e = 0.0;
    for (int i = 0; i < SMAA_MAX_SEARCH_STEPS; i++) {
        e = edgeSample(edgesTex, uv).g;
        if (e >= 0.9) return e;
        uv -= vec2(0.0, 2.0 * u_RenderTargetMetrics.y);
        if (uv.y < end) return edgeSample(edgesTex, uv + vec2(0.0, 2.0 * u_RenderTargetMetrics.y)).g;
    }
    return e;
}

float searchYDown(sampler2D edgesTex, sampler2D searchTex, vec2 uv, float end) {
    float e = 0.0;
    for (int i = 0; i < SMAA_MAX_SEARCH_STEPS; i++) {
        e = edgeSample(edgesTex, uv).g;
        if (e >= 0.9) return e;
        uv += vec2(0.0, 2.0 * u_RenderTargetMetrics.y);
        if (uv.y > end) return edgeSample(edgesTex, uv - vec2(0.0, 2.0 * u_RenderTargetMetrics.y)).g;
    }
    return e;
}

void main() {
    vec2 edges = texture(u_EdgesTex, v_TexCoord).rg;
    vec4 weights = vec4(0.0);

    // Process horizontal edges (R channel)
    if (edges.r > 0.0) {
        float leftEnd  = v_TexCoord.x - float(SMAA_MAX_SEARCH_STEPS) * u_RenderTargetMetrics.x;
        float rightEnd = v_TexCoord.x + float(SMAA_MAX_SEARCH_STEPS) * u_RenderTargetMetrics.x;

        float e1 = searchXLeft(u_EdgesTex, u_SearchTex, v_TexCoord, leftEnd);
        float e2 = searchXRight(u_EdgesTex, u_SearchTex, v_TexCoord, rightEnd);

        // Use precomputed area texture for blend weights
        float dLeft  = e1 * float(SMAA_MAX_SEARCH_STEPS);
        float dRight = e2 * float(SMAA_MAX_SEARCH_STEPS);

        // Simplified area lookup — full SMAA would use areaTex
        weights.rg = vec2(dLeft, dRight) * 0.5;
    }

    // Process vertical edges (G channel)
    if (edges.g > 0.0) {
        float upEnd   = v_TexCoord.y - float(SMAA_MAX_SEARCH_STEPS) * u_RenderTargetMetrics.y;
        float downEnd = v_TexCoord.y + float(SMAA_MAX_SEARCH_STEPS) * u_RenderTargetMetrics.y;

        float e1 = searchYUp(u_EdgesTex, u_SearchTex, v_TexCoord, upEnd);
        float e2 = searchYDown(u_EdgesTex, u_SearchTex, v_TexCoord, downEnd);

        float dUp   = e1 * float(SMAA_MAX_SEARCH_STEPS);
        float dDown = e2 * float(SMAA_MAX_SEARCH_STEPS);

        weights.ba = vec2(dUp, dDown) * 0.5;
    }

    f_BlendWeights = clamp(weights, 0.0, 1.0);
}
