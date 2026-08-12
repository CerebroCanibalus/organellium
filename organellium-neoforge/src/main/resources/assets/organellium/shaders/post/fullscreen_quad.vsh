#version 330 core

// Minimal fullscreen pass-through vertex shader.
// Renders a single triangle covering the viewport (NDC space).
// No vertex buffer needed — vertex ID encodes position.

out vec2 v_TexCoord;

void main() {
    // Generate NDC position from vertex ID (0-2)
    // Vertex 0: (-1, -1), Vertex 1: (3, -1), Vertex 2: (-1, 3)
    float x = float((gl_VertexID & 1) << 2) - 1.0;
    float y = float((gl_VertexID & 2) << 1) - 1.0;
    gl_Position = vec4(x, y, 0.0, 1.0);

    // Generate UV from NDC position
    v_TexCoord = vec2((x + 1.0) * 0.5, (y + 1.0) * 0.5);
}
