#version 330 core

// SMAA Edge Detection pass — detects horizontal and vertical edges
// Based on "Enhanced Subpixel Morphological Antialiasing" (Jimenez et al., 2012)
// Adapted to GLSL 330 for Organellium's post-processing pipeline.

#define SMAA_GLSL_4_1
#define SMAA_PRESET_HIGH
#define SMAA_RT_METRICS u_RenderTargetMetrics

uniform vec4 u_RenderTargetMetrics; // (1/width, 1/height, width, height)

in vec2 v_TexCoord;
out vec2 f_Edges; // R = horizontal edge, G = vertical edge

uniform sampler2D u_ColorTex;

// ---------------------------------------------------------------------------
// SMAA Edge Detection (color-based using perceptual redmean difference)
// ---------------------------------------------------------------------------

// Redmean color difference — better than luma for Minecraft's flat colors
float redmeanDistance(vec3 a, vec3 b) {
    float r = (a.r + b.r) * 0.5;
    vec3 diff = a - b;
    return sqrt((2.0 + r) * diff.r * diff.r + 4.0 * diff.g * diff.g + (3.0 - r) * diff.b * diff.b);
}

void main() {
    vec2 texCoord = v_TexCoord;

    // Sample 3x3 neighborhood
    vec3 c = texture(u_ColorTex, texCoord).rgb;
    vec3 l = texture(u_ColorTex, texCoord + vec2(-u_RenderTargetMetrics.x, 0.0)).rgb;
    vec3 r = texture(u_ColorTex, texCoord + vec2( u_RenderTargetMetrics.x, 0.0)).rgb;
    vec3 t = texture(u_ColorTex, texCoord + vec2(0.0, -u_RenderTargetMetrics.y)).rgb;
    vec3 b = texture(u_ColorTex, texCoord + vec2(0.0,  u_RenderTargetMetrics.y)).rgb;

    vec3 tl = texture(u_ColorTex, texCoord + vec2(-u_RenderTargetMetrics.x, -u_RenderTargetMetrics.y)).rgb;
    vec3 tr = texture(u_ColorTex, texCoord + vec2( u_RenderTargetMetrics.x, -u_RenderTargetMetrics.y)).rgb;
    vec3 bl = texture(u_ColorTex, texCoord + vec2(-u_RenderTargetMetrics.x,  u_RenderTargetMetrics.y)).rgb;
    vec3 br = texture(u_ColorTex, texCoord + vec2( u_RenderTargetMetrics.x,  u_RenderTargetMetrics.y)).rgb;

    // Calculate color deltas for horizontal and vertical edges
    float deltaLeft  = redmeanDistance(c, l) + redmeanDistance(c, tl) * 0.5 + redmeanDistance(c, bl) * 0.5;
    float deltaRight = redmeanDistance(c, r) + redmeanDistance(c, tr) * 0.5 + redmeanDistance(c, br) * 0.5;
    float deltaTop    = redmeanDistance(c, t) + redmeanDistance(c, tl) * 0.5 + redmeanDistance(c, tr) * 0.5;
    float deltaBottom = redmeanDistance(c, b) + redmeanDistance(c, bl) * 0.5 + redmeanDistance(c, br) * 0.5;

    // Edge thresholds
    float threshold = 0.05; // SMAA_HIGH preset default
    float maxDelta = max(max(deltaLeft, deltaRight), max(deltaTop, deltaBottom));
    float contrast = maxDelta;

    // Conditional edge detection (only output edge if the contrast is high enough)
    float horizontalEdge = step(threshold, max(deltaLeft, deltaRight)) * contrast;
    float verticalEdge   = step(threshold, max(deltaTop, deltaBottom))  * contrast;

    f_Edges = vec2(horizontalEdge, verticalEdge);
}
