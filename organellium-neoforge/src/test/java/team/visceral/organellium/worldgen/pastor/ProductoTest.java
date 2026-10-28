// [DELTA] (2026-10-27) ADR-0020 P5 (test): la puerta de PastorProducto. Todo se mide contra el
// SEAM de test (ServidorCoral falso) y contra holders VANILLA (HolderFalso extiende
// GenerationChunkHolder): el bump CAS, el completeFuture y el futuro del status son los de
// verdad; lo unico falseado es el coral (que exige un ServerLevel) y el mapa.
// Casos: flag apagado (cero efectos), sin producto (sin bump), camino feliz (bump + servir +
// futuro pagado), servir=false (futuro completo igual: ley anti-hueco), bump perdido (no sirve
// y no completa), padre ausente y status ajeno. (o_O)
package team.visceral.organellium.worldgen.pastor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;
import team.visceral.organellium.worldgen.pastor.fake.CmFalso;
import team.visceral.organellium.worldgen.pastor.fake.HolderFalso;

class ProductoTest {

    /**
     * Escalera resuelta en @BeforeAll: ChunkStatus registra sus estados en BuiltInRegistries y
     * esa clase EXIGE el arranque de vanilla (mismo motivo que AvanzaTest) (x_x).
     */
    private static ChunkStatus EMPTY;
    private static ChunkStatus BIOMES;
    private static ChunkStatus NOISE;
    private static ChunkStatus SURFACE;

    /** Posicion NO diagonal y con Z negativa: una transposicion X/Z se ve en la asercion. (o_O) */
    private static final int CX = 3;
    private static final int CZ = -7;

    @BeforeAll
    static void arranqueVanilla() {
        TestBootstrap.vanilla();
        EMPTY = ChunkStatus.EMPTY;
        BIOMES = ChunkStatus.BIOMES;
        NOISE = ChunkStatus.NOISE;
        SURFACE = ChunkStatus.SURFACE;
    }

    @BeforeEach
    void limpiaBandera() {
        System.clearProperty(PastorProducto.FLAG);
    }

    @AfterEach
    void restauraBandera() {
        System.clearProperty(PastorProducto.FLAG); // nunca dejar el pastor encendido a los demas tests
    }

    // ------------------------------------------------------------------ dobles

    /** Coral falso: cuenta llamadas y contesta el guion. (^-^) */
    private static final class CoralFalso implements PastorProducto.ServidorCoral {
        private final boolean listo;
        private final boolean sirve;
        private int listoVeces;
        private int servirVeces;
        private int ultimoX = Integer.MIN_VALUE;
        private int ultimoZ = Integer.MIN_VALUE;
        private ProtoChunk ultimoProto;

        CoralFalso(boolean listo, boolean sirve) {
            this.listo = listo;
            this.sirve = sirve;
        }

        @Override
        public boolean listo(int x, int z) {
            this.listoVeces++;
            this.ultimoX = x;
            this.ultimoZ = z;
            return this.listo;
        }

        @Override
        public boolean servir(ProtoChunk proto) {
            this.servirVeces++;
            this.ultimoProto = proto;
            return this.sirve;
        }
    }

    /**
     * Chunk de ALTURA CERO: sin secciones no hace falta Registry&lt;Biome&gt; (en 1.21.1 el registro
     * de biomas es de datapack y un JUnit no lo tiene). El camino bajo prueba no lee bloques:
     * solo `setPersistedStatus` y el futuro del holder. (o_O)
     */
    private static ProtoChunk proto(ChunkPos pos) {
        return new ProtoChunk(pos, UpgradeData.EMPTY, LevelHeightAccessor.create(0, 0), null, null);
    }

    private static long clave() {
        return ChunkPos.asLong(CX, CZ);
    }

    /** Holder con el padre (BIOMES) ya pagado CON un ProtoChunk real: el caso sano. (o_-) */
    private static HolderFalso holderConPadre(CmFalso cm, ProtoChunk[] proto) {
        HolderFalso h = cm.crear(CX, CZ);
        proto[0] = proto(new ChunkPos(CX, CZ));
        h.pagar(BIOMES, proto[0]);
        h.iniciar(BIOMES); // el bump que el motor consumio para pedir NOISE
        return h;
    }

