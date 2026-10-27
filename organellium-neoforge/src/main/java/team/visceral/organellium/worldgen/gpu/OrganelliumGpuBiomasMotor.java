// [DELTA] Organellium (2026-10-26) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.BelowZeroRetrogen;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.worldgen.clima.OrganelliumRejillaClima;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * [DELTA] (2026-10-26) ADR-0018 S2-M3: el BIOMES del motor GPU vive en el device.
 *
 * <p>Hook de {@code NoiseBasedChunkGenerator.doCreateBiomes}: si el motor es coral y el organo
 * {@code organellium.coral.biomas} esta encendido, evaluamos las 6 densidades de clima del chunk
 * entero (4x4 quarts XZ por {@code qy} quarts Y = 1536 puntos en el overworld) con los 6 arboles
 * dfcl ({@code evalTreesMany}), cuantizamos, y el kernel {@code biomasSeleccion} escanea las
 * 7.593 hojas en device. Luego <b>la escritura la hace vanilla</b>:
 * {@code ChunkAccess.fillBiomesFromNoise(resolver, null)} con un resolver respaldado por la rejilla
 * - el empaquetado del contenedor (recreate + getAndSetUnchecked, orden x,y,z local) es
 * bit-a-bit el camino vanilla, y asi el contrato del formato queda en manos de su dueno.
 *
 * <p>Por que {@code evalTreesMany} y no meter las 6 densidades dentro del kernel (otra vez):
 * {@code evalTreesMany} ya es el batch de muchas-fuentes-mismas-coordenadas del medula (un finish
 * para las 6); separar densidad (arbol, dfcl lo pinta) de seleccion (scan, kernel fijo) fue la
 * decision de S2 y sigue vigente.
 *
 * <h2>Que cede a vanilla (contadores, ⊘ silencioso)</h2>
 * <ul>
 *   <li>el organo apagado, o el motor no-coral (ADR 0017: no se mezcla motor CPU con BIOMES GPU);</li>
 *   <li>biome source que no es {@code MultiNoiseBiomeSource} (flat/source de mod: perimetro);</li>
 *   <li>BIOMES con envoltorios activos: {@code Blender} o {@code BelowZeroRetrogen} - la prueba es
 *       por IDENTIDAD del resolver: ambos envoltorios son la identidad cuando no hay borde ni
 *       retrogen (leido del extract: {@code Blender.getBiomeResolver} devuelve el argumento para
 *       EMPTY; {@code BelowZeroRetrogen} igual si {@code !chunk.isUpgrading()}). Que un chunk de
 *       borde del mundo use CPU es CERO RIESGO y frecuencia ~0;</li>
 *   <li>router con densidad nula (dimensiones sin {@code depth}): se marca NO_APTO permanente;</li>
 *   <li>arboles sin compilar todavia (el build es async - landmine #8: se re-pide en CADA
 *       intento; los primeros chunks del mundo ceden mientras calienta, el resto no).</li>
 * </ul>
 *
 * <p>Cache por identidad de {@code NoiseRouter} (estable: un RandomState por nivel). La subida de
 * la tabla al device la gestiona {@link OrganelliumGpuBiomas#seleccionar} por identidad de la
 * replica, una vez por ParameterList (landmine: si el ParameterList cambiara de identidad cada
 * llamada habria re-subida por chunk; {@code parameters()} sobre preset devuelve la lista del
 * data-pack, estable - verificado en la fila CEDE_* y en el log de subida).
 */
public final class OrganelliumGpuBiomasMotor {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium-GPU");

    // --- contadores de servicion (regla: ninguna salida muda) ---
    private static final AtomicLong SERVIDOS = new AtomicLong();
    private static final AtomicLong CEDE_INACTIVO = new AtomicLong();
    private static final AtomicLong CEDE_PERIMETRO = new AtomicLong();   // no-MultiNoise
    private static final AtomicLong CEDE_BORDE = new AtomicLong();       // blender/retrogen
    private static final AtomicLong CEDE_NO_APTO = new AtomicLong();     // densidad nula
    private static final AtomicLong CEDE_ARBOLES = new AtomicLong();     // sin compilar/readback null
    private static final AtomicLong FUERA_RANGO = new AtomicLong();      // resolver fuera de rejilla (~0 esperado)

    private static final class Estado {
        List<OrganelliumDfClCompiler.Compiled> comps;   // los 6 arboles fp32
        OrganelliumRejillaClima<Holder<Biome>> tabla;
        Climate.Sampler oraculoCrudo;                   // solo para el rama fuera-de-rango (~nunca)
        MultiNoiseBiomeSource fuente;
        volatile boolean noApto;
        volatile boolean listos;
    }

    /** Por identidad de router: cada nivel tiene su RandomState/router estable. */
    private static final Map<NoiseRouter, Estado> POR_ROUTER =
            java.util.Collections.synchronizedMap(new IdentityHashMap<>());

    /** Buffers por hilo: coordenadas + q6 + hojas + rejilla (recargarse, no re-asignarse). */
    private static final class Buffers {
        int capacidad;
        int[] bxs, bys, bzs;
        int[] q6;
        int[] hojas;
        Holder<Biome>[] rejilla;

        @SuppressWarnings("unchecked")
        void asegurar(int n) {
            if (capacidad >= n) {
                return;
            }
            capacidad = n;
            bxs = new int[n];
            bys = new int[n];
            bzs = new int[n];
            q6 = new int[n * 6];
            hojas = new int[n];
            rejilla = new Holder[n];
        }
    }

    private static final ThreadLocal<Buffers> HILO = ThreadLocal.withInitial(Buffers::new);

    private OrganelliumGpuBiomasMotor() {
    }

    /** Resumen para el log periodico y el diagnostico post-A/B. */
    public static String resumen() {
        return String.format(
                "[BiomasMotor] servidos=%d | cede: inact=%d perim=%d borde=%d noApto=%d arbol=%d | fueraRango=%d",
                SERVIDOS.get(), CEDE_INACTIVO.get(), CEDE_PERIMETRO.get(), CEDE_BORDE.get(),
                CEDE_NO_APTO.get(), CEDE_ARBOLES.get(), FUERA_RANGO.get());
    }

    /**
     * Intenta servir el BIOMES del chunk desde el device. {@code true} = chunk servido (el llamador
     * cancela vanilla); {@code false} = dejar correr vanilla intacto.
     *
     * @param src     el biome source del generator (ya leido por el mixin)
     * @param chunk   el chunk a llenar (ProtoChunk en la fase BIOMES)
     * @param rs      el RandomState del nivel (router = sus 6 funciones de clima)
     * @param blender el blender que vanilla usaria (solo para la prueba de identidad)
     */
    public static boolean servir(net.minecraft.world.level.biome.BiomeSource src, ChunkAccess chunk,
                                 RandomState rs, Blender blender) {
        // ADR 0017: el organo solo manda DENTRO del motor coral. Leido VIGENTE y SIN tocar
        // Enganche: `Enganche.ACTIVO` es static final horneado al init de clase (default false)
        // y en un JVM compartido su valor lo decide quien toque la clase primero (landmine
        // 26-10). En el juego la propiedad se pone antes de cargar nada, asi que lectura vigente
        // == ACTIVO horneado SIEMPRE; en la suite el test manda con la propiedad y el orden
        // deja de importar.
        if (!Boolean.getBoolean("organellium.coral.enabled") || !OrganelliumGpuBiomas.activo()) {
            CEDE_INACTIVO.incrementAndGet();
            return false;
        }
        if (!(src instanceof MultiNoiseBiomeSource mns)) {
            CEDE_PERIMETRO.incrementAndGet();
            return false;
        }
        // Identidad: Blender y BelowZeroRetrogen son la identidad cuando no hay borde/retrogen.
        // Cualquier envoltorio -> ceder (los chunks de borde del mundo son ~0 en pregen).
        BiomeResolver brida = (x, y, z, s) -> null;
        if (blender.getBiomeResolver(brida) != brida
                || BelowZeroRetrogen.getBiomeResolver(brida, chunk) != brida) {
            CEDE_BORDE.incrementAndGet();
            return false;
        }
        // El device, los arboles y la tabla se resuelven DENTRO de rejillaDeChunk (que es la
        // parte gateable sin server); aqui solo quedan los gates de identidad del chunk.
        Rejilla r = rejillaDeChunk(mns, chunk.getPos(), chunk.getMinBuildHeight(),
                chunk.getMaxBuildHeight(), rs);
        if (r == null) {
            return false;   // ya contado dentro
        }
        // La escritura la hace vanilla: fillBiomesFromNoise hace recreate() + getAndSetUnchecked por
        // seccion con sus indices locales (x,y,z) - el formato del contenedor queda en manos de su
        // dueno. El sampler se ignora (nuestro resolver no lo toca); null es lo que pagaria
        // cualquier mod cuyo resolver SI lo toque - pero eso esta excluido por la identidad arriba.
        chunk.fillBiomesFromNoise(resolverDe(r), null);

        long tot = SERVIDOS.incrementAndGet();
        if (tot % 256 == 0) {
            LOGGER.info(resumen());
        }
        return true;
    }

    /**
     * Rejilla de BIOMES servida por el device para UN chunk (bases en coordenadas de QUART
     * absolutas). OJO: `holders` y `hojas` apuntan al buffer del hilo que la pidio - consumirla
     * (resolver/fill o copiar) ANTES de pedir otra en el MISMO hilo. `hojas` es el indice de
     * leaf del kernel (la verdad de la seleccion, para el gate).
     */
    public static final class Rejilla {
        public final Holder<Biome>[] holders;
        public final int[] hojas;
        public final int bx, byBase, bz, qy;

        public Rejilla(Holder<Biome>[] holders, int[] hojas, int bx, int byBase, int bz, int qy) {
            this.holders = holders;
            this.hojas = hojas;
            this.bx = bx;
            this.byBase = byBase;
            this.bz = bz;
            this.qy = qy;
        }

        public int n() {
            return 4 * qy * 4;
        }
    }

    /**
     * El calculo del device, separado del writing vanilla para poder gatearlo sin server
     * (en 1.21.1 no hay forma en JUnit de un `Registry<Biome>` real -> ProtoChunk es
     * inconstruible en test; el writing es codigo de vanilla, lo que hay que probar es esto).
     * Devuelve null si cede (contadores puestos por dentro).
     */
    public static Rejilla rejillaDeChunk(MultiNoiseBiomeSource mns, ChunkPos cp, int minBuild,
                                  int maxBuild, RandomState rs) {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (dev == null || !dev.isAvailable()) {
            CEDE_INACTIVO.incrementAndGet();
            return null;
        }
        Estado est = estadoDe(rs.router(), mns);
        if (est == null) {
            CEDE_NO_APTO.incrementAndGet();
            return null;
        }
        if (!est.listos) {
            CEDE_ARBOLES.incrementAndGet();
            return null;
        }

        final int bx = QuartPos.fromBlock(cp.getMinBlockX());
        final int bz = QuartPos.fromBlock(cp.getMinBlockZ());
        final int byBase = QuartPos.fromBlock(minBuild);
        final int qy = (maxBuild - minBuild) >> 2;
        final int n = 4 * qy * 4;
        if (qy <= 0 || n > 1 << 20) {
            CEDE_NO_APTO.incrementAndGet();
            return null;
        }

        Buffers b = HILO.get();
        b.asegurar(n);

        // Aplana la rejilla del chunk: orden lx (mas rapido), ly, lz => i == lx + 4*(ly + qy*lz),
        // que es EXACTAMENTE la formula del resolver abajo (una sola convencion, ⊘ dos).
        int i = 0;
        for (int lz = 0; lz < 4; lz++) {
            int bzq = bz + lz;
            for (int ly = 0; ly < qy; ly++) {
                int byq = byBase + ly;
                for (int lx = 0; lx < 4; lx++) {
                    b.bxs[i] = QuartPos.toBlock(bx + lx);
                    b.bys[i] = QuartPos.toBlock(byq);
                    b.bzs[i] = QuartPos.toBlock(bzq);
                    i++;
                }
            }
        }

        List<double[]> dens = OrganelliumGpuDfKernels.evalTreesMany(est.comps, b.bxs, b.bys, b.bzs,
                0, 0, 4, 0);
        if (dens == null || dens.size() != 6) {
            CEDE_ARBOLES.incrementAndGet();
            return null;
        }
        for (int d = 0; d < 6; d++) {
            double[] v = dens.get(d);
            for (int p = 0; p < n; p++) {
                // Misma cuantizacion que Climate.target: (float) del doble del arbol -> q.
                b.q6[p * 6 + d] = (int) Climate.quantizeCoord((float) v[p]);
            }
        }
        int[] hojas = OrganelliumGpuBiomas.seleccionar(dev, est.tabla, b.q6, n);
        if (hojas == null) {
            CEDE_ARBOLES.incrementAndGet();
            return null;
        }
        final List<Holder<Biome>> valores = est.tabla.valores;
        for (int p = 0; p < n; p++) {
            int idx = hojas[p];
            if (idx < 0 || idx >= valores.size()) {
                LOGGER.warn("[BiomasMotor] hoja fuera de tabla ({}) - cediendo chunk", idx);
                CEDE_ARBOLES.incrementAndGet();
                return null;
            }
            b.rejilla[p] = valores.get(idx);
        }
        return new Rejilla(b.rejilla, hojas, bx, byBase, bz, qy);
    }

    /** El resolver que vanilla comeria: cuart absoluto -> holder de la rejilla (fuera -> respaldo). */
    public static BiomeResolver resolverDe(Rejilla r) {
        final int bx = r.bx, byBase = r.byBase, bz = r.bz, qyF = r.qy;
        final Holder<Biome> respaldo = r.holders[0];
        return (qx, qyq, qz, s) -> {
            int lx = qx - bx;
            int ly = qyq - byBase;
            int lz = qz - bz;
            if (lx < 0 || lx > 3 || lz < 0 || lz > 3 || ly < 0 || ly >= qyF) {
                FUERA_RANGO.incrementAndGet();
                return respaldo;
            }
            return r.holders[lx + 4 * (ly + qyF * lz)];
        };
    }

    /**
     * Estado por router; construye arboles+tabla al primer contacto (build async, retry por
     * intento). REGLA DE PUBLICACION (cazada en el primer encendido en juego, 27-00: un worker
     * vio `est.comps == null` porque el esqueleto se publicaba ANTES de construir - race entre
     * los 5 workers de BIOMES que el test unitario, monohilo, no podia ver): el Estado se
     * construye del todo FUERA del mapa y se publica terminado, bajo un lock de construccion.
     */
    private static final Object CANDADO_ESTADO = new Object();

    private static Estado estadoDe(NoiseRouter router, MultiNoiseBiomeSource mns) {
        Estado est = POR_ROUTER.get(router);
        if (est == null) {
            synchronized (CANDADO_ESTADO) {
                est = POR_ROUTER.get(router);
                if (est == null) {
                    Estado nuevo = new Estado();
                    nuevo.fuente = mns;
                    try {
                        List<DensityFunction> seis = OrganelliumGpuBiomas.funcionesClima(router);
                        for (DensityFunction df : seis) {
                            if (df == null) {
                                nuevo.noApto = true;
                                break;
                            }
                        }
                        if (!nuevo.noApto) {
                            nuevo.oraculoCrudo = new Climate.Sampler(seis.get(0), seis.get(1),
                                    seis.get(2), seis.get(3), seis.get(4), seis.get(5), List.of());
                            nuevo.tabla = OrganelliumRejillaClima.desde(mns.parameters());
                            var comps = new java.util.ArrayList<OrganelliumDfClCompiler.Compiled>(6);
                            for (DensityFunction df : seis) {
                                OrganelliumDfClCompiler.Compiled c =
                                        OrganelliumDfClCompiler.compile(df, null, true);
                                OrganelliumGpuDfKernels.prepare(c);   // idempotente, async (LM #8)
                                comps.add(c);
                            }
                            nuevo.comps = comps;
                        }
                    } catch (Throwable t) {
                        nuevo.noApto = true;
                        LOGGER.warn("[BiomasMotor] estado no apto ({}): {}",
                                t.getClass().getSimpleName(), String.valueOf(t.getMessage()));
                    }
                    // El noApto TAMBIEN se publica (terminado): asi el cede es permanente y
                    // barato, no se re-intenta la construicion por chunk eternamente.
                    POR_ROUTER.put(router, nuevo);
                    est = nuevo;
                }
            }
        }
        if (est.noApto) {
            return null;
        }
        if (est.fuente != mns) {
            // Router compartido entre dos fuentes MultiNoise distintas (casi imposible): no hay
            // garantía de que la tabla sirva a esta fuente. Ceder. Contrato de estadoDe: null =
            // estado INSERVIBLE (noApto o fuente que no casa) -> el llamador cuenta NO_APTO.
            return null;
        }
        if (!est.listos) {
            // Re-pedir el build en cada intento (contrato real de request/serve, landmine #8).
            // OJO: NO devolver null aqui aunque aun no este listo - el llamador distingue por
            // est.listos y asi el warm-up cae en CEDE_ARBOLES, no en CEDE_NO_APTO (26-10: el
            // primer intento veia null y el contador mentia "no apto" cuando era "sin compilar").
            boolean todos = true;
            for (OrganelliumDfClCompiler.Compiled c : est.comps) {
                if (!OrganelliumGpuDfKernels.listo(c)) {
                    OrganelliumGpuDfKernels.prepare(c);
                    todos = false;
                }
            }
            est.listos = todos;
        }
        return est;
    }
}
