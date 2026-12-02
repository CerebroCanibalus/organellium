// [DELTA] (2026-12-01) - Module: neoforge
//
// LA PUERTA DE LAS TRES COSAS QUE DEJABAN LA GRILLA SIN DATO (y de los instrumentos que las cuentan).
//
// POR QUE EXISTE. La partida del General del 01-12 (`run-client.log`, 12:53:34) dejo el diagnostico
// escrito en UNA linea de telemetria:
//
//   [OrganelliumField] emisores=2495 ... tilesValidos=378 ... estado: listo=18 sinGrilla=7982 de 8000
//   validez: ocupacion=378 emisores=8000 | cache=... hit=18.4% ... sinDato=7622
//   certificadosSinDato=59883 grillaFaltan=59883 sinGrillaHornado=46684
//
// O sea: los emisores conocian 759 secciones y la REJILLA DE OCUPACION solo 378 de 8000. Y la rejilla
// es la unica fuente de oclusion de los cinco computes: sin ella el rayo de horneado ATRAVIESA la
// piedra. Las tres causas eran de forma, no de valor:
//
//   1) `refreshSection` ponia el SELLO del anillo aunque el chunk no estuviera cargado (rejilla a
//      cero) => `nextStaleSlot` no volvia a mirarla nunca.
//   2) `ensureAnchor` ponia `rebuildCursor = 0` en cada movimiento de caja => el barrido de seguridad
//      (4-8 secciones/frame sobre 8.000) solo recorria las primeras ~400 posiciones mientras se
//      andaba. Es el bug que `SectionEmitters` ya habia cerrado en P6.
//   3) `recordarHash` hacia `clear()` al llenarse => las 8.000 claves del cache de disco se perdian
//      de golpe (`indecSello=558.993`, `hit=18,4 %`): el "vuelve a hornear todo al entrar".
//
// Es un gate de TEXTO a proposito: `refreshSection` necesita un `LevelReader` vivo y el fallo de
// estas tres lineas no rompe el compilador ni el arranque -solo deja el campo sin datos-, que es la
// peor clase de fallo de este proyecto. ASCII puro. (x_x)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

class GrillaConDatoTest {

    private static final Path BUFFER = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/VoxelOccupancyBuffer.java");
    private static final Path CAMPO = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java");
    private static final Path PROBE = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/VoxelOccupancyProbe.java");
    private static final Path FEED = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/VulkanDynLightFeed.java");

    private static String leer(Path p) throws Exception {
        return Files.readString(p).replace("\r\n", "\n");
    }

    /**
     * El trozo de fuente entre dos anclas (para mirar UNA funcion, no el fichero), SIN COMENTARIOS.
     * Se quitan porque el gate mira el CONTRATO de la linea, no lo que un comentario cuenta de ella
     * (landmine 240: un comentario que cita el codigo viejo puso rojo un gate de texto). (o_-)
     */
    private static String entre(String src, String desde, String hasta) {
        int a = src.indexOf(desde);
        int b = src.indexOf(hasta, a + desde.length());
        assertTrue(a >= 0 && b > a, "no se encontro el bloque `" + desde + "`");
        return src.substring(a, b).replaceAll("(?m)//.*$", "");
    }

    /**
     * **1) UN SELLO SOLO SE PONE CON DATO.** Si vuelve el sello incondicional, una seccion vista antes
     * de cargar su chunk se queda con la rejilla de CERO y no se reintenta: es la mitad del
     * `sinGrilla=7982`. (x_x)
     */
    @Test
    void elSelloDeLaGrillaExigeDato() throws Exception {
        String src = leer(BUFFER);
        assertTrue(src.contains("slotStamp[rslotRefresh] = SectionEmitters.SELLO_INVALIDO;"),
                "sin chunk el sello tiene que quedar INVALIDO: es lo que hace que `nextStaleSlot` "
                        + "devuelva la seccion cada vuelta (landmine 229, el arreglo que "
                        + "`SectionEmitters` ya tenia)");
        assertTrue(src.contains("if (hayDato) {\n            slotStamp[rslotRefresh] = "
                        + "SectionEmitters.sectionStamp(wx, wy, wz);"),
                "el sello de 'al dia' tiene que estar DENTRO de `if (hayDato)`");
        assertTrue(src.contains("reintentosSinDato++;"),
                "y la seccion sin dato tiene que CONTARSE: una puerta sin contador es una puerta que "
                        + "miente (landmine 222)");
    }

