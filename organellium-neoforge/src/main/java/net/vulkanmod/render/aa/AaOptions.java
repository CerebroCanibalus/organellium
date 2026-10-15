// [DELTA] Organellium (2026-10-14): nivel de AA del renderer unificado, expuesto en el
// menu de opciones graficas. FUENTE UNICA que leen todos los gates del AA.
//
// ESCALERA DE MODOS (decision del General 2026-10-14): Off | Bajo | Alto.
// Los dos niveles son MSAA + GAA (la tecnica de SELECCION de Bob Burrough) a distinto
// costo de muestras:
//   0 Off   sin AA (1x, camino vanilla byte-identico)
//   1 Bajo  TAA                      (~1x fill + 1 imagen de historial)
//   2 Medio MorphAA (SMAA+FXAA)      (3 pases a pantalla completa, sin memoria extra)
//   3 Alto  MSAA 8x + MorphAA        (8 muestras/pixel + la cadena encima)
// El costo dominante del SSAA (SxS fill) no existe aca: con MSAA se sombrea 1 vez por
// pixel y el costo real es cobertura/memoria (N muestras).
//
// POR QUE SIN CLASIFICADOR DE PROFUNDIDAD (diagnostico definitivo 2026-10-14, ver
// docs/architecture/aa-gaussian.md 12):
//  1) La SELECCION nunca MEZCLA: copia UNA muestra intacta. En una costura coplanar el
//     pixel queda con el color de un quad (no una banda de medio valor) => la REJILLA
//     por bloque no puede existir, y los bloques quedan NITIDOS por construccion
//     (regla de oro: no se aliasean bloques individuales).
//  2) El gate depth-edge (DepthEdgeAA) estaba ROTO: su ruido (el redondeo con que dos
//     quads COPLANARES interpolan la depth, proporcional al gradiente local) y su senal
//     (el escalon) viven en la MISMA cantidad => todo piso que mata el ruido mata el
//     escalon. Todos los umbrales (0.5 / 1.0 / 2.0) dieron rejilla. Queda DORMIDO
//     (flag organellium.render.depthEdgeAA=true) para diagnostico, con debug modes.
//  3) El "Experimental Bajo" validado por el General (SSAA 2x + IGN + jitter Radial)
//     TAMPOCO tenia clasificador: seleccion pura.
// Los ids viejos del config (SSAA 1..5, MSAA 6..7) se MIGRAN con normalize() para no
// romper configs guardadas ni los flags -Dorganellium.render.aaLevel=6|7 de las docs.
package net.vulkanmod.render.aa;

import java.util.Locale;

public final class AaOptions {

    // Anti-aliasing off.
    public static final int OFF = 0;
    // [DELTA 2026-10-15] ESCALERA FINAL, ordenada por la MEDICION del General (no por teoria):
    //   Bajo  = TAA            -> temporal; arregla bordes Y texturas, ghosting leve
    //   Medio = MorphAA        -> espacial: SMAA (bordes + pesos) + FXAA 3.11 + FUSION (el alfa
    //                             del mapa de bordes de SMAA es el umbral del FXAA) => el
    //                             detector robusto maneja la puerta del FXAA y casi no hay
    //                             falsos positivos. Sin ghosting.
    //   Alto  = MSAA 8x + MorphAA -> el "killer combo": el MSAA da cobertura de geometria
    //                             EXACTA y la cadena cubre lo que el MSAA no puede ver
    //                             (texturas, hojas/pasto). MEDIDO en GTX1060 1080p:
    //                             "practicamente ni noto los dientes de sierra y los FPS
    //                             iguales". El 4x se DESCARTO como tier por "casi no hay
    //                             diferencia de medio" => no justificaba su costo.
    // El 8x corre con patron de sample locations PROPIO (BASE8_*, muestra 0 en el centro):
    // caer al patron estandar del driver reintroduce la linea en cada costura de bloque.
    public static final int BAJO = 1;
    public static final int MEDIA = 2;
    public static final int ALTO = 3;
    public static final int MAX = ALTO;

    // Modos de jitter del frustum: 1:1 con CameraJitter.FrustumSamplingMode del autor
    // (C:\...\GaussianAntialiasing\Assets\CameraJitter.cs, lineas 117-159).
    public static final int JITTER_EQUIRECT = 0;   // 4 esquinas +-0.25px (DEFAULT del autor)
    public static final int JITTER_RANDOM = 1;     // uniforme +-0.5px
    public static final int JITTER_GAUSSIAN = 2;   // gaussiana sigma ~0.25px (el "namesake")
    public static final int JITTER_RADIAL = 3;     // 5 puntos en un circulo r=0.5px, ciclo determinista

