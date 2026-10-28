// [DELTA] (2026-10-27) ADR-0020 PASTOR: gate del PUENTE sobre sus partes PURAS.
// Que se prueba aqui: la resolucion del objetivo por nombre (case-insensitive, fallback SURFACE),
// la geometria del anillo (sin centro, sin duplicados, determinista), el CERO EFECTOS con la
// bandera apagada y el formato de resumen(). Que NO se prueba aqui: el alta real de tickets ni el
// avanzado - eso exige ServerLevel/ChunkMap y se valida en el primer encendido del pastor (misma
// ley que el paseo: "un subsistema gateado se prueba cuando se enciende"). (mu_mu)
package team.visceral.organellium.worldgen.pastor;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PuenteTest {

    /** Las 6 banderas del contrato 2.5 (se guardan/restauran: el test no deja basura). (o_o) */
    private static final List<String> BANDERAS = List.of(
            "organellium.pastor",
            "organellium.pastor.hilos",
            "organellium.pastor.ring",
            "organellium.pastor.objetivo",
            "organellium.pastor.radio",
            "organellium.pastor.reimpulso");

    private final Map<String, String> previas = new HashMap<>();

    @BeforeAll
    static void arranqueVanilla() {
        // ChunkStatus se registra en BuiltInRegistries en <clinit>: sin bootstrap la clase no
        // inicializa y el test moriria por una causa que no es la suya (leccion 2026-10-07). (u_u)
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    @BeforeEach
    void guardarBanderas() {
        for (String clave : BANDERAS) {
            String valor = System.getProperty(clave);
            if (valor != null) {
                previas.put(clave, valor);
            }
            System.clearProperty(clave);
        }
    }

    @AfterEach
    void restaurarBanderas() {
        for (String clave : BANDERAS) {
            System.clearProperty(clave);
            String valor = previas.get(clave);
            if (valor != null) {
                System.setProperty(clave, valor);
            }
        }
        previas.clear();
        PastorPuente.parar(); // el test no deja un motor vivo para el siguiente. (T_T)
    }

    // === OBJETIVO: resolucion por NOMBRE sobre la lista de estados de vanilla. (^o^) ===

    @Test
    void objetivoPorDefectoEsFull() {
        // La metrica del driver cuenta FULL (getChunkNow != null, L508-524): parar en SURFACE
        // dejaria la banda final al mailbox de vanilla y el rate no se moveria. (o_O)
        int esperado = ChunkStatus.getStatusList().indexOf(ChunkStatus.FULL);
        assertEquals(esperado, PastorPuente.objetivoIdx(),
                "sin -Dorganellium.pastor.objetivo el objetivo es FULL");
    }

    @Test
    void objetivoSeResuelveSinImportarMayusculas() {
        System.setProperty("organellium.pastor.objetivo", "BiOmEs");
        int esperado = ChunkStatus.getStatusList().indexOf(ChunkStatus.BIOMES);
        assertEquals(esperado, PastorPuente.objetivoIdx(),
                "el nombre del estado se compara case-insensitive");
    }

    @Test
    void objetivoAceptaLaClaveConNamespace() {
        // getName() devuelve "minecraft:surface" (medido 2026-10-27): la forma con namespace
        // tambien tiene que resolver, o el flag queda muerto en el fallback. (mu_mu)
        System.setProperty("organellium.pastor.objetivo", "minecraft:carvers");
        int esperado = ChunkStatus.getStatusList().indexOf(ChunkStatus.CARVERS);
        assertEquals(esperado, PastorPuente.objetivoIdx(),
                "la clave con namespace es la forma NATIVA de ChunkStatus.getName()");
    }

    @Test
    void objetivoDesconocidoCaeASurface() {
        System.setProperty("organellium.pastor.objetivo", "no_existe_este_estado");
        int surface = ChunkStatus.getStatusList().indexOf(ChunkStatus.SURFACE);
        assertEquals(surface, PastorPuente.objetivoIdx(),
                "un objetivo desconocido no puede dejar al pastor sin objetivo");
    }

    // === ANILLO: geometria pura, la usa exigirAdmitido para pedir cobertura. (o_o) ===

    @Test
    void anilloExcluyeElCentroYNoDuplica() {
        long[] anillo = PastorPuente.ringDe(0, 0, 1);
        assertEquals(8, anillo.length, "un anillo r=1 son 8 chunks (3x3 sin centro)");
        Set<Long> vistos = new HashSet<>();
        for (long k : anillo) {
            assertTrue(vistos.add(k), "posicion duplicada en el anillo: " + k);
            int cheb = Math.max(Math.abs(ChunkPos.getX(k)), Math.abs(ChunkPos.getZ(k)));
            assertEquals(1, cheb, "r=1 solo admite posiciones de Chebyshev 1");
        }
        assertFalse(vistos.contains(ChunkPos.asLong(0, 0)), "el centro es el CORE, no cobertura");
    }

    @Test
    void anilloDesplazadoConservaTamanoYCentro() {
        long[] anillo = PastorPuente.ringDe(5, -3, 2);
        assertEquals(24, anillo.length, "r=2 son 24 chunks (5x5 sin centro)");
        Set<Long> vistos = new HashSet<>();
        for (long k : anillo) {
            assertTrue(vistos.add(k), "posicion duplicada en el anillo: " + k);
        }
        assertFalse(vistos.contains(ChunkPos.asLong(5, -3)), "el centro jamas entra al anillo");
        assertTrue(vistos.contains(ChunkPos.asLong(5 + 2, -3 + 2)), "la esquina debe estar");
    }

    @Test
    void anilloCeroEsVacio() {
        assertEquals(0, PastorPuente.ringDe(7, 7, 0).length,
                "ring=0 = sin cobertura propia (el core sigue exigido)");
    }

    // === BANDERA APAGADA = CERO EFECTOS (primera linea del contrato). (mu_mu) ===

    @Test
    void flagApagadaNoArrancaNiTieneEfectos() {
        assertFalse(Boolean.getBoolean("organellium.pastor"), "el test necesita la bandera apagada");
        assertFalse(PastorPuente.arrancar(null), "sin bandera, arrancar devuelve false");
        assertFalse(PastorPuente.vivo(), "sin bandera no hay motor vivo");
        assertDoesNotThrow(() -> PastorPuente.exigirAdmitido(0, 0),
                "exigir con el pastor apagado es no-op (el driver no tiene que preguntar)");
        assertDoesNotThrow(PastorPuente::parar, "parar sin pastor vivo es no-op");
        assertFalse(PastorPuente.vivo(), "parar no puede dejar nada vivo");
    }

    @Test
    void arrancarSinNivelNoPublicaMedioPuente() {
        System.setProperty("organellium.pastor", "true");
        assertFalse(PastorPuente.arrancar(null),
                "con nivel nulo no se construye nada (no hay ChunkMap al que pedirle nada)");
        assertFalse(PastorPuente.vivo(), "nada se publica si la construccion no puede empezar");
    }

    // === RESUMEN: linea unica y con las claves del puente. (u_u) ===

    @Test
    void resumenTieneLasClavesDelPuente() {
        String linea = PastorPuente.resumen();
        assertNotNull(linea, "resumen() nunca es null");
        assertFalse(linea.isBlank(), "resumen() nunca esta vacio");
        assertTrue(linea.contains("vivo="), "falta vivo= en: " + linea);
        assertTrue(linea.contains("objetivos="), "falta objetivos= en: " + linea);
        assertTrue(linea.contains("estado="), "falta estado= en: " + linea);
        assertTrue(linea.contains("anillo="), "falta anillo= en: " + linea);
        assertFalse(linea.contains("\n"), "resumen() es UNA linea (el ledger la lee sin grep)");
    }
}