    /**
     * **2) EL BARRIDO DE SEGURIDAD NO SE REINICIA AL MOVER LA CAJA.** Con 8.000 posiciones y 4-8 por
     * frame, reiniciar el cursor en cada frontera de seccion (cada 16 bloques) deja 7.600 posiciones
     * sin releer mientras se anda. (x_x)
     */
    @Test
    void elBarridoNoSeReiniciaConLaCaja() throws Exception {
        String src = leer(BUFFER);
        String ensure = entre(src, "public static boolean ensureAnchor(", "public static int originSx()");
        assertFalse(ensure.contains("rebuildCursor"),
                "`ensureAnchor` no puede tocar `rebuildCursor`: reiniciarlo deja el barrido "
                        + "round-robin sin llegar nunca al final de la caja (el bug de P6 de "
                        + "`SectionEmitters`)"); 
    }

    /**
     * **2-bis) EL BARRIDO NO GASTA UN INTENTO EN UNA COLUMNA QUE NO TIENE MUNDO (01-12, noche).**
     *
     * <p>MEDIDO con el censo y los contadores por consumidor: la caja es un CUADRADO de 20x20 columnas
     * y el mundo cargado es un CIRCULO, asi que `columnas=303/400` (76 %, que es pi/4: la firma
     * geometrica) y el 71 % de los 25.042 pedidos del barrido se iban a esas esquinas, que no pueden
     * tener dato NUNCA. Su sello se queda invalido, el barrido las vuelve a pedir y el presupuesto que
     * le falta al resto de la caja se queda ahi. Con el campo encendido el cliente no aguantaba una
     * sesion de 40 s; apagado hacia 39 s a 385 fps. (x_x)</p>
     */
    @Test
    void elBarridoNoGastaIntentosEnUnaColumnaSinMundo() throws Exception {
        String src = leer(BUFFER);
        String barrido = entre(src, "private static int nextStaleSlot()", "public static int ringSlot(");
        assertTrue(barrido.contains("if (!columnaConMundo(x, z)) {"),
                "`nextStaleSlot` tiene que consultar el censo de columnas antes de devolver un slot");
        assertTrue(barrido.contains("saltadosSinMundo++;"),
                "y el salto tiene que CONTARSE: una puerta sin contador es una puerta que miente");
        int iFiltro = barrido.indexOf("if (!columnaConMundo(x, z)) {");
        int iCont = barrido.indexOf("continue;", iFiltro);
        assertTrue(iCont > iFiltro, "la columna sin mundo se SALTA (continue), no se devuelve");
    }

    /**
     * **2-ter) SIN CENSO NO SE FILTRA NADA.** El censo se refresca cada segundo; en los primeros
     * frames no hay dato, y un "no se" no puede dejar la caja entera sin barrer (es la leccion de la
     * landmine 209: un "no lo se" no se convierte en "aqui no hay nada"). (o_-)
     */
    @Test
    void sinCensoNoSeFiltraNada() throws Exception {
        String src = leer(BUFFER);
        String col = entre(src, "private static boolean columnaConMundo(", "private static int nextStaleSlot(");
        assertTrue(col.contains("if (!censoListo) {"),
                "`columnaConMundo` tiene que mirar si el censo esta listo");
        assertTrue(col.contains("return true;"),
                "y sin censo tiene que devolver TRUE (no filtrar), o la caja se queda sin barrer "
                        + "durante el primer segundo de cada sesion");
        String tick = entre(src, "public static void tick(LevelReader level", "public static String censoColumnas()");
        assertTrue(tick.contains("refrescarCenso(level);"),
                "el censo se refresca desde el tick, que es donde esta el `LevelReader`");
        assertFalse(tick.contains("2_000_000_000L"),
                "el censo se refresca cada SEGUNDO: con 2 s la luz tarda de mas en salir al entrar a "
                        + "una zona nueva");
    }

