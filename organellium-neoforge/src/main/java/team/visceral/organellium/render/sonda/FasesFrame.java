// [DELTA] LUMINA PERF (2026-12-21) - DUENO DE LA CPU RESTANTE: una marca por frontera del frame.
//
// POR QUE EXISTE: en `p1-final3` el frame tenia CPU-busy ~0.96 ms y las piezas de `[perfil]`
// (hook, bloom, setup, terreno + upload) solo sumaban ~0.48 ms: la otra mitad caia en un saco sin
// dueno. Este medidor toma `nanoTime` en las fronteras REALES del frame (inicio/fin de CPU-busy
// en FrameTimer, Renderer, GameRenderer, LevelRenderer, Minecraft.tick y las etapas de
// RenderLevelStageEvent) y atribuye el tiempo entre dos marcas consecutivas a la PRIMERA de ellas.
// Cada tramo se llama por la marca que lo abre (o_-).
//
// COMO SE LEE (dos lineas cada 3 s):
//   [fases] 3.0s frames=N | arranque=.. cielo=.. hook_lumina=.. setup_total=.. entidades=..
//           ... submit=<pared> | submit_cpu=.. cpu_busy=.. cpu_est=.. sin_dueno=..
//   [fases] fuera | update_display=.. preinit=.. tareas_y_tick=.. tick_cliente=..
//           post_tick=.. espera_beginframe=.. | suma_ciclo=..
// `cpu_busy` es tiempo de CPU del hilo de render medido entre INICIO y FIN (igual que `Perf:`);
// `cpu_est` es la suma de los tramos de dentro sustituyendo `submit` por su CPU real (el submit
// bloquea en la espera de GPU, que no es CPU). `sin_dueno = cpu_busy - cpu_est`; si sale ~0 el
// reparto esta cerrado.
//
// COSTE: ~30 `nanoTime` por frame (~1 us) + 4 lecturas de CPU de hilo; con `ON` apagado
// (`static final` = `Perfil.ON`) las ramas se pliegan. ASCII puro. (o_O)
package team.visceral.organellium.render.sonda;

import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import team.visceral.organellium.glue.config.OrganelliumFlags;

public final class FasesFrame {

    /** Mismo interruptor que `Perfil`: `organellium.perfil=true` (archivo del jugador). (o_-) */
    public static final boolean ON = Perfil.ON;

    /**
     * [DELTA] LUMINA PERF (2026-12-21): detalle del pase de terreno (split de `terreno`). Se publica
     * una tercera linea `[fases] terreno | ...` y sin el flag no se toma ningun `nanoTime` de
     * detalle (`static final` = el JIT pliega la rama). (o_-)
     */
    public static final boolean DETALLE = ON && OrganelliumFlags.getBoolean(
            "organellium.fases.detalle", false);

