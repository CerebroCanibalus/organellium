// [DELTA] Organellium (2026-10-28) - Module: neoforge - POLISOMA P0: LA PUERTA DEL CONTRATO.
//
// Es la puerta que ADR-0023 s5 pide antes de escribir ni una linea de OpenCL, y prueba las tres
// cosas que el contrato afirma:
//
//   1. `ofrecerUltimo` (atomic_max) == APLICAR EN ORDEN Y SOBRESCRIBIR. Es la equivalencia central
//      de ADR-0024: "no hace falta ejecutar en orden, hace falta resolver el orden". Se compara
//      contra una referencia que ordena las ofertas por su clave y aplica la ultima - el camino
//      secuencial de toda la vida - con la MISMA CBRNG. Si esto no cuadra, el kernel tampoco.
//   2. EL ORDEN DE LLEGADA NO IMPORTA: las mismas ofertas barajadas dan el mismo resultado. Eso es
//      exactamente lo que permite que la GPU las emita en cualquier orden.
//   3. EL EMPAQUETADO COINCIDE: reconstruir la seccion desde los `long[]` con el ancho de vanilla
//      devuelve el mismo indice por celda que el resolutor. Un ancho mal elegido no da error: da
//      otra paleta al releer y corrompe el chunk al guardarlo.
//
// Todo con la MISMA CBRNG a los dos lados (regla de la casa: contra vanilla NO se compara, el RNG
// es otro por diseno). (o_o)
package team.visceral.organellium.polisoma;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.feature.configurations.OreConfiguration;
import net.minecraft.world.level.levelgen.structure.templatesystem.BlockMatchTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.RandomBlockMatchTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.TagMatchTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;

class PolisomaResolucionTest {

    private static final int MIN_Y = -64;
    private static final int GEN_DEPTH = 384;
    private static final int PASO = 6;
    private static final int FEATURE = 3;
    private static final TagKey<Block> REEMPLAZABLES = TagKey.create(Registries.BLOCK,
            ResourceLocation.fromNamespaceAndPath("minecraft", "stone_ore_replaceables"));

    /** Una celda ofertada: lo que el plan produce antes de resolver. (mu_mu) */
    private record Oferta(int x, int y, int z, int orden, int estado) {
        long celda() {
            return BlockPos.asLong(this.x, this.y, this.z);
        }
    }

    @BeforeAll
    static void arranqueVanilla() {
        TestBootstrap.vanilla();
    }

    /** Mundo sintetico: todo piedra (pasa `stone_ore_replaceables`). (o_-) */
    private static PolisomaP0.Mundo todoPiedra() {
        return (x, y, z) -> Blocks.STONE.defaultBlockState();
    }

    /**
     * Mena "sin datapacks": `BlockMatchTest` es puro (`state.is(block)`) igual que `TagMatchTest`,
     * pero NO necesita que los tags esten cargados. En un test JUnit no hay datapacks, asi que un
     * `TagMatchTest` no casa NUNCA y el plan saldria vacio por la razon equivocada. (x_x)
     */
    private static OreConfiguration menaSinTags(int size) {
        return new OreConfiguration(List.of(OreConfiguration.target(
                new BlockMatchTest(Blocks.STONE), Blocks.DIAMOND_ORE.defaultBlockState())),
                size, 0.0F);
    }

    /**
     * Las ofertas de una vena, con un estado que DEPENDE del orden (para que "gane la ultima" sea
     * observable: si el estado fuera siempre el mismo, el test pasaria con cualquier resolucion). (x_x)
     */
    private static List<Oferta> ofertas(long semilla, int ox, int oy, int oz, int size) {
        long clave = PolisomaVena.clave(semilla, ox, oy, oz, size, 1);
        PolisomaVena.Vena vena = PolisomaVena.describir(clave, ox, oy, oz, size);
        double[] esferas = PolisomaVena.esferas(vena, clave);
        List<Oferta> salida = new ArrayList<>();
        int n = PolisomaVena.ofrecer(vena, esferas, MIN_Y, MIN_Y + GEN_DEPTH, PASO, FEATURE,
                (x, y, z, orden) -> salida.add(new Oferta(x, y, z, orden, 1 + (orden % 3))));
        assertTrue(n > 0, "la vena de prueba no ofrecio nada");
        return salida;
    }

