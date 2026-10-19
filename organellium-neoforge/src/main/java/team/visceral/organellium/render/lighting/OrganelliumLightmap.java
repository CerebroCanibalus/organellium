// [DELTA] L4 (2026-10-19): NUESTRO LIGHTMAP -- generado, no transformado.
// Ver docs/plans/luz-fases.md (L4) y docs/plans/roadmap-vulkan-y-memoria.md (§10).
//
// QUE ES EL LIGHTMAP Y POR QUE SOMOS NOSOTROS QUIENES TENEMOS QUE ESCRIBIRLO
//   El lightmap de vanilla es una tabla de 16x16 texeles: un texel por cada combinacion de
//   (nivel de bloque, nivel de cielo). Los shaders lo muestrean POR VERTICE con las coordenadas de luz
//   de ese vertice, asi que esa tabla ES la funcion de respuesta de toda la iluminacion de la escena.
//   Vanilla la llena con SU curva (sus tablas de brillo, su oscurecimiento ambiental, su respuesta no
//   lineal y su TEMPERATURA de color: calido al mediodia, azulado de noche).
//
// DIFERENCIA CLAVE CON LA VERSION ANTERIOR (que el General rechazo, con razon):
//   Antes se TRANSFORMABAN los texeles de vanilla (se les quitaba el tono y se les aplicaba gamma).
//   Eso es DERIVAR: la forma de la curva seguia siendo la de vanilla. Esto GENERA los 256 texeles con
//   NUESTRA formula: nuestra curva, nuestro peso de bloque, nuestro ambiente, nuestro techo.
//
// LO QUE ESTO DESBLOQUEA (el motivo real de hacerlo, no un capricho):
//   El crossfade existia para deshacer la luz de vanilla. Existia porque el lightmap de vanilla le da
//   MUCHO peso al nivel de bloque => una antorcha COLOCADA ya esta en ese nivel Y ADEMAS es una de
//   nuestras fuentes => la misma luz contada dos veces. Con el lightmap nuestro elegimos CUANTO pesa
//   el nivel de bloque (BLOCK_WEIGHT): con el peso bajo, el nivel de vanilla queda de FONDO y la luz
//   real la dan nuestras fuentes, que ya promedian el color de la textura del bloque. => COLOR
//   DIRECTO, y el crossfade deja de ser necesario.
//
// LIMITE ESTRUCTURAL, dicho claro para no prometer de mas:
//   La tabla es 2D (nivelBloque, nivelCielo): NO sabe DE QUE FUENTE viene la luz, asi que NO puede
//   llevar el color de una fuente concreta. Lo que si controla es CUANTA luz aporta cada nivel. El
//   color sigue viniendo del modelo por fragmento, que si sabe cual es la fuente.
//
// COSTO: 256 texeles por frame + una subida de textura de 16x16. Despreciable al lado del terreno.
package team.visceral.organellium.render.lighting;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.texture.DynamicTexture;

/**
 * Genera el lightmap entero con nuestra propia funcion de respuesta.
 *
 * <p>Se aplica <b>despues</b> de {@code updateLightTexture} (que es quien reescribe los 256 texeles
 * cada frame) y antes de dibujar cualquier capa de chunks.
 */
public final class OrganelliumLightmap {

