// [DELTA] LUMINA 2.0 (2026-11-18) - puerta de L2-P10b-1: EL CRISTAL TINE LA LUZ QUE LO CRUZA (G15).
//
// Vanilla NO puede hacer esto: su lightmap es una tabla 2D (nivel de bloque, nivel de cielo) y un
// nivel de luz no lleva color, asi que un cristal rojo y uno azul dan la MISMA luz. Aqui el color es
// el invariante (L27) y el dato ya estaba en la GPU (`SectionAlbedo` sube el MapColor de cada bloque).
//
// ESTADO (19-11): las DOS cosas encendidas y MEDIDAS. La atenuacion es una correccion (el cristal no
// es el vacio; el vidrio tenido no deja pasar la luz y aqui se colaba entera). El tinte se midio con
// cristal AZUL y camara lateral: la luz que lo cruza pierde el ambar y gana azul (luma -55,3 %,
// dominancia azul +0,0507). Dos lecciones que costaron dos corridas y estan en las landmines 153 y
// 156: (a) la escena no puede tener una segunda fuente que domine, y (b) el COLOR del A/B tiene que
// cambiar la escala del efecto -ambar filtrado por rojo sigue pareciendo ambar-.
//
// LO QUE NO HACE, declarado: el campo guarda UN color por muestra (manda la fuente que mas aporta) y
// el CIELO es el lightmap de vanilla, que no pasa por este camino => una ventana de colores a la luz
// del dia no se tine. Para eso hay que acumular irradiancia POR CANAL (P2/P11). Ver el doc 36.2.
//
// LO QUE FIJA ESTA PUERTA, y por que cada mitad es necesaria:
//   1. EL CRISTAL TIENE QUE ATENUAR (codigo FINO). El march solo mira las celdas que atenuan: si el
//      cristal sigue siendo "aire" (lo que era hasta hoy: `noOcclusion()` => NADA) el rayo lo cruza
//      SIN VERLO y no hay donde colgar el tinte.
//   2. EL ALFA DEL ALBEDO TIENE QUE MARCARLO (254). El color de un bloque ya viaja; lo que no viajaba
//      era la pregunta "¿esto tine?". Sin la marca el shader tendria que adivinar por el rgb, y el
//      VIDRIO NORMAL (MapColor 0 = negro) apagaria la luz que lo cruza.
//   3. EL VIDRIO TEÑIDO VA A OPACO. En vanilla no deja pasar NADA; aqui se colaba entero.
//   4. EL SHADER TIENE QUE LLAMARLO en el horneado Y en el splat (si solo lo hiciera uno, la antorcha
//      de la mano y la colocada darian luces distintas al cruzar el mismo cristal).
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeAll;

import team.visceral.organellium.support.TestBootstrap;
import org.junit.jupiter.api.Test;

class TinteCristalTest {

    private static final Path TINTE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/include/organellium_tinte.glsl");
    private static final Path BAKE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_bake/field_bake.csh");
    private static final Path SPLAT = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_splat/field_splat.csh");

    @BeforeAll
    static void arrancarVanilla() {
        TestBootstrap.vanilla();
    }