    /** Camino de REFERENCIA: ordenar por clave y sobrescribir (secuencial, el de vanilla). (o_-) */
    private static Map<Long, Integer> secuencial(List<Oferta> ofertas) {
        List<Oferta> ordenadas = new ArrayList<>(ofertas);
        ordenadas.sort(Comparator.comparingInt(Oferta::orden));
        Map<Long, Integer> estado = new HashMap<>();
        for (Oferta o : ordenadas) {
            estado.put(o.celda(), o.estado());
        }
        return estado;
    }

    /** Camino NUEVO: buffer + resolutor por max. (o_-) */
    private static Map<Long, Integer> resuelto(List<Oferta> ofertas) {
        PolisomaBuffer buffer = new PolisomaBuffer();
        for (Oferta o : ofertas) {
            buffer.ofrecer(o.x(), o.y(), o.z(), o.orden(), o.estado());
        }
        Map<Long, Integer> estado = new HashMap<>();
        for (PolisomaBuffer.SeccionResuelta s : buffer.resolver()) {
            for (int c = 0; c < PolisomaBuffer.CELDAS_SECCION; c++) {
                if (s.indices()[c] < 0) {
                    continue;
                }
                int x = (s.seccionX() << 4) + (c & 15);
                int z = (s.seccionZ() << 4) + ((c >> 4) & 15);
                int y = (s.seccionY() << 4) + (c >> 8);
                estado.put(BlockPos.asLong(x, y, z), s.paleta()[s.indices()[c]]);
            }
        }
        return estado;
    }

    @Test
    void elResolutorEsExactamenteElUltimoGanaSecuencial() {
        // LA equividad de ADR-0024 s1. Si falla, el kernel no puede ser correcto. (o_O)
        List<Oferta> ofertas = ofertas(4242L, 16, 32, -48, 9);
        Map<Long, Integer> esperado = secuencial(ofertas);
        Map<Long, Integer> obtenido = resuelto(ofertas);
        assertEquals(esperado, obtenido,
                "resolver por max no coincide con aplicar en orden y sobrescribir");
        assertTrue(esperado.size() > 0);
    }

    @Test
    void elOrdenDeLlegadaNoCambiaElResultado() {
        // Lo que permite que la GPU emita en cualquier orden y con cualquier reparto. (o_-)
        List<Oferta> ofertas = ofertas(4242L, 16, 32, -48, 33);
        Map<Long, Integer> directo = resuelto(ofertas);
        List<Oferta> barajadas = new ArrayList<>(ofertas);
        // Barajado DETERMINISTA (nada de `new Random()`): mismo test en cada corrida. (x_x)
        for (int i = 0; i < barajadas.size(); i++) {
            int j = Math.floorMod(i * 7919 + 13, barajadas.size());
            Oferta t = barajadas.get(i);
            barajadas.set(i, barajadas.get(j));
            barajadas.set(j, t);
        }
        assertEquals(directo, resuelto(barajadas),
                "el resultado depende del orden de llegada de las ofertas");
    }

    @Test
    void lasSeccionesSeResuelvenEnOrdenDeterminista() {
        List<Oferta> ofertas = ofertas(7L, -40, 8, 40, 33);
        PolisomaBuffer a = new PolisomaBuffer();
        for (Oferta o : ofertas) {
            a.ofrecer(o.x(), o.y(), o.z(), o.orden(), o.estado());
        }
        List<PolisomaBuffer.SeccionResuelta> sa = a.resolver();
        List<PolisomaBuffer.SeccionResuelta> sa2 = a.resolver();
        assertEquals(sa.size(), sa2.size());
        long anterior = Long.MIN_VALUE;
        for (int i = 0; i < sa.size(); i++) {
            PolisomaBuffer.SeccionResuelta s = sa.get(i);
            assertArrayEquals(sa2.get(i).paleta(), s.paleta(), "paleta distinta entre resoluciones");
            assertArrayEquals(sa2.get(i).indices(), s.indices(), "indices distintos");
            long clave = net.minecraft.core.SectionPos.asLong(s.seccionX(), s.seccionY(),
                    s.seccionZ());
            assertTrue(clave > anterior, "las secciones no salen en orden de coordenada");
            anterior = clave;
        }
    }