    // ---- MARCAS. Cada una cierra el tramo abierto por la marca anterior; el tramo lleva el
    // nombre de la marca que lo ABRE. No anadir marcas sin anadir nombre y subir N. (o_-)
    /** `FrameTimer.onBeginFrame`: empieza el CPU-busy. Tramo: resto de beginFrame + bind/mouse. (o_-) */
    public static final int INICIO = 0;
    /** `GameRenderer.render` HEAD. Tramo: prologo de render hasta `renderLevel`. (o_-) */
    public static final int G_RENDER_INICIO = 1;
    /** `GameRenderer.renderLevel` HEAD. Tramo: lightTexture, pick, camara, proyeccion, frustum. (o_-) */
    public static final int G_LEVEL_INICIO = 2;
    /** `LevelRenderer.renderLevel` HEAD. Tramo: light updates, fog color/bioma, clear, fog. (o_-) */
    public static final int LR_INICIO = 3;
    /** `LevelRenderer.renderSky` HEAD. Tramo: `renderSky`. (o_-) */
    public static final int SKY_INICIO = 4;
    /** `LevelRenderer.renderSky` RETURN. Tramo: dispatch de AFTER_SKY hasta nuestro handler. (o_-) */
    public static final int SKY_FIN = 5;
    /** Entrada del handler AFTER_SKY (`VulkanDynLightFeed`). Tramo: LUMINA. (o_-) */
    public static final int HOOK_INICIO = 6;
    /** Salida del handler AFTER_SKY. Tramo: resto de dispatch + fog hasta `setupRender`. (o_-) */
    public static final int HOOK_FIN = 7;
    /** `LevelRenderer.setupRender` HEAD. Tramo: setupRenderer + cuerpo vanilla de setupRender. (o_-) */
    public static final int SETUP_INICIO = 8;
    /** `LevelRenderer.setupRender` RETURN. Tramo: hasta `compileSections`. (o_-) */
    public static final int SETUP_FIN = 9;
    /** `LevelRenderer.compileSections` HEAD. Tramo: `compileSections` (vanilla). (o_-) */
    public static final int COMPILE_INICIO = 10;
    /** `LevelRenderer.compileSections` RETURN. Tramo: capa solida (terreno + vanilla). (o_-) */
    public static final int COMPILE_FIN = 11;
    /** Evento AFTER_SOLID_BLOCKS. Tramo: capa cutout_mipped. (o_-) */
    public static final int AFTER_SOLID = 12;
    /** Evento AFTER_CUTOUT_MIPPED_BLOCKS_BLOCKS. Tramo: capa cutout. (o_-) */
    public static final int AFTER_CUTOUT_MIPPED = 13;
    /** Evento AFTER_CUTOUT_BLOCKS. Tramo: bucle de entidades + endBatch. (o_-) */
    public static final int AFTER_CUTOUT = 14;
    /** Evento AFTER_ENTITIES. Tramo: block entities + endBatch. (o_-) */
    public static final int AFTER_ENTITIES = 15;
    /** Evento AFTER_BLOCK_ENTITIES. Tramo: destruccion, outline, debug, particulas solidas, translucido. (o_-) */
    public static final int AFTER_BE = 16;
    /** Evento AFTER_TRANSLUCENT_BLOCKS. Tramo: capa tripwire. (o_-) */
    public static final int AFTER_TRANSLUCENT = 17;
    /** Evento AFTER_TRIPWIRE_BLOCKS. Tramo: particulas translucidas. (o_-) */
    public static final int AFTER_TRIPWIRE = 18;
    /** Evento AFTER_PARTICLES. Tramo: hasta `renderClouds`. (o_-) */
    public static final int AFTER_PARTICLES = 19;
    /** `LevelRenderer.renderClouds` HEAD. Tramo: nubes. (o_-) */
    public static final int CLOUDS_INICIO = 20;
    /** `LevelRenderer.renderClouds` RETURN. Tramo: entre nubes y clima. (o_-) */
    public static final int CLOUDS_FIN = 21;
    /** `LevelRenderer.renderSnowAndRain` HEAD. Tramo: lluvia/nieve. (o_-) */
    public static final int WEATHER_INICIO = 22;
    /** `LevelRenderer.renderSnowAndRain` RETURN. Tramo: hasta AFTER_WEATHER. (o_-) */
    public static final int WEATHER_FIN = 23;
    /** Evento AFTER_WEATHER. Tramo: borde del mundo + debug + cierre de renderLevel. (o_-) */
    public static final int AFTER_WEATHER = 24;
    /** `LevelRenderer.renderLevel` RETURN. Tramo: dispatch de AFTER_LEVEL hasta nuestro handler. (o_-) */
    public static final int LR_FIN = 25;
    /** Evento AFTER_LEVEL. Tramo: bloom (subconjunto conocido) + mano + cierre de renderLevel. (o_-) */
    public static final int AFTER_LEVEL = 26;
    /** `GameRenderer.renderLevel` RETURN. Tramo: doEntityOutline + GUI + pantallas + toasts + flush. (o_-) */
    public static final int G_LEVEL_FIN = 27;
    /** `GameRenderer.render` RETURN. Tramo: fireRenderFramePost + blit hasta `endFrame`. (o_-) */
    public static final int G_RENDER_FIN = 28;
    /** `Renderer.endFrame` HEAD. Tramo: `mainPass.end` hasta `submitFrame`. (o_-) */
    public static final int ENDFRAME_INICIO = 29;
    /** `Renderer.submitFrame` HEAD. Tramo: submit + espera de GPU + present (pared). (o_-) */
    public static final int SUBMIT_INICIO = 30;
    /** `Renderer.submitFrame` RETURN. Tramo: cierre de endFrame (post-submit). (o_-) */
    public static final int SUBMIT_FIN = 31;
    // --- FIN de CPU-busy (FrameTimer.onEndFrameCpu HEAD). A partir de aqui: fuera de CPU-busy.
    /** `FrameTimer.onEndFrameCpu` HEAD. Tramo: updateDisplay + vuelta de runTick. (o_-) */
    public static final int FIN = 32;
    /** `Renderer.preInitFrame` HEAD. Tramo: espera de fences + subidas del frame. (o_-) */
    public static final int PREINIT_INICIO = 33;
    /** `Renderer.preInitFrame` RETURN. Tramo: runAllTasks + sonido (hasta tick o beginFrame). (o_-) */
    public static final int PREINIT_FIN = 34;
    /** `Minecraft.tick` HEAD. Tramo: tick de cliente (0..10 por frame). (o_-) */
    public static final int TICK_INICIO = 35;
    /** `Minecraft.tick` RETURN. Tramo: hasta el siguiente tick o `beginFrame`. (o_-) */
    public static final int TICK_FIN = 36;
    /** `Renderer.beginFrame` HEAD. Tramo: `vkWaitForFences` + acquire de imagen. (o_-) */
    public static final int BEGINFRAME_INICIO = 37;
    /** `renderSectionLayer` HEAD. Tramo: submit del terreno de ESA capa (suma = Perfil.TERRENO). (o_-) */
    public static final int CAPA_INICIO = 38;
    /** Tras `worldRenderer.renderSectionLayer`. Tramo: cuerpo vanilla de la capa hasta el evento. (o_-) */
    public static final int CAPA_FIN = 39;
    public static final int N = 40;

