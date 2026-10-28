// [DELTA] (2026-10-27) ADR-0020 P5 SERVIR EL PRODUCTO EN NOISE: el pastor deja de ejecutar el
// cuerpo de vanilla del paso NOISE cuando el CORAL ya tiene el cuadro de esa celda. Es el patron
// de OrganelliumPromocion.paso (W2 del paseo, probado en produccion) COPIADO entero y sin el
// manifiesto ni el beat: el motor ya gano su propio claim (`estado.reclamar`) y el impulso es
// suyo, asi que aqui solo se decide QUIEN pone los bloques. (o_O)
//
// PROTOCOLO ESPEJO-VENDOR (anclas leidas en build/_extract, sin invento):
//  * bump = startedWork CAS(padre -> status), la MISMA primitiva de acquireStatusBump
//    (GenerationChunkHolder L215-225; startedWork es AT L117). El bump es LA exclusion de
//    mutacion del chunk: jamas se sirve antes de ganarlo (dos volcados concurrentes sobre
//    PalettedContainer son corrupcion, no idempotencia). (mu_mu)
//  * status promotion = ProtoChunk.setPersistedStatus (publico), espejo de
//    ChunkStep.completeChunkGeneration L33.
//  * remate = holder.completeFuture (AT L118), espejo del handle del applyStep de vanilla: crea
//    el futuro del status si no existia (compareAndSet null -> completedFuture) y lanza ISE si
//    ya estaba pagado con exito. (o_-)
//
// LEY ANTI-HUECO (sangre W1 del paseo: dos stalls por bumps quemados): quien gana el CAS
// SIEMPRE completa, pase lo que pase. Todo lo que puede fallar sin consecuencia se pre-valida
// ANTES del bump (futuro pagado, padre ProtoChunk, producto residente) y lo posterior es
// captura local: si servir o el propio completeFuture lanzan, se cuenta, se loguea y se sigue
// (el futuro EXISTE completo; nunca un futuro huesco). (x_x)
//
// Nada de managedBlock, nada de esperar futuros, nada de mailbox de vanilla: este paso no bloquea nunca. (o_o)
package team.visceral.organellium.worldgen.pastor;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import team.visceral.organellium.worldgen.corazon.OrganelliumCoralEnganche;

public final class PastorProducto {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium/pastor");

    /** Bandera de la casa: se lee VIGENTE en cada `encendido()` (landmine 18: nunca hornear en static final). */
    public static final String FLAG = "organellium.pastor.producto";

    /** Avisos acotados: un fallo sistematico no puede inundar el log del pregen (x_x). */
    private static final int AVISOS = 5;

    /**
     * Seam de test: lo unico que no se puede falsear es el coral (necesita un ServerLevel de
     * verdad - `productoListo`/`servir` leen el estado del motor por nivel). `listo` es el
     * pre-check del cuadro; `servir` es el volcado. (^-^)
     */
    public interface ServidorCoral {
        boolean listo(int x, int z);

        boolean servir(ProtoChunk proto);
    }

    // ------------------------------------------------------------------ instrumento
    // Contadores PROPIOS de la pieza (clase plana, nunca un mixin: landmine 18). La fila unica sale por
    // `resumen()`, que el orquestador pega en el log del DONE sin tocar PastorContadores. (o_O)
    private static final AtomicLong INTENTOS = new AtomicLong();
    /** Futuros REMATADOS por nosotros (completeFuture ok), haya servido bien o no. (^_^) */
    private static final AtomicLong GANADAS = new AtomicLong();
    private static final AtomicLong SIN_PRODUCTO = new AtomicLong();
    private static final AtomicLong YA_PAGADO = new AtomicLong();
    private static final AtomicLong SIN_PADRE = new AtomicLong();
    private static final AtomicLong PADRE_TERMINADO = new AtomicLong();
    private static final AtomicLong PERDIDAS = new AtomicLong();
    private static final AtomicLong FALLOS = new AtomicLong();
    private static final AtomicLong ERRORES = new AtomicLong();

    // ------------------------------------------------------------------ estado
    /** Nivel real (null en el camino de test: entonces no hay radiografia posible). (o_-) */
    private final ServerLevel level;
    private final ServidorCoral servidor;

    /** Impl real: el coral se consulta y se sirve por el nivel (ServerLevel obligatorio). (o_o) */
    public PastorProducto(ServerLevel level) {
        this.level = level;
        this.servidor = level == null ? null : new ServidorReal(level);
    }

    /** COSTURA DE TEST: inyecta el coral falso; sin nivel no hay radiografia ni superficie. (^-^) */
    PastorProducto(ServidorCoral servidor) {
        this.level = null;
        this.servidor = servidor;
    }

    /** Bandera del pastor: OFF por defecto (el paseo y el cuerpo de vanilla quedan intactos). (mu_mu) */
    public static boolean encendido() {
        return Boolean.getBoolean(FLAG);
    }

