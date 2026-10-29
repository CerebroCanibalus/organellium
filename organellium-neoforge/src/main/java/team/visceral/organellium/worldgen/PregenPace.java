// [DELTA] (2026-10-29) - Module: neoforge
//
// EL GOBERNADOR DEL PREGEN: por defecto es LENTO Y PASIVO, y el LIVE SIEMPRE GANA.
//
// QUE ARREGLA: `OrganelliumPregenDriver` admitia chunks a ventana completa (128 en vuelo) sin
// ningun freno. Un pregen lanzado con `/organellium pregen <radio>` competia con la generacion que
// el jugador necesita AHORA, en la misma maquina y con los mismos workers. El ticket de nivel 33 ya
// es mas debil que el del jugador, pero eso solo ordena la COLA: la ventana seguia metiendo 128
// chunks a la vez, y con ellos el frente de onda entero.
//
// LA REGLA: el pregen es trabajo de FONDO. Si el servidor va justo, el pregen no pide nada.
//
// TRES FRENOS, en este orden (el mas importante primero):
//
//   1. LIVE (yield): si el tick del servidor se alarga por encima del limite, el pregen NO admite
//      este tick. El periodo del tick es el unico sintoma barato y fiable de "el live esta
//      sufriendo": si el servidor va a 20 TPS no hay demanda viva esperando; si cae, la hay.
//      OJO: al ceder NO se acumula credito. Un pregen que "recupera" lo cedido es un pregen que
//      luego da un tiron; pasivo significa pasivo.
//
//   2. DUTY (ciclo de trabajo): admite 1 de cada N ticks. Es lo que convierte "una ventana llena
//      de golpe" en un goteo.
//
//   3. PACE (chunks/s): techo de chunks COMPLETADOS por segundo. Cierra el caso de que el duty
//      solo no baste porque los chunks terminan en rafagas.
//
// LO QUE NO SE FRENA NUNCA: la liberacion de tickets y la purga. Eso vive en los pasos 1 y 1b de
// `tick()` y corre en TODOS los ticks. Si se frenara, los chunks quedarian cargados para siempre y
// el pregen se comeria la memoria que venia a ahorrar. (x_x)
//
// PERFILES: `organellium.pregen.perfil` = `pasivo` (default) | `normal` | `agresivo`.
// Las banderas sueltas (`organellium.pregen.pace`, `.duty`, `.window`) mandan sobre el perfil.
//
// POR QUE EL DEFAULT ES PASIVO: un pregen agresivo solo tiene sentido cuando es LO UNICO que hace
// la maquina (benchmark, pregen de servidor sin jugadores). En una partida normal el jugador esta
// caminando, y ahi el live manda.
package team.visceral.organellium.worldgen;

/**
 * Gobernador de ritmo del pregen in-game. Ver la cabecera del fichero.
 *
 * <p>Estado por instancia (no estatico) para que el gate se pueda probar sin tocar el driver y sin
 * arrancar un servidor. El driver tiene una sola instancia, asi que no hay carrera.</p>
 */
public final class PregenPace {

    /** Perfiles: el nombre es lo que escribe el jugador en el archivo de configuracion. */
    public enum Perfil {
        /** Default: goteo, cede al live, ventana minima. */
        PASIVO(8, 0.25d, 32),
        /** El comportamiento calibrado de siempre: ventana 128, sin frenos. */
        NORMAL(0, 1.0d, 128),
        /** Solo para benchmark o pregen sin jugadores: mas ventana que NORMAL. */
        AGRESIVO(0, 1.0d, 256);

        final int pace;
        final double duty;
        final int ventana;

        Perfil(int pace, double duty, int ventana) {
            this.pace = pace;
            this.duty = duty;
            this.ventana = ventana;
        }
    }

    /** Techo de chunks completados por segundo. 0 = sin techo. */
    public final int pace;
    /** Fraccion de ticks en los que puede admitir (0.01 .. 1.0). */
    public final double duty;
    /** Chunks en vuelo permitidos (la ventana del frente de onda). */
    public final int ventana;
    /** Si cede cuando el tick del servidor se alarga. */
    public final boolean cederAlLive;
    /** Umbral de periodo de tick a partir del cual se considera que el live sufre. */
    public final long msptLimiteNs;
    /** Nombre del perfil, para el log. */
    public final String nombre;

    // --- estado ---
    private long ticks;
    /** NO se usa un centinela en `ventanaInicioNs`: un `ahoraNs` legitimo puede ser 0 y entonces
     *  la ventana se reinicializaria en cada llamada y el techo de pace no frenaria NADA. Lo
     *  encontro el test `elTechoDePaceFrenaLaRafaga`. (o_O) */
    private boolean ventanaInicializada;
    private long ventanaInicioNs;
    private int baseCompletados;
    private int hechosVentana;

    // --- contadores de diagnostico (los lee el driver para el log) ---
    private long cedidosLive;
    private long cedidosDuty;
    private long cedidosPace;