    /** Contador de `resumen()` (los estaticos son globales: los tests miden DELTAS) (mu_mu). */
    private static long contador(String clave) {
        String fila = PastorProducto.resumen();
        String aguja = clave + "=";
        int i = fila.indexOf(aguja);
        assertTrue(i >= 0, "falta el contador " + clave + " en: " + fila);
        int ini = i + aguja.length();
        int fin = ini;
        while (fin < fila.length() && Character.isDigit(fila.charAt(fin))) {
            fin++;
        }
        return Long.parseLong(fila.substring(ini, fin));
    }

    // ------------------------------------------------------------------ casos

    /** (a) Flag APAGADO: no disponible y el intento no toca NADA (cero efectos). (mu_mu) */
    @Test
    void flagApagadoNoTocaNada() {
        System.setProperty(PastorProducto.FLAG, "false");
        CmFalso cm = new CmFalso();
        ProtoChunk[] proto = new ProtoChunk[1];
        HolderFalso h = holderConPadre(cm, proto);
        CoralFalso coral = new CoralFalso(true, true);
        PastorProducto producto = new PastorProducto(coral);

        assertFalse(producto.disponible(), "flag OFF = no disponible");
        assertFalse(producto.intentar(clave(), h, NOISE), "flag OFF = nunca paga el status");
        assertEquals(BIOMES, h.iniciado(), "startedWork intacto con el flag apagado");
        assertEquals(0, coral.listoVeces, "el coral ni se consulta con el flag apagado");
        assertEquals(0, coral.servirVeces, "el coral ni se sirve con el flag apagado");
        assertFalse(h.pagado(NOISE), "el futuro de NOISE sigue sin pagar");
    }

    /** (b) Sin producto: NO se gana el bump a ciegas (la orfandad de W1). (x_x) */
    @Test
    void sinProductoNoGanaElBump() {
        System.setProperty(PastorProducto.FLAG, "true");
        CmFalso cm = new CmFalso();
        ProtoChunk[] proto = new ProtoChunk[1];
        HolderFalso h = holderConPadre(cm, proto);
        CoralFalso coral = new CoralFalso(false, true);
        PastorProducto producto = new PastorProducto(coral);
        long sinProducto0 = contador("sinProducto");

        assertTrue(producto.disponible(), "flag ON con servidor = disponible");
        assertFalse(producto.intentar(clave(), h, NOISE), "sin cuadro residente no se paga NOISE");
        assertEquals(BIOMES, h.iniciado(), "SIN bump: startedWork sigue en el padre");
        assertEquals(1, coral.listoVeces, "se pregunto una vez por el producto");
        assertEquals(0, coral.servirVeces, "sin producto jamas se sirve");
        assertFalse(h.pagado(NOISE), "el futuro de NOISE sigue sin pagar");
        assertEquals(sinProducto0 + 1, contador("sinProducto"), "se conto SIN_PRODUCTO");
        assertEquals(CX, coral.ultimoX, "coordenada X sin transponer (landmine 21)");
        assertEquals(CZ, coral.ultimoZ, "coordenada Z sin transponer (landmine 21)");
    }

    /** (c) Camino feliz: gana el bump, sirve el padre y deja el futuro de NOISE PAGADO. (^o^) */
    @Test
    void caminoFelizPagaElStatusConElProducto() {
        System.setProperty(PastorProducto.FLAG, "true");
        CmFalso cm = new CmFalso();
        ProtoChunk[] proto = new ProtoChunk[1];
        HolderFalso h = holderConPadre(cm, proto);
        CoralFalso coral = new CoralFalso(true, true);
        PastorProducto producto = new PastorProducto(coral);
        long ganadas0 = contador("ganadas");

        assertTrue(producto.intentar(clave(), h, NOISE), "el producto pago NOISE");
        assertEquals(NOISE, h.iniciado(), "el bump quedo en NOISE (CAS ganado)");
        assertEquals(1, coral.servirVeces, "se sirvio exactamente una vez");
        org.junit.jupiter.api.Assertions.assertSame(proto[0], coral.ultimoProto,
                "se sirvio el PADRE ProtoChunk del holder");
        assertTrue(h.pagado(NOISE), "el futuro de NOISE quedo completo con exito");
        assertEquals(ganadas0 + 1, contador("ganadas"), "se conto la ganada");
        // El cuerpo de vanilla NO se ejecuto: el mapa falso no vio ningun applyStep (o_-).
        assertEquals(0, cm.totalEjecuciones(), "el producto no pide cuerpo de vanilla");
    }

