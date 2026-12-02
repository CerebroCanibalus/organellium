// [DELTA] LUMINA PERF (2026-12-02) LA PUERTA DEL CAMBIO QUE NO TOCA LA LUZ.
//
// QUE VIGILA: que el fuego que ENVEJECE y la lava que cambia de nivel no se traten como cambios de
// luz (eran 27 secciones sucias por bloque y el horneado no vaciaba la cola nunca), y que lo que SI
// mueve la luz (encender, apagar, tapar, atenuar) siga marcando.
//
// MEDIDO antes del arreglo (`run-client.log`, 00:39-00:40, 3.361 emisores): tramos de TARJETA del
// campo = horneado 3,66 + fuentes 1,20 + splat 1,04 + blur 2,55 = 8,87 ms p50 sobre un frame de
// 13,45 ms. `pendientes=1.436..1.749` con el tope en 8 secciones/frame.
//
// POR QUE SE PUEDE PROBAR SIN CLIENTE: `laLuzNoCambia` es una funcion pura sobre estados de bloque.
// La puerta de verdad es la proxima partida con fuego (`neutros=` en la linea del campo). (x_x)
package team.visceral.organellium.render.lighting;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CambioNeutroTest {

    private static final BlockPos POS = BlockPos.ZERO;

    /** El mixin, para que el camino con estados no se pueda revertir sin que esto se ponga rojo. (o_-) */
    private static final Path MIXIN = Path.of(
            "src/main/java/team/visceral/organellium/render/mixin/lighting/MixinClientLevelBlockChange.java");

    @BeforeAll
    static void arranque() {
        TestBootstrap.vanilla();
    }

    /** EL CASO DEL GENERAL: un bloque de fuego envejece 16 veces y NINGUNA cambia su luz. (o_-) */
    @Test
    void elFuegoQueEnvejeceNoTocaLaLuz() {
        BlockState joven = Blocks.FIRE.defaultBlockState();
        for (int edad = 1; edad <= 15; edad++) {
            BlockState viejo = joven.setValue(BlockStateProperties.AGE_15, edad);
            assertEquals(15, viejo.getLightEmission(), "el fuego emite 15 a cualquier edad");
            assertTrue(OrganelliumField.laLuzNoCambia(joven, viejo, null, POS),
                    "edad " + edad + ": mismo emisor y misma oclusion => rehornear daria lo mismo");
        }
    }

    /** La lava que sube o baja de nivel tampoco: mismo emisor y misma oclusion. (o_-) */
    @Test
    void laLavaQueCambiaDeNivelNoTocaLaLuz() {
        BlockState llena = Blocks.LAVA.defaultBlockState();
        BlockState baja = llena.setValue(BlockStateProperties.LEVEL, 3);
        assertEquals(15, baja.getLightEmission());
        assertTrue(OrganelliumField.laLuzNoCambia(llena, baja, null, POS));
    }

    /** Un bloque que no cambia de estado no cuesta nada. (o_-) */
    @Test
    void elMismoEstadoNoTocaNada() {
        BlockState piedra = Blocks.STONE.defaultBlockState();
        assertTrue(OrganelliumField.laLuzNoCambia(piedra, piedra, null, POS));
    }

    /** LO QUE SI MUEVE LA LUZ: encender una antorcha. (o_-) */
    @Test
    void laAntorchaQueApareceSiTocaLaLuz() {
        assertFalse(OrganelliumField.laLuzNoCambia(
                Blocks.AIR.defaultBlockState(), Blocks.TORCH.defaultBlockState(), null, POS));
        assertFalse(OrganelliumField.laLuzNoCambia(
                Blocks.TORCH.defaultBlockState(), Blocks.AIR.defaultBlockState(), null, POS));
    }

    /** Y tapar: el agua no emite (0 igual que el aire) pero ATENUA => la oclusion cambio. (o_-) */
    @Test
    void elAguaQueSustituyeAlAireSiTocaLaOclusion() {
        BlockState aire = Blocks.AIR.defaultBlockState();
        BlockState agua = Blocks.WATER.defaultBlockState();
        assertEquals(aire.getLightEmission(), agua.getLightEmission(),
                "el caso solo vale si la EMISION es la misma en los dos");
        assertFalse(OrganelliumField.laLuzNoCambia(aire, agua, null, POS),
                "el agua atenua: su seccion tiene que rehornearse");
    }

    /** Dos bloques distintos que emiten LO MISMO siguen siendo otro emisor (otro color). (o_-) */
    @Test
    void dosEmisoresIgualesDeColorDistintoSiTocanLaLuz() {
        BlockState piedraLuz = Blocks.GLOWSTONE.defaultBlockState();
        BlockState linterna = Blocks.SEA_LANTERN.defaultBlockState();
        assertEquals(piedraLuz.getLightEmission(), linterna.getLightEmission(),
                "el caso solo vale si la EMISION es la misma en los dos");
        assertFalse(OrganelliumField.laLuzNoCambia(piedraLuz, linterna, null, POS),
                "el tinte del emisor viaja por bloque: hay que reescribir la seccion");
    }

    /** La puerta de texto: el mixin tiene que pasar los DOS estados, o el filtro no existe. (x_x) */
    @Test
    void elMixinUsaElCaminoConEstados() throws Exception {
        String src = Files.readString(MIXIN);
        assertTrue(src.contains("noteBlockChange((ClientLevel) (Object) this, pos, state)"),
                "el mixin tiene que llamar noteBlockChange(level, pos, state)");
        assertFalse(src.contains("noteBlockChange(pos.getX()"),
                "el camino viejo (solo coordenadas) no puede volver: rehornea el fuego en vano");
    }
}
