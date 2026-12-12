// [DELTA] LUMINA 2.0 (2026-11-18) - puerta de L2-P10b-1: EL CRISTAL TINE LA LUZ QUE LO CRUZA (G15).
//
// Vanilla NO puede hacer esto: su lightmap es una tabla 2D (nivel de bloque, nivel de cielo) y un
// nivel de luz no lleva color, asi que un cristal rojo y uno azul dan la MISMA luz. Aqui el color es
// el invariante (L27) y el dato ya estaba en la GPU (`SectionAlbedo` sube el MapColor de cada bloque).
//
// ESTADO (19-11, noche): la atenuacion esta encendida y medida. El TINTE estaba ROTO y esta puerta no
// lo veia: `state.getMapColor(...)` devuelve NONE (0) para el cristal de color -`StainedGlassBlock` no
// sobreescribe `getMapColor`-, asi que la condicion `color != 0` era SIEMPRE falsa y el flag no hacia
// absolutamente nada. Se supo porque el banco es DETERMINISTA: con el tinte a on y a off las dos
// capturas salian identicas al 0,00002 de luma. Ahora el color sale de `BeaconBeamBlock.getColor()` y
// viaja como INDICE en el alfa (224 + ordinal). Y la puerta 2 fija justo eso: que un cristal de color
// TIENE indice, y que el vidrio normal, la piedra y el vidrio tenido NO.
//
// Las dos lecciones de las corridas anteriores siguen en pie (landmines 153 y 156): (a) la escena no
// puede tener una segunda fuente que domine, y (b) el COLOR del A/B tiene que cambiar la escala del
// efecto -ambar filtrado por rojo sigue pareciendo ambar-.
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
//      era la pregunta "esto tine?". Sin la marca el shader tendria que adivinar por el rgb, y el
//      VIDRIO NORMAL (MapColor 0 = negro) apagaria la luz que lo cruza.
//   3. EL VIDRIO TENIDO VA A OPACO. En vanilla no deja pasar NADA; aqui se colaba entero.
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
    private static final Path TERRAIN_VSH = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.vsh");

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
     * **EL INDICE DE TINTE: SOLO EL CRISTAL CON COLOR PROPIO, Y CON SU COLOR.**
     *
     * <p>Esta es la mitad que estaba ROTA y que la version anterior de esta puerta no veia, porque le
     * pasaba el {@code MapColor} como argumento y daba por hecho que el bloque tenia uno. No lo tiene:
     * {@code StainedGlassBlock} no sobreescribe {@code getMapColor} y el default es {@code NONE}, asi
     * que el predicado real era siempre falso. Ahora se pregunta al bloque ({@code BeaconBeamBlock}) y
     * se compara el ORDINAL del color, que es lo que viaja en el alfa.</p>
     */
    @Test
    void elIndiceDeTinteSaleDelColorDelCristal() {
        var azul = net.minecraft.world.level.block.Blocks.BLUE_STAINED_GLASS.defaultBlockState();
        assertEquals(net.minecraft.world.item.DyeColor.BLUE.ordinal(),
                VoxelOccupancy.indiceDeTinte(azul),
                "el cristal azul tine, y con el indice de SU color");

        var rojo = net.minecraft.world.level.block.Blocks.RED_STAINED_GLASS.defaultBlockState();
        assertEquals(net.minecraft.world.item.DyeColor.RED.ordinal(),
                VoxelOccupancy.indiceDeTinte(rojo), "el cristal rojo, con el suyo");

        var vidrio = net.minecraft.world.level.block.Blocks.GLASS.defaultBlockState();
        assertEquals(-1, VoxelOccupancy.indiceDeTinte(vidrio),
                "el vidrio NORMAL no tine: no tiene color de tinte propio");

        assertEquals(-1, VoxelOccupancy.indiceDeTinte(
                net.minecraft.world.level.block.Blocks.STONE.defaultBlockState()),
                "un cubo opaco no tine (la luz muere antes de cruzarlo)");
        assertEquals(-1, VoxelOccupancy.indiceDeTinte(
                net.minecraft.world.level.block.Blocks.TINTED_GLASS.defaultBlockState()),
                "el vidrio tenido no tine: es opaco en vanilla");
    }

    /**
     * **LA TABLA DEL SHADER ES LA DE VANILLA, VALOR A VALOR.**
     *
     * <p>El shader no puede leer {@code DyeColor}: lleva los 16 colores como constantes. Este test
     * compara esa tabla con {@code DyeColor.getMapColor().col} leyendo el propio {@code .glsl}, asi
     * que un cambio de color en vanilla (o un dedazo al pegar la tabla) sale aqui y no en una foto.</p>
     */
    @Test
    void laTablaDelShaderEsLaDeDyeColor() throws Exception {
        String tinte = Files.readString(TINTE);
        int i = tinte.indexOf("ORG_TINTES[16] = uint[16](");
        assertTrue(i > 0, "la tabla de los 16 colores tiene que estar en el include");
        int fin = tinte.indexOf(';', i);
        String trozo = tinte.substring(i, fin);
        java.util.List<Integer> hallados = new java.util.ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("0x([0-9A-Fa-f]{6})u").matcher(trozo);
        while (m.find()) {
            hallados.add(Integer.parseInt(m.group(1), 16));
        }
        var colores = net.minecraft.world.item.DyeColor.values();
        assertEquals(colores.length, hallados.size(),
                "tienen que estar los 16 (uno por DyeColor)");
        for (int k = 0; k < colores.length; k++) {
            assertEquals(colores[k].getMapColor().col & 0xFFFFFF, hallados.get(k).intValue(),
                    "el color " + k + " (" + colores[k] + ") no coincide con DyeColor.getMapColor()");
        }
    }

    /**
     * **EL ALFA QUE VIAJA: 224 + indice = tine, 255 = neutro, 0 = sin subir.**
     */
    @Test
    void elAlfaDelAlbedoLlevaElIndiceDelColor() {
        int slot = 7;
        int muestra = 33;
        int azul = net.minecraft.world.item.DyeColor.BLUE.ordinal();
        SectionAlbedo.pon(slot, muestra, 0xAB1B1B, azul);
        int tenida = SectionAlbedo.muestra(slot, muestra);
        assertEquals(SectionAlbedo.ALFA_TINTE_BASE + azul, (tenida >>> 24) & 0xFF,
                "el alfa es 224 + ordinal: el shader saca de ahi QUE color filtra");
        // [DELTA] LUMINA PERF (2026-12-02): EL RGB SOLO VIAJA CON EL COLOR ENCENDIDO. Con la GI y el
        // rebote apagados (el default) el albedo de host guarda 1 byte por muestra y el rgb que se
        // entrega es el NEUTRO, que es EXACTAMENTE lo que `SectionEmitters` escribe en ese modo
        // (`albedoUtil` en false => no calcula el MapColor). El byte que se guarda en los dos modos es
        // el ALFA, que es el unico que usan el tinte y la marca de "subido". (o_-)
        assertEquals(SectionAlbedo.conColor() ? 0xAB1B1B : SectionAlbedo.NEUTRO, tenida & 0xFFFFFF,
                "con color, el MapColor del bloque viaja intacto; sin el, el neutro del productor");

        SectionAlbedo.pon(slot, muestra + 1, 0x7F7F7F, -1);
        assertEquals(0xFF, (SectionAlbedo.muestra(slot, muestra + 1) >>> 24) & 0xFF,
                "el neutro sigue siendo 255 (la marca de 'subido' de siempre)");

        // Y 0 sigue significando "sin subir" (la landmine de la imagen que no nace a cero).
        SectionAlbedo.limpiar(slot + 1);
        assertEquals(0, (SectionAlbedo.muestra(slot + 1, 0) >>> 24) & 0xFF,
                "limpiar deja el ALFA a 0: sin dato, sin tinte y sin rebote");

        // Los 16 caben en el rango y el ultimo no pisa el 255 de "neutro".
        assertTrue(SectionAlbedo.ALFA_TINTE_BASE + 15 < 0xFF,
                "224 + 15 tiene que quedar por debajo de 255 (si no, el ultimo color seria 'neutro')");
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
        assertTrue(tinte.contains("const uint ORG_ALFA_TINTE_BASE = 224u;"),
                "y su marca tiene que ser la MISMA que SectionAlbedo.ALFA_TINTE_BASE (224)");
        assertTrue(tinte.contains("ORG_TINTES[a.r - ORG_ALFA_TINTE_BASE]"),
                "el color se resuelve por INDICE: el color del albedo no puede llevar el tinte porque"
                        + " para la GI gba == 0 significa AIRE, y la marca va en r");
        assertTrue(tinte.contains("return (m > 0.0) ? (v / m) : vec3(1.0);"),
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

    /**
     * **EL CIELO NO SE TINE, Y ESO ES UNA DECISION, NO UN OLVIDO.**
     *
     * <p>La tentacion al ver "el tinte es sutil" es multiplicar tambien el termino de cielo. Seria un
     * desastre: el `skyTerm` es la luz del SOL, no la de un emisor, y una pared de cristal de color no
     * tiene por que tenir el mundo entero al mediodia. Ademas ese termino viene del lightmap de vanilla
     * y no lleva color por construccion: para tenir la luz del dia de verdad hay que acumular
     * irradiancia POR CANAL (clase P2/P11), no multiplicar una tabla.</p>
     *
     * <p>Esta puerta fija las DOS mitades del contrato: el cielo se suma SIN tinte, y el tinte solo
     * multiplica el termino de BLOQUE (el de los emisores).</p>
     */
    @Test
    void elCieloNoSeTineYElTinteSoloTocaElTerminoDeBloque() throws Exception {
        String vsh = Files.readString(TERRAIN_VSH);
        // [DELTA] R2 (2026-11-24): el cielo sale por su propia variable y se SUMA al aporte de bloque,
        // asi que no hay ninguna forma de que lo alcance un tinte. Y el unico tinte que queda es el del
        // bloque, aplicado DENTRO de la rama nuestra. (o_-)
        assertTrue(vsh.contains("vec3 cielo = Color.rgb * skyTerm;"),
                "el cielo se suma SIN tinte (si se tinera, una ventana de color cambiaria el mundo entero)");
        assertTrue(vsh.contains("vec3 total = cielo + aporte;"),
                "el total es CIELO + aporte de bloque, y el cielo viaja por su propia variable");
        assertFalse(vsh.contains("skyTerm * tinte"),
                "el tinte NO puede multiplicar el termino de cielo");
        assertFalse(vsh.contains("Color.rgb * skyTerm *"),
                "el cielo tampoco se tine por el otro lado");
        // [DELTA] D0 (2026-11-24): lo UNICO que puede escalar el cielo es la perilla de oscuridad
        // nocturna (y con el sol arriba vale 1,0 exacto). Cualquier otro factor sobre `cielo` seria
        // un tinte escondido. (o_-)
        assertTrue(vsh.contains("cielo * mix(u_OrgNoche, 1.0, sol)"),
                "el cielo solo se escala por la oscuridad NOCTURNA, y solo donde no hay sol");
        // [DELTA] LUMINA (2026-12-01): el aporte es una MEZCLA CONVEXA, asi que el tinte del bloque tiene
        // que ir SOLO en el extremo nuestro (`propio * mix(1, Color, 0.5)`) y el extremo de vanilla
        // queda TAL CUAL. Se sigue vigilando lo mismo: el tinte no toca el cielo y no toca la ley de
        // vanilla. (o_-)
        assertTrue(vsh.contains("aporte = mix(suyo, propio * mix(vec3(1.0), Color.rgb, 0.5), orgPesoDueno(fld.a));"),
                "el tinte del bloque solo toca NUESTRO aporte, y a media fuerza (al 100 % el agua se"
                        + " apaga): es el extremo nuestro de la banda");
        assertTrue(vsh.contains("vec3 suyo = Color.rgb * blockTerm;"),
                "y el extremo de vanilla va TAL CUAL (su color del vertice UNA vez, sin tinte nuestro)");
    }
}
