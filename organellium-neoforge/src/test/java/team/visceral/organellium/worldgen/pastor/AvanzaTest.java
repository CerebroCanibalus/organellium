// [DELTA] (2026-10-27) ADR-0020 P2/P3 MOTOR (test): la puerta de PastorAvanza.
// Todo lo que se afirma aqui se mide contra un GeneratingChunkMap FALSO (fake/CmFalso) cuyos
// holders son GenerationChunkHolder VANILLA: el bump CAS, el .handle y el completeFuture son los
// de verdad; solo se falsea el cuerpo del paso (que en el juego ejecuta worldgen) y el techo de
// permisos. Casos: cadena completa, padre incompleto, capa prohibida, explosion+cuarentena,
// futuro pendiente + continuacion, objetivo del ticket, orden determinista, drenaje, dedupe y
// 4 hilos sin doble ejecucion del mismo (chunk, status). (o_o)
package team.visceral.organellium.worldgen.pastor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;
import team.visceral.organellium.worldgen.pastor.fake.CmFalso;
import team.visceral.organellium.worldgen.pastor.fake.HolderFalso;

class AvanzaTest {

    /**
     * Escalera de referencia. Se resuelve EN @BeforeAll y no en el <clinit> del test: ChunkStatus
     * registra sus 12 estados en BuiltInRegistries y esa clase EXIGE el arranque de vanilla
     * (Bootstrap.checkBootstrapCalled) - cargarla antes de TestBootstrap.vanilla() revienta el
     * <clinit> del test con ExceptionInInitializerError (medido en la primera corrida) (x_x).
     */
    private static ChunkStatus EMPTY;
    private static ChunkStatus SS;
    private static ChunkStatus SR;
    private static ChunkStatus BIOMES;
    private static ChunkStatus NOISE;
    private static ChunkStatus SURFACE;
    private static ChunkStatus CARVERS;

    /** Indice de la escalera (mu_mu). */
    private static int idx(ChunkStatus status) {
        return status.getIndex();
    }

    /** Foto de los contadores globales para medir DELTAS (no absolutos: son estaticos) (o_-). */
    private static final class Marcas {
        private final long impulsos = PastorContadores.IMPULSOS.get();
        private final long pasos = PastorContadores.PASOS.get();
        private final long completados = PastorContadores.COMPLETADOS.get();
        private final long enVuelo = PastorContadores.EN_VUELO.get();
        private final long sinHolder = PastorContadores.SIN_HOLDER.get();
        private final long sinPermiso = PastorContadores.SIN_PERMISO.get();
        private final long explosiones = PastorContadores.EXPLOSIONES.get();
        private final long cicatrices = PastorContadores.CICATRICES.get();
        private final long reimpulsos = PastorContadores.REIMPULSOS.get();
        private final long sinDependencia = PastorContadores.SIN_DEPENDENCIA.get();
        private final long tareasCalladas = PastorContadores.TAREAS_CALLADAS.get();

        long impulsos() {
            return PastorContadores.IMPULSOS.get() - this.impulsos;
        }

        long pasos() {
            return PastorContadores.PASOS.get() - this.pasos;
        }

        long completados() {
            return PastorContadores.COMPLETADOS.get() - this.completados;
        }

        long enVuelo() {
            return PastorContadores.EN_VUELO.get() - this.enVuelo;
        }

        long sinHolder() {
            return PastorContadores.SIN_HOLDER.get() - this.sinHolder;
        }

        long sinPermiso() {
            return PastorContadores.SIN_PERMISO.get() - this.sinPermiso;
        }

        long explosiones() {
            return PastorContadores.EXPLOSIONES.get() - this.explosiones;
        }

        long cicatrices() {
            return PastorContadores.CICATRICES.get() - this.cicatrices;
        }

        long reimpulsos() {
            return PastorContadores.REIMPULSOS.get() - this.reimpulsos;
        }

        long sinDependencia() {
            return PastorContadores.SIN_DEPENDENCIA.get() - this.sinDependencia;
        }

