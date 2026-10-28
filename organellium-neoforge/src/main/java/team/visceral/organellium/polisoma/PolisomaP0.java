// [DELTA] Organellium (2026-10-28) - Module: neoforge - POLISOMA P0: el plan de emision.
//
// QUE ES Y QUE NO ES. P0 es la PUERTA DEL CONTRATO (ADR-0023 s4.2): produce las SECCIONES
// RESUELTAS de una colocacion de mena, en CPU, sin kernel, para poder afirmar con un test que el
// contrato CBRNG + resolucion por max cuadra antes de que nadie escriba OpenCL. NO aplica nada al
// mundo: no hay hook en juego todavia, y por eso `organellium.polisoma` no tiene consumidor
// in-game (declarado en {@link PolisomaFlags#PLAN}); encenderlo y correrle un A/B mediria humo.
//
// EL PREDICADO SI MIRA EL MUNDO, y eso es correcto: `OreFeature.canPlaceOre` decide contra el
// estado del bloque (`targets`, `replaceable`, exposicion al aire). Lo que NO puede hacer es
// depender de escrituras de la MISMA fase, o dejaria de ser paralelizable. La regla es la de
// ADR-0024 s2.2: se lee el estado SEMILLA (el que habia antes de que la fase escribiera). Aqui se
// cumple por construccion porque el mundo se pasa como funcion pura de (x,y,z) y este codigo no
// escribe ni un bloque.
//
// DIVERGENCIA CONOCIDA Y ACEPTADA frente a vanilla (se declara, no se esconde): si dos esferas de
// la misma vena cubren una celda, vanilla se queda con la PRIMERA (su `BitSet` por colocacion) y
// el buffer con la de clave MAYOR (la ultima). Como las dos escriben el mismo `target.state`, el
// bloque final es el mismo; solo cambia cuantas veces se evalua el predicado. (o_O)
//
// EL AZAR DEL STREAM COMPARTIDO NO SE TOCA, porque aqui no se consume: P0 no engancha en
// `OreFeature.place`, asi que no hay ningun `RandomSource` de vanilla al que desalinear. Cuando
// llegue P1 y se enganche, la regla sera la de siempre: los mismos sorteos, en el mismo orden,
// quemados en el mismo punto. (x_x)
package team.visceral.organellium.polisoma;

import java.util.List;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import net.minecraft.world.level.levelgen.feature.configurations.OreConfiguration;
import net.minecraft.world.level.levelgen.structure.templatesystem.BlockMatchTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.TagMatchTest;

public final class PolisomaP0 {

    private PolisomaP0() {
    }

    /**
     * El mundo que ve el plan: estado SEMILLA por coordenada.
     *
     * <p>Es una funcion (una sola abstracta) para que el test pueda alimentar un mundo sintetico
     * sin arrancar un servidor, y para que en P1 se pueda pasar la region de worldgen tal cual sin
     * que este codigo escriba nada. (o_-)
     */
    @FunctionalInterface
    public interface Mundo {
        BlockState estado(int x, int y, int z);

        /** Adaptador al tipo que pide `canPlaceOre` (lectura de los 6 vecinos). (mu_mu) */
        default Function<BlockPos, BlockState> lector() {
            BlockPos.MutableBlockPos tmp = new BlockPos.MutableBlockPos();
            return pos -> {
                tmp.set(pos.getX(), pos.getY(), pos.getZ());
                return this.estado(tmp.getX(), tmp.getY(), tmp.getZ());
            };
        }
    }

    /**
     * Clase de configs que pueden entrar: las que NO consumen azar en el predicado.
     *
     * <p>La lista es BLANCA y se comprueba por CLASE EXACTA, no por comportamiento (no se puede
     * saber si un `RuleTest` de un mod consume azar sin ejecutarlo):
     * <ul>
     *   <li>{@code TagMatchTest} - {@code state.is(tag)}, puro;</li>
     *   <li>{@code BlockMatchTest} - {@code state.is(block)}, puro.</li>
     * </ul>
     * Todo lo demas declina. El caso que hay que rechazar de verdad es
     * {@code RandomBlockMatchTest}: hace `nextFloat()` por bloque, y en Polisoma la forma la decide
     * la CBRNG, o sea que el numero de visitas cambia y el `RandomSource` compartido del chunk
     * quedaria en otra posicion (se moveria el chunk entero, no solo las menas).
     *
     * <p>NO se reusa {@code OreTagTables.exportable} de Ribosoma a proposito: ese predicado exige
     * `TagMatchTest` porque alimenta las tablas de bits del puente de Rust, y aceptar tambien
     * `BlockMatchTest` aqui no es duplicarlo, es una lista blanca DISTINTA para un consumidor
     * distinto. Ribosoma no se toca. (x_x)
     */
    public static boolean elegible(OreConfiguration config) {
        if (config == null) {
            return false;
        }
        if (config.discardChanceOnAirExposure != 0.0F) {
            return false;
        }
        if (config.size <= 0 || config.targetStates.isEmpty()) {
            return false;
        }
        for (OreConfiguration.TargetBlockState objetivo : config.targetStates) {
            Class<?> tipo = objetivo.target.getClass();
            if (tipo != TagMatchTest.class && tipo != BlockMatchTest.class) {
                return false;
            }
        }
        return true;
    }

