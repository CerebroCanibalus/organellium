// [DELTA] L4 (2026-10-19): LIGHTMAP NEUTRO -- la causa de que la luz no se viera COLORIDA.
//
// EL PROBLEMA (reportado): "la luz no es colorida, pongo una crying obsidian y en vez de salir azul,
// sale del tono del lightmap".
//
// POR QUE PASA: el lightmap de vanilla NO es blanco -- tiene TEMPERATURA (calido al mediodia, azulado
// de noche, naranja al amanecer). Y MULTIPLICA la textura. Nuestro modelo modula el color DESPUES, asi
// que cuando llega ya esta tenido por el lightmap: la luz de color queda ahogada por un tinte que no
// eligio nadie.
//
// POR QUE NEUTRALIZARLO ES LO CORRECTO (y no un parche): si la luz la provee NUESTRO modelo, el
// lightmap no tiene por que aportar color. Su trabajo es decir CUANTA luz hay (el nivel de bloque y de
// cielo, por texel), no DE QUE COLOR. Con el lightmap neutro, el unico color de la escena viene de la
// fuente que lo emite, que es exactamente lo que se pidio desde el principio.
//
// QUE HACE: lleva cada texel hacia su LUMINANCIA (Rec.709), o sea quita el tono y CONSERVA el brillo.
// No es "poner blanco": es quitar la temperatura. El nivel de luz queda intacto.
//
// COSTO: 256 texeles por frame (16x16) + una subida de textura. Es despreciable al lado del terreno.
package team.visceral.organellium.render.lighting;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.texture.DynamicTexture;

/**
 * Quita la temperatura de color del lightmap de vanilla, conservando su brillo.
 *
 * <p>Se aplica <b>despues</b> de {@code updateLightTexture} (que es quien reescribe los 256 texeles
 * cada frame) y antes de dibujar cualquier capa de chunks.
 */
public final class LightmapNeutralizer {

    /** Kill-switch (patron `?` del proyecto: default TRUE, `-D...=false` lo apaga). */
    public static final boolean ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("organellium.light.neutralLightmap", "true"));

    /** 0 = temperatura de vanilla intacta; 1 = sin tono (luminancia pura). */
    private static final float STRENGTH =
            Float.parseFloat(System.getProperty("organellium.light.neutralLightmap.strength", "1.0"));

    private static long applied;

    private LightmapNeutralizer() {
    }

    public static void apply(LightTexture lightTexture) {
        if (!ENABLED || lightTexture == null) {
            return;
        }
        // El `DynamicTexture` es un CAMPO de LightTexture (accesible por AT -- el proyecto ya lo usa en
        // TextureUtil: `lightTex.lightTexture.getId()`). `getPixels()`/`upload()` son de ESE objeto, no
        // de LightTexture: pedirlos en LightTexture no compila (medido: "cannot find symbol").
        DynamicTexture dynamic = lightTexture.lightTexture;
        if (dynamic == null) {
            return;
        }
        NativeImage img = dynamic.getPixels();
        if (img == null) {
            return;
        }
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                // OJO: `getPixelRGBA` de NativeImage devuelve ABGR (nombre historico en vanilla).
                int abgr = img.getPixelRGBA(x, y);
                int a = (abgr >>> 24) & 0xFF;
                int b = (abgr >>> 16) & 0xFF;
                int g = (abgr >>> 8) & 0xFF;
                int r = abgr & 0xFF;

                int luma = Math.round(0.2126f * r + 0.7152f * g + 0.0722f * b);
                r = Math.round(r + (luma - r) * STRENGTH);
                g = Math.round(g + (luma - g) * STRENGTH);
                b = Math.round(b + (luma - b) * STRENGTH);

                img.setPixelRGBA(x, y, (a << 24) | (b << 16) | (g << 8) | r);
            }
        }
        dynamic.upload();
        applied++;
    }

    public static String stats() {
        return "lightmap neutro: aplicaciones=" + applied + " enabled=" + ENABLED
                + " fuerza=" + STRENGTH;
    }
}
