// [DELTA] MEMORIA (2026-12-12) - Module: neoforge
//
// UN CUADRO HORNEADO POR CONTENIDO, NO POR HORNEADO.
//
// QUE PASA HOY: cada cara de cada elemento de cada modelo se hornea a su propio `BakedQuad`, con su
// propio `int[]` de 32 vertices (128 B + cabecera). Dos modelos con la misma geometria, sprite,
// tinte y sombreado acaban con DOS cuadros iguales. Medido en el cliente dev: 89.790 `BakedQuad` y
// 17 MB de `int[]` (vanilla); en un modpack se multiplica.
//
// LA CLAVE ES EL CUADRO MISMO: un mapa abierto de fastutil con una `Strategy` de contenido (hash y
// equals sobre los vertices, el sprite por IDENTIDAD - es un singleton del atlas -, direccion, tinte,
// sombreado y AO). Asi no se anade NI UN objeto por cuadro unico: la clave es el propio valor.
//
// CUANDO ES SEGURO COMPARTIR: despues de que el cuadro este FINAL (todos los flags escritos). El
// enganche esta en `SimpleBakedModel.Builder.add*Face`, que es el ultimo paso antes de que el cuadro
// entre en un modelo. Nadie muta un cuadro despues de eso (los flags se escriben en `FaceBakery`).
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.model;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

import it.unimi.dsi.fastutil.objects.Object2ObjectOpenCustomHashMap;
import it.unimi.dsi.fastutil.Hash.Strategy;
import net.minecraft.client.renderer.block.model.BakedQuad;

public final class InternerQuads {

    /** Kill-switch: -Dorganellium.memoria.internar.quads=false deja el cuadro de vanilla. (o_-) */
    private static final boolean ACTIVO =
            Boolean.parseBoolean(System.getProperty("organellium.memoria.internar.quads", "true"));

    private static final AtomicLong CONSULTADOS = new AtomicLong();
    private static final AtomicLong SERVIDOS = new AtomicLong();

    /**
     * El contenido del cuadro como clave: vertices por CONTENIDO, sprite por IDENTIDAD (un sprite es
     * un singleton del atlas), el resto por valor. (o_-)
     */
    static final Strategy<BakedQuad> CONTENIDO = new Strategy<>() {
        @Override
        public int hashCode(BakedQuad q) {
            int h = Arrays.hashCode(q.getVertices());
            h = 31 * h + q.getTintIndex();
            h = 31 * h + q.getDirection().ordinal();
            h = 31 * h + System.identityHashCode(q.getSprite());
            h = 31 * h + (q.isShade() ? 1 : 0);
            return 31 * h + (q.hasAmbientOcclusion() ? 1 : 0);
        }

        @Override
        public boolean equals(BakedQuad a, BakedQuad b) {
            return a == b || (a != null && b != null
                    && a.getTintIndex() == b.getTintIndex()
                    && a.getDirection() == b.getDirection()
                    && a.getSprite() == b.getSprite()
                    && a.isShade() == b.isShade()
                    && a.hasAmbientOcclusion() == b.hasAmbientOcclusion()
                    && Arrays.equals(a.getVertices(), b.getVertices()));
        }
    };

    private static final Object2ObjectOpenCustomHashMap<BakedQuad, BakedQuad> UNICOS =
            new Object2ObjectOpenCustomHashMap<>(CONTENIDO);

    private InternerQuads() {
    }

    /** Devuelve el cuadro canonico con el mismo contenido (o registra este si es el primero). (o_-) */
    public static BakedQuad de(BakedQuad quad) {
        if (!ACTIVO || quad == null) {
            return quad;
        }
        CONSULTADOS.incrementAndGet();
        synchronized (UNICOS) {
            BakedQuad canonico = UNICOS.putIfAbsent(quad, quad);
            if (canonico != null) {
                SERVIDOS.incrementAndGet();
                return canonico;
            }
            return quad;
        }
    }

    /** Una linea de telemetria por recarga de recursos. (o_-) */
    public static String resumen() {
        long n = CONSULTADOS.get();
        long unicos = UNICOS.size();
        return String.format(java.util.Locale.ROOT,
                "cuadros[consultados=%d unicos=%d servidos=%d (%.1f %%)]",
                n, unicos, SERVIDOS.get(), n == 0 ? 0.0 : 100.0 * SERVIDOS.get() / n);
    }

    /** Solo tests: vuelve al estado de arranque. (o_-) */
    static void reiniciar() {
        synchronized (UNICOS) {
            UNICOS.clear();
            CONSULTADOS.set(0);
            SERVIDOS.set(0);
        }
    }

    /** Solo tests: los cuadros unicos vivos. (o_-) */
    static int unicos() {
        synchronized (UNICOS) {
            return UNICOS.size();
        }
    }
}