    /** (d) `servir` falla: el futuro SE COMPLETA IGUAL (ley anti-hueco) y se cuenta el fallo. (x_x) */
    @Test
    void servirQueFallaCompletaElFuturoIgual() {
        System.setProperty(PastorProducto.FLAG, "true");
        CmFalso cm = new CmFalso();
        ProtoChunk[] proto = new ProtoChunk[1];
        HolderFalso h = holderConPadre(cm, proto);
        CoralFalso coral = new CoralFalso(true, false);
        PastorProducto producto = new PastorProducto(coral);
        long fallos0 = contador("fallos");
        long ganadas0 = contador("ganadas");

        assertTrue(producto.intentar(clave(), h, NOISE),
                "ganamos el bump: el motor NO puede ejecutar el cuerpo (applyStep lanzaria ISE)");
        assertEquals(NOISE, h.iniciado(), "el bump quedo gastado");
        assertTrue(h.pagado(NOISE), "jamas futuro huesco: se completa pase lo que pase");
        assertEquals(fallos0 + 1, contador("fallos"), "se conto el fallo de servir");
        assertEquals(ganadas0 + 1, contador("ganadas"),
                "el futuro SI se remato: ganada con fallo contado aparte");
        assertEquals(0, cm.totalEjecuciones(), "el motor no ejecuta vanilla tras el bump");
    }

    /** (e) Bump PERDIDO: no servimos y no completamos (el dueno del claim remata). (o_-) */
    @Test
    void bumpPerdidoNoSirveNiCompleta() {
        System.setProperty(PastorProducto.FLAG, "true");
        CmFalso cm = new CmFalso();
        ProtoChunk[] proto = new ProtoChunk[1];
        HolderFalso h = holderConPadre(cm, proto);
        h.iniciar(NOISE); // otro gano el bump de NOISE y aun no pago el futuro
        CoralFalso coral = new CoralFalso(true, true);
        PastorProducto producto = new PastorProducto(coral);
        long perdidas0 = contador("perdidas");

        assertFalse(producto.intentar(clave(), h, NOISE), "perder el CAS = no es nuestro");
        assertEquals(0, coral.servirVeces, "el perdedor jamas sirve");
        assertFalse(h.pagado(NOISE), "el futuro lo completa el dueno, no nosotros");
        assertEquals(perdidas0 + 1, contador("perdidas"), "se conto la perdida de bump");
    }

    /** Padre en vuelo: se suelta sin bump (lo re-empuja el completado del padre). (o_-) */
    @Test
    void padreAusenteNoGanaElBump() {
        System.setProperty(PastorProducto.FLAG, "true");
        CmFalso cm = new CmFalso();
        HolderFalso h = cm.crear(CX, CZ);
        CoralFalso coral = new CoralFalso(true, true);
        PastorProducto producto = new PastorProducto(coral);
        long sinPadre0 = contador("sinPadre");

        assertFalse(producto.intentar(clave(), h, NOISE), "sin padre no hay NOISE que servir");
        assertNull(h.iniciado(), "startedWork intacto");
        assertEquals(0, coral.listoVeces, "no se consulta el producto antes del padre");
        assertEquals(sinPadre0 + 1, contador("sinPadre"), "se conto SIN_PADRE");
    }

    /** Status ajeno (P5 es NOISE): el producto ni mira el holder. (o_o) */
    @Test
    void otroStatusNoEsAsuntoDelProducto() {
        System.setProperty(PastorProducto.FLAG, "true");
        CmFalso cm = new CmFalso();
        HolderFalso h = cm.crear(CX, CZ);
        h.pagar(NOISE, proto(new ChunkPos(CX, CZ)));
        CoralFalso coral = new CoralFalso(true, true);
        PastorProducto producto = new PastorProducto(coral);
        long intentos0 = contador("intentos");

        assertFalse(producto.intentar(clave(), h, SURFACE), "SURFACE es otra fase");
        assertEquals(0, coral.listoVeces, "ni se consulta el coral");
        assertEquals(intentos0, contador("intentos"), "no cuenta como intento de producto");
        assertFalse(h.pagado(SURFACE), "SURFACE sigue sin pagar");
        assertTrue(h.pagado(NOISE), "lo que ya estaba pagado no se toca");
        assertEquals(EMPTY.getIndex(), 0, "la escalera arranco en EMPTY (indice 0)");
    }
}