    private static final String[] NOMBRE = {
        "arranque", "render_prologo", "camara_frustum", "nucleo_pre", "cielo", "sky_dispatch",
        "hook_lumina", "post_hook", "setup_total", "pre_compile", "compile_sections", "pre_capa",
        "capa_cutout_mipped", "capa_cutout", "entidades", "block_entities", "basura_y_translucido",
        "capa_tripwire", "particulas_translucidas", "pre_nubes", "nubes", "post_nubes", "clima",
        "post_clima", "borde_y_debug", "dispatch_after_level", "mano_y_cierre", "gui", "post_render",
        "mainpass_end", "submit", "post_submit", "update_display", "preinit", "tareas_y_tick",
        "tick_cliente", "post_tick", "espera_beginframe", "terreno", "resto_capa"
    };

    private static final long CADA_NS =
            Math.max(500L, Long.getLong("organellium.fases.cadaMs", 3000L)) * 1_000_000L;

    // ---- DETALLE DEL PASE DE TERRENO (solo con DETALLE; ver plan-cpu F1 / plan-gpu G0). (o_-)
    // `muerta` + `opaca` + `translucida` PARTEN las llamadas a `renderSectionLayer` (suman = `terreno`).
    // `bind`, `tabla`, `lista` y `fade` son SUBCONJUNTOS de las capas reales (se publican aparte).
    /** Capa que `allowedRenderTypes` rechaza (SOLID/CUTOUT/TRIPWIRE con uniqueOpaqueLayer). (o_-) */
    public static final int D_MUERTA = 0;
    /** Capa opaca real (CUTOUT_MIPPED; CUTOUT tambien si se compacta). (o_-) */
    public static final int D_OPACA = 1;
    /** Capa translucida real (TableDraw la rechaza: camino CPU). (o_-) */
    public static final int D_TRANSLUCIDA = 2;
    /** `bindBuffers` + `uploadAndBindUBOs` por area. (o_-) */
    public static final int D_BIND = 3;
    /** `TableDraw.draw`: grabar compute cull + barreras + draw indirecto por area. (o_-) */
    public static final int D_TABLA = 4;
    /** `buildDrawBatchesInternal`/`Direct`: construir la lista indirecta en CPU. (o_-) */
    public static final int D_LISTA = 5;
    /** Segundo bucle de `fadeSplit` (incluye su lista: solapa con `lista`). (o_-) */
    public static final int D_FADE = 6;
    public static final int D_N = 7;
    private static final String[] D_NOMBRE = {
        "muerta", "opaca", "translucida", "bind", "tabla", "lista", "fade"};