        long tareasCalladas() {
            return PastorContadores.TAREAS_CALLADAS.get() - this.tareasCalladas;
        }
    }

    private PastorEstado estado;
    private PastorTickets tickets;
    private CmFalso cm;
    private final List<PastorAvanza> motores = new ArrayList<>();

    @BeforeAll
    static void arranqueVanilla() {
        TestBootstrap.vanilla();
        EMPTY = ChunkStatus.EMPTY;
        SS = ChunkStatus.STRUCTURE_STARTS;
        SR = ChunkStatus.STRUCTURE_REFERENCES;
        BIOMES = ChunkStatus.BIOMES;
        NOISE = ChunkStatus.NOISE;
        SURFACE = ChunkStatus.SURFACE;
        CARVERS = ChunkStatus.CARVERS;
    }

    @BeforeEach
    void preparar() {
        this.estado = new PastorEstado(4096);
        this.tickets = new PastorTickets();
        this.cm = new CmFalso();
    }

    @AfterEach
    void cerrar() {
        for (PastorAvanza motor : this.motores) {
            motor.esperarOciosos(5000L);
            motor.parar();
        }
        this.motores.clear();
        // Releases parejos: si un paso dejo refcounts vivos o solto de mas, se ve aqui (x_x).
        assertEquals(0, this.cm.refsVivos(), "refcounts de generacion vivos al cerrar");
        assertEquals(0, this.cm.desequilibrios(), "releases descuadrados al cerrar");
    }

    /** Motor con la costura del fake; radioReimpulso 0 salvo que el caso pida vecinos (o_o). */
    private PastorAvanza motor(int hilos, int radioReimpulso, boolean arrancarYa) {
        PastorAvanza motor = new PastorAvanza(this.cm, this.cm::buscar, this.estado, this.tickets,
                1, hilos, null, radioReimpulso, arrancarYa);
        this.motores.add(motor);
        return motor;
    }

    private long alta(int x, int z, ChunkStatus objetivo) {
        long clave = ChunkPos.asLong(x, z);
        this.estado.registrar(clave, 0);
        this.tickets.exigir(clave, idx(objetivo));
        return clave;
    }

    /**
     * Cobertura minima del guardia 5-bis para poder conducir hasta SURFACE: SS en la corona r8 y
     * BIOMES en r1 (los radios que exige la piramide). NUNCA se le paga un status a un chunk que
     * el pastor conduce: eso saltaria su cuerpo y falsearia el caso. (o_o)
     */
    private void cobertura(int x, int z) {
        pagarAnillo(x, z, 8, SS);
        pagarAnillo(x, z, 1, BIOMES);
    }

    private void pagarAnillo(int x, int z, int radio, ChunkStatus status) {
        for (int dz = -radio; dz <= radio; dz++) {
            for (int dx = -radio; dx <= radio; dx++) {
                if (dx == 0 && dz == 0) {
                    continue; // el centro se conduce de verdad (mu_mu).
                }
                long clave = ChunkPos.asLong(x + dx, z + dz);
                if (this.estado.contiene(clave)) {
                    continue; // es otro chunk CONDUCIDO: no se le falsea el cuerpo (x_x).
                }
                this.cm.pagar(clave, status);
            }
        }
    }

    // ------------------------------------------------------------------ casos

