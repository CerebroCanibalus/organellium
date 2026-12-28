// [DELTA] CULLING 2.0 (2026-12-20) - F5: cull por frame de particulas con presupuesto e histeresis.
package net.vulkanmod.render.culling;

import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.AABB;

/**
 * [DELTA] CULLING 2.0 (2026-12-20) - Cull de particulas en el render, no al nacer.
 *
 * <p>La particula existe y simula; si no se ve (frustum, Hi-Z fresco) o no cabe en el presupuesto
 * del frame, se deja de dibujar ESE frame y se cuenta. Nunca se descarta al `add` por la mirada de
 * la camara (P1/P2). (o_O)</p>
 *
 * <p>[DELTA] F5 medicion (2026-12-20): ademas del cull, esta clase publica una linea
 * `[cull particulas]` cada ~3 s con `vivas_max`, `ticks_sim` y el tiempo CPU medido de
 * `ParticleEngine.tick`/`render`, para juzgar el coste de simulacion con numero y no de oido. (o_-)</p>
 */
public final class ParticleCull {

    public static final boolean ON = CullFlags.PARTICLES;

    private static int lastFrameToken = Integer.MIN_VALUE;
    private static int budgetActual;
    private static int budgetBase;
    private static int drawnFrame;
    private static int testedFrame;

    // ---- medicion de simulacion (siempre que la sonda este ON) (o_-)
    private static long ventanaInicio;
    private static long tickNs, renderNs, tickMaxNs, renderMaxNs;
    private static long tickLlamadas, renderLlamadas;
    private static long vivasMax, ticksSimulados, addTotal, addDescartadas, frameDescartadas, dibujadas;

    private ParticleCull() {
    }

    /** Presupuesto con histeresis: sube x1,5 con cola y baja de a poco. Puro (test). (o_-) */
    public static final class Presupuesto {
        private final int base;
        private final int maximo;
        private int actual;

        public Presupuesto(int base, int maximo) {
            this.base = Math.max(0, base);
            this.maximo = Math.max(this.base, maximo);
            this.actual = this.base;
        }

        public int ajustar(int cola) {
            if (this.base <= 0) {
                return 0;
            }
            if (cola > this.actual) {
                int subida = Math.max(1, this.actual / 2); // x1,5
                this.actual = Math.min(this.maximo, this.actual + subida);
            } else if (cola < this.actual / 2) {
                int bajada = Math.max(1, this.actual / 4);
                this.actual = Math.max(this.base, this.actual - bajada);
            }
            return this.actual;
        }

        public int actual() {
            return this.actual;
        }

        public int base() {
            return this.base;
        }
    }

    /** Reinicia el conteo del frame (llamado al HEAD de ParticleEngine.render). (o_-) */
    public static void beginFrame(int frameToken, int cola) {
        if (!ON) {
            return;
        }
        if (budgetBase != CullFlags.PARTICLE_BUDGET) {
            budgetBase = CullFlags.PARTICLE_BUDGET;
            budgetActual = budgetBase;
        }
        if (frameToken != lastFrameToken) {
            lastFrameToken = frameToken;
            drawnFrame = 0;
            testedFrame = 0;
            if (budgetActual > 0) {
                Presupuesto p = new Presupuesto(budgetBase, budgetBase * 2);
                p.ajustar(cola);
                budgetActual = p.actual();
            }
        }
    }

    /** Test de visibilidad por particula dentro de ParticleEngine.render. (o_-) */
    public static boolean visible(Frustum frustum, AABB aabb) {
        if (!ON) {
            return frustum == null || frustum.isVisible(aabb);
        }
        testedFrame++;
        CullProbe.particulaViva();
        boolean enFrustum = frustum == null || frustum.isVisible(aabb);
        if (!enFrustum) {
            frameDescartadas++;
            CullProbe.particulaDescartadaFrame();
            return false;
        }
        if (!VisibilityState.conservative() && VisibilityState.hizFresh(1) && DepthOcclusion.active()
                && !aabb.hasNaN()
                && DepthOcclusion.hidden(aabb.minX, aabb.minY, aabb.minZ,
                        aabb.maxX, aabb.maxY, aabb.maxZ, 1.0)) {
            frameDescartadas++;
            CullProbe.particulaDescartadaFrame();
            return false;
        }
        if (budgetActual > 0 && drawnFrame >= budgetActual) {
            frameDescartadas++;
            CullProbe.particulaDescartadaFrame();
            return false;
        }
        drawnFrame++;
        dibujadas++;
        CullProbe.particulaDibujadaFrame();
        return true;
    }

    /** Cuenta un `add` y si se descarto (medicion F5; corre tambien en modo legacy). (o_-) */
    public static void nueva(boolean descartada) {
        if (!CullFlags.LOG) {
            return;
        }
        addTotal++;
        if (descartada) {
            addDescartadas++;
        }
    }

    /** [DELTA] F5: coste de ParticleEngine.tick con N particulas vivas. (o_-) */
    public static void registrarTick(long nanos, int vivas, int simuladas) {
        if (!CullFlags.LOG) {
            return;
        }
        tickNs += nanos;
        tickLlamadas++;
        if (nanos > tickMaxNs) tickMaxNs = nanos;
        if (vivas > vivasMax) vivasMax = vivas;
        ticksSimulados += simuladas;
        publicarSiToca();
    }

    /** [DELTA] F5: coste de ParticleEngine.render (incluye el cull por frame). (o_-) */
    public static void registrarRender(long nanos, int vivas) {
        if (!CullFlags.LOG) {
            return;
        }
        renderNs += nanos;
        renderLlamadas++;
        if (nanos > renderMaxNs) renderMaxNs = nanos;
        if (vivas > vivasMax) vivasMax = vivas;
        publicarSiToca();
    }

    private static void publicarSiToca() {
        if (ventanaInicio == 0L) {
            ventanaInicio = System.nanoTime();
            return;
        }
        long ahora = System.nanoTime();
        if (ahora - ventanaInicio < 3_000_000_000L) {
            return;
        }
        double seg = (ahora - ventanaInicio) / 1_000_000_000.0;
        net.vulkanmod.Initializer.LOGGER.info(
                "[cull particulas] {}s ticks={} renders={} vivas_max={} ticks_sim={} "
                        + "tick_ms_media={} tick_ms_max={} render_ms_media={} render_ms_max={} "
                        + "add={} descartadas_add={} descartadas_frame={} dibujadas={} modo={}",
                String.format("%.1f", seg), tickLlamadas, renderLlamadas, vivasMax, ticksSimulados,
                ms(tickLlamadas == 0 ? 0 : tickNs / tickLlamadas), ms(tickMaxNs),
                ms(renderLlamadas == 0 ? 0 : renderNs / renderLlamadas), ms(renderMaxNs),
                addTotal, addDescartadas, frameDescartadas, dibujadas,
                ON ? "cull_frame" : "legacy_add");
        ventanaInicio = ahora;
        tickNs = renderNs = tickMaxNs = renderMaxNs = 0;
        tickLlamadas = renderLlamadas = 0;
        vivasMax = ticksSimulados = 0;
        addTotal = addDescartadas = frameDescartadas = dibujadas = 0;
    }

    private static String ms(long ns) {
        return String.format("%.3f", ns / 1_000_000.0);
    }

    static int drawnFrame() {
        return drawnFrame;
    }
}