    /** Cuentas por frame del detalle (no son ms). (o_-) */
    public static final int C_CAPAS = 0;
    public static final int C_MUERTAS = 1;
    public static final int C_OPACAS = 2;
    public static final int C_TRANSLUCIDAS = 3;
    public static final int C_AREAS = 4;
    public static final int C_TABLAS = 5;
    public static final int C_LISTAS = 6;
    public static final int C_N = 7;
    private static final String[] C_NOMBRE = {
        "capas", "muertas", "opacas", "translucidas", "areas", "tablas", "listas"};

    private static final long[] D_SUMA = new long[D_N];
    private static final long[] C_SUMA = new long[C_N];

    private static final java.lang.management.ThreadMXBean TMX =
            java.lang.management.ManagementFactory.getThreadMXBean();
    private static final boolean CPU_OK = TMX.isCurrentThreadCpuTimeSupported();

    private static final long[] SUMA = new long[N];   // ns acumulados en la ventana por tramo
    private static long tPrev;
    private static int idPrev = -1;
    private static long tUltimoInicio;
    private static long ventana;
    private static long frames;
    private static long cpuInicio;
    private static long cpuSubmitInicio;
    private static long cpuSubmitAcum;
    private static long cpuBusyAcum;

    private FasesFrame() {
    }

    /** Lectura de reloj para las marcas; no hace nada si la sonda esta apagada. (o_-) */
    public static void marca(int id) {
        if (!ON) {
            return;
        }
        marcaEn(id, System.nanoTime());
    }

    /** Lectura de reloj para el detalle del terreno; 0 si el detalle esta apagado (sin coste). (o_-) */
    public static long tDet() {
        return DETALLE ? System.nanoTime() : 0L;
    }

    /** Suma un tramo de detalle a partir de su `tDet()`. (o_-) */
    public static void sumaDet(int id, long t0) {
        if (!DETALLE || t0 == 0L) {
            return;
        }
        long d = System.nanoTime() - t0;
        if (d > 0L && d < 1_000_000_000L) {
            D_SUMA[id] += d;
        }
    }

    /** Cuerpo de `sumaDet` con duracion inyectada (lo usan los gates). (o_-) */
    static void sumaDetEn(int id, long nanos) {
        if (id >= 0 && id < D_N && nanos > 0L) {
            D_SUMA[id] += nanos;
        }
    }

    /** Incrementa una cuenta del detalle del terreno (capas, areas, tablas...). (o_-) */
    public static void cuentaDet(int id) {
        if (DETALLE) {
            C_SUMA[id]++;
        }
    }

