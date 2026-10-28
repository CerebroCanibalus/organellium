// [DELTA] (2026-10-27) ADR-0019 W2 / paseo-pushgen §4-W2: LA PROMO. No empuja trabajo:
// COMPLETA FUTUROS en el beat del productor para que la tarea vanilla que llegue haga
// pop-sin-wait y cruce la capa sin hops de mailbox (W1 demostro `pasos=0`: los pasos no
// faltaban; lo que cuesta segundos es el reencolado por wake con el sorter drenandose al
// compas del tick). Territorio legitimo = SOLO NOISE+SURFACE (el cuadro los contiene; SS/SR
// son estructuras = ADR-0018 §6; BIOMES-promo es W2b condicional).
// Protocolo espejo-vendor (anclas leidas en build/_extract, ⊘ invento):
//  * bump = startedWork CAS(padre->S), la MISMA primitiva de acquireStatusBump
//    (GenerationChunkHolder L215-225; startedWork es AT L117 y ChunkHolder HEREDA de
//    GenerationChunkHolder, ChunkHolder.java L32 del extract).
//  * status promotion = ProtoChunk.setPersistedStatus (publico), espejo de
//    ChunkStep.completeChunkGeneration L31-41.
//  * remate = holder.completeFuture (AT L118), espejo del handle L69. El loser de un bump
//    llama getOrCreateFuture y obtiene NUESTRO futuro al completarlo: el slot es compartido,
//    un-paso-una-vez lo arbitra el CAS.
// LA LEY ANTI-HUECO (sangre W1: smoke2/diag10 - dos stalls por bumps quemados): quien gana
// el CAS SIEMPRE completa, pase lo que pase. Todo se pre-valida ANTES del bump (holder,
// padre hecho ProtoChunk, producto residente, permiso) y lo posterior es captura local.
// Si aun asi lanza: completamos con la cicatriz adentro (cadena VIVA + PROMO_FALLOS suena +
// log con stack) - ⊘ futuro hueco jamas. (μ_μ)
// SPIN-CID (smoke3: ec=138,896 reencolazos): el reintento NO rota en la cola viva - duerme
// en PROMO_VIVA con backoff geometrico (200->400->800->3200 ms, cap ~5 s y se retira). La
// espera barata es un mapa, no el presupuesto del paseo ni el mailbox de vanilla. (￣ε￣＠)
package team.visceral.organellium.worldgen.paseo;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import team.visceral.organellium.worldgen.corazon.OrganelliumCoralEnganche;

public final class OrganelliumPromocion {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium/paseo");

    private static final int SURFACE_IDX =
            ChunkStatus.getStatusList().indexOf(ChunkStatus.SURFACE);

    /** Lado de la celda ESPEJO de CorazonCeldas (`chunkX & ~3`): 4x4 = 16 chunks. */
    private static final int LADO_CELDA = 4;

    private static final int HECHO = 1;
    private static final int ESPERA = 0;
    private static final int PERDIDA = -1;

    private static final long[] RETRASOS_NS = {
            64_000_000L, 128_000_000L, 256_000_000L, 512_000_000L, 1_024_000_000L,
            2_048_000_000L};
    /**
     * Retiro tras este numero de reintentos (diag10x: el cap viejo de 6 ≈ 4 s MORIA antes de
     * que el frente llegara al borde - la cadena tarda 5-15 s y `tarde=6/p=11` probo que
     * nunca competimos con vanilla: simplemente no estabamos ahi). Con RETIRO=24 la entrada
     * cubre ~40 s (los 64..2048 ms iniciales + reintentos fijos a 2 s) - y el `limpiar()` del
     * DONE/STOP recoge las que sobreviven. El coste de estar vivo es un mapa-op cada 2 s.
     */
    private static final int RETIRO_INTENTOS = 24;

    /**
     * Clave -> [siguiente-intento-nano, intentos-usados]. Nace con deadline MAX (la oferta
     * inicial la hizo `publicar`; solo DUERME aqui quien un intento encontro ESPERA). Al
     * agotar RETRASOS_NS la clave se retira: el chunk queda en manos de vanilla (⊘ deuda).
     */
    private static final ConcurrentHashMap<Long, long[]> PROMO_VIVA = new ConcurrentHashMap<>();
    private static final int TOPE_REGISTRO = 4096;

    private OrganelliumPromocion() {
    }

    /** Bandera vigente (leida por llamada - landmine 18: ⊘ hornear en static final). */
    public static boolean bandera() {
        return Boolean.getBoolean("organellium.paseo.promo");
    }