    @Test
    void cadenaAvanzaHastaElObjetivo() {
        Marcas marcas = new Marcas();
        HolderFalso holder = this.cm.crear(0, 0);
        cobertura(0, 0);
        long clave = alta(0, 0, SURFACE);
        PastorAvanza avanza = motor(1, 0, true);

        avanza.impulsar(clave);
        assertTrue(avanza.esperarOciosos(5000L));

        assertEquals(idx(SURFACE), this.estado.status(clave));
        assertEquals(SURFACE, holder.iniciado());
        assertEquals(6, this.cm.totalEjecuciones());
        for (ChunkStatus capa : List.of(EMPTY, SS, SR, BIOMES, NOISE, SURFACE)) {
            assertEquals(1, this.cm.ejecuciones(0, 0, capa), "capa " + capa);
        }
        assertEquals(0, this.cm.ejecuciones(0, 0, CARVERS), "no se pasa del objetivo");
        assertEquals(1, this.cm.maxEjecucionesMismoPar());
        assertEquals(6L, marcas.pasos());
        assertEquals(6L, marcas.completados());
        assertEquals(0L, marcas.cicatrices());
        assertEquals(-1, this.estado.enVuelo(clave));
    }

    @Test
    void padreIncompletoNoConduce() {
        Marcas marcas = new Marcas();
        this.cm.crear(0, 0);
        cobertura(0, 0);
        this.cm.modo(0, 0, CmFalso.Modo.PENDIENTE_UNA);
        long clave = alta(0, 0, SURFACE);
        PastorAvanza avanza = motor(1, 0, true);

        avanza.impulsar(clave);
        assertTrue(avanza.esperarOciosos(5000L));
        assertEquals(1, this.cm.totalEjecuciones(), "solo el primer paso");
        assertEquals(idx(EMPTY), this.estado.enVuelo(clave), "el paso quedo en vuelo");
        assertTrue(this.cm.hayPendiente(0, 0));
        assertEquals(1L, marcas.enVuelo());
        assertEquals(0L, marcas.completados());

        // Se suelta el claim a mano: el UNICO guard que queda es el PADRE incompleto (regla 5).
        this.estado.caido(clave, idx(EMPTY));
        avanza.impulsar(clave);
        assertTrue(avanza.esperarOciosos(5000L));
        assertEquals(1, this.cm.totalEjecuciones(), "sin padre completo no se conduce SS");
        assertEquals(0, this.cm.ejecuciones(0, 0, SS));

        // El cuerpo termina: el whenComplete completa el estado y re-impulsa. La cadena sigue.
        assertTrue(this.cm.completar(0, 0));
        assertTrue(avanza.esperarOciosos(5000L));
        assertEquals(idx(SURFACE), this.estado.status(clave));
        assertEquals(6, this.cm.totalEjecuciones());
        assertEquals(0L, marcas.cicatrices());
        assertEquals(-1, this.estado.enVuelo(clave));
    }

    @Test
    void capaProhibidaCuentaYSuelta() {
        Marcas marcas = new Marcas();
        HolderFalso holder = this.cm.crear(0, 0);
        holder.techo(EMPTY);
        long clave = alta(0, 0, SURFACE);
        PastorAvanza avanza = motor(1, 0, true);

        avanza.impulsar(clave);
        assertTrue(avanza.esperarOciosos(5000L));

        assertEquals(idx(EMPTY), this.estado.status(clave));
        assertEquals(1, this.cm.totalEjecuciones(), "solo EMPTY esta permitido");
        assertTrue(marcas.sinPermiso() >= 1L && marcas.sinPermiso() <= 9L,
                "1 intento + 8 reintentos ACOTADOS (sin vanilla de respaldo, un park debe reintentarse)");
        assertEquals(-1, this.estado.enVuelo(clave), "el claim se suelta");
    }

    @Test
    void techoDelNivelNoSeConfundeConPermiso() {
        // El tope por NIVEL se aplica como profundidad de CORONA (barrera) antes de tocar el
        // permiso: el chunk se para limpio y NO se cuenta como rechazo. Antes este caso esperaba
        // SR con nivel 40; la tabla del vendor dice que a radio 7 solo se permite SS - la premisa
        // era falsa y el barrier la corrige. (o_O)
        Marcas marcas = new Marcas();
        HolderFalso holder = this.cm.crear(0, 0);
        holder.techo(SR);
        holder.nivel(33 + 7);
        long clave = alta(0, 0, SURFACE);
        PastorAvanza avanza = motor(1, 0, true);

        avanza.impulsar(clave);
        assertTrue(avanza.esperarOciosos(5000L));

        int esperado = ChunkLevel.generationStatus(33 + 7).getIndex();
        assertEquals(esperado, this.estado.status(clave), "se para en la profundidad de su nivel");
        assertEquals(0L, marcas.sinPermiso(), "la corona no es un rechazo de permiso");
        assertEquals(-1, this.estado.enVuelo(clave));
    }