    // Dither del resolve (hash del shader de seleccion).
    public static final int DITHER_WHITE = 0;      // rand3dTo1d del autor (ruido blanco)
    public static final int DITHER_IGN = 1;        // interleaved gradient noise (Jimenez)

    private AaOptions() {
    }

    /**
     * [DELTA 2026-10-14] Migracion de ids viejos a la escalera Off/Bajo/Alto:
     *   0 Off, 1 Baja(SSAA2), 2 Media(SSAA3), 3 Alta(SSAA4), 4 ExpBajo, 5 ExpAlto,
     *   6 MSAA4, 7 MSAA2.
     *   -> 0/1/1/2/1/2/2/1  (todo nivel de AA no-Off cae en Bajo o Alto).
     * Asi los configs persistidos y los flags de sesion (-Dorganellium.render.aaLevel=6)
     * siguen funcionando sin sorpresas. Valores desconocidos se clampean al rango.
     */
    public static int normalize(int raw) {
        return switch (raw) {
            case 0 -> OFF;
            case 1 -> BAJO;                // TAA
            case 2 -> MEDIA;               // MorphAA (SMAA+FXAA)
            case 3 -> ALTO;                // MSAA 8x + MorphAA
            default -> Math.max(OFF, Math.min(MAX, raw));
        };
    }

    /**
     * Nivel efectivo del menu (0..MAX). Null-safe: durante el arranque del device el
     * CONFIG puede no estar cargado todavia -> OFF.
     *
     * Override de sesion para PRUEBAS: -Dorganellium.render.aaLevel=N (0..7, ver
     * normalize()) fija el nivel desde el launch sin depender del menu ni del config.
     */
    public static int mode() {
        int forced = Integer.getInteger("organellium.render.aaLevel", -1);
        if (forced >= 0) {
            return normalize(forced);
        }
        try {
            net.vulkanmod.config.Config cfg = net.vulkanmod.Initializer.CONFIG;
            return cfg != null ? normalize(cfg.aaLevel) : OFF;
        } catch (Throwable t) {
            return OFF;
        }
    }

    /** Etiqueta del modo (la usa el menu). CORTA a proposito: el detalle va en description(). */
    public static String label(int mode) {
        return switch (normalize(mode)) {
            case BAJO -> "Bajo";
            case MEDIA -> "Medio";
            case ALTO -> "Alto";
            default -> "Off";
        };
    }

    /** Nombre de la TECNICA del modo (para logs y para la explicacion del menu). */
    public static String technique(int mode) {
        return switch (normalize(mode)) {
            case BAJO -> "TAA";
            case MEDIA -> "MorphAA (SMAA+FXAA)";
            case ALTO -> "MSAA 8x + MorphAA";
            default -> "ninguna";
        };
    }

    /**
     * Explicacion del modo para el TOOLTIP del menu: que tecnica es, COMO funciona y que
     * RECURSOS consume. El menu ya soporta tooltip por VALOR (Option.setTooltip(Function<T,
     * Component>) + getTooltip() aplicado al valor actual), asi que cada nivel explica lo suyo
     * en vez de compartir un texto generico.
     * ASCII puro (cp1252) y sin acentos, como el resto del archivo.
     */
    public static String description(int mode) {
        return switch (normalize(mode)) {
            case BAJO -> """
                    TAA - antialiasing TEMPORAL.
                    Como funciona: acumula varias imagenes de frames anteriores, reproyectadas
                    segun el movimiento de la camara, y las mezcla. Suaviza bordes de geometria
                    Y el detalle fino de las TEXTURAS (lo que el MSAA no puede ver).
                    Costo: BAJO - 1 imagen de historial extra + 1 pase de resolucion.
                    Contra: deja estelas (ghosting) en objetos en movimiento.""";
            case MEDIA -> """
                    MorphAA - SMAA + FXAA, post-proceso sobre la imagen final.
                    Como funciona: SMAA detecta los bordes por patrones y calcula pesos; FXAA
                    los suaviza, y el UMBRAL del FXAA sale del detector de SMAA (por eso casi
                    no emborrona lo que no es un borde real). Sin estelas.
                    Arregla bordes de geometria y parte del detalle de texturas, incluidas
                    hojas y pasto (que el MSAA no toca).
                    Costo: MEDIO - 3 pases a pantalla completa, sin memoria extra.""";
            case ALTO -> """
                    MSAA 8x + MorphAA - la combinacion completa.
                    Como funciona: la geometria se muestrea 8 veces dentro de cada pixel y se
                    promedia al resolver (bordes EXACTOS, sin heuristicas ni falsos positivos);
                    ENCIMA corre la cadena MorphAA, que cubre lo que el MSAA no puede ver: el
                    detalle de las TEXTURAS y las hojas/pasto.
                    Costo: ALTO - 8x memoria y ancho de banda de color y profundidad del mundo
                    (~128 MB a 1080p), aunque se sigue sombreando 1 vez por pixel.
                    MEDIDO en GTX1060 a 1080p: los FPS NO caen respecto del 4x.""";
            default -> """
                    Sin anti-aliasing.
                    Los bordes de la geometria y el detalle fino de las texturas se ven
                    escalonados (aliasing) y titilan al moverse.
                    Costo: ninguno.""";
        };
    }