    /**
     * [hook del enganche, los DOS puntos de publicacion del latido] Una celda ACABA de
     * publicar su cuadro: sus 16 chunks entran al manifiesto con bit promo. ⊘ trabajo de
     * producto aqui - O(16) map-ops en el hilo que publica; el paseador ejecuta con su
     * presupuesto.
     */
    public static void ofrecerCeldaPublicada(int baseChunkX, int baseChunkZ) {
        if (!bandera()) {
            return;
        }
        OrganelliumManifiesto m = OrganelliumPaseador.MANIFIESTO;
        if (m == null) {
            return; // paseo OFF: sin cola donde anunciar (kill-switch doble, §2 del plan)
        }
        for (int dz = 0; dz < LADO_CELDA; dz++) {
            for (int dx = 0; dx < LADO_CELDA; dx++) {
                long k = ChunkPos.asLong(baseChunkX + dx, baseChunkZ + dz);
                if (PROMO_VIVA.size() <= TOPE_REGISTRO) {
                    PROMO_VIVA.putIfAbsent(k, new long[] {Long.MAX_VALUE, 0});
                }
                m.ofrecer(k, SURFACE_IDX, true);
            }
        }
    }

    /**
     * Llamado por el paseador (gate de tiempo propio, ⊘ cada beat): re-vive los intentos
     * vencidos. Barato: scan del registro dormido (≤4096), ninguna mutacion de chunk.
     */
    static void promoverVencidos(OrganelliumManifiesto m) {
        long ahora = System.nanoTime();
        var it = PROMO_VIVA.entrySet().iterator();
        while (it.hasNext()) {
            var en = it.next();
            long[] v = en.getValue();
            boolean expirado;
            synchronized (v) {
                expirado = v[0] <= ahora;
                if (expirado) {
                    if (v[1] >= RETIRO_INTENTOS) {
                        it.remove(); // vida agotada: vanilla es el plan B (⊘ deuda)
                        expirado = false; // nada que ofrecer
                    } else {
                        v[0] = ahora
                                + RETRASOS_NS[(int) Math.min(v[1], RETRASOS_NS.length - 1)];
                        v[1]++;
                    }
                }
            }
            if (expirado) {
                if (!m.ofrecerSilencioso(en.getKey(), SURFACE_IDX, true)) {
                    it.remove(); // cola llena: ⊘ acumular deuda
                }
            }
        }
    }

    /** El paseo se va: ⊘ heredar registro dormido ni enganches al siguiente run. */
    public static void limpiar() {
        PROMO_VIVA.clear();
        ENGANCHADO.clear();
    }

    private static void dormirReintento(long clave) {
        long[] v = PROMO_VIVA.get(clave);
        if (v == null) {
            return;
        }
        synchronized (v) {
            if (v[1] >= RETIRO_INTENTOS) {
                return; // agotado: promoverVencidos la retira; no volvera a intentarse
            }
            v[0] = System.nanoTime() + RETRASOS_NS[(int) Math.min(v[1], RETRASOS_NS.length - 1)];
            v[1]++;
        }
    }

    /** Intento de promo sobre una entrada. Consume 1 unidad del presupuesto del beat. */
    static void intento(OrganelliumManifiesto.Entrada e, ChunkMap cm, ServerLevel level) {
        // [DELTA] (2026-10-27) SCAR DEL ESCUADRÓN: `clave >> 32` es Z y `(int) clave` es X (asLong
        // = x | z<<32). La transposicion hacia que productoListo/radiografiaCelda preguntaran por
        // la celda (z,x) del coral: fuera de la diagonal la promo se retiraba sola
        // (PROMO_SIN_PRODUCTO) con el producto ESTANDO ahi. (x_x)
        int x = ChunkPos.getX(e.clave);
        int z = ChunkPos.getZ(e.clave);
        ChunkHolder h;
        try {
            h = cm.getUpdatingChunkIfPresent(e.clave);
        } catch (RuntimeException rehash) {
            // carrera de rehash fastutil (vease Paseador): ⊘ matar el beat, ⊘ perder la entrada
            PaseoContadores.PROMO_PERDIDAS.incrementAndGet();
            return;
        }
        if (h == null) {
            // Sin holder = no admitido/ticketeado: se RETIRA (la admision re-animara la cadena
            // por vanilla; ⊘ rotar huerfanos, ⊘ deuda de reintento).
            PaseoContadores.SIN_HOLDER.incrementAndGet();
            PROMO_VIVA.remove(e.clave);
            return;
        }
        GenerationChunkHolder gh = h; // ChunkHolder HEREDA de GenerationChunkHolder (L32 extract)
        if (gh.getChunkIfPresentUnchecked(ChunkStatus.SURFACE) != null) {
            PaseoContadores.PROMO_YA_DADO.incrementAndGet();
            PROMO_VIVA.remove(e.clave);
            return;
        }
        int r = paso(gh, level, x, z, ChunkStatus.NOISE);
        if (r == ESPERA) {
            PaseoContadores.PROMO_EN_CURSO.incrementAndGet();
            reavivarODormir(gh, ChunkStatus.BIOMES, e.clave);
            return;
        }
        if (r == PERDIDA) {
            PROMO_VIVA.remove(e.clave); // vanilla gano el claim: el wake es dueno
            return;
        }
        if (gh.getChunkIfPresentUnchecked(ChunkStatus.NOISE) != null) {
            int r2 = paso(gh, level, x, z, ChunkStatus.SURFACE);
            if (r2 == ESPERA) {
                PaseoContadores.PROMO_EN_CURSO.incrementAndGet();
                reavivarODormir(gh, ChunkStatus.NOISE, e.clave);
                return;
            }
            if (r2 == PERDIDA) {
                PROMO_VIVA.remove(e.clave);
                return;
            }
        }
        if (gh.getChunkIfPresentUnchecked(ChunkStatus.SURFACE) != null) {
            PROMO_VIVA.remove(e.clave); // trabajo terminado: ⊘ quedar registrado
        }
    }