    @Test
    void explosionCuentaYEncuarentena() {
        Marcas marcas = new Marcas();
        this.cm.crear(0, 0);
        this.cm.modo(0, 0, CmFalso.Modo.EXPLOTA);
        long clave = alta(0, 0, SURFACE);
        PastorAvanza avanza = motor(1, 0, true);

        avanza.impulsar(clave);
        assertTrue(avanza.esperarOciosos(5000L));
        assertEquals(1L, marcas.explosiones());
        assertEquals(1, this.cm.totalEjecuciones());
        assertEquals(-1, this.estado.enVuelo(clave), "el claim se suelta");

        // ENVENENADA: el re-impulso no la vuelve a tocar (regla 8).
        avanza.impulsar(clave);
        assertTrue(avanza.esperarOciosos(5000L));
        assertEquals(1, this.cm.totalEjecuciones(), "no se reintenta");
        assertEquals(idx(EMPTY), this.estado.status(clave));
    }

    @Test
    void futuroPendienteSeCompletaYLaCadenaSigue() {
        Marcas marcas = new Marcas();
        this.cm.crear(0, 0);
        cobertura(0, 0);
        this.cm.modo(0, 0, CmFalso.Modo.PENDIENTE_UNA);
        long clave = alta(0, 0, SURFACE);
        PastorAvanza avanza = motor(1, 0, true);

        avanza.impulsar(clave);
        assertTrue(avanza.esperarOciosos(5000L));
        assertEquals(1L, marcas.enVuelo());
        assertEquals(0L, marcas.completados());
        assertTrue(this.cm.hayPendiente(0, 0));

        assertTrue(this.cm.completar(0, 0));
        assertTrue(avanza.esperarOciosos(5000L));

        assertEquals(idx(SURFACE), this.estado.status(clave));
        assertEquals(6, this.cm.totalEjecuciones());
        assertEquals(5L, marcas.completados(), "el pendiente no cuenta como completado in-situ");
        assertEquals(0L, marcas.cicatrices());
    }

    @Test
    void objetivoDelTicketManda() {
        this.cm.crear(0, 0);
        cobertura(0, 0);
        long clave = alta(0, 0, BIOMES);
        PastorAvanza avanza = motor(1, 0, true);

        avanza.impulsar(clave);
        assertTrue(avanza.esperarOciosos(5000L));

        assertEquals(idx(BIOMES), this.estado.status(clave));
        assertEquals(4, this.cm.totalEjecuciones());
        assertEquals(1, this.cm.ejecuciones(0, 0, BIOMES));
        assertEquals(0, this.cm.ejecuciones(0, 0, NOISE));
    }

    @Test
    void sinObjetivoNoSeTrabaja() {
        Marcas marcas = new Marcas();
        this.cm.crear(0, 0);
        long clave = ChunkPos.asLong(0, 0);
        this.estado.registrar(clave, 0); // registrado pero SIN ticket (regla 1)
        PastorAvanza avanza = motor(1, 0, true);

        avanza.impulsar(clave);
        assertTrue(avanza.esperarOciosos(5000L));
        assertEquals(0, this.cm.totalEjecuciones());
        assertEquals(0L, marcas.pasos());
    }

    @Test
    void sinHolderCuentaYNoRompe() {
        Marcas marcas = new Marcas();
        long clave = alta(3, -7, SURFACE); // registrado pero el mapa no tiene holder (regla 3)
        PastorAvanza avanza = motor(1, 0, true);

        avanza.impulsar(clave);
        assertTrue(avanza.esperarOciosos(5000L));
        assertEquals(0, this.cm.totalEjecuciones());
        assertTrue(marcas.sinHolder() >= 1L && marcas.sinHolder() <= 9L,
                "1 intento + 8 reintentos acotados (holder transitorio, no bucle)");
    }