    /** Cuerpo de `marca` con reloj inyectable (lo usan los gates). (o_-) */
    static void marcaEn(int id, long ahora) {
        if (id < 0 || id >= N) {
            return;
        }
        if (tPrev != 0L) {
            long d = ahora - tPrev;
            if (d > 1_000_000_000L) {
                reiniciarParaTest();   // una pausa no es un frame (mismo criterio que Perfil) (o_-)
            } else {
                SUMA[idPrev] += d;
            }
        }
        if (id == INICIO) {
            if (tUltimoInicio != 0L) {
                frames++;
            } else if (ventana == 0L) {
                ventana = ahora;
            }
            tUltimoInicio = ahora;
            if (CPU_OK) {
                cpuInicio = TMX.getCurrentThreadCpuTime();
            }
        } else if (id == FIN) {
            if (CPU_OK && cpuInicio != 0L) {
                long c = TMX.getCurrentThreadCpuTime();
                if (c > 0L) {
                    cpuBusyAcum += c - cpuInicio;
                }
            }
        } else if (id == SUBMIT_INICIO) {
            cpuSubmitInicio = CPU_OK ? TMX.getCurrentThreadCpuTime() : 0L;
        } else if (id == SUBMIT_FIN) {
            if (CPU_OK && cpuSubmitInicio != 0L) {
                long c = TMX.getCurrentThreadCpuTime();
                if (c > 0L) {
                    cpuSubmitAcum += c - cpuSubmitInicio;
                }
            }
        }
        tPrev = ahora;
        idPrev = id;
        if (id == INICIO && frames > 0 && ahora - ventana >= CADA_NS) {
            publicar(ahora);
        }
    }

    /** Traduce una etapa de `RenderLevelStageEvent` a su marca. (o_-) */
    public static void etapa(RenderLevelStageEvent.Stage stage) {
        if (!ON || stage == null) {
            return;
        }
        if (stage == RenderLevelStageEvent.Stage.AFTER_SKY) {
            marca(HOOK_INICIO);
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_SOLID_BLOCKS) {
            marca(AFTER_SOLID);
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_CUTOUT_MIPPED_BLOCKS_BLOCKS) {
            marca(AFTER_CUTOUT_MIPPED);
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS) {
            marca(AFTER_CUTOUT);
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_ENTITIES) {
            marca(AFTER_ENTITIES);
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_BLOCK_ENTITIES) {
            marca(AFTER_BE);
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            marca(AFTER_TRANSLUCENT);
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_TRIPWIRE_BLOCKS) {
            marca(AFTER_TRIPWIRE);
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_PARTICLES) {
            marca(AFTER_PARTICLES);
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_WEATHER) {
            marca(AFTER_WEATHER);
        } else if (stage == RenderLevelStageEvent.Stage.AFTER_LEVEL) {
            marca(AFTER_LEVEL);
        }
    }

    /** Reinicia la ventana (lo llama `Perfil.reiniciar()` al empezar el barrido). (o_-) */
    public static void reiniciar() {
        if (!ON) {
            return;
        }
        reiniciarParaTest();
    }

    /** Cuerpo de `reiniciar` sin el gate (lo usan los gates). (o_-) */
    static void reiniciarParaTest() {
        tPrev = 0L;
        idPrev = -1;
        tUltimoInicio = 0L;
        ventana = 0L;
        frames = 0L;
        cpuInicio = 0L;
        cpuSubmitInicio = 0L;
        cpuSubmitAcum = 0L;
        cpuBusyAcum = 0L;
        java.util.Arrays.fill(SUMA, 0L);
        java.util.Arrays.fill(D_SUMA, 0L);
        java.util.Arrays.fill(C_SUMA, 0L);
    }

    /**
     * true si el tramo esta DENTRO del CPU-busy que mide FrameTimer (entre INICIO y FIN). Los de
     * fuera son los que corren entre el fin de un frame y el inicio del siguiente. (o_-)
     */
    private static boolean esDentro(int id) {
        return id != FIN && id != PREINIT_INICIO && id != PREINIT_FIN
                && id != TICK_INICIO && id != TICK_FIN && id != BEGINFRAME_INICIO;
    }

    /** La CPU estimada de un tramo a partir de sumas crudas: dentro de CPU-busy con submit en CPU. (o_-) */
    static float cpuEstimadoMs(long[] suma, long frames, long cpuSubmitNs) {
        if (frames <= 0) {
            return 0f;
        }
        long total = 0L;
        for (int i = 0; i < N; i++) {
            if (esDentro(i) && i != SUBMIT_INICIO) {
                total += suma[i];
            }
        }
        total += cpuSubmitNs;
        return total / (float) frames / 1_000_000.0f;
    }

