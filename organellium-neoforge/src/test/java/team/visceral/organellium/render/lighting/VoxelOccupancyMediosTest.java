// [DELTA] (2026-11-14) - Module: neoforge
//
// LA CLASIFICACION DE MEDIOS BLOQUES: de la FORMA del bloque a la OPACIDAD (0..3).
//
// POR QUE ESTE TEST EXISTE: el reporte del General fue "LUMINA toma los medios bloques como bloques
// completos". La causa era `state.canOcclude()`, que responde que SI a una capa de nieve de 2/16 y a
// un cubo de 16/16 por igual. La clasificacion nueva mira el VOLUMEN de la forma de oclusion.
//
// POR QUE NO SE PRUEBA `Blocks.SNOW`: en JUnit el registro de bloques esta VACIO (landmine 46), asi
// que `Blocks.SNOW.defaultBlockState()` no es una opcion. Lo que se prueba es la parte PURA: la
// aritmetica del volumen (`VoxelShape`/`AABB` no necesitan registro) y los cortes. Las formas del
// test son las de vanilla copiadas a mano (`SnowLayerBlock.SHAPE_BY_LAYER`, `SlabBlock`,
// `StairBlock`), que es justo lo que hay que fijar para que un cambio de criterio no pase inadvertido.
//
// ASCII puro. (⌒‿⌒)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.junit.jupiter.api.Test;

class VoxelOccupancyMediosTest {

    /** Una capa de nieve: la caja de `SHAPE_BY_LAYER[1]` (2/16 de alto). (o_-) */
    @Test
    void unaCapaDeNieveEsFinaNoOpaca() {
        VoxelShape unaCapa = Shapes.box(0.0, 0.0, 0.0, 16.0, 2.0, 16.0);

        assertEquals(0.125, VoxelOccupancy.volumenDeForma(unaCapa), 1.0e-9, "el volumen es 1/8");
        assertEquals(VoxelOccupancy.FINO, VoxelOccupancy.codigoPorVolumen(0.125),
                "una capa de nieve tiene que ser FINA (atenua), no OPACA (tapa)");
    }

    /** Nieve de 4 capas = medio bloque: tiene que atenuar como una losa. (o_-) */
    @Test
    void cuatroCapasDeNieveSonMedias() {
        VoxelShape cuatro = Shapes.box(0.0, 0.0, 0.0, 16.0, 8.0, 16.0);

        assertEquals(VoxelOccupancy.MEDIO, VoxelOccupancy.codigoPorVolumen(VoxelOccupancy.volumenDeForma(cuatro)));
    }

    /** Nieve de 8 capas = bloque entero (aqui `isSolidRender` ya lo coge antes). (o_-) */
    @Test
    void ochoCapasDeNieveSonOpacas() {
        VoxelShape ocho = Shapes.box(0.0, 0.0, 0.0, 16.0, 16.0, 16.0);

        assertEquals(VoxelOccupancy.OPACO, VoxelOccupancy.codigoPorVolumen(VoxelOccupancy.volumenDeForma(ocho)));
    }

    /** Una losa (media) y una escalera (tres cuartos) atenuan, no tapan. (o_-) */
    @Test
    void losaYEscaleraSonMediasYNoTapan() {
        VoxelShape losa = Shapes.box(0.0, 0.0, 0.0, 16.0, 8.0, 16.0);
        VoxelShape escalera = Shapes.or(
                Shapes.box(0.0, 0.0, 0.0, 16.0, 8.0, 16.0),
                Shapes.box(0.0, 8.0, 0.0, 16.0, 16.0, 8.0));

        assertEquals(0.5, VoxelOccupancy.volumenDeForma(losa), 1.0e-9);
        assertEquals(0.75, VoxelOccupancy.volumenDeForma(escalera), 1.0e-9);
        assertEquals(VoxelOccupancy.MEDIO, VoxelOccupancy.codigoPorVolumen(0.5));
        assertEquals(VoxelOccupancy.MEDIO, VoxelOccupancy.codigoPorVolumen(0.75),
                "una escalera es 3/4: atenua, pero no es un cubo lleno");
    }

    /**
     * [DELTA] (2026-11-14) LA VALLA ES EL CASO QUE OBLIGA A SUMAR CAJAS, NO A USAR LA ENVOLVENTE.
     *
     * <p>Una valla son un poste de 4x16x4 y dos travesanos de 16x6x4: su ENVOLVENTE mide casi el
     * cubo entero, asi que clasificarla por la envolvente la volveria OPACA. Sumando las cajas da
     * ~0,10 (FINA), que es lo que hace vanilla: la luz pasa por una valla. (o_O)</p>
     */
    @Test
    void unaVallaEsFinaAunqueSuEnvolventeSeaCasiUnCubo() {
        VoxelShape valla = Shapes.or(
                Shapes.box(6.0, 0.0, 6.0, 10.0, 16.0, 10.0),
                Shapes.box(7.0, 12.0, 0.0, 9.0, 15.0, 16.0),
                Shapes.box(7.0, 6.0, 0.0, 9.0, 9.0, 16.0));
        double volumen = VoxelOccupancy.volumenDeForma(valla);

        assertTrue(volumen > 0.05 && volumen < 0.2, "el volumen de la valla tiene que ser ~0,10 y dio " + volumen);
        assertEquals(VoxelOccupancy.FINO, VoxelOccupancy.codigoPorVolumen(volumen));
    }