    @Test
    void ordenDeterministaPorClave() {
        PastorAvanza diferido = motor(1, 0, false);
        int[][] posiciones = {{5, 0}, {-3, 2}, {0, 0}, {9, -4}, {1, 1}};
        List<Long> esperadas = new ArrayList<>();
        for (int[] p : posiciones) {
            this.cm.crear(p[0], p[1]);
            esperadas.add(alta(p[0], p[1], SS)); // objetivo SS = dos pasos (EMPTY y SS)
        }
        // Impulsos en orden CAOTICO: la cola manda (ASCENDENTE por clave) (^-^).
        for (int i = posiciones.length - 1; i >= 0; i--) {
            diferido.impulsar(ChunkPos.asLong(posiciones[i][0], posiciones[i][1]));
        }
        diferido.arrancar();
        assertTrue(diferido.esperarOciosos(5000L));

        long[] ordenadas = esperadas.stream().mapToLong(Long::longValue).sorted().toArray();
        long[] secuencia = this.cm.secuencia();
        assertEquals(posiciones.length * 2, secuencia.length);
        // La primera ola (un paso por chunk) sale en orden ASCENDENTE de clave; la segunda
        // (el paso SS que re-impulsa el centro) tambien (mu_mu).
        assertArrayEquals(ordenadas, Arrays.copyOfRange(secuencia, 0, posiciones.length));
        assertArrayEquals(ordenadas, Arrays.copyOfRange(secuencia, posiciones.length,
                posiciones.length * 2));
        assertEquals(posiciones.length * 2, this.cm.totalEjecuciones());
    }

    @Test
    void impulsarDeduplicaPorClave() {
        Marcas marcas = new Marcas();
        this.cm.crear(0, 0);
        cobertura(0, 0);
        long clave = alta(0, 0, SURFACE);
        PastorAvanza diferido = motor(1, 0, false);

        diferido.impulsar(clave);
        diferido.impulsar(clave);
        diferido.impulsar(clave);
        assertEquals(1L, marcas.impulsos(), "idempotente por chunk en cola");

        diferido.arrancar();
        assertTrue(diferido.esperarOciosos(5000L));
        assertEquals(idx(SURFACE), this.estado.status(clave));
    }

    @Test
    void esperarOciososDrenaLaCola() {
        PastorAvanza avanza = motor(1, 8, true);
        long[] claves = new long[3];
        for (int i = 0; i < 3; i++) {
            this.cm.crear(i, 0);
            cobertura(i, 0);
            claves[i] = alta(i, 0, SURFACE);
        }
        for (long clave : claves) {
            avanza.impulsar(clave);
        }
        assertTrue(avanza.esperarOciosos(5000L));
        assertEquals(18, this.cm.totalEjecuciones());
        for (long clave : claves) {
            assertEquals(idx(SURFACE), this.estado.status(clave));
        }
        assertTrue(avanza.esperarOciosos(0L), "cola ya drenada");
    }

    @Test
    void reimpulsaElCuadradoDeVecinosRegistrados() {
        Marcas marcas = new Marcas();
        this.cm.crear(0, 0);
        this.cm.crear(1, 0);
        this.cm.crear(0, 1);
        long centro = alta(0, 0, SS);
        long vecinoA = alta(1, 0, SS);
        long vecinoB = alta(0, 1, SS);
        PastorAvanza avanza = motor(1, 1, true); // radioReimpulso = 1

        avanza.impulsar(centro);
        assertTrue(avanza.esperarOciosos(5000L));

        // El cuadrado (r=1) incluye centro + 2 vecinos registrados: todos terminados (^-^).
        assertEquals(idx(SS), this.estado.status(centro));
        assertEquals(idx(SS), this.estado.status(vecinoA));
        assertEquals(idx(SS), this.estado.status(vecinoB));
        assertTrue(marcas.reimpulsos() >= 3L);
    }

