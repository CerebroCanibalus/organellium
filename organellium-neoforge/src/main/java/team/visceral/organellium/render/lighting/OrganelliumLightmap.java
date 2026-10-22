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
import net.vulkanmod.Initializer;
import team.visceral.organellium.Organellium;

/**
 * Genera el lightmap entero con nuestra propia funcion de respuesta.
 *
 * <p>Se aplica <b>despues</b> de {@code updateLightTexture} (que es quien reescribe los 256 texeles
 * cada frame) y antes de dibujar cualquier capa de chunks.
 */
public final class OrganelliumLightmap {

    /**
     * Kill-switch (patron `?` del proyecto: default TRUE, `-D...=false` deja el lightmap de vanilla).
     *
     * <p>[DELTA] LUMINA (2026-10-21): con el motor LUMINA OFF, tambien se apaga nuestro lightmap
     * =&gt; el juego usa el lightmap de VANILLA entero.</p>
     */
    public static final boolean ENABLED =
            team.visceral.organellium.glue.config.LuminaConfig.engineEnabled()
                    && !"false".equalsIgnoreCase(System.getProperty("organellium.light.lightmap", "true"));

    /**
     * CUANTO PESA EL NIVEL DE BLOQUE <b>PARA LOS CONSUMIDORES QUE NO SON EL TERRENO</b>.
     *
     * <p><b>MEDIDO 2026-10-19 (reportado por el General con captura: "de noche toda la UI — bloques del
     * inventario, texto — se oscurece")</b>: la tabla tiene un consumidor que NO es el mundo — la
     * <b>UI</b> y los <b>items en la mano</b> — y lo usa con el texel <b>(bloque 15, cielo 15)</b>
     * ({@code LightTexture.FULL_BRIGHT} = {@code 0xF000F0}). Vanilla lo deja <b>BLANCO</b> porque su
     * eje de bloque <b>satura</b> en el nivel 15 ({@code getBrightness(15) = 1.0}, y encima lo multiplica
     * por el parpadeo 1.5 ⇒ clamp a 1). Con el eje de bloque en CERO (la particion de C2) ese texel
     * quedaba valiendo solo el CIELO ⇒ de noche valia ~0.2 ⇒ <b>la UI entera se oscurecia</b>.</p>
     *
     * <p><b>El arreglo es de raiz, no un parche al texel</b>: el TERRENO deja de leer el eje de bloque
     * (muestrea la COLUMNA DE CIELO, ver {@code sample_lightmap_sky} en {@code terrain.vsh}) porque el
     * CAMPO es quien lleva los emisores ⇒ no hay doble cuenta, y el eje de bloque queda LIBRE para
     * quien si lo necesita (la UI y las ENTIDADES, que no pueden muestrear el campo todavia = C5).
     * ⇒ peso <b>1.0</b> = como vanilla. (⌒‿⌒)</p>
     */
    private static final float BLOCK_WEIGHT =
            Float.parseFloat(System.getProperty("organellium.light.lightmap.blockWeight", "1.0"));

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
    /** Traza del primer frame: "el mixin no se aplico" y "se aplico pero las escaleras estan en vanilla"
     * se ven IDENTICO en el log (nada). */
    private static boolean traced;
    /** Ultimo valor logueado del texel de FULL_BRIGHT (-1 = todavia no se logueo ninguno). */
    private static int lastFullBright = -1;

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

        // El UNICO dato que se toma de vanilla: el factor de DIA. Y sale de la CURVA DE VANILLA
        // (`ClientLevel.getSkyDarken`, la misma que usa `LightTexture.updateLightTexture` en su linea 85),
        // NO de nuestra propia tabla.
        //
        // POR QUE NO DE NUESTRA TABLA -- error de diseno corregido el 2026-10-19 (reportado por el General
        // con captura: "la noche se ve totalmente iluminada del suelo, no se oscurece en absoluto"): escribir
        // el factor en el texel (0,15) y volver a leerlo al frame siguiente crea un PUNTO FIJO => el valor
        // NUNCA cambia, y la noche queda congelada en el que habia cuando arranco el mod. En el plan quedo
        // escrito como "autoconsistente con un frame de atraso" y era un bug. (o_O)
        float dayFactor = skyDarken();
        float skyMul = skyMultiplier(dayFactor);
        if (!traced) {
            traced = true;
            // Traza del primer frame CON el estado de las perillas. Sin esto, "el mixin no se aplico"
            // (raiz del paquete => descartado en silencio, ver LightTextureMixin) y "se aplico pero las
            // escaleras estan en vanilla" se ven IDENTICO en el log: nada. (o_o)
            Initializer.LOGGER.info("[Lightmap] lightmap PROPIO activo: factorDeDia={} mulCielo={} "
                            + "pesoBloque={} pesoCielo={} noche={} dia={}",
                    dayFactor, skyMul, BLOCK_WEIGHT,
                    SKY_WEIGHT,
                    Organellium.options().quality.nightLuminosity,
                    Organellium.options().quality.dayLuminosity);
        }