    /** Lo que no ocupa nada (una seta, un cable): no atenua. (o_-) */
    @Test
    void loQueNoOcupaNadaNoAtenua() {
        assertEquals(VoxelOccupancy.NADA, VoxelOccupancy.volumenDeForma(Shapes.empty()), 1.0e-9);
        assertEquals(VoxelOccupancy.NADA, VoxelOccupancy.codigoPorVolumen(0.0));
        assertEquals(VoxelOccupancy.NADA, VoxelOccupancy.codigoPorVolumen(0.01));
    }

    /**
     * [DELTA] (2026-11-14) EL ORDEN DE LOS CODIGOS ES PARTE DEL CONTRATO.
     *
     * <p>El codigo viaja a la GPU en 2 bits y se usa como INDICE de `ORG_TRANS`
     * (`organellium_occlusion.glsl`) y de `TRANSMITANCIA` (Java). Si alguien reordena las constantes,
     * una losa pasaria a cortar la luz y una pared a dejarla pasar. Este test lo fija. (x_x)</p>
     */
    @Test
    void losCodigosSonElIndiceDeLaTabla() {
        assertEquals(0, VoxelOccupancy.NADA);
        assertEquals(1, VoxelOccupancy.FINO);
        assertEquals(2, VoxelOccupancy.MEDIO);
        assertEquals(3, VoxelOccupancy.OPACO);
        assertEquals(4, VoxelOccupancy.TRANSMITANCIA.length, "la tabla tiene una entrada por codigo");
    }

    /**
     * [DELTA] (2026-11-14) EL ESPEJO DEL SHADER TIENE LOS MISMOS CUATRO NUMEROS QUE JAVA.
     *
     * <p>La tabla de transmitancia vive DOS veces (Java y GLSL, a proposito: la GPU no puede leer una
     * constante de Java sin otro binding). Las dos tienen que decir lo mismo o el horneado y su
     * referencia de CPU dejan de coincidir y la sonda `[FieldProbe]` reporta DESAJUSTES. (o_O)</p>
     */
    @Test
    void laTablaDelShaderCoincideConLaDeJava() throws Exception {
        String include;
        try (java.io.InputStream in = VoxelOccupancyMediosTest.class.getResourceAsStream(
                "/assets/vulkanmod/shaders/include/organellium_occlusion.glsl")) {
            assertTrue(in != null, "no se encuentra el include de oclusion");
            include = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII);
        }
        String esperado = "uint[4](" + VoxelOccupancy.TRANSMITANCIA[0] + "u, "
                + VoxelOccupancy.TRANSMITANCIA[1] + "u, "
                + VoxelOccupancy.TRANSMITANCIA[2] + "u, "
                + VoxelOccupancy.TRANSMITANCIA[3] + "u)";
        assertTrue(include.contains(esperado),
                "el include tiene que declarar ORG_TRANS = " + esperado);
    }

    /**
     * [DELTA] (2026-11-15) EL AGUA ATENUA Y NO TAPA (la excepcion declarada a la regla del VOLUMEN).
     *
     * <p><b>POR QUE ES UN TEST DE TEXTO Y NO DE COMPORTAMIENTO</b>: en JUnit `BLOCK_STATE_REGISTRY`
     * esta vacio (landmine 46), asi que no se puede pedir `Blocks.WATER.defaultBlockState()` sin
     * montar el registro entero. Lo que SI se puede fijar es lo que se rompe facil: que la rama del
     * agua este ANTES del `return NADA` de `!canOcclude()` (el agua tiene `canOcclude = false`, asi
     * que puesta despues no hace nada) y que el codigo elegido sea {@link VoxelOccupancy#FINO} (si
     * fuera OPACO, una laguna taparia la luz como una pared). (o_-)</p>
     */
    @Test
    void elAguaAtenuaYNoTapa() throws Exception {
        // El .java no esta en los recursos: se lee del arbol, como hacen los otros gates de texto.
        String fuente = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/team/visceral/organellium/render/lighting/VoxelOccupancy.java"));
        int agua = fuente.indexOf("Blocks.WATER");
        int filtro = fuente.indexOf("if (!state.canOcclude())");
        assertTrue(agua > 0, "tiene que existir la rama del agua en `codigoDe`");
        assertTrue(agua < filtro,
                "la rama del agua va ANTES de `!canOcclude()`: el agua tiene canOcclude=false y detras "
                        + "no haria NADA (era el bug: no atenuaba)");
        assertTrue(fuente.substring(agua, Math.min(fuente.length(), agua + 120)).contains("FINO"),
                "el agua es FINA (9 % por bloque), no OPACA: una laguna no puede tapar como una pared");
        assertEquals(232, VoxelOccupancy.TRANSMITANCIA[VoxelOccupancy.FINO],
                "la transmitancia de FINO es la que hace que el agua atenue sin cortar");
    }
}