    @Test
    void cuatroHilosNoDuplicanElMismoPar() {
        Marcas marcas = new Marcas();
        PastorAvanza avanza = motor(4, 8, true);
        List<Long> claves = new ArrayList<>();
        for (int i = 0; i < 48; i++) {
            int x = i % 8;
            int z = i / 8;
            this.cm.crear(x, z);
            cobertura(x, z);
            claves.add(alta(x, z, SURFACE));
        }
        for (long clave : claves) {
            avanza.impulsar(clave);
        }
        assertTrue(avanza.esperarOciosos(20000L));

        assertEquals(1, this.cm.maxEjecucionesMismoPar(), "dos hilos jamas el mismo (chunk,status)");
        assertEquals(48 * 6, this.cm.paresEjecutados(), "48 chunks x 6 capas distintas");
        assertEquals(48 * 6, this.cm.totalEjecuciones());
        for (long clave : claves) {
            assertEquals(idx(SURFACE), this.estado.status(clave));
        }
        assertEquals(0L, marcas.cicatrices());
        assertEquals(0L, marcas.explosiones());
    }

    @Test
    void futuroFallidoLiberaElClaim() {
        HolderFalso holder = this.cm.crear(0, 0);
        holder.fallo(true);
        long clave = alta(0, 0, SURFACE);
        PastorAvanza avanza = motor(1, 0, true);

        avanza.impulsar(clave);
        assertTrue(avanza.esperarOciosos(5000L));

        assertEquals(-1, this.estado.enVuelo(clave), "fallo = status NO cambia y claim suelto");
        assertEquals(0, this.cm.ejecuciones(0, 0, EMPTY), "el cuerpo ni se ejecuto");
    }

    @Test
    void pararCortaLosImpulsos() {
        cobertura(0, 0);
        Marcas marcas = new Marcas();
        this.cm.crear(0, 0);
        long clave = alta(0, 0, SURFACE);
        PastorAvanza avanza = motor(1, 0, true);

        avanza.parar();
        avanza.impulsar(clave);
        assertEquals(0L, marcas.impulsos(), "parado = no se encola nada");
        assertEquals(0, this.cm.totalEjecuciones());
    }

    @Test
    void sinDependenciaDirectaParqueaYNoConduce() {
        Marcas marcas = new Marcas();
        this.cm.crear(0, 0);
        long clave = alta(0, 0, SURFACE);
        // BIOMES r1 presente, SS r8 AUSENTE: el primer paso con dependencia por anillo (SR) no
        // se puede conducir. En el juego esto seria el ReportedException del main thread (x_x).
        pagarAnillo(0, 0, 1, BIOMES);
        PastorAvanza avanza = motor(1, 8, true);

        avanza.impulsar(clave);
        assertTrue(avanza.esperarOciosos(5000L));

        assertEquals(idx(SS), this.estado.status(clave), "se para donde falta la dependencia");
        assertEquals(0, this.cm.ejecuciones(0, 0, SR), "SR exige SS r8: jamas se conduce");
        assertEquals(0, this.cm.ejecuciones(0, 0, BIOMES));
        assertEquals(-1, this.estado.enVuelo(clave), "park = claim suelto, no colgado");
        assertTrue(marcas.sinDependencia() >= 1L, "el park se cuenta");

        // Aparece la cobertura: el chunk se re-impulsa y la cadena termina.
        cobertura(0, 0);
        avanza.impulsar(clave);
        assertTrue(avanza.esperarOciosos(5000L));

        assertEquals(idx(SURFACE), this.estado.status(clave));
        assertEquals(1, this.cm.ejecuciones(0, 0, SR));
        assertEquals(0L, marcas.explosiones());
        assertEquals(0L, marcas.cicatrices());
    }