    /**
     * LEY DEL EVENTO (investigacion en linea 27-10, patron `ItemTicket.callback` del FlowSched
     * MIT de C2ME): quien espera un status se ENGANCHA a un futuro PENDIENTE con un callback de
     * un solo uso. Y el ancla es la CADENA ENTERA (smoke8 enseno el fallo del diseno "solo
     * BIOMES": la ventana pending de BIOMES creada-por-la-tarea se pillegaba a 200 ms y casi
     * nadie se enganchaba - ec=1595, g=183 por pura suerte). Aqui: al primer futuro pendiente
     * MAS PROFUNDO de la cadena (EMPTY/SS/SR/BIOMES...). Cada completado despierta al paseador
     * (2 ms), que re-engancha UNA capa mas abajo; la cascada termina enganchar BIOMES en SU
     * ventana real de pending (dispatch de pool + body = cientos de ms, NO 1 ms), y al
     * completarlo el walk gana el CAS de NOISE ~60x antes del hop de mailbox vanilla (~240 ms).
     * El thenRun corre en el hilo que completo (worker, ⊘ main): su UNICO trabajo es encolar
     * (O(1)); el trabajo de producto vive SIEMPRE en el beat del paseador (contrato §2).
     */
    private static void reavivarODormir(GenerationChunkHolder gh, ChunkStatus tope, long clave) {
        OrganelliumManifiesto m = OrganelliumPaseador.MANIFIESTO;
        if (m == null) {
            return;
        }
        CompletableFuture<ChunkResult<ChunkAccess>> pendiente = null;
        for (int i = tope.getIndex(); i >= 0; i--) {
            CompletableFuture<ChunkResult<ChunkAccess>> c = gh.futures.get(i);
            if (c == null) {
                continue; // esa capa aun no fue pedida: mira mas abajo
            }
            if (!c.isDone()) {
                pendiente = c; // el ancestro pendiente mas hondo: aqui se planta el evento
                break;
            }
        }
        if (pendiente != null) {
            if (ENGANCHADO.replace(clave, pendiente) == pendiente) {
                return; // ya enganchado a ESTE futuro: el evento viene, ⊘ apilar clones
            }
            CompletableFuture<ChunkResult<ChunkAccess>> f = pendiente;
            pendiente.thenRun(() -> {
                try {
                    ENGANCHADO.remove(clave, f);
                    if (m.ofrecerSilencioso(clave, SURFACE_IDX, true)) {
                        PaseoContadores.PROMO_EVENTOS.incrementAndGet();
                    }
                } catch (Throwable sigueVivo) {
                    // ⊘ propagar JAMAS: estamos dentro de la cadena de completado de vanilla.
                }
            });
            return;
        }
        dormirReintento(clave); // todo hecho o nada pedido: backoff corto lo remata
    }

    private static final ConcurrentHashMap<Long, CompletableFuture<?>> ENGANCHADO =
            new ConcurrentHashMap<>();

