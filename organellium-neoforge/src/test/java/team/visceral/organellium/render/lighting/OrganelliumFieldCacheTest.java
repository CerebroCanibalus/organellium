// [DELTA] (2026-11-16) - Module: neoforge
//
// EL GATE DE LA HUELLA DE LA LEY (la cache del near tier).
//
// POR QUE EXISTE: el cache de la iluminacion se sirve SIN HORNEAR cuando el hash de contenido coincide
// (el mundo no cambio). Eso es correcto solo si la LEY que produjo el valor tampoco cambio: el hash de
// contenido protege del mundo, NO de nuestra aritmetica. Esa regla ya se incumplio dos veces y la
// segunda costo luz que no se actualizaba.
//
// La huella automatica (`huellaLey`) hashea el TEXTO de los kernels del horneado, asi que tocar la ley
// invalida los ficheros sin que nadie tenga que acordarse. Pero si un kernel se MUEVE de sitio, la
// huella se degrada en silencio a un hash de la RUTA: seguiria siendo estable (nadie notaria nada) y
// dejaria de proteger. Este test lo caza.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OrganelliumFieldCacheTest {

    /**
     * TODOS los kernels de la ley se LEEN de verdad (no basta con que existan las rutas).
     *
     * <p>`kernelsLeidos()` cuenta los recursos que se pudieron abrir: si alguien mueve o renombra un
     * `.csh`/`.glsl` de la ley, baja y este test falla. (o_-)</p>
     */
    @Test
    void laHuellaCubreDeVerdadLosKernelsDelHorneado() {
        String[] rutas = OrganelliumFieldCache.rutasLey();
        assertTrue(rutas.length >= 4, "la ley son varios kernels (horneado, blur, rebote, atlas)");
        assertEquals(rutas.length, OrganelliumFieldCache.kernelsLeidos(),
                "alguna ruta de la ley no se pudo leer: la huella degradaria a un hash de la RUTA y "
                        + "dejaria de invalidar el cache (revisa la lista LEY)");
    }

    /**
     * La huella es ESTABLE dentro de una sesion y no es el valor de los ficheros viejos.
     *
     * <p>El int reservado de las cabeceras anteriores a la version 6 era 0; una huella 0 haria que esos
     * ficheros se colaran. (o_-)</p>
     */
    @Test
    void laHuellaEsEstableYNoEsElCeroDeLasCabecerasViejas() {
        int a = OrganelliumFieldCache.huellaLey();
        int b = OrganelliumFieldCache.huellaLey();
        assertEquals(a, b, "la huella tiene que ser la misma en toda la sesion (se cachea)");
        assertNotEquals(0, a, "0 es el valor reservado de las cabeceras viejas");
    }

    /**
     * [DELTA] (2026-11-19, T3-y) **EL TINTE DEL CRISTAL CAMBIA LA HUELLA.**
     *
     * <p>Es la puerta del bug medido: con el tinte OFF el banco servia 413 secciones del cache en
     * disco horneadas con el tinte ON, y el brazo "sin tinte" salia AZUL MARINO. La huella tiene que
     * cambiar con el flag ESTE o el cache miente. Y al volver al valor de partida, la huella tambien
     * vuelve: si no volviera, el cache quedaria invalidado para siempre.</p>
     */
    /**
     * [DELTA] (2026-11-19, T2-A5) **LA PUERTA DEL FORMATO: LO QUE SE ESCRIBE SE VUELVE A LEER.**
     *
     * <p>EL DEFECTO QUE FIJA (medido, y llevaba ahi desde que existe el cache): `putInt(indice, valor)`
     * es ABSOLUTO y NO mueve `position`, asi que los datos comprimidos se appendaban ENCIMA de la
     * cabecera. La traza lo dijo con dos numeros: `bytes=435 head=d0ed0178` (el primer int del buffer
     * era el `78 01` de zlib, no `OBGL`) y el fichero no encogia (3659 -> 3659) porque `Files.write`
     * con opciones explicitas no trunca.</p>
     *
     * <p>Consecuencia real: NINGUNA sesion pudo leer un tile del disco. El "el cache acierta" que se
     * publico en P2b era el MEMO en RAM de la MISMA sesion -que si funciona-, y al reabrir el mundo no
     * se servia nada. Es la landmine 135 (medir el humo) un piso mas abajo.</p>
     *
     * <p>El test NO necesita mundo: escribe un fichero en un directorio temporal y lo vuelve a leer
     * con el mismo camino que usa el juego (`writeChunk` / `readChunkFrom`).</p>
     */
    @Test
    void loQueSeEscribeSeVuelveALeerYElFicheroNoGuardaRabo(@TempDir java.nio.file.Path dir)
            throws java.io.IOException {
        java.nio.file.Path f = dir.resolve("0.0.bin");

        // Un fichero GRANDE primero (relleno de 0x7F, para que se vea si queda rabo): si la escritura
        // no trunca, el tamano final no es el de la cabecera + datos (defecto medido: 435 escritos,
        // 3659 en disco).
        byte[] basura = new byte[9000];
        java.util.Arrays.fill(basura, (byte) 0x7F);
        java.nio.file.Files.write(f, basura);

        OrganelliumFieldCache.Chunk c = new OrganelliumFieldCache.Chunk();
        byte[] datos = {1, 2, 3, 4, 5, 6, 7};
        OrganelliumFieldCache.Entry e = new OrganelliumFieldCache.Entry();
        e.hash = 0x1234_5678_9ABC_DEF0L;
        e.packed = datos;
        c.entries.put(12, e);
        OrganelliumFieldCache.writeChunk(f, 0, 0, c);

        long esperado = 20 + OrganelliumFieldCache.ENTRIES_Y * 20 + datos.length;
        org.junit.jupiter.api.Assertions.assertEquals(esperado, java.nio.file.Files.size(f),
                "el fichero tiene que medir cabecera + entradas + datos: si mide mas, NO se trunco");
        org.junit.jupiter.api.Assertions.assertEquals(0x4C47424F, magia(f),
                "tras escribir, la cabecera tiene que seguir siendo OBGL");

        OrganelliumFieldCache.Chunk leido = OrganelliumFieldCache.readChunkFrom(f);
        org.junit.jupiter.api.Assertions.assertNotNull(leido,
                "el fichero recien escrito TIENE que leerse (huella de la ley y version coinciden); "
                        + "cabecera en disco = " + cabecera(f));
        OrganelliumFieldCache.Entry otra = leido.entries.get(12);
        org.junit.jupiter.api.Assertions.assertNotNull(otra,
                "la entrada secY=12 tiene que volver: si es null, la tabla de entradas se piso");
        org.junit.jupiter.api.Assertions.assertEquals(0x1234_5678_9ABC_DEF0L, otra.hash,
                "el hash del contenido tiene que sobrevivir al viaje");
        org.junit.jupiter.api.Assertions.assertArrayEquals(datos, otra.packed,
                "los datos comprimidos tienen que sobrevivir al viaje, byte a byte");
    }

    /** La cabecera cruda (20 B) en hex, para que un fallo diga QUE campo no casa. (o_-) */
    private static String cabecera(java.nio.file.Path f) throws java.io.IOException {
        byte[] b = java.nio.file.Files.readAllBytes(f);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(20, b.length); i++) {
            sb.append(String.format("%02x", b[i]));
            if (i % 4 == 3) {
                sb.append(' ');
            }
        }
        return sb.toString();
    }

    /** El primer int del fichero, como lo lee el juego (little-endian). (o_-) */
    private static int magia(java.nio.file.Path f) throws java.io.IOException {
        byte[] b = java.nio.file.Files.readAllBytes(f);
        if (b.length < 4) {
            return 0;
        }
        return java.nio.ByteBuffer.wrap(b, 0, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt();
    }

    @Test
    void elTinteDelCristalEntraEnLaHuellaDelCache() {
        boolean original = team.visceral.organellium.render.lighting.VoxelOccupancy.TINTE;
        int conTinteOn = OrganelliumFieldCache.huellaLey();
        try {
            team.visceral.organellium.render.lighting.VoxelOccupancy.setTinte(!original);
            int conTinteCambiado = OrganelliumFieldCache.huellaLey();
            assertNotEquals(conTinteOn, conTinteCambiado,
                    "un tile horneado con el tinte encendido NO puede servirse al arrancar con el "
                            + "apagado (fue el brazo que salio azul marino)");
        } finally {
            team.visceral.organellium.render.lighting.VoxelOccupancy.setTinte(original);
        }
        assertEquals(conTinteOn, OrganelliumFieldCache.huellaLey(),
                "al volver al estado de partida la huella tiene que volver, o el cache queda muerto");
    }

    /**
     * [DELTA] S2 (2026-11-20) **LA CUARTA VEZ: `luz.extendidos` Y `strictOcclusion` EN LA HUELLA.**
     *
     * <p>MEDIDO: tres corridas de `charco-cenital` con `luz.extendidos` = 8, 16 y 32 dieron el MISMO
     * mapa por bloque, aunque el log decia que la seleccion de emisores cambiaba. La causa: la huella
     * del cache no incluia ese flag, asi que los tiles del disco (horneados con 8) se servian como
     * buenos. `strictOcclusion` tenia el mismo agujero.</p>
     *
     * <p>Los dos son {@code static final} y no se pueden cambiar en caliente, asi que la puerta es de
     * TEXTO: la expresion de la huella tiene que nombrarlos. Si alguien anade un flag que cambie lo
     * horneado y no lo mezcla, este test sigue verde (no puede saberlo), pero los cuatro que ya
     * incumplieron la regla quedan clavados. (o_-)</p>
     */
    @Test
    void laHuellaMezclaTodosLosFlagsQueCambianElHorneado() throws Exception {
        String src = java.nio.file.Files.readString(
                java.nio.file.Path.of("src/main/java/team/visceral/organellium/render/lighting/"
                        + "OrganelliumFieldCache.java"));
        assertTrue(src.contains("SectionEmitters.EXTENDIDOS"),
                "`luz.extendidos` cambia la lista de emisores que se hornea: tiene que entrar en la "
                        + "huella o el knob se puede apagar sin querer (medido el 20-11)");
        assertTrue(src.contains("OrganelliumField.STRICT_OCCLUSION"),
                "`strictOcclusion` cambia el veredicto de la marcha: idem");
        assertTrue(src.contains("OrganelliumField.PENUMBRA_MODO"), "la penumbra ya estaba (T3)");
        assertTrue(src.contains("VoxelOccupancy.TINTE"), "el tinte ya estaba (T3-y)");
        assertTrue(src.contains("VoxelOccupancy.CRISTAL"), "el cristal ya estaba (T3-y)");
    }

    /**
     * [DELTA] LUMINA 2.0 P2b-1 (2026-11-19) **LA PUERTA DE LA CLAVE: SIN STAGING NO SE INVENTA.**
     *
     * <p>EL DEFECTO QUE FIJA (medido, G12): `hash` leia el anillo del staging, que es una MASCARA de la
     * seccion. Sin caja -o con el slot ocupado por otra seccion- devolvia el hash de los CEROS o el de
     * otra seccion, y ese valor se comparaba con el guardado en disco. Al abrir un mundo se piden las
     * 256 claves en el frame en que la caja se acaba de anclar: el staging estaba a cero, ninguna
     * coincidia y el cache no servia nada (`servidas=12 horneadas=894 rechazadas=894`).</p>
     *
     * <p>La clave ahora contesta "no lo se" ({@link OrganelliumFieldCache#HASH_INDECIDIBLE}) y quien
     * llama HORNEA. Y ese "no lo se" tampoco se sirve ni se guarda.</p>
     */
    @Test
    void sinStagingLaClaveNoSeInventaYNoSeSirveNiSeGuarda() {
        VoxelOccupancyBuffer.reiniciarMundo();
        SectionEmitters.reiniciarMundo();
        assertEquals(Integer.MIN_VALUE, VoxelOccupancyBuffer.originSx(), "el punto de partida del test");

        assertEquals(OrganelliumFieldCache.HASH_INDECIDIBLE, OrganelliumFieldCache.hash(0, 0, 0),
                "sin caja anclada no hay anillo: la clave NO puede ser un numero (era el hash de cero)");

        long cargadasAntes = OrganelliumFieldCache.savedTotal();
        long indecidiblesAntes = OrganelliumFieldCache.indecidiblesTotal();
        assertEquals(null, OrganelliumFieldCache.load(0, 0, 0, OrganelliumFieldCache.HASH_INDECIDIBLE),
                "un 'no lo se' no puede servir una seccion");
        assertTrue(OrganelliumFieldCache.indecidiblesTotal() > indecidiblesAntes,
                "el intento indecidible se tiene que CONTAR (si no, 'no lo se' y 'no vale' se ven igual)");
        OrganelliumFieldCache.save(0, 0, 0, OrganelliumFieldCache.HASH_INDECIDIBLE,
                new int[OrganelliumField.SAMPLES_PER_SECTION]);
        assertEquals(cargadasAntes, OrganelliumFieldCache.savedTotal(),
                "una seccion sin clave fiable NO se guarda: ocuparia una entrada que nunca acertaria");

        // Y con la caja anclada pero SIN sellos (el caso del arranque), tampoco: el anillo es de otra
        // seccion hasta que el barrido la escriba.
        VoxelOccupancyBuffer.ensureAnchor(0, 0, 0);
        assertEquals(OrganelliumFieldCache.HASH_INDECIDIBLE, VoxelOccupancyBuffer.sectionHash(0, 0, 0),
                "un slot sin sello es el dato de OTRA seccion: su hash no vale como clave");
        assertEquals(OrganelliumFieldCache.HASH_INDECIDIBLE, SectionEmitters.sectionHash(0, 0, 0),
                "idem para los emisores");
        // Un vecino fuera de la caja es AUSENTE (constante), no "indecidible": el horneado no lo lee.
        assertTrue(!VoxelOccupancyBuffer.enCaja(999, 999, 999), "fuera de la caja, sin dato");

        VoxelOccupancyBuffer.reiniciarMundo();
        SectionEmitters.reiniciarMundo();
    }
}