    @Test
    void statusPagoNoSeVuelveAEjecutar() {
        Marcas marcas = new Marcas();
        HolderFalso holder = this.cm.crear(0, 0);
        cobertura(0, 0);
        holder.hecho(EMPTY); // futuro ya pagado (promo/vanilla) con el bump todavia atras (o_O)
        long clave = alta(0, 0, SURFACE);
        PastorAvanza avanza = motor(1, 0, true);

        avanza.impulsar(clave);
        assertTrue(avanza.esperarOciosos(5000L));

        assertEquals(0, this.cm.ejecuciones(0, 0, EMPTY), "no se re-ejecuta un status pagado");
        assertEquals(5, this.cm.totalEjecuciones(), "se conduce desde SS");
        assertEquals(idx(SURFACE), this.estado.status(clave));
        assertEquals(SURFACE, holder.iniciado());
        assertEquals(0L, marcas.cicatrices());
    }
    @Test
    void espectadorCallaLaTareaDeVanilla() {
        Marcas marcas = new Marcas();
        HolderFalso holder = this.cm.crear(0, 0);
        cobertura(0, 0);                 // objetivo de CORE: ese SI se calla (el anillo no)
        long clave = alta(0, 0, SURFACE);
        // Tarea REAL de vanilla sobre el fake (create es publico), instalada en el campo AT'd: el
        // motor debe callarla para dejar de competir por el bump de este chunk. (o_O)
        ChunkGenerationTask tarea =
                ChunkGenerationTask.create(this.cm, ChunkStatus.FULL, new ChunkPos(0, 0));
        holder.task.set(tarea);
        System.setProperty("organellium.pastor.espectador", "true");
        try {
            PastorAvanza avanza = motor(1, 0, true);
            avanza.impulsar(clave);
            assertTrue(avanza.esperarOciosos(5000L));
            assertTrue(marcas.tareasCalladas() >= 1L, "la tarea de vanilla se callo");

            // Prueba de fuego: ejecutada, la tarea cancelada suelta el claim y NO conduce.
            assertNull(tarea.runUntilWait(), "cancelada = no encola trabajo");
            assertNull(holder.task.get(), "el holder suelta la tarea cancelada");
            assertEquals(idx(SURFACE), this.estado.status(clave), "el pastor siguio conduciendo");
            assertTrue(this.cm.totalEjecuciones() >= 6, "EMPTY..SURFACE, sin vanilla");
        } finally {
            System.clearProperty("organellium.pastor.espectador");
        }
    }
    @Test
    void esperanteDespiertaAlDependienteSinBarrido() {
        // El caso que mato a p4b: A parquea esperando SS de B a distancia 8 y el barrido geometrico
        // (radioReimpulso=0 aqui, como en el motor desnudo) NO lo despertaria si el evento llega en
        // la ventana. El esperante registrado con callback SI. (o_O)
        this.cm.crear(0, 0);
        cobertura(0, 0);                    // SS r8 y BIOMES r1 de A, pagados...
        long claveA = alta(0, 0, SURFACE);
        long claveB = alta(8, 0, SS);       // B es la dep SS de A a r8
        // ...menos B: se le deja el futuro SS PENDIENTE (no "pagado") antes de arrancar.
        HolderFalso holderB = (HolderFalso) this.cm.buscar(claveB);
        holderB.futures.set(idx(SS), new java.util.concurrent.CompletableFuture<>());

        PastorAvanza avanza = motor(1, 0, true);   // radioReimpulso = 0: sin barrido de vecinos
        avanza.impulsar(claveA);
        avanza.impulsar(claveB);
        assertTrue(avanza.esperarOciosos(5000L));

        assertEquals(idx(SURFACE), this.estado.status(claveA), "A termino gracias al esperante");
        assertEquals(idx(SS), this.estado.status(claveB));
        assertEquals(0L, marcasCicatrices(), "sin cicatrices");
    }