    /** Costo de FILL del modo = multiplicador de pixeles del render del mundo (SxS). */
    public static int fillCost(int mode) {
        // MSAA: ~1x fill (se sombrea 1 vez por pixel); el costo real es cobertura y
        // memoria (N muestras), no NxN pixeles.
        return 1;
    }

    /**
     * [DELTA v13] true si el nivel es MSAA + seleccion (N muestras del MISMO instante a
     * resolucion nativa, leidas con sampler2DMS en el resolve).
     */
    public static boolean msaa() {
        // [DELTA 2026-10-14] MSAA UNIFORME = tier ALTO. MEDIDO EN CLIENTE ("se ve perfecto"):
        // con el resolve UNIFORME (sin mascara) y SIN jitter, el MSAA 4x reemplaza al SSAA 2x
        // a ~1x fill en vez de 4x pixeles. El "grid" historico NO era el MSAA: era el JITTER
        // sin acumulador (VtuJitter, activo porque el backend quedaba en VTU) + la frontera
        // que creaba la mascara (pixeles promediados vs no promediados).
        return mode() >= ALTO || msaaDiagnosticSamples() > 0;
    }

    /** Muestras del MSAA de diagnostico (2|4|8); 0 si el flag no esta. */
    public static int msaaDiagnosticSamples() {
        int n = Integer.getInteger("organellium.render.msaa", 0);
        // [DELTA 2026-10-15] techo 8 (antes 4): el device soporta 8 muestras y el patron
        // custom de 8 posiciones existe, asi que el "Muy alto" es alcanzable por flag.
        return n >= 2 ? Math.min(8, n) : 0;
    }

    /**
     * [DELTA 2026-10-14] HQAA (cadena SMAA + FXAA + fusion) = la version completa del tier
     * MEDIA. Flag de sesion mientras se integra la plomeria de multi-pase:
     * -Dorganellium.render.hqaa=true. Sin el, MEDIA = FXAA puro.
     */
    public static boolean hqaa() {
        // [DELTA 2026-10-15] ALTO tambien corre la cadena: el tier es MSAA 8x + MorphAA (el
        // "killer combo"). El MSAA pone cobertura de geometria exacta; la cadena pone lo que el
        // MSAA NO puede ver (detalle de TEXTURAS, hojas/pasto). MEDIDO por el General en 8x:
        // "practicamente ni noto los dientes de sierra y los FPS iguales" => "excelente".
        return mode() == MEDIA || mode() == ALTO
                || "true".equalsIgnoreCase(System.getProperty("organellium.render.hqaa", "false"));
    }

    /**
     * [DELTA 2026-10-14] FXAA (tier BAJO, en validacion): post-proceso ESPACIAL, port de HQAA
     * (FXAA 3.11 con luma por canal dominante + spans diagonales). Flag de sesion mientras se
     * mide: -Dorganellium.render.fxaa=true. NO arregla el aliasing de texturas (eso es TAA/MSAA).
     */
    public static boolean fxaa() {
        // [DELTA 2026-10-14] MEDIA ya NO es FXAA suelto: es HQAA (SMAA+FXAA+fusion). El FXAA
        // suelto queda como override de diagnostico (-Dorganellium.render.fxaa=true).
        return "true".equalsIgnoreCase(System.getProperty("organellium.render.fxaa", "false"));
    }

