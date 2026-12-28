// [DELTA] MERMA (2026-12-22) - Module: neoforge
//
// Puerta de la politica y del mapeo de bloques de la foto cercana: bandas de paso con histeresis,
// y que los bloques reales del mundo cargado caigan en el tipo de paleta correcto (hierba, nieve,
// terracota, madera, hojas...). Sin cliente: bootstrap de vanilla como el resto de tests. (o_-)
package team.visceral.organellium.render.merma;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MermaPoliticaTest {

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    @ParameterizedTest
    @CsvSource({
            "0,0,2", "384,0,2", "385,0,4", "700,4,4", "860,4,4",
            "861,4,8", "1433,8,8", "1434,8,16",
            "2560,0,16", "2561,0,32", "2867,16,16", "2868,16,32",
            "5120,0,32", "5121,0,64", "5734,32,32", "5735,32,64",
            "10240,0,64", "10241,0,128", "11468,64,64", "11469,64,128",
            "16384,0,128"
    })
    void lasBandasDePasoYSuHisteresis(double distancia, int actual, int esperado) {
        assertEquals(esperado, Merma.pasoPara(distancia, actual),
                "paso para d=" + distancia + " actual=" + actual);
        // transicion suave entre bandas: umbralSalida es el techo de la histeresis donde el
        // paso fino deja de mantenerse al alejarse. (o_-)
        assertEquals(-1.0, Merma.umbralSalida(128), 1e-9, "128 no tiene siguiente paso");
        assertEquals(2560.0 * 1.12, Merma.umbralSalida(16), 1e-9, "16 sale a 2560 x 1.12");
        assertEquals(-1, Merma.pasoAnterior(2), "2 no tiene paso anterior");
        assertEquals(2, Merma.pasoAnterior(4));
        assertEquals(4, Merma.pasoAnterior(8));
        assertEquals(8, Merma.pasoAnterior(16));
        assertEquals(16, Merma.pasoAnterior(32));
        assertEquals(32, Merma.pasoAnterior(64));
        assertEquals(64, Merma.pasoAnterior(128));
        assertEquals(-1, Merma.pasoAnterior(256), "256 no es un paso valido");
        int[] finos = {2, 4, 8, 16, 32, 64};
        int[] gruesos = {4, 8, 16, 32, 64, 128};
        for (int k = 0; k < finos.length; k++) {
            double u = Merma.umbralSalida(finos[k]);
            assertTrue(u > 0.0, "umbral de salida de " + finos[k]);
            assertEquals(finos[k], Merma.pasoPara(u - 0.5, finos[k]),
                    "justo antes de " + u + " sigue el paso fino " + finos[k]);
            assertEquals(gruesos[k], Merma.pasoPara(u + 0.5, finos[k]),
                    "justo despues de " + u + " pasa al paso " + gruesos[k]);
        }
    }

    @Test
    void losBloquesRealesDelMundoSeMapeanALaPaleta() {
        assertEquals(MermaPaleta.GRASS,
                MermaCercano.tipoDeBloque(Blocks.GRASS_BLOCK.defaultBlockState()));
        assertEquals(MermaPaleta.SNOW,
                MermaCercano.tipoDeBloque(Blocks.SNOW_BLOCK.defaultBlockState()));
        assertEquals(MermaPaleta.SAND,
                MermaCercano.tipoDeBloque(Blocks.SAND.defaultBlockState()));
        assertEquals(MermaPaleta.RED_SAND,
                MermaCercano.tipoDeBloque(Blocks.RED_SAND.defaultBlockState()));
        assertEquals(MermaPaleta.TERRACOTTA,
                MermaCercano.tipoDeBloque(Blocks.TERRACOTTA.defaultBlockState()));
        assertEquals(MermaPaleta.MUD,
                MermaCercano.tipoDeBloque(Blocks.MUD.defaultBlockState()));
        assertEquals(MermaPaleta.MADERA,
                MermaCercano.tipoDeBloque(Blocks.OAK_PLANKS.defaultBlockState()));
        assertEquals(MermaPaleta.COPA,
                MermaCercano.tipoDeBloque(Blocks.OAK_LEAVES.defaultBlockState()));
        assertEquals(MermaPaleta.COPA,
                MermaCercano.tipoDeBloque(Blocks.OAK_LOG.defaultBlockState()));
        assertEquals(MermaPaleta.PACKED_ICE,
                MermaCercano.tipoDeBloque(Blocks.PACKED_ICE.defaultBlockState()));
        assertEquals(15, MermaCercano.nivelEmisor(Blocks.LANTERN.defaultBlockState()));
        assertEquals(14, MermaCercano.nivelEmisor(Blocks.TORCH.defaultBlockState()));
        assertEquals(0, MermaCercano.nivelEmisor(Blocks.STONE.defaultBlockState()));
    }

    @Test
    void elNbtGuardadoVuelcaAlturaBloqueYAgua() {
        // chunk (0,0): columna (5,7) hierba en y=64; columna (6,7) agua y fondo arena. (o_-)
        int minY = -64;
        int alturaMundo = 384;
        int bits = 9;
        int vpl = 64 / bits;
        long[] hm = new long[37];
        putBits(hm, 5 + 7 * 16, 65 - minY, bits, vpl);
        putBits(hm, 6 + 7 * 16, 63 - minY, bits, vpl);

        CompoundTag tag = new CompoundTag();
        tag.putInt("xPos", 0);
        tag.putInt("zPos", 0);
        CompoundTag hms = new CompoundTag();
        hms.put("MOTION_BLOCKING", new LongArrayTag(hm));
        tag.put("Heightmaps", hms);
        ListTag secs = new ListTag();
        // seccion Y=4 (64..79): hierba por defecto + antorcha en (5, y=68, 7). (o_-)
        CompoundTag s4 = new CompoundTag();
        s4.putByte("Y", (byte) 4);
        CompoundTag bs4 = new CompoundTag();
        ListTag pal4 = new ListTag();
        CompoundTag p4 = new CompoundTag();
        p4.putString("Name", "minecraft:grass_block");
        CompoundTag p4t = new CompoundTag();
        p4t.putString("Name", "minecraft:torch");
        pal4.add(p4);
        pal4.add(p4t);
        bs4.put("palette", pal4);
        long[] datos4 = new long[256];
        int idxTorch = (4 << 8) | (7 << 4) | 5;
        putPal4(datos4, idxTorch, 1);
        bs4.put("data", new LongArrayTag(datos4));
        s4.put("block_states", bs4);
        secs.add(s4);
        // seccion Y=3 (48..63): arena por defecto + agua en (6,61..62,7). (o_-)
        CompoundTag s3 = new CompoundTag();
        s3.putByte("Y", (byte) 3);
        CompoundTag bs3 = new CompoundTag();
        ListTag pal3 = new ListTag();
        CompoundTag p3a = new CompoundTag();
        p3a.putString("Name", "minecraft:sand");
        CompoundTag p3b = new CompoundTag();
        p3b.putString("Name", "minecraft:water");
        pal3.add(p3a);
        pal3.add(p3b);
        bs3.put("palette", pal3);
        long[] datos3 = new long[256];
        int idx61 = (13 << 8) | (7 << 4) | 6;
        int idx62 = (14 << 8) | (7 << 4) | 6;
        putPal4(datos3, idx61, 1);
        putPal4(datos3, idx62, 1);
        bs3.put("data", new LongArrayTag(datos3));
        s3.put("block_states", bs3);
        secs.add(s3);
        tag.put("sections", secs);

        int[] altura = new int[MermaGuardado.LADO * MermaGuardado.LADO];
        byte[] tipo = new byte[altura.length];
        byte[] agua = new byte[altura.length];
        java.util.Arrays.fill(altura, MermaCercano.MIN_SENTINELA);
        java.util.Arrays.fill(tipo, (byte) -1);
        MermaGuardado.Emisores em = new MermaGuardado.Emisores();
        int n = MermaGuardado.volcarTag(tag, 0, 0, 0, 0, altura, tipo, agua, minY, alturaMundo, em);
        assertEquals(2, n, "dos columnas con datos");
        int iG = 5 + MermaGuardado.LADO * 7;
        assertEquals(65, altura[iG], "cara superior de la hierba en y=64");
        assertEquals(MermaPaleta.GRASS, tipo[iG] & 0xFF);
        assertEquals(0, agua[iG]);
        int iW = 6 + MermaGuardado.LADO * 7;
        assertEquals(61, altura[iW], "fondo de arena en y=60");
        assertEquals(MermaPaleta.SAND, tipo[iW] & 0xFF);
        assertEquals(1, agua[iW], "columna con agua");
        assertEquals(-1, (int) tipo[7 + MermaGuardado.LADO * 7], "columna sin dato queda a -1");
        assertEquals(4, em.n, "una antorcha recogida como emisor");
        assertEquals(5, em.datos[0]);
        assertEquals(7, em.datos[1]);
        assertEquals(68, em.datos[2]);
        assertEquals(14, em.datos[3]);
    }

    @Test
    void losEmisoresSeMapeanYLaLuzLejanaSeDifunde() {
        assertEquals(14, MermaGuardado.nivelEmision("torch"));
        assertEquals(15, MermaGuardado.nivelEmision("lava"));
        assertEquals(15, MermaGuardado.nivelEmision("lantern"));
        assertEquals(10, MermaGuardado.nivelEmision("soul_lantern"));
        assertEquals(0, MermaGuardado.nivelEmision("stone"));
        assertEquals(0, MermaGuardado.nivelEmision(null));
        assertEquals(MermaPaleta.LAVA, MermaCercano.tipoDeNombre("lava"));

        int n = 8;
        int paso = 2;
        int m = n + 1;
        int[] topes = new int[m * m];
        java.util.Arrays.fill(topes, 64); // cara superior en y=64 (o_-)
        // emisor (70, 70, 65, 8): la sub-celda (71,71) recibe luz; la esquina (65,65) queda a 0.
        int[] emisores = new int[]{70, 70, 65, 8};
        byte[] luz = MermaFuente.luzDeEmisores(emisores, 64, 64, paso, n, topes);
        assertNotNull(luz);
        int idxCerca = 3 + 8 * 3; // subPara(2)=1: centro (71,71). (o_-)
        assertTrue((luz[idxCerca] & 0xFF) >= 4,
                "luz cerca del emisor: " + (luz[idxCerca] & 0xFF));
        assertEquals(0, luz[0] & 0xFF, "esquina lejana sin luz");
        assertEquals(null, MermaFuente.luzDeEmisores(new int[0], 64, 64, paso, n, topes),
                "sin emisores no hay luz");

        // Oclusion: un muro (cresta de 16 bloques) entre emisor y celda tapa la luz; sin muro
        // la misma celda recibe luz. (o_-)
        int[] topesMuro = new int[m * m];
        java.util.Arrays.fill(topesMuro, 64);
        for (int i = 2; i <= 4; i++) {
            for (int j = 0; j < m; j++) {
                topesMuro[i + m * j] = 80;
            }
        }
        int[] em = new int[]{66, 66, 65, 15};
        int idxDetras = 5 + 8 * 1; // centro (75, 67), detras del muro. (o_-)
        byte[] luzPlano = MermaFuente.luzDeEmisores(em, 64, 64, paso, n, topes);
        byte[] luzMuro = MermaFuente.luzDeEmisores(em, 64, 64, paso, n, topesMuro);
        assertNotNull(luzPlano);
        assertNotNull(luzMuro);
        assertTrue((luzPlano[idxDetras] & 0xFF) > 0, "sin muro la celda recibe luz");
        assertEquals(0, luzMuro[idxDetras] & 0xFF, "el muro tapa la luz");

        // Emisores del anillo cercano: filtrado por rectangulo de tesela con margen. (o_-)
        MermaCercano.Mapa mapa = new MermaCercano.Mapa(0, 0, 16, 16, new int[256],
                new byte[256], new byte[256], 1,
                new int[]{10, 10, 65, 14, 500, 500, 65, 15});
        int[] cerca = mapa.emisoresEn(0, 0, 16, 16);
        assertNotNull(cerca);
        assertEquals(4, cerca.length);
        assertEquals(10, cerca[0]);
        assertEquals(14, cerca[3]);
        assertEquals(null, mapa.emisoresEn(600, 600, 16, 4));

        // Chunk ausente en la foto (altura centinela) = sin dato, aunque el byte de tipo sea 0. (o_-)
        int[] altHueco = new int[256];
        java.util.Arrays.fill(altHueco, MermaCercano.MIN_SENTINELA);
        MermaCercano.Mapa hueco = new MermaCercano.Mapa(0, 0, 16, 16, altHueco,
                new byte[256], new byte[256], 2, new int[0]);
        assertEquals(-1, hueco.tipoEn(3, 3), "altura centinela = tipo sin dato");
    }

    private static void putBits(long[] dst, int idx, int valor, int bits, int vpl) {
        int palabra = idx / vpl;
        int desp = (idx - palabra * vpl) * bits;
        dst[palabra] |= ((long) valor & ((1L << bits) - 1L)) << desp;
    }

    private static void putPal4(long[] dst, int idx, int valor) {
        int palabra = idx / 16;
        int desp = (idx - palabra * 16) * 4;
        dst[palabra] |= ((long) valor & 15L) << desp;
    }
}