    /**
     * EL PLAN. Devuelve las secciones resueltas de UNA colocacion de mena, o {@code null} si
     * declina (bandera apagada, config no elegible, clave de orden fuera de rango). Declinar NO es
     * un error: es "que lo haga el camino de siempre".
     *
     * @param paso        paso de decoracion (GenerationStep ordinal) - entra en la clave de orden
     * @param featureIdx  indice de la feature dentro del paso - entra en la clave de orden
     * @return secciones resueltas en orden determinista, o {@code null}. (o_O)
     */
    public static List<PolisomaBuffer.SeccionResuelta> planificar(
            long semilla, int origenX, int origenY, int origenZ,
            OreConfiguration config, Mundo mundo, int paso, int featureIdx,
            int minY, int genDepth) {

        if (!PolisomaFlags.plan()) {
            return null;
        }
        if (!elegible(config)) {
            if (PolisomaSonda.on()) {
                PolisomaSonda.declinada(0); // no elegible
            }
            return null;
        }
        int size = config.size;
        long clave = PolisomaVena.clave(semilla, origenX, origenY, origenZ, size,
                config.targetStates.size());
        PolisomaVena.Vena vena = PolisomaVena.describir(clave, origenX, origenY, origenZ, size);

        // La caja de la vena tiene que caber en `subOrden` (16 bits) o la clave de orden se
        // deformaria en silencio. Se comprueba ANTES de emitir. (x_x)
        if (PolisomaVena.celdasMaximas(vena) >= (1 << PolisomaVena.BITS_SUBORDEN)) {
            if (PolisomaSonda.on()) {
                PolisomaSonda.declinada(1); // caja fuera de subOrden
            }
            return null;
        }
        if (PolisomaVena.claveDeOrden(paso, featureIdx, 0) < 0) {
            if (PolisomaSonda.on()) {
                PolisomaSonda.declinada(2); // clave fuera de rango
            }
            return null;
        }

        double[] esferas = PolisomaVena.esferas(vena, clave);
        int maxY = minY + genDepth;
        PolisomaBuffer buffer = new PolisomaBuffer();

        // El azar del predicado: con `TagMatchTest` NO se consume (verificado en el extract:
        // `TagMatchTest.test` solo hace `state.is(tag)`). Se pasa igual porque la firma lo exige. (o_-)
        RandomSource azar = RandomSource.create(0L);
        Function<BlockPos, BlockState> lector = mundo.lector();
        BlockPos.MutableBlockPos mut = new BlockPos.MutableBlockPos();

        int ofertas = PolisomaVena.ofrecer(vena, esferas, minY, maxY, paso, featureIdx,
                (x, y, z, orden) -> {
                    BlockState estadoSemilla = mundo.estado(x, y, z);
                    mut.set(x, y, z);
                    for (OreConfiguration.TargetBlockState objetivo : config.targetStates) {
                        if (OreFeature.canPlaceOre(estadoSemilla, lector, azar, config, objetivo,
                                mut)) {
                            buffer.ofrecer(x, y, z, orden, Block.getId(objetivo.state));
                            return;
                        }
                    }
                });
        if (ofertas < 0) {
            if (PolisomaSonda.on()) {
                PolisomaSonda.declinada();
            }
            return null;
        }

        List<PolisomaBuffer.SeccionResuelta> secciones = buffer.resolver();
        if (PolisomaSonda.on()) {
            int celdas = 0;
            for (PolisomaBuffer.SeccionResuelta s : secciones) {
                celdas += s.tocadas();
            }
            PolisomaSonda.vena(ofertas, secciones.size(), celdas);
        }
        return secciones;
    }
}