    /**
     * [DELTA 2026-10-14] BAJO = TAA (jitter sub-pixel + historial + reproyeccion por camara +
     * clamping de vecindario). Costo ~1x fill + el historial. Decision del General.
     */
    public static boolean taa() {
        return mode() == BAJO;
    }

    /**
     * [DELTA 2026-10-14] ALTO = SSAA 2x SOLO (decision del General tras medir): el render a
     * 2x con el downsample del present es lo que da el resultado limpio; el GAA (seleccion)
     * quedo DESCARTADO porque a 4 muestras es un dither de 4 niveles (misma familia de
     * artefacto que el MSAA) y el PROMEDIO es un estimador estrictamente mejor. La tecnica
     * del autor solo paga a 16+ capturas, donde el dither ya es fino.
     */
    public static boolean supersample() {
        // [DELTA 2026-10-14] La escalera ya NO usa SSAA: ALTO = MSAA 4x uniforme (mas barato y
        // medido como "perfecto"). El SSAA sigue alcanzable por el override aaSpatial.
        return false;
    }

    /**
     * [DELTA 2026-10-14] Supermuestreo de SESION: -Dorganellium.render.aaSpatial=N (N>=2).
     * Con el activo el mundo renderiza a Sx y el GAA (depth_edge_present) SELECCIONA una de
     * las SxS sub-posiciones por pixel (tecnica del autor; ver aa-gaussian.md). 0 = sin
     * override (escalera normal). Es la puerta del camino SSAA+GAA que quedo dormido al
     * adoptar MSAA, y la base del tier ALTO de la escalera nueva.
     */
    public static int supersampleOverride() {
        String p = System.getProperty("organellium.render.aaSpatial");
        if (p == null) {
            return 0;
        }
        try {
            int n = Integer.parseInt(p.trim());
            return n >= 2 ? Math.min(4, n) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Muestras MSAA del nivel (2|4|8); 0 si el nivel es Off. */
    public static int msaaSamples() {
        // [DELTA 2026-10-15] ALTO = MSAA 8x. Decision del General tras MEDIR en cliente:
        // "practicamente ni noto los dientes de sierra y los FPS iguales" (GTX1060, 1080p).
        // El 4x quedo DESCARTADO como tier porque "casi no hay diferencia de medio" => no
        // justificaba su costo de memoria. El flag de diagnostico puede forzar 2|4|8.
        if (mode() == ALTO) {
            return 8;
        }
        return msaaDiagnosticSamples();
    }

    /**
     * Modo de jitter del frustum (sub-posicion de muestreo por frame). Solo aplica a los
     * caminos SSAA (frustumJitter()); el MSAA no lo usa (sus N muestras son del MISMO
     * instante). Default Radial = la receta del "Experimental Bajo" validado.
     * Override de sesion -Dorganellium.render.aaJitter=equirect|random|gaussian|radial.
     */
    public static int jitterMode() {
        String p = System.getProperty("organellium.render.aaJitter");
        if (p != null) {
            switch (p.trim().toLowerCase(Locale.ROOT)) {
                case "random" -> {
                    return JITTER_RANDOM;
                }
                case "gaussian" -> {
                    return JITTER_GAUSSIAN;
                }
                case "radial" -> {
                    return JITTER_RADIAL;
                }
                case "equirect" -> {
                    return JITTER_EQUIRECT;
                }
                default -> {
                }
            }
        }
        return JITTER_RADIAL;
    }

    /**
     * Dither del resolve. Default IGN (receta del "Experimental Bajo": IGN + jitter
     * Radial). Override: -Dorganellium.render.aaDither=white|ign.
     */
    public static int ditherMode() {
        String p = System.getProperty("organellium.render.aaDither");
        if (p != null) {
            return "ign".equalsIgnoreCase(p.trim()) ? DITHER_IGN : DITHER_WHITE;
        }
        return DITHER_IGN;
    }

    /**
     * true si el nivel pide jitter TEMPORAL del frustum (sub-posicion por frame). El MSAA
     * no lo pide: sus N muestras ya son variedad sub-pixel del MISMO instante; ademas un
     * jitter de frustum sin acumulador temporal mueve la imagen entera entre frames.
     */
    public static boolean frustumJitter() {
        // [DELTA 2026-10-14] BAJO = TAA: el jitter sub-pixel por frame ES su fuente de
        // muestras (sin el, el historial acumularia la MISMA imagen => cero AA).
        return taa();
    }
}