    private PregenPace(Perfil perfil, int pace, double duty, int ventana,
                       boolean cederAlLive, long msptLimiteNs, String nombre) {
        this.pace = pace;
        this.duty = duty;
        this.ventana = ventana;
        this.cederAlLive = cederAlLive;
        this.msptLimiteNs = msptLimiteNs;
        this.nombre = nombre;
    }

    /**
     * Construye el gobernador desde las propiedades del sistema.
     *
     * <p>Se lee UNA vez al arrancar (los flags del proyecto son de arranque, no de caliente: un
     * valor que cambia a media partida es un valor que no se puede reproducir).</p>
     */
    public static PregenPace desdePropiedades() {
        String crudo = System.getProperty("organellium.pregen.perfil", "pasivo");
        Perfil perfil = switch (crudo == null ? "" : crudo.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "agresivo", "aggressive" -> Perfil.AGRESIVO;
            case "normal", "auto" -> Perfil.NORMAL;
            default -> Perfil.PASIVO;
        };

        // Las banderas sueltas mandan sobre el perfil; ausentes = valor del perfil.
        Integer paceFlag = entero("organellium.pregen.pace");
        Double dutyFlag = decimal("organellium.pregen.duty");
        Integer ventanaFlag = entero("organellium.pregen.window");

        int pace = paceFlag != null ? Math.max(0, paceFlag) : perfil.pace;
        double duty = dutyFlag != null ? Math.max(0.01d, Math.min(1.0d, dutyFlag)) : perfil.duty;
        int ventana = ventanaFlag != null
                ? Math.max(1, Math.min(4096, ventanaFlag))
                : perfil.ventana;

        boolean ceder = !"false".equalsIgnoreCase(
                System.getProperty("organellium.pregen.yield", "true"));
        // OJO con el default: un tick SANO son 50 ms (20 TPS). Un limite de 45 cedería SIEMPRE y
        // el pregen no avanzaria nunca; 55 deja margen para el jitter de un servidor sano y solo
        // dispara por debajo de ~18 TPS. (o_O)
        long mspt = Math.max(51, Integer.getInteger("organellium.pregen.yield.mspt", 55)) * 1_000_000L;

        return new PregenPace(perfil, pace, duty, ventana, ceder, mspt, perfil.name().toLowerCase());
    }

    /**
     * ¿Puede el pregen ADMITIR demanda en este tick?
     *
     * <p>Solo decide sobre la admision (paso 2 de `tick`). El mantenimiento corre siempre y no
     * pasa por aqui a proposito.</p>
     *
     * @param ahoraNs      reloj monotono
     * @param periodoNs    duracion del ultimo tick del servidor (proxy de MSPT)
     * @param completados  contador MONOTONO de chunks completados del driver
     */
    public boolean permite(long ahoraNs, long periodoNs, int completados) {
        this.ticks++;

        // 1. LIVE PRIMERO. Y sin acumular credito: si se cede, la ventana de 1 s NO se reinicia
        //    por haber cedido, o el pregen recuperaria lo cedido en un tiron. (o_-)
        if (this.cederAlLive && periodoNs > this.msptLimiteNs) {
            this.cedidosLive++;
            return false;
        }

        // 2. DUTY: admite 1 de cada N ticks.
        int n = Math.max(1, (int) Math.round(1.0d / this.duty));
        if (n > 1 && (this.ticks % n) != 0L) {
            this.cedidosDuty++;
            return false;
        }

        // 3. PACE: techo de completados por segundo.
        if (!this.ventanaInicializada
                || (ahoraNs - this.ventanaInicioNs) >= 1_000_000_000L) {
            this.ventanaInicializada = true;
            this.ventanaInicioNs = ahoraNs;
            this.baseCompletados = completados;
            this.hechosVentana = 0;
        } else {
            this.hechosVentana = Math.max(0, completados - this.baseCompletados);
        }

        if (this.pace > 0 && this.hechosVentana >= this.pace) {
            this.cedidosPace++;
            return false;
        }

        return true;
    }

    /** Chunks en vuelo que el driver debe usar con este gobernador. */
    public int ventana() {
        return this.ventana;
    }

    /** Linea de una fila para el log de progreso del pregen. */
    public String resumen() {
        return String.format("perfil=%s pace=%s duty=1/%d ventana=%d cedeLive=%s | cedidos live=%d duty=%d pace=%d",
                this.nombre,
                this.pace == 0 ? "sin-techo" : this.pace + "/s",
                Math.max(1, (int) Math.round(1.0d / this.duty)),
                this.ventana,
                this.cederAlLive ? "si" : "no",
                this.cedidosLive, this.cedidosDuty, this.cedidosPace);
    }

    private static Integer entero(String clave) {
        String v = System.getProperty(clave);
        if (v == null || v.isEmpty()) {
            return null;
        }
        try {
            return Integer.valueOf(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Double decimal(String clave) {
        String v = System.getProperty(clave);
        if (v == null || v.isEmpty()) {
            return null;
        }
        try {
            return Double.valueOf(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