    /** Devuelve HECHO (completamos o estaba/no nos compete), ESPERA (padre en vuelo) o PERDIDA. */
    private static int paso(GenerationChunkHolder h, ServerLevel level, int x, int z,
                            ChunkStatus s) {
        if (h.getChunkIfPresentUnchecked(s) != null) {
            if (s == ChunkStatus.NOISE) {
                PaseoContadores.PROMO_TARDE.incrementAndGet(); // vanilla gano la carrera a NOISE
            }
            return HECHO; // ya estaba (vanilla o un intento anterior nuestro)
        }
        ChunkStatus padre = s.getParent();
        ChunkAccess pc = h.getChunkIfPresentUnchecked(padre);
        if (pc == null) {
            return ESPERA; // padre en vuelo: dormir y volver (⊘ bump a ciegas)
        }
        if (!(pc instanceof ProtoChunk proto)) {
            return HECHO; // LevelChunk/Imposter: generacion terminada, no es nuestro mundo
        }
        if (s == ChunkStatus.NOISE && !OrganelliumCoralEnganche.productoListo(level, x, z)) {
            // Sin cuadro residente o celda condenada: vanilla lo sirve por la via larga.
            // ⊘ bump a ciegas: el bump quemado sin producto es LA orfandad de W1.
            PaseoContadores.PROMO_SIN_PRODUCTO.incrementAndGet();
            PROMO_VIVA.remove(ChunkPos.asLong(x, z));
            return HECHO;
        }
        if (h.isStatusDisallowed(s)) {
            // Permiso transitorio (el holder nace sin ticket y la escalera/admision lo sube al
            // tick): ESPERA con backoff, ⊘ rendirse al primer no. AT L113.
            return ESPERA;
        }
        // === bump espejo de acquireStatusBump: CAS(padre->S). El bump es LA exclusion de
        // mutacion del chunk (⊘ reordenar servir-antes-del-CAS: el cuerpo de vanilla puede
        // estar a mitad de volcar y dos volcar concurrentes sobre PalettedContainer son
        // corrupcion, no idempotencia). Cualquier otro valor = perdedor: NOS SALIMOS, el dueno
        // del claim completara. ⊘ ISE: startedWork jamas puede estar DETRAS del padre (pc !=
        // null arriba: padre completo => bump del padre ocurrido => current>=padre). ===
        if (h.startedWork.compareAndExchange(padre, s) != padre) {
            PaseoContadores.PROMO_PERDIDAS.incrementAndGet();
            return PERDIDA;
        }
        // Desde aqui EL DUEÑO DEL FUTURO SOMOS NOSOTROS: completar es obligatorio.
        try {
            if (s == ChunkStatus.NOISE) {
                // La MISMA llamada del CoralFillMixin (idempotente por `servidos`). false tras
                // el bump solo puede venir de una contienda ya extinta (celda condenada pese a
                // cuadro residente: `publicar` puso candado TRUE - ver OrganelliumCoralEnganche
                // W2-fix). Si AUN asi apareciera: se cuenta, se LOGUEA con el nombre de la
                // contienda y se completa igual (cadena viva > hueco; ⊘ futuro huesco jamas).
                if (!OrganelliumCoralEnganche.servir(proto, level.structureManager(),
                        level.getChunkSource().randomState())) {
                    if (PaseoContadores.PROMO_FALLOS.incrementAndGet() <= 5) {
                        // Regla 17: el instrumento ANTES de la cura - la radiografia nombra la
                        // contienda (ring0: fl=5 todas en celda (4,16): cuadro? decision? sync?).
                        LOGGER.warn("[paseo] promo NOISE ({},{}): servir=false POST-BUMP | {}",
                                x, z, OrganelliumCoralEnganche.radiografiaCelda(level, x, z));
                    }
                } else {
                    // La piel viene EN el volcar (CoralFillMixin doc): bookkeeping para que
                    // nadie la aplique dos veces si un camino rezagado llegara al buildSurface.
                    OrganelliumCoralEnganche.silenciarSuperficie(level, proto);
                }
            }
            proto.setPersistedStatus(s); // espejo de ChunkStep.completeChunkGeneration L33
        } catch (Throwable explosivo) {
            if (PaseoContadores.PROMO_FALLOS.incrementAndGet() <= 5) {
                LOGGER.warn("[paseo] promo {} ({},{}) EXPLOTO post-bump (completo cicatriz): {}",
                        s, x, z, explosivo.toString());
                LOGGER.warn("promo-detalle", explosivo);
            }
        }
        try {
            h.completeFuture(s, proto); // espejo del handle L69 (AT L118)
            PaseoContadores.PROMO_GANADAS.incrementAndGet();
        } catch (Throwable remate) {
            // ISE L183 "already completed successfully": solo puede ser un fantasma que nos
            // adelanto un pelo - el futuro EXISTE completo, la cadena vive. Se cuenta.
            if (PaseoContadores.PROMO_FALLOS.incrementAndGet() <= 5) {
                LOGGER.warn("[paseo] promo {} ({},{}) completeFuture: {}", s, x, z,
                        remate.toString());
            }
        }
        return HECHO;
    }
}