    /** Cicatrices globales (lectura directa: el caso no usa Marcas por claridad). (mu_mu) */
    private static long marcasCicatrices() {
        return PastorContadores.CICATRICES.get();
    }
    @Test
    void barreraPorNivelDeTicketLimitaLaCorona() {
        // El NIVEL DE TICKET manda: a 33+8 la unica profundidad legal es generationStatus(41), que
        // en 1.21.1 es STRUCTURE_STARTS (accDep del paso FULL a radio 8). Demandar SURFACE a TODO
        // viola la escalera y deja ciclos en el borde (p4e/p4f: 1325 esperantes, 0 claims).
        HolderFalso holder = this.cm.crear(0, 0);
        holder.nivel(33 + 8);
        long clave = alta(0, 0, SURFACE);
        PastorAvanza avanza = motor(1, 0, true);

        avanza.impulsar(clave);
        assertTrue(avanza.esperarOciosos(5000L));

        int esperado = ChunkLevel.generationStatus(33 + 8).getIndex();
        assertEquals(ChunkStatus.STRUCTURE_STARTS.getIndex(), esperado,
                "33+8 debe ser STRUCTURE_STARTS: si no, la tabla del vendor cambio");
        assertEquals(esperado, this.estado.status(clave), "la corona se para en su nivel");
        assertEquals(0, this.cm.ejecuciones(0, 0, ChunkStatus.STRUCTURE_REFERENCES),
                "no se pasa de la profundidad del nivel");
        assertEquals(-1, this.estado.enVuelo(clave), "claim suelto");
    }
    @Test
    void estrictoParqueaSinProductoYNoEjecutaCuerpo() {
        // NOISE A GPU COMPLETO: con `producto.estricto`, un NOISE sin producto NO ejecuta el cuerpo
        // de CPU. Parquea, suelta el claim y el tick del puente lo re-empuja. Sin bucle: el
        // re-empuje es por tick. (o_O)
        this.cm.crear(0, 0);
        this.cm.modo(0, 0, CmFalso.Modo.PROTO); // padre ProtoChunk real (el producto lo exige)
        cobertura(0, 0);
        long clave = alta(0, 0, NOISE);
        System.setProperty(PastorProducto.FLAG, "true");
        System.setProperty(PastorProducto.FLAG_ESTRICTO, "true");
        try {
            PastorProducto producto = new PastorProducto(new PastorProducto.ServidorCoral() {
                @Override
                public boolean listo(int x, int z) {
                    return false; // el productor aun no publico la celda
                }

                @Override
                public boolean servir(net.minecraft.world.level.chunk.ProtoChunk proto) {
                    return false;
                }
            });
            PastorAvanza avanza = new PastorAvanza(this.cm, this.cm::buscar, this.estado,
                    this.tickets, 16, 1, null, 8, true, producto);
            this.motores.add(avanza);

            avanza.impulsar(clave);
            assertTrue(avanza.esperarOciosos(5000L));

            assertEquals(idx(BIOMES), this.estado.status(clave), "se para antes de NOISE");
            assertEquals(0, this.cm.ejecuciones(0, 0, NOISE), "el cuerpo de NOISE NO se ejecuta");
            assertTrue(avanza.parqueadosParaPrueba() >= 1, "quedo parqueado esperando producto");
            assertEquals(-1, this.estado.enVuelo(clave), "claim suelto, no colgado");

            // El tick re-empuja: sin producto sigue sin ejecutar cuerpo.
            avanza.reimpulsarParqueados(64);
            assertTrue(avanza.esperarOciosos(5000L));
            assertEquals(0, this.cm.ejecuciones(0, 0, NOISE), "sigue sin ejecutar cuerpo");
            assertTrue(avanza.parqueadosParaPrueba() >= 1, "vuelve a parquearse");
            assertEquals(-1, this.estado.enVuelo(clave));
        } finally {
            System.clearProperty(PastorProducto.FLAG);
            System.clearProperty(PastorProducto.FLAG_ESTRICTO);
        }
    }
}