    @Test
    void elEmpaquetadoCoincideConLosIndicesDelResolutor() {
        // El ancho de bits NO es libre (se relee de la seccion al guardar). Aqui se comprueba que
        // empaquetar y desempatar con ESE ancho devuelve lo mismo que el resolutor, celda a celda. (x_x)
        List<Oferta> ofertas = ofertas(99L, 8, -20, -8, 17);
        PolisomaBuffer buffer = new PolisomaBuffer();
        for (Oferta o : ofertas) {
            buffer.ofrecer(o.x(), o.y(), o.z(), o.orden(), o.estado());
        }
        int comprobadas = 0;
        for (PolisomaBuffer.SeccionResuelta s : buffer.resolver()) {
            assertEquals(OrganelliumEscrituraBits.bitsDe(s.paleta().length), s.bits(),
                    "el ancho no es el de vanilla para " + s.paleta().length + " estados");
            if (s.uniforme()) {
                assertEquals(1, s.paleta().length, "uniforme con mas de un estado");
                continue;
            }
            assertNotNull(s.longs(), "seccion no uniforme sin empaquetado");
            SimpleBitStorage almacen = new SimpleBitStorage(s.bits(),
                    PolisomaBuffer.CELDAS_SECCION, s.longs().clone());
            for (int c = 0; c < PolisomaBuffer.CELDAS_SECCION; c++) {
                if (s.indices()[c] < 0) {
                    continue;
                }
                assertEquals(s.indices()[c], (short) almacen.get(c),
                        "celda " + c + " no sobrevive al empaquetado");
            }
            comprobadas += s.tocadas();
        }
        assertTrue(comprobadas > 0, "no se comprobo ni una celda empaquetada");
    }

    @Test
    void laCoberturaSePublicaYNoSeSupone() {
        // Una vena toca decenas de celdas de 4096: la seccion NO puede declararse completa, porque
        // de eso depende que el instalador pueda hacer `memcpy` o tenga que superponer. (mu_mu)
        List<Oferta> ofertas = ofertas(5L, 0, 16, 0, 9);
        PolisomaBuffer buffer = new PolisomaBuffer();
        for (Oferta o : ofertas) {
            buffer.ofrecer(o.x(), o.y(), o.z(), o.orden(), o.estado());
        }
        for (PolisomaBuffer.SeccionResuelta s : buffer.resolver()) {
            assertFalse(s.completa(), "una vena no puede cubrir las 4096 celdas de una seccion");
            assertTrue(s.tocadas() > 0 && s.tocadas() < PolisomaBuffer.CELDAS_SECCION);
        }
    }

    // ------------------------------------------------------------------ PolisomaP0 (el plan) (o_-)

    @Test
    void elPlanDeclinaConLaBanderaApagada() {
        String flag = PolisomaFlags.PLAN;
        System.clearProperty(flag);
        try {
            assertNull(PolisomaP0.planificar(1L, 0, 16, 0, menaSinTags(9), todoPiedra(), PASO,
                    FEATURE, MIN_Y, GEN_DEPTH), "con la bandera OFF no se planifica NADA");
        } finally {
            System.clearProperty(flag);
        }
    }

    @Test
    void elPlanProduceSeccionesResueltasConLaBanderaEncendida() {
        String flag = PolisomaFlags.PLAN;
        System.setProperty(flag, "true");
        try {
            List<PolisomaBuffer.SeccionResuelta> secciones = PolisomaP0.planificar(1L, 0, 16, 0,
                    menaSinTags(9), todoPiedra(), PASO, FEATURE, MIN_Y, GEN_DEPTH);
            assertNotNull(secciones, "el plan declino con una mena normal y un mundo de piedra");
            assertTrue(secciones.size() > 0, "no se resolvio ninguna seccion");
            int idMena = Block.getId(Blocks.DIAMOND_ORE.defaultBlockState());
            int celdas = 0;
            for (PolisomaBuffer.SeccionResuelta s : secciones) {
                for (int c = 0; c < PolisomaBuffer.CELDAS_SECCION; c++) {
                    if (s.indices()[c] < 0) {
                        continue;
                    }
                    assertEquals(idMena, s.paleta()[s.indices()[c]],
                            "la celda resolvio a algo que no es la mena");
                    celdas++;
                }
            }
            assertTrue(celdas > 0, "la vena no escribio ni una celda");
        } finally {
            System.clearProperty(flag);
        }
    }

