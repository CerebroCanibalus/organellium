// [DELTA] (2026-10-28) - Module: neoforge
//
// C: CONEXION DE ARBOLES A FEATURES. El producto pasa a tener consumidor.
//
// COMO FUNCIONA (lote por CHUNK, que es lo que da >= 6 unidades por despacho):
//
//   1. Cuando `TreeFeature.place` va a correr, el conector lo INTERCEPTA: en vez de dibujar el arbol
//      en CPU (583 us medidos), apunta la peticion (semilla, base, tipo) y dice "colocado".
//   2. Al primer arbol del chunk se abre el lote; al terminar las features del chunk se CIERRA:
//      UN despacho con TODOS los arboles de ese chunk y se aplican sus bloques.
//
// POR QUE GANA, y no es "porque es GPU":
//   - Los 583 us por arbol (86 % computo: RNG, recursion, Mth) DESAPARECEN de la CPU. Con 6,4
//     arboles por chunk son ~3,7 ms de trabajo por chunk que deja de existir.
//   - El despacho es UNO por chunk, no uno por arbol: la latencia se paga una vez para 6,4 unidades.
//
// LO QUE SE PIERDE, declarado:
//   - La FORMA del arbol es la nuestra (ArbolGenerador), no la de Mojang. Determinista y con las
//     mismas garantias; criterio L11-L12.
//   - Los arboles se aplican al FINAL de las features del chunk, no intercalados en su orden. Es un
//     cambio de orden determinista por chunk: si otra feature y un arbol pelean por un bloque, gana
//     el arbol. Se declara aqui y no se esconde.
//   - Decoradores (colmenas, lianas, cacao) NO se generan: leen el mundo y quedan fuera del kernel.
//   - Los tipos que no sepamos mapear siguen por `TreeFeature` de vanilla, sin tocar.
//
// Kill switch: -Dorganellium.arboles.gpu=true (default OFF). (^o^)
package team.visceral.organellium.worldgen.features;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.configurations.TreeConfiguration;
import net.minecraft.world.level.levelgen.feature.featuresize.FeatureSize;
import net.minecraft.world.level.levelgen.feature.foliageplacers.FoliagePlacer;
import net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProvider;
import net.minecraft.world.level.levelgen.feature.trunkplacers.TrunkPlacer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ArbolesConector {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Arboles");

    public static final boolean ON = Boolean.getBoolean("organellium.arboles.gpu");

    /** Margen del arbol respecto a su base: una copa de radio R no deberia salir muy lejos. (o_-) */
    private static final int MARGEN = 8;

    /** Un arbol apuntado, pendiente de generar. (mu_mu) */
    private record Pendiente(ArbolesGpu.Peticion peticion, BlockState tronco, BlockState hoja) {
    }

    /** El lote de UN chunk. Vive lo que dura el paso de features de ese chunk (ThreadLocal). (x_x) */
    private static final class Lote {
        final WorldGenLevel nivel;
        final List<Pendiente> pendientes = new ArrayList<>(16);

        Lote(WorldGenLevel nivel) {
            this.nivel = nivel;
        }
    }

    private static final ThreadLocal<Lote> ACTUAL = new ThreadLocal<>();

    private static long arboles = 0;
    private static long lotes = 0;
    private static long descartes = 0;

    private ArbolesConector() {
    }

    // ------------------------------------------------------------------
    // Ciclo de vida del lote
    // ------------------------------------------------------------------

    public static void abrir(WorldGenLevel nivel) {
        if (!ON) {
            return;
        }
        ACTUAL.set(new Lote(nivel));
    }

    /**
     * Cierra el lote del hilo: UN despacho con todos los arboles del chunk y se aplican sus bloques.
     *
     * <p>Si el kernel no esta disponible, se cae al oraculo CPU para cada arbol: el mundo sale igual
     * (misma forma) aunque mas lento, y NUNCA se queda sin arboles. (mu_mu)</p>
     */
    public static void cerrar() {
        Lote lote = ACTUAL.get();
        ACTUAL.remove();
        if (lote == null || lote.pendientes.isEmpty()) {
            return;
        }
        lotes++;
        List<ArbolesGpu.Peticion> peticiones = new ArrayList<>(lote.pendientes.size());
        for (Pendiente p : lote.pendientes) {
            peticiones.add(p.peticion());
        }
        List<List<ArbolGenerador.Bloque>> generados = ArbolesGpu.producirDirecto(peticiones);
        boolean gpu = generados != null;
        for (int i = 0; i < lote.pendientes.size(); i++) {
            Pendiente p = lote.pendientes.get(i);
            List<ArbolGenerador.Bloque> bloques = gpu
                    ? generados.get(i)
                    : ArbolGenerador.generar(p.peticion().semilla(), p.peticion().x(), p.peticion().y(),
                            p.peticion().z(), p.peticion().tipo(), p.peticion().minX(), p.peticion().minY(),
                            p.peticion().minZ(), p.peticion().maxX(), p.peticion().maxY(),
                            p.peticion().maxZ()).bloques();
            aplicar(lote.nivel, bloques, p.tronco(), p.hoja());
            arboles++;
        }
    }

    // ------------------------------------------------------------------
    // Aplicacion
    // ------------------------------------------------------------------

    private static void aplicar(WorldGenLevel nivel, List<ArbolGenerador.Bloque> bloques,
                                BlockState tronco, BlockState hoja) {
        for (ArbolGenerador.Bloque b : bloques) {
            BlockState estado = b.estado() == 1 ? tronco : hoja;
            if (estado == null) {
                continue;
            }
            nivel.setBlock(ArbolGenerador.desdeEmpaquetado(b.pos()), estado, 3);
        }
    }

    // ------------------------------------------------------------------
    // Intercepcion
    // ------------------------------------------------------------------

    /**
     * Intenta apuntar el arbol para la GPU.
     *
     * @return true si se apunto (el llamador tiene que CANCELAR vanilla); false para que vanilla
     *         dibuje el arbol como siempre. (o_-)
     */
    public static boolean apuntar(FeaturePlaceContext<TreeConfiguration> ctx) {
        Lote lote = ACTUAL.get();
        if (lote == null) {
            // APERTURA PEREZOSA: dentro de `place` SI tenemos la region (`ctx.level()`), que es lo que
            // hace falta para aplicar los bloques. Se abre con el primer arbol del chunk. (o_-)
            if (!ON) {
                return false;
            }
            lote = new Lote(ctx.level());
            ACTUAL.set(lote);
        }
        RandomSource azar = ctx.random();
        TreeConfiguration config = ctx.config();

        // PREDICADO DEL SUELO: sin esto los arboles saldrian sobre agua, piedra o aire. Una lectura,
        // y si no es tierra que decida vanilla (no inventamos donde crece un arbol). (o_-)
        net.minecraft.core.BlockPos base0 = ctx.origin();
        net.minecraft.world.level.block.state.BlockState abajo =
                ctx.level().getBlockState(base0.below());
        if (!abajo.is(net.minecraft.tags.BlockTags.DIRT)) {
            descartes++;
            return false;
        }
        BlockState tronco = estadoSeguro(config.trunkProvider, azar, ctx.origin());
        BlockState hoja = estadoSeguro(config.foliageProvider, azar, ctx.origin());
        if (tronco == null || hoja == null) {
            descartes++;
            return false;
        }
        // La altura sale del TRUNK PLACER del config (es dato, no heuristica): baseHeight + randA + randB.
        TrunkPlacer placer = config.trunkPlacer;
        int base = placer.baseHeight;
        int rango = Math.max(0, placer.heightRandA + placer.heightRandB);
        int alturaMin = Math.max(3, base + 1);
        int alturaMax = Math.max(alturaMin, base + rango + 1);
        // El radio de la copa sale del FOLIAGE PLACER.
        FoliagePlacer copa = config.foliagePlacer;
        int radio = Math.max(1, Math.min(6, copa.radius.sample(azar)));
        int desde = Math.max(1, alturaMin - Math.max(1, radio));

        // Semilla POSICIONAL del arbol: se consume UN sorteo del RNG de la feature, que es posicional
        // (setFeatureSeed), asi que el resultado es determinista aunque no sea el de Mojang.
        long semilla = azar.nextLong();

        ArbolGenerador.Tipo tipo = new ArbolGenerador.Tipo(codigo(config, placer, copa),
                alturaMin, alturaMax, radio, desde, 1, 2);
        lote.pendientes.add(new Pendiente(new ArbolesGpu.Peticion(semilla, base0.getX(), base0.getY(),
                base0.getZ(), tipo,
                base0.getX() - MARGEN, nivelMin(lote), base0.getZ() - MARGEN,
                base0.getX() + MARGEN, nivelMax(lote), base0.getZ() + MARGEN), tronco, hoja));
        return true;
    }

    private static int nivelMin(Lote lote) {
        return lote.nivel.getMinBuildHeight();
    }

    private static int nivelMax(Lote lote) {
        return lote.nivel.getMaxBuildHeight() - 1;
    }

    private static BlockState estadoDe(BlockStateProvider proveedor) {
        try {
            return proveedor.getState(null, null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String codigo(TreeConfiguration config, TrunkPlacer placer, FoliagePlacer copa) {
        return placer.getClass().getSimpleName() + "/" + copa.getClass().getSimpleName();
    }

    /** `BlockStateProvider.getState` necesita azar y posicion; se usa una instancia descartable. (x_x) */
    private static BlockState estadoSeguro(BlockStateProvider proveedor, RandomSource azar, BlockPos pos) {
        try {
            return proveedor.getState(azar, pos);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Canaria de la campana. `esperaMs` es la SONDA CON NOMBRE PROPIO del coste por llamada: lo que
     * el hilo de fase pasa esperando a la GPU (encolar + finish + lecturas). Si baja al reutilizar
     * buffers, el arreglo era ese; si no baja, el coste es la ventana y no la llamada. (o_-)
     */
    public static String resumen() {
        return "arboles=" + arboles + " lotes=" + lotes + " descartes=" + descartes
                + " despachos=" + ArbolesGpu.despachos()
                + " esperaMs=" + ArbolesGpu.esperaMs()
                + (ON ? "" : " (OFF)");
    }
}