    static float msPorFrame(long ns, long frames) {
        return frames <= 0 ? 0f : ns / (float) frames / 1_000_000.0f;
    }

    private static void publicar(long ahora) {
        float seg = (ahora - ventana) / 1_000_000_000.0f;
        float cpuBusy = msPorFrame(cpuBusyAcum, frames);
        float cpuSubmit = msPorFrame(cpuSubmitAcum, frames);
        float cpuEst = cpuEstimadoMs(SUMA, frames, cpuSubmitAcum);
        long totalCiclo = 0L;
        for (int i = 0; i < N; i++) {
            totalCiclo += SUMA[i];
        }

        StringBuilder sb = new StringBuilder(512);
        sb.append(String.format(java.util.Locale.ROOT, "[fases] %.1fs frames=%d |", seg, frames));
        for (int i = 0; i < N; i++) {
            if (esDentro(i)) {
                sb.append(String.format(java.util.Locale.ROOT, " %s=%.2f", NOMBRE[i],
                        msPorFrame(SUMA[i], frames)));
            }
        }
        sb.append(String.format(java.util.Locale.ROOT,
                " | submit_cpu=%.2f cpu_busy=%.2f cpu_est=%.2f sin_dueno=%.2f",
                cpuSubmit, cpuBusy, cpuEst, cpuBusy - cpuEst));
        net.vulkanmod.Initializer.LOGGER.info(sb.toString());

        StringBuilder sb2 = new StringBuilder(256);
        sb2.append(String.format(java.util.Locale.ROOT, "[fases] fuera |"));
        for (int i = 0; i < N; i++) {
            if (!esDentro(i)) {
                sb2.append(String.format(java.util.Locale.ROOT, " %s=%.2f", NOMBRE[i],
                        msPorFrame(SUMA[i], frames)));
            }
        }
        sb2.append(String.format(java.util.Locale.ROOT, " | suma_ciclo=%.2f",
                msPorFrame(totalCiclo, frames)));
        net.vulkanmod.Initializer.LOGGER.info(sb2.toString());

        // [DELTA] LUMINA PERF (2026-12-21): detalle del pase de terreno (solo con DETALLE). `muerta` +
        // `opaca` + `translucida` particionan `terreno`; `bind`/`tabla`/`lista`/`fade` son subconjuntos. (o_-)
        if (DETALLE) {
            StringBuilder sb3 = new StringBuilder(320);
            sb3.append(String.format(java.util.Locale.ROOT, "[fases] terreno |"));
            for (int i = 0; i < D_N; i++) {
                sb3.append(String.format(java.util.Locale.ROOT, " %s=%.2f", D_NOMBRE[i],
                        msPorFrame(D_SUMA[i], frames)));
            }
            sb3.append(String.format(java.util.Locale.ROOT, " |"));
            for (int i = 0; i < C_N; i++) {
                sb3.append(String.format(java.util.Locale.ROOT, " %s=%.1f", C_NOMBRE[i],
                        frames > 0 ? C_SUMA[i] / (float) frames : 0.0f));
            }
            net.vulkanmod.Initializer.LOGGER.info(sb3.toString());
        }

        frames = 0L;
        cpuSubmitAcum = 0L;
        cpuBusyAcum = 0L;
        ventana = ahora;
        java.util.Arrays.fill(SUMA, 0L);
        java.util.Arrays.fill(D_SUMA, 0L);
        java.util.Arrays.fill(C_SUMA, 0L);
    }

    // ---- Accesores para tests. (o_-)
    static long sumaParaTest(int id) {
        return SUMA[id];
    }

    static long framesParaTest() {
        return frames;
    }

    // ---- Accesores del detalle del terreno para tests. (o_-)
    static long detalleParaTest(int id) {
        return D_SUMA[id];
    }

    static long cuentaParaTest(int id) {
        return C_SUMA[id];
    }
}
