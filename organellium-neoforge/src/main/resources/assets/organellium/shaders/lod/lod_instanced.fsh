#version 430 core

// [DELTA] (2026-10-29)
//
// L4: FRAGMENT SHADER INSTANCIADO DEL LOD. Color plano por ahora.
//
// SIN NIEBLA A PROPOSITO, en este primer corte: la niebla del motor se calcula con
// `getFragDistance`/`_linearFog` de fog.glsl y su firma hay que respetarla al milimetro. Anadirla
// antes de ver un solo pixel cambia dos incognitas por una: si sale negro no se sabria si es el
// SSBO, el pipeline o la niebla. Se anade cuando la captura demuestre que la geometria sale. (o_-)
//
// SIN TEXTURA tampoco: no hay bloque superficial ni tinte de bioma todavia (L1.1); el color viene
// de la altura y del agua, y se sustituye sin tocar el vertex shader.

in vec4 v_Color;

out vec4 fragColor;

void main() {
    fragColor = v_Color;
}