    /** Kill-switch (patron `?` del proyecto: default TRUE, `-D...=false` deja el lightmap de vanilla). */
    public static final boolean ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("organellium.light.lightmap", "true"));

    /**
     * CUANTO PESA EL NIVEL DE BLOQUE. Es la perilla que elimina la doble cuenta.
     *
     * <p>1.0 = el nivel de bloque de vanilla manda igual que en vanilla => una antorcha colocada
     * aporta por el lightmap Y por nuestro modelo (doble). 0.35 = el nivel de vanilla queda de FONDO y
     * la luz real la dan nuestras fuentes, que si tienen color. Bajarlo mas oscurece los emisores que
     * NO tenemos como fuente (mas alla de las K = 8 cercanas).
     */
    private static final float BLOCK_WEIGHT =
            Float.parseFloat(System.getProperty("organellium.light.lightmap.blockWeight", "0.35"));

    /** Peso del CIELO (sol/luna). Es la luz de fondo de la escena; 1.0 = como vanilla. */
    private static final float SKY_WEIGHT =
            Float.parseFloat(System.getProperty("organellium.light.lightmap.skyWeight", "1.0"));

    /** Forma del desvanecido por nivel. >1 oscurece los niveles medios, <1 los sube. */
    private static final float GAMMA_BLOCK =
            Float.parseFloat(System.getProperty("organellium.light.lightmap.gammaBlock", "1.0"));
    private static final float GAMMA_SKY =
            Float.parseFloat(System.getProperty("organellium.light.lightmap.gammaSky", "1.0"));

    /** Piso de luz: nada queda a negro absoluto. */
    private static final float AMBIENT =
            Float.parseFloat(System.getProperty("organellium.light.lightmap.ambient", "0.0"));

    /** Techo: el brillo maximo que puede devolver la tabla. */
    private static final float MAX =
            Float.parseFloat(System.getProperty("organellium.light.lightmap.max", "1.0"));

    private static long applied;

    private OrganelliumLightmap() {
    }

    public static void apply(LightTexture lightTexture, float partialTick) {
        if (!ENABLED || lightTexture == null) {
            return;
        }
        // El `DynamicTexture` es un CAMPO de LightTexture (accesible por AT -- el proyecto ya lo usa en
        // TextureUtil: `lightTex.lightTexture.getId()`). `getPixels()`/`upload()` son de ESE objeto:
        // pedirlos en LightTexture no compila (medido: "cannot find symbol").
        DynamicTexture dynamic = lightTexture.lightTexture;
        if (dynamic == null) {
            return;
        }
        NativeImage img = dynamic.getPixels();
        if (img == null) {
            return;
        }

        // El UNICO dato que se toma del lightmap anterior: el factor de DIA. El texel (bloque 0, cielo
        // 15) es "cielo lleno sin luz de bloque" => su luminancia ES el brillo del sol/luna.
        //
        // Se lee del contenido ANTERIOR (una tabla ya escrita) y no de vanilla, porque vanilla ya no
        // corre: el mixin cancela su computo. Es autoconsistente -- nuestro propio texel (0,15) vale
        // exactamente el factor de dia que escribimos -- asi que se realimenta con UN frame de atraso,
        // que a 60 fps es invisible.
        //
        // El fallback NO es cosmetico: en el primer frame la tabla puede estar en cero, y sin el
        // factor quedaria 0 => mundo a oscuras hasta el segundo frame.
        int probe = luminance(img.getPixelRGBA(0, 15));
        float dayFactor = probe <= 0 ? 1.0f : probe / 255.0f;

        for (int sky = 0; sky < 16; sky++) {
            for (int block = 0; block < 16; block++) {
                // Nuestra respuesta: el cielo es la luz de FONDO, el nivel de bloque es luz LOCAL.
                // Se combinan con max (no suma): una zona al sol no se sobre-ilumina por tener un
                // bloque emisor lejano, y una cueva con antorcha no hereda el sol.
                float b = curve(block, GAMMA_BLOCK) * BLOCK_WEIGHT;
                float s = curve(sky, GAMMA_SKY) * SKY_WEIGHT * dayFactor;
                float v = Math.min(MAX, Math.max(b, s) + AMBIENT);
                int i = Math.max(0, Math.min(255, Math.round(v * 255.0f)));

                // SIN TEMPERATURA: los tres canales iguales. El color de la escena lo pone el modelo
                // por fragmento (que si sabe de que fuente viene la luz).
                // x = nivel de bloque, y = nivel de cielo: es el orden de vanilla (`sky * 16 + block`
                // como indice del buffer => x es el eje rapido).
                img.setPixelRGBA(block, sky, 0xFF000000 | (i << 16) | (i << 8) | i);
            }
        }

        dynamic.upload();
        applied++;
    }

    /** Nuestra curva de nivel: normalizado a 0..1 y elevado a gamma. */
    private static float curve(int level, float gamma) {
        float norm = level / 15.0f;
        return gamma == 1.0f ? norm : (float) Math.pow(norm, gamma);
    }

    private static int luminance(int abgr) {
        // OJO: `getPixelRGBA` de NativeImage devuelve ABGR (nombre historico en vanilla).
        int b = (abgr >>> 16) & 0xFF;
        int g = (abgr >>> 8) & 0xFF;
        int r = abgr & 0xFF;
        return Math.round(0.2126f * r + 0.7152f * g + 0.0722f * b);
    }

    public static String stats() {
        return "lightmap propio: aplicaciones=" + applied + " enabled=" + ENABLED
                + " pesoBloque=" + BLOCK_WEIGHT + " pesoCielo=" + SKY_WEIGHT
                + " gammaBloque=" + GAMMA_BLOCK + " gammaCielo=" + GAMMA_SKY
                + " ambiente=" + AMBIENT + " techo=" + MAX;
    }
}