        for (int sky = 0; sky < 16; sky++) {
            for (int block = 0; block < 16; block++) {
                // Nuestra respuesta: el cielo es la luz de FONDO, el nivel de bloque es luz LOCAL.
                // Se combinan con max (no suma): una zona al sol no se sobre-ilumina por tener un
                // bloque emisor lejano, y una cueva con antorcha no hereda el sol.
                //
                // [DELTA] C2b (2026-10-19): el multiplicador de CIELO sale de las dos escaleras de
                // jugador (noche hasta "negro puro", dia hasta "sol eterno"), MEZCLADAS por el factor
                // de dia => al atardecer el aporte pasa de una a otra sin escalon visible.
                // [DELTA] C2-fix (2026-10-19): EL EJE DE BLOQUE VUELVE, y con el se arregla la UI. La
                // particion de autoridades es la MISMA (el CAMPO lleva los emisores, esta tabla el
                // CIELO) pero cambio QUIEN la aplica: antes se ponia en CERO aca, y como la tabla es UN
                // objeto compartido eso tambien apagaba el texel que usa la UI (`FULL_BRIGHT` = (15,15))
                // => MEDIDO con captura del General: "de noche toda la UI (bloques del inventario,
                // texto) se oscurece". Ahora el TERRENO es quien ignora el eje de bloque (muestrea la
                // COLUMNA DE CIELO, ver `sample_lightmap_sky` en terrain.vsh) => el eje puede valer
                // como en vanilla y la UI queda BLANCA por construccion, sin ningun caso especial.
                // (⌒‿⌒)
                float b = curve(block, GAMMA_BLOCK) * BLOCK_WEIGHT;
                float s = curve(sky, GAMMA_SKY) * SKY_WEIGHT * dayFactor * skyMul;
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

        // [DELTA] C2-fix: GATE NUMERICO de la UI. El sintoma ("de noche la UI se oscurece") se VE, pero
        // verlo cuesta una corrida; el VALOR del texel que usa la UI (`FULL_BRIGHT` = (15,15)) se puede
        // afirmar en el log: tiene que ser 255 SIEMPRE, a cualquier hora. Se loguea cuando CAMBIA (no
        // por frame: la tabla se reescribe 60 veces por segundo) => una linea por cambio de dia/noche.
        int fullBright = img.getPixelRGBA(15, 15) & 0xFF;
        if (fullBright != lastFullBright) {
            lastFullBright = fullBright;
            Initializer.LOGGER.info("[Lightmap] texel FULL_BRIGHT (bloque 15, cielo 15) = {} / 255 "
                            + "(lo usan la UI y los items; 255 = correcto) | factorDeDia={} mulCielo={} "
                            + "pesoBloque={}",
                    fullBright, dayFactor, skyMul, BLOCK_WEIGHT);
        }
    }

    /** Nuestra curva de nivel: normalizado a 0..1 y elevado a gamma. */
    private static float curve(int level, float gamma) {
        float norm = level / 15.0f;
        return gamma == 1.0f ? norm : (float) Math.pow(norm, gamma);
    }

    /**
     * El factor de dia REAL, de la curva de vanilla: {@code ClientLevel.getSkyDarken} (la misma que usa
     * {@code LightTexture.updateLightTexture}). 1 = dia pleno, ~0,2 = noche, 0 = noche cerrada.
     *
     * <p>Sin nivel (pantalla de menu) devuelve 1: es el maximo, y es lo que hacia vanilla con la tabla
     * recien creada.
     */
    private static float skyDarken() {
        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            if (mc != null && mc.level != null) {
                return net.minecraft.util.Mth.clamp(mc.level.getSkyDarken(1.0F), 0.0F, 1.0F);
            }
        } catch (Throwable ignored) {
            // sin nivel: se cae al maximo
        }
        return 1.0f;
    }

    /** El multiplicador de CIELO de este frame: las dos escaleras de jugador, mezcladas por el dia. */
    private static float skyMultiplier(float dayFactor) {
        int night = 0;
        int day = 0;
        try {
            if (Organellium.options() != null) {
                night = Organellium.options().quality.nightLuminosity;
                day = Organellium.options().quality.dayLuminosity;
            }
        } catch (Throwable ignored) {
            // Antes de que las opciones esten cargadas (o en un entorno sin ellas) se usa vanilla: el
            // multiplicador queda en 1.0, que es el paso 0 de las DOS escaleras.
        }
        return SkyLuminosity.mix(night, day, dayFactor);
    }

    public static String stats() {
        return "lightmap propio: aplicaciones=" + applied + " enabled=" + ENABLED
                + " pesoBloque=" + BLOCK_WEIGHT + " pesoCielo=" + SKY_WEIGHT
                + " gammaBloque=" + GAMMA_BLOCK + " gammaCielo=" + GAMMA_SKY
                + " ambiente=" + AMBIENT + " techo=" + MAX;
    }
}