    /**
     * NOISE A GPU COMPLETO: con esto encendido, un NOISE sin producto NO ejecuta el cuerpo de CPU
     * (el motor parquea y el tick del puente lo re-empuja). Sin esta bandera el producto compite
     * con el cuerpo de vanilla y paga la mitad. (o_O)
     */
    public static final String FLAG_ESTRICTO = "organellium.pastor.producto.estricto";

    public static boolean estricto() {
        return Boolean.getBoolean(FLAG_ESTRICTO);
    }

    /**
     * true si ESTE paso debe pagarse con el producto y ahora mismo no lo hay. Solo lee: no toca
     * el holder ni cuenta (el motor decide parquear). Excluye los casos que NO son del producto
     * (padre no listo o mundo ya terminado): esos los resuelve el motor por su via. (o_-)
     */
    public boolean faltaProducto(long clave, GenerationChunkHolder holder, ChunkStatus status) {
        if (!disponible() || !estricto() || holder == null || status != ChunkStatus.NOISE) {
            return false;
        }
        if (pagado(holder, status)) {
            return false;
        }
        ChunkAccess padre = holder.getChunkIfPresentUnchecked(status.getParent());
        if (!(padre instanceof ProtoChunk)) {
            return false;
        }
        return !this.servidor.listo(ChunkPos.getX(clave), ChunkPos.getZ(clave));
    }

    /** Encendido Y con un camino real al coral (sin nivel no hay nada que servir). (o_o) */
    public boolean disponible() {
        return encendido() && this.servidor != null;
    }

    // ------------------------------------------------------------------ el paso

    /**
     * Intenta PAGAR el status con el producto del coral.
     *
     * <p>Devuelve true SOLO si el status quedo pagado por nosotros (el motor NO debe ejecutar el
     * cuerpo de vanilla: el bump ya fue consumido y `applyStep` lanzaria ISE). Devuelve false en
     * todo lo demas, y en esos casos NO se toco nada (nunca bump a ciegas). (o_O)</p>
     */
    public boolean intentar(long clave, GenerationChunkHolder holder, ChunkStatus status) {
        if (!disponible() || holder == null || status == null) {
            return false; // flag apagado o motor sin contexto: cero efectos (mu_mu)
        }
        if (status != ChunkStatus.NOISE) {
            return false; // P5 es NOISE; SURFACE tiene su propia fase (o_-)
        }
        INTENTOS.incrementAndGet();
        // Espejo de ChunkMap L161: `clave >> 32` es Z y `(int) clave` es X. La forma CORRECTA de
        // preguntar por la celda del coral es ChunkPos.getX/getZ (landmine 21: la transposicion
        // hacia que productoListo preguntara por OTRA celda y el producto "no existia"). (x_x)
        final int x = ChunkPos.getX(clave);
        final int z = ChunkPos.getZ(clave);
        ProtoChunk proto = null;
        try {
            // 1) Ya pagado: que el motor lo vea por el camino normal (`hecho`/`adelantar`). (o_o)
            if (pagado(holder, status)) {
                YA_PAGADO.incrementAndGet();
                return false;
            }
            // 2) Padre presente y en generacion: LevelChunk/Imposter = mundo ya terminado. (o_-)
            ChunkStatus padre = status.getParent();
            ChunkAccess pc = holder.getChunkIfPresentUnchecked(padre);
            if (pc == null) {
                SIN_PADRE.incrementAndGet();
                return false; // el padre en vuelo re-impulsara al completarse (regla 5)
            }
            if (!(pc instanceof ProtoChunk pcProto)) {
                PADRE_TERMINADO.incrementAndGet();
                return false;
            }
            proto = pcProto;
            // 3) Producto RESIDENTE o se cede a vanilla. Nada de bump sin producto: la orfandad de W1
            //    era exactamente un bump quemado sin cuadro detras. (x_x)
            if (!this.servidor.listo(x, z)) {
                SIN_PRODUCTO.incrementAndGet();
                return false;
            }
            // === EL BUMP: CAS(padre -> status). Cualquier otro valor = perdedor: NOS SALIMOS,
            // el dueno del claim completara. Sin ISE: startedWork jamas puede ir DETRAS del padre
            // (pc != null arriba: padre completo => bump del padre ocurrido). === (o_O)
            if (holder.startedWork.compareAndExchange(padre, status) != padre) {
                PERDIDAS.incrementAndGet();
                return false;
            }
        } catch (Throwable antesDelBump) {
            // Nada se consumio: el motor sigue su camino por vanilla. (o_-)
            contarError(antesDelBump, x, z, "pre-bump");
            return false;
        }
        // DESDE AQUI EL FUTURO ES NUESTRO: completar es obligatorio. Nada de esta mitad puede
        // devolver false (el bump ya esta gastado: llamar al cuerpo de vanilla seria el ISE de
        // acquireStatusBump). (mu_mu)
        try {
            servirYCompletar(holder, status, proto, x, z);
        } catch (Throwable ultimoRecurso) {
            // Red final: `servirYCompletar` ya captura por llamada; si aun asi algo escapa, el
            // bump esta gastado y devolver false mataria la cadena, asi que se cuenta y se sale. (x_x)
            contarError(ultimoRecurso, x, z, "post-bump");
        }
        return true;
    }