    @Test
    void elPlanEsDeterministaEntreLlamadas() {
        String flag = PolisomaFlags.PLAN;
        System.setProperty(flag, "true");
        try {
            List<PolisomaBuffer.SeccionResuelta> a = PolisomaP0.planificar(77L, -16, 8, 32,
                    menaSinTags(9), todoPiedra(), PASO, FEATURE, MIN_Y, GEN_DEPTH);
            List<PolisomaBuffer.SeccionResuelta> b = PolisomaP0.planificar(77L, -16, 8, 32,
                    menaSinTags(9), todoPiedra(), PASO, FEATURE, MIN_Y, GEN_DEPTH);
            assertNotNull(a);
            assertNotNull(b);
            assertEquals(a.size(), b.size(), "distinto numero de secciones entre llamadas");
            for (int i = 0; i < a.size(); i++) {
                assertArrayEquals(a.get(i).paleta(), b.get(i).paleta(), "paleta distinta");
                assertArrayEquals(a.get(i).indices(), b.get(i).indices(), "indices distintos");
            }
        } finally {
            System.clearProperty(flag);
        }
    }

    @Test
    void elPlanDeclinaConConfigNoElegible() {
        String flag = PolisomaFlags.PLAN;
        System.setProperty(flag, "true");
        try {
            OreConfiguration conDescarte = new OreConfiguration(List.of(OreConfiguration.target(
                    new TagMatchTest(REEMPLAZABLES), Blocks.DIAMOND_ORE.defaultBlockState())),
                    9, 0.5F);
            assertNull(PolisomaP0.planificar(1L, 0, 16, 0, conDescarte, todoPiedra(), PASO,
                    FEATURE, MIN_Y, GEN_DEPTH), "un discard != 0 tiene que declinar");

            OreConfiguration conAzar = new OreConfiguration(List.of(OreConfiguration.target(
                    new RandomBlockMatchTest(Blocks.STONE, 0.5F),
                    Blocks.DIAMOND_ORE.defaultBlockState())), 9, 0.0F);
            assertNull(PolisomaP0.planificar(1L, 0, 16, 0, conAzar, todoPiedra(), PASO,
                    FEATURE, MIN_Y, GEN_DEPTH), "un RuleTest que consume azar tiene que declinar");
        } finally {
            System.clearProperty(flag);
        }
    }

    @Test
    void sinPiedraNoHayMena() {
        // El predicado SI mira el mundo: en un mundo de aire no se coloca nada. Es la prueba de
        // que el plan no escribe a ciegas las celdas de la esfera. (o_-)
        String flag = PolisomaFlags.PLAN;
        System.setProperty(flag, "true");
        try {
            PolisomaP0.Mundo aire = (x, y, z) -> Blocks.AIR.defaultBlockState();
            List<PolisomaBuffer.SeccionResuelta> secciones = PolisomaP0.planificar(1L, 0, 16, 0,
                    menaSinTags(9), aire, PASO, FEATURE, MIN_Y, GEN_DEPTH);
            assertNotNull(secciones, "el plan no debe declinar: solo no encuentra piedra");
            assertEquals(0, secciones.size(), "en un mundo de aire el plan escribio celdas");
        } finally {
            System.clearProperty(flag);
        }
    }

    /** Puente al ancho de vanilla, para no duplicar la cuenta en el test. (mu_mu) */
    private static final class OrganelliumEscrituraBits {
        static int bitsDe(int estados) {
            return team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura
                    .bitsDe(estados);
        }
    }
}