    /**
     * **3) EL MAPA DE HASHES SE PODA, NO SE VACIA.** Un `clear()` tira las claves UTILES del cache
     * de disco y toda la caja pasa a indecidible en un frame. (o_-)
     */
    @Test
    void elMapaDeHashesSePodaAntesDeVaciar() throws Exception {
        String src = leer(BUFFER);
        String recordar = entre(src, "private static void recordarHash(", "private static long hashApuntado(");
        assertTrue(recordar.contains("podarFueraDeCaja();"),
                "al llenarse el mapa hay que PODAR las secciones fuera de la caja: lo que sobra son "
                        + "las cajas anteriores, no las claves del jugador");
        assertTrue(src.contains("podarFueraDeCaja() {"),
                "la poda tiene que existir");
    }

    /**
     * **4) EL HALO A CIEGAS SE CUENTA.** La puerta del horneado mira la rejilla PROPIA; las 26
     * vecinas son las que el march recorre. Un tile horneado con vecinas de cortesia es luz que
     * atraveso una pared: si no se cuenta, "no hay fantasma" y "no lo miramos" se leen igual. (x_x)
     */
    @Test
    void elHaloDesconocidoSeCuentaYSePublica() throws Exception {
        String src = leer(CAMPO);
        assertTrue(src.contains("int halo = vecinosSinGrilla(wx, wy, wz);"),
                "el horneado tiene que preguntar por sus vecinas antes de escribir el tile");
        assertTrue(src.contains("haloDesconocido++;"),
                "y contarlo");
        assertTrue(src.contains("haloDesconocido={}"),
                "un contador que no sale en la telemetria no existe (landmine 131)");
        assertTrue(src.contains("VoxelOccupancyBuffer.medidor()"),
                "los contadores del barrido (`reintentosGrilla`, `podaHash`) tienen que publicarse en "
                        + "la misma linea");
    }

    /**
     * **5) EL MEDIDOR DEL CAMPO CUBRE LAS DOS TICKS Y SE CIERRA UNA VEZ POR FRAME.** Es el pedido del
     * General: sin la pieza `grilla`/`emisores` no se puede culpar a nadie del tiron al moverse. (o_-)
     */
    @Test
    void elMedidorCubreLasDosTicks() throws Exception {
        String probe = leer(PROBE);
        assertTrue(probe.contains("MedidorCampo.suma(MedidorCampo.GRILLA, tGrilla);"),
                "el barrido de la grilla tiene que estar medido: es el candidato numero uno del "
                        + "tiron (4.096 lecturas de paleta por seccion)");
        assertTrue(probe.contains("MedidorCampo.suma(MedidorCampo.EMISORES, tEmisores);"),
                "y el de emisores, que hace el mismo recorrido");
        String campo = leer(CAMPO);
        // [DELTA] LUMINA PERF (2026-12-02): `sucio` se partio en tres motivos + la espera del candado.
        // La pieza unica daba 252,97 ms sin decir cual de los caminos pagaba el frame (medido).
        for (String pieza : new String[]{"CACHE", "HORNEADO", "LEJOS", "SPLAT", "BLUR",
                "SUCIO_TODO", "SUCIO_MUEVE", "SUCIO_COLA", "SUCIO_ESPERA"}) {
            assertTrue(campo.contains("MedidorCampo.suma(MedidorCampo." + pieza),
                    "falta la pieza " + pieza + " en el medidor: el reparto del pico quedaria "
                            + "incompleto");
        }
        String feed = leer(FEED);
        assertTrue(feed.contains("MedidorCampo.frame();"),
                "el medidor se cierra UNA vez por frame, en el hook que ya corre una vez por frame");
    }
}