    /**
     * Mitad POST-BUMP: volcar el producto, promover el status y rematar el futuro. Todo error se
     * captura y se cuenta; el futuro termina completo igual (ley anti-hueco). (x_x)
     */
    private void servirYCompletar(GenerationChunkHolder holder, ChunkStatus status,
                                  ProtoChunk proto, int x, int z) {
        boolean servido = false;
        try {
            servido = this.servidor.servir(proto);
        } catch (Throwable explosivo) {
            contarError(explosivo, x, z, "servir lanzo");
        }
        if (!servido) {
            if (FALLOS.incrementAndGet() <= AVISOS) {
                // Regla 17: el instrumento nombra la contienda (cuadro? decision? sync?). (o_O)
                LOGGER.warn("[pastor] producto NOISE ({},{}): servir=false POST-BUMP | {}",
                        x, z, radiografia(x, z));
            }
        } else if (this.level != null) {
            // La piel viene EN el volcado: se silencia la superficie de vanilla para que un
            // buildSurface rezagado no la pise con SUS alturas (el mixin cancela solo con esta
            // marca; sin ella el terreno coral se ve con piedra y cuevas en superficie). (o_O)
            try {
                OrganelliumCoralEnganche.silenciarSuperficie(this.level, proto);
            } catch (Throwable t) {
                contarError(t, x, z, "silenciarSuperficie");
            }
        }
        try {
            proto.setPersistedStatus(status); // espejo de ChunkStep.completeChunkGeneration (o_-)
        } catch (Throwable t) {
            contarError(t, x, z, "setPersistedStatus");
        }
        try {
            holder.completeFuture(status, proto); // espejo del handle del applyStep (AT L118)
            GANADAS.incrementAndGet();
        } catch (Throwable remate) {
            // ISE "already completed successfully": solo puede ser un fantasma que nos adelanto
            // un pelo - el futuro EXISTE completo, la cadena vive. Se cuenta y se sigue. (x_x)
            contarError(remate, x, z, "completeFuture");
        }
    }

    // ------------------------------------------------------------------ piezas

    /**
     * "El status esta pagado": su futuro existe y completo con exito. Se pregunta por el FUTURO
     * y no por getChunkIfPresentUnchecked (que devuelve null con exito de valor null). (mu_mu)
     */
    private static boolean pagado(GenerationChunkHolder holder, ChunkStatus status) {
        AtomicReferenceArray<CompletableFuture<ChunkResult<ChunkAccess>>> ranuras = holder.futures;
        if (ranuras == null) {
            return false;
        }
        CompletableFuture<ChunkResult<ChunkAccess>> f = ranuras.get(status.getIndex());
        if (f == null) {
            return false;
        }
        try {
            ChunkResult<ChunkAccess> ahora = f.getNow(null);
            return ahora != null && ahora.isSuccess();
        } catch (Throwable completadoExcepcional) {
            return false;
        }
    }

    /** Radiografia de la celda del coral si hay nivel; en test solo queda el nombre. (o_-) */
    private String radiografia(int x, int z) {
        if (this.level == null) {
            return "sin-nivel(test)";
        }
        try {
            return OrganelliumCoralEnganche.radiografiaCelda(this.level, x, z);
        } catch (Throwable t) {
            return "radiografia-fallo:" + t;
        }
    }

    /** Un error nunca sale de esta clase: se cuenta, se loguea acotado y el motor sigue. (x_x) */
    private void contarError(Throwable t, int x, int z, String donde) {
        if (ERRORES.incrementAndGet() <= AVISOS) {
            LOGGER.warn("[pastor] producto NOISE ({},{}) {} : {}", x, z, donde, t.toString());
            LOGGER.warn("producto-detalle", t);
        }
    }

    /** Fila UNICA con todas las claves, para pegar en el log del DONE (o_O). */
    public static String resumen() {
        return "producto intentos=" + INTENTOS.get()
                + " ganadas=" + GANADAS.get()
                + " sinProducto=" + SIN_PRODUCTO.get()
                + " yaPagado=" + YA_PAGADO.get()
                + " sinPadre=" + SIN_PADRE.get()
                + " padreTerminado=" + PADRE_TERMINADO.get()
                + " perdidas=" + PERDIDAS.get()
                + " fallos=" + FALLOS.get()
                + " errores=" + ERRORES.get();
    }

    /** Implementacion real: el coral por el nivel (la MISMA llamada del CoralFillMixin). (^o^) */
    private static final class ServidorReal implements ServidorCoral {

        private final ServerLevel level;

        ServidorReal(ServerLevel level) {
            this.level = level;
        }

        @Override
        public boolean listo(int x, int z) {
            return OrganelliumCoralEnganche.productoListo(this.level, x, z);
        }

        @Override
        public boolean servir(ProtoChunk proto) {
            return OrganelliumCoralEnganche.servir(proto, this.level.structureManager(),
                    this.level.getChunkSource().randomState());
        }
    }
}