    /**
     * **EL CRISTAL ATENUA UN POCO Y EL TINTED GLASS NO DEJA PASAR NADA.**
     *
     * <p>Es la mitad que hace posible el tinte: sin un codigo de ocupacion, el rayo atraviesa el
     * cristal sin verlo y no hay celda donde leer el color.</p>
     */
    @Test
    void elCristalAtenuaYElVidrioTenidoNoDejaPasar() {
        int vidrio = VoxelOccupancy.codigoDe(net.minecraft.world.level.block.Blocks.GLASS
                .defaultBlockState(), null, 0, 0, 0);
        assertEquals(VoxelOccupancy.FINO, vidrio,
                "el vidrio tiene que atenuar (si es NADA, el rayo lo cruza sin verlo y no hay tinte)");

        int rojo = VoxelOccupancy.codigoDe(
                net.minecraft.world.level.block.Blocks.RED_STAINED_GLASS.defaultBlockState(),
                null, 0, 0, 0);
        assertEquals(VoxelOccupancy.FINO, rojo, "el cristal de color atenua igual que el normal");

        int tenido = VoxelOccupancy.codigoDe(
                net.minecraft.world.level.block.Blocks.TINTED_GLASS.defaultBlockState(), null, 0, 0, 0);
        assertEquals(VoxelOccupancy.OPACO, tenido,
                "el vidrio tenido es OPACO: en vanilla no deja pasar la luz (aqui se colaba entera)");

        // Y el suelo sigue opaco y el aire sigue siendo aire (la regla no se ha comido los extremos).
        assertEquals(VoxelOccupancy.OPACO, VoxelOccupancy.codigoDe(
                net.minecraft.world.level.block.Blocks.STONE.defaultBlockState(), null, 0, 0, 0));
        assertEquals(VoxelOccupancy.NADA, VoxelOccupancy.codigoDe(
                net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), null, 0, 0, 0));
    }

    /**
     * **LA MARCA DEL TINTE: SOLO EL CRISTAL CON COLOR PROPIO.**
     *
     * <p>El VIDRIO NORMAL es el caso que obliga a la marca: su {@code MapColor} es NONE (0) y si se
     * usara el rgb tal cual, la luz que cruza una ventana saldria NEGRA. Por eso el tinte no se
     * deduce del color: se declara en el alfa.</p>
     */
    @Test
    void soloElCristalConColorPropioTine() {
        var rojo = net.minecraft.world.level.block.Blocks.RED_STAINED_GLASS.defaultBlockState();
        assertTrue(VoxelOccupancy.tineLaLuz(rojo, rojo.getMapColor(null, null)),
                "el cristal rojo tine (su MapColor es el tinte)");

        var vidrio = net.minecraft.world.level.block.Blocks.GLASS.defaultBlockState();
        assertFalse(VoxelOccupancy.tineLaLuz(vidrio, vidrio.getMapColor(null, null)),
                "el vidrio NORMAL no tine: su MapColor es 0 y pintaria de negro la luz");

        var piedra = net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
        assertFalse(VoxelOccupancy.tineLaLuz(piedra, piedra.getMapColor(null, null)),
                "un cubo opaco no tine (la luz muere antes de cruzarlo)");

        var tenido = net.minecraft.world.level.block.Blocks.TINTED_GLASS.defaultBlockState();
        assertFalse(VoxelOccupancy.tineLaLuz(tenido, tenido.getMapColor(null, null)),
                "el vidrio tenido no tine: es opaco");
    }

    /**
     * **EL ALFA QUE VIAJA: 254 = tine, 255 = neutro, y la marca no rompe el "sin subir" (0).**
     */
    @Test
    void elAlfaDelAlbedoDistingueTinteDeNeutroYSinSubir() {
        int slot = 7;
        int muestra = 33;
        SectionAlbedo.pon(slot, muestra, 0xAB1B1B, true);
        int tenida = SectionAlbedo.muestra(slot, muestra);
        assertEquals(SectionAlbedo.ALFA_TINTE, (tenida >>> 24) & 0xFF,
                "el alfa 254 es la marca de TINE");
        assertEquals(0xAB1B1B, tenida & 0xFFFFFF, "y el color del bloque viaja intacto");

        SectionAlbedo.pon(slot, muestra + 1, 0x7F7F7F, false);
        assertEquals(0xFF, (SectionAlbedo.muestra(slot, muestra + 1) >>> 24) & 0xFF,
                "el neutro sigue siendo 255 (la marca de 'subido' de siempre)");

        // Y 0 sigue significando "sin subir" (la landmine de la imagen que no nace a cero).
        SectionAlbedo.limpiar(slot + 1);
        assertEquals(0, SectionAlbedo.muestra(slot + 1, 0),
                "limpiar deja 0: sin dato, sin tinte y sin rebote");
    }

    /**
     * **LOS SHADERS LO LLAMAN, Y EN LOS DOS SITIOS.** Textual a proposito: lo que se fija es el
     * CONTRATO (el horneado y el splat tiran del mismo tinte y el splat lee el albedo que ya tenia
     * enlazado). La compilacion de verdad la hace `FieldShadersCompileTest` con shaderc.
     */
    @Test
    void elHorneadoYElSplatAplicanElTinte() throws Exception {
        String tinte = Files.readString(TINTE);
        assertTrue(tinte.contains("vec3 orgTinteRayo(ivec3 a, ivec3 b, ivec3 org) {"),
                "la funcion del tinte tiene que existir en el include compartido");
        assertTrue(tinte.contains("const uint ORG_ALFA_TINTE = 254u;"),
                "y su marca tiene que ser la MISMA que SectionAlbedo.ALFA_TINTE (254)");
        assertTrue(tinte.contains("return (m > 0.0) ? (c / m) : vec3(1.0);"),
                "el tono se normaliza por el canal maximo: si no, el cristal rojo apagaria la luz");
        // El DDA del tinte es el MISMO del escalar (mismos acumuladores, mismos ejes).
        assertTrue(tinte.contains("int steps = max(adx, max(ady, adz));"),
                "el tinte recorre la MISMA linea que la transmitancia");
        assertTrue(tinte.contains("if (c >= 3) {\n            return tinte;"),
                "un cubo lleno CORTA el tinte (la magnitud la decide el escalar)");

        String bake = Files.readString(BAKE);
        assertTrue(bake.contains("#define ORG_ALBEDO_BINDING 4"),
                "el horneado lee el albedo en el binding 4 (el 5o descriptor de su pipeline)");
        assertTrue(bake.contains("tinteMax = orgTinteRayo(ep, blk, org);"),
                "y lo llama para la fuente que manda");
        assertTrue(bake.contains("r = (r * tr0) / 255u;"),
                "el color del ganador se multiplica por el tinte antes de escribirlo");

        String splat = Files.readString(SPLAT);
        assertTrue(splat.contains("#define ORG_ALBEDO_BINDING 7"),
                "el splat usa el albedo que YA tenia enlazado (binding 7)");
        assertTrue(splat.contains("vec3 tinte = orgTinteRayo(ep, blk, org);"),
                "la luz dinamica tiene que atravesar el MISMO cristal (si no, la mano y la colocada"
                        + " dan luces distintas)");
        assertTrue(splat.contains("bestR = ((col & 255u) * tr0) / 255u;"),
                "y el color del ganador dinamico tambien pasa por el tinte");
    }
}
