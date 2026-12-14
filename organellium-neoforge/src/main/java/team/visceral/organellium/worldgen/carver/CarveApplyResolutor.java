// [DELTA] (2026-10-28) ADR-0024 CARVERS: EL APLICADOR POR RESOLUTOR DE CELDAS.
//
// LA DEUDA QUE PAGA: `CarveApply.aplicar` recorria la lista ordenada de posiciones y llamaba a
// `chunk.setBlockState` BLOQUE A BLOQUE (~3,4 ms/chunk medidos). La GPU ya emite en paralelo; el
// tramo que se quedaba secuencial era este. Aqui el recorrido NO escribe el mundo: ofrece cada
// celda al `ResolutorCeldas` (una seccion en resolucion por seccion de chunk) y al final cada
// seccion se instala DE UNA PASADA (paleta + `long[]` + memcpy), que es el mismo camino que ya usa
// `OrganelliumNoiseVolcado` para NOISE. (o_O)
//
// QUE ES LO MISMO Y QUE NO (esto es lo que hay que leer antes de tocar nada):
//   - El ORDEN del recorrido y la MASCARA son los de siempre: la mascara se consulta y se marca en
//     el mismo sitio, con las mismas coordenadas locales. (^o^)
//   - El PREDICADO `replaceable` y el ACUIFERO siguen en la CPU y en el mismo orden: son funciones,
//     no escrituras, y su resultado no depende del chunk. (mu_mu)
//   - `ctx.topMaterial` (la regla de superficie) se evalua igual, con el chunk real; se comprobo en
//     el fuente de vanilla que su unica lectura del chunk es la heightmap WORLD_SURFACE_WG
//     (`SurfaceRules.Context` -> `HoleCondition`), que este camino NO toca durante el recorrido.
//     (x_x)
//   - LO QUE SI CAMBIA DE FORMA: `carveBlock` lee el bloque ACTUAL, y hay dos escrituras que se
//     pisan (la del carver y la del material superior en el bloque de ABAJO). Eso se reproduce con
//     un espejo por seccion (`BlockState[4096]` copiado al primer cambio), asi que el orden
//     secuencial se respeta sin escribir el chunk. (o_-)
//   - La PRIORIDAD dentro de una celda es "el ULTIMO gana" (`ofrecerUltimo`), NO "el primero": el
//     material superior se escribe DESPUES del bloque que lo dispara y tiene que pisarlo, y en
//     vanilla la arena del material superior ES reemplazable, asi que el carver puede pisarla. La
//     mascara, que si es "el primero gana", se sigue llevando a mano. Con `ofrecerPrimero` el mundo
//     saldria con arena donde vanilla deja aire. (o_O)
//
// LO QUE SE PAGA APARTE (declarado, no escondido): la seccion se instala entera, asi que hay que
// recorrer sus 4.096 celdas para empaquetarla; y las heightmaps se actualizan DESPUES de instalar,
// en el mismo orden en que el camino viejo las actualizaba. El coste hay que MEDIRLO (no se afirma
// nada aqui): la sonda `organellium.gpu.carvers.resolutor.probe` da celdas, secciones y us. (mu_mu)
//
// CONCURRENCIA: el contrato es el de siempre - UN chunk lo aplica UN hilo de worldgen. `Obra`, la
// paleta y el scratch son por llamada; lo unico compartido son los contadores (AtomicLong). (x_x)
package team.visceral.organellium.worldgen.carver;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.carver.CarverConfiguration;
import net.minecraft.world.level.levelgen.carver.CarvingContext;
import net.minecraft.world.level.material.FluidState;
import team.visceral.organellium.worldgen.celdas.ResolutorCeldas;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;

/**
 * El aplicador de CARVERS por resolutor de celdas: recorrido en orden sobre un espejo, escritura
 * por seccion. Sin GPU y sin kernels: es CPU, pero CPU que NO toca el chunk por bloque. (^o^)
 */
public final class CarveApplyResolutor {

    /** Interruptor del camino nuevo. OFF por defecto y LEIDO VIGENTE (landmine 18). (o_-) */
    public static final String FLAG = "organellium.gpu.carvers.resolutor";

    /** Sonda propia (regla L5): nace con su bandera, no con la del interruptor. (mu_mu) */
    public static final String FLAG_PROBE = "organellium.gpu.carvers.resolutor.probe";

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** Chunks que pasaron por este camino (dice si el resolutor corrio, con sonda o sin ella). (o_-) */
    public static final AtomicLong CHUNKS = new AtomicLong();

    /** Celdas que el resolutor resolvio (tocadas, no ofertas). Solo con la sonda. (o_-) */
    public static final AtomicLong CELDAS = new AtomicLong();

    /** Secciones instaladas de una pasada. Solo con la sonda. (o_-) */
    public static final AtomicLong SECCIONES = new AtomicLong();

    /** Nanosegundos del tramo completo (recorrido + instalacion). Solo con la sonda. (o_-) */
    public static final AtomicLong NS = new AtomicLong();

    private static final AtomicLong AVISOS = new AtomicLong();
    private static final long AVISOS_INICIALES = 8L;
    private static final long AVISOS_CADA = 256L;

    private static final int CELDAS_SECCION = 4096;

    /** Scratch por hilo (no por chunk): los mapas id de paleta -> id local se reusan. (mu_mu) */
    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private CarveApplyResolutor() {
    }

    /** true = camino nuevo. Se pregunta por CHUNK: un `static final` hornearia el flag. (o_O) */
    public static boolean activo() {
        return Boolean.parseBoolean(System.getProperty(FLAG, "false"));
    }

    private static boolean sonda() {
        return Boolean.parseBoolean(System.getProperty(FLAG_PROBE, "false"));
    }

    /**
     * Aplica las posiciones EN ORDEN con el resolutor y DEVUELVE lo mismo que el camino viejo
     * (`flag` de carveEllipsoid: si se tallo algo). (o_-)
     */
    public static boolean aplicar(long[] posiciones, CarverConfiguration cfg, CarvingContext ctx,
                                  ChunkAccess chunk, Function<BlockPos, Holder<Biome>> biomas,
                                  Aquifer acuifero, CarvingMask mascara) {
        boolean medir = sonda();
        long t0 = medir ? System.nanoTime() : 0L;
        CHUNKS.incrementAndGet(); // [DELTA] contador de CAMINO: con la sonda apagada tambien cuenta (o_-)
        Obra obra = new Obra(chunk);
        boolean flag = recorrer(obra, posiciones, cfg, ctx, biomas, acuifero, mascara);
        long celdas = obra.instalar();
        if (medir) {
            // [DELTA] la sonda se emite FUERA de la ventana: el tiempo ya esta tomado (L5) (o_O)
            sonda(chunk, System.nanoTime() - t0, celdas, obra.seccionesInstaladas);
        }
        return flag;
    }

    // ================================================================== recorrido (o_-)

    /**
     * El cuerpo de `WorldCarver.carveEllipsoid` + `carveBlock`, SIN las escrituras al chunk: cada
     * bloque que el camino viejo habria puesto se ofrece a la seccion en resolucion. (o_O)
     */
    private static boolean recorrer(Obra obra, long[] posiciones, CarverConfiguration cfg,
                                    CarvingContext ctx, Function<BlockPos, Holder<Biome>> biomas,
                                    Aquifer acuifero, CarvingMask mascara) {
        boolean flag = false;
        // [DELTA] `mutado` es PEGAJOSO por llamada, igual que el `MutableBoolean` de
        // `CarveApply.aplicarSecuencial` (vanilla lo reinicia por columna; el camino viejo no).
        // Copiar el camino viejo es el contrato de la puerta de paridad, no "arreglarlo" de paso.
        // (x_x)
        boolean mutado = false;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos abajo = new BlockPos.MutableBlockPos();
        int orden = 0;
        for (long empaquetada : posiciones) {
            int x = BlockPos.getX(empaquetada);
            int y = BlockPos.getY(empaquetada);
            int z = BlockPos.getZ(empaquetada);
            int lx = x & 15;
            int lz = z & 15;
            orden++;
            if (mascara.get(lx, y, lz)) {
                continue; // ya tallado por otro carver/elipsoide: vanilla lo salta igual (mu_mu)
            }
            mascara.set(lx, y, lz);
            if (y < obra.minY || y >= obra.maxY) {
                continue; // fuera del chunk: aqui no hay seccion donde ofrecer la celda (o_-)
            }
            BlockState estado = obra.estado(x, y, z);
            if (estado.is(Blocks.GRASS_BLOCK) || estado.is(Blocks.MYCELIUM)) {
                mutado = true;
            }
            if (!estado.is(cfg.replaceable)) {
                continue;
            }
            pos.set(x, y, z);
            BlockState nuevo = CarveApply.getCarveState(cfg, ctx, pos, acuifero);
            if (nuevo == null) {
                continue;
            }
            obra.escribir(x, y, z, nuevo, orden);
            if (acuifero.shouldScheduleFluidUpdate() && !nuevo.getFluidState().isEmpty()) {
                obra.marcar(x, y, z);
            }
            if (mutado) {
                abajo.setWithOffset(pos, Direction.DOWN);
                if (obra.estado(x, y - 1, z).is(Blocks.DIRT)) {
                    Optional<BlockState> superior = ctx.topMaterial(biomas, obra.chunk, abajo,
                            !nuevo.getFluidState().isEmpty());
                    if (superior.isPresent()) {
                        BlockState bs = superior.get();
                        obra.escribir(x, y - 1, z, bs, orden);
                        if (!bs.getFluidState().isEmpty()) {
                            obra.marcar(x, y - 1, z);
                        }
                    }
                }
            }
            flag = true;
        }
        return flag;
    }

    // ================================================================== obra (estado por llamada) (x_x)

    /** El estado de UNA llamada: espejos, resolutores, cambios en orden y marcas en orden. (o_-) */
    private static final class Obra {
        final ChunkAccess chunk;
        final int minY;
        final int maxY;
        final Nodo[] nodos;
        int seccionesInstaladas;

        /**
         * [DELTA] La PALETA de la llamada (estado -> id corto). NO se usa el registro global de
         * estados porque en NeoForge lo llena FML al congelar los registros: en un JUnit esta VACIO
         * y `getId` devuelve -1 para todo (medido: `Index -1 out of bounds`). Una paleta por chunk
         * es ademas mas barata que hashear: busqueda lineal sobre menos de 32 estados. (x_x)
         */
        final Paleta paleta = new Paleta();

        /** Cambios (posicion, id de estado) EN ORDEN de escritura: alimentan las heightmaps. (mu_mu) */
        private long[] cambioPos = new long[256];
        private int[] cambioId = new int[256];
        private int nCambios;

        /** Marcas de post-proceso EN ORDEN (vanilla usa una lista, no un booleano). (o_-) */
        private long[] marca = new long[64];
        private int nMarcas;

        Obra(ChunkAccess chunk) {
            this.chunk = chunk;
            this.minY = chunk.getMinBuildHeight();
            this.maxY = chunk.getMaxBuildHeight();
            this.nodos = new Nodo[chunk.getSectionsCount()];
        }

        /** Estado VIGENTE de una celda: el espejo si la seccion ya se materializo. (o_O) */
        BlockState estado(int x, int y, int z) {
            if (y < this.minY || y >= this.maxY) {
                return Blocks.VOID_AIR.defaultBlockState(); // mismo valor que vanilla fuera de rango (o_-)
            }
            int indice = this.chunk.getSectionIndex(y);
            Nodo n = this.nodos[indice];
            if (n != null && n.espejo != null) {
                return n.espejo[celda(x, y, z)];
            }
            return this.chunk.getSection(indice).getBlockState(x & 15, y & 15, z & 15);
        }

        /** Escritura logica: espejo + oferta al resolutor + apunte para las heightmaps. (^o^) */
        void escribir(int x, int y, int z, BlockState estado, int orden) {
            int indice = this.chunk.getSectionIndex(y);
            Nodo n = this.nodos[indice];
            if (n == null) {
                n = new Nodo(indice);
                this.nodos[indice] = n;
            }
            int c = celda(x, y, z);
            n.materializar(this.chunk);
            n.espejo[c] = estado;
            int id = this.paleta.id(estado);
            n.resolutor().ofrecerUltimo(c, orden, id);
            this.apuntarCambio(BlockPos.asLong(x, y, z), id);
        }

        void marcar(int x, int y, int z) {
            if (this.nMarcas == this.marca.length) {
                this.marca = java.util.Arrays.copyOf(this.marca, this.nMarcas * 2);
            }
            this.marca[this.nMarcas++] = BlockPos.asLong(x, y, z);
        }

        private void apuntarCambio(long pos, int id) {
            if (this.nCambios == this.cambioPos.length) {
                this.cambioPos = java.util.Arrays.copyOf(this.cambioPos, this.nCambios * 2);
                this.cambioId = java.util.Arrays.copyOf(this.cambioId, this.nCambios * 2);
            }
            this.cambioPos[this.nCambios] = pos;
            this.cambioId[this.nCambios] = id;
            this.nCambios++;
        }

        /**
         * Resuelve e instala las secciones tocadas, en ORDEN de indice de seccion (determinista), y
         * despues ajusta heightmaps y marcas EN ORDEN de escritura. Devuelve las celdas tocadas.
         * (o_O)
         */
        long instalar() {
            long celdas = 0L;
            for (Nodo n : this.nodos) {
                if (n == null || n.espejo == null) {
                    continue;
                }
                ResolutorCeldas.Resuelta r = n.resolutor.resolver();
                if (r.celdasTocadas() == 0) {
                    continue;
                }
                instalarSeccion(this.chunk, n, r, this.paleta);
                this.seccionesInstaladas++;
                celdas += r.celdasTocadas();
            }
            if (this.seccionesInstaladas > 0) {
                // [DELTA] el chunk cambio aunque no haya pasado por setBlockState: sin esto se
                // puede descartar al guardar (es el bug silencioso del volcado empaquetado). (o_-)
                this.chunk.setUnsaved(true);
            }
            alturas(this.chunk, this.cambioPos, this.cambioId, this.nCambios, this.paleta);
            for (int i = 0; i < this.nMarcas; i++) {
                long p = this.marca[i];
                this.chunk.markPosForPostprocessing(
                        new BlockPos(BlockPos.getX(p), BlockPos.getY(p), BlockPos.getZ(p)));
            }
            return celdas;
        }
    }

    /** Una seccion del chunk en resolucion: espejo (lazy) + buffer del resolutor (lazy). (mu_mu) */
    private static final class Nodo {
        final int indice;
        BlockState[] espejo;
        ResolutorCeldas.Seccion resolutor;

        Nodo(int indice) {
            this.indice = indice;
        }

        /** Copia la seccion al espejo la PRIMERA vez: despues las lecturas ya ven lo escrito. (o_-) */
        void materializar(ChunkAccess chunk) {
            if (this.espejo != null) {
                return;
            }
            LevelChunkSection seccion = chunk.getSection(this.indice);
            BlockState[] copia = new BlockState[CELDAS_SECCION];
            for (int c = 0; c < CELDAS_SECCION; c++) {
                copia[c] = seccion.getBlockState(c & 15, (c >> 8) & 15, (c >> 4) & 15);
            }
            this.espejo = copia;
        }

        ResolutorCeldas.Seccion resolutor() {
            if (this.resolutor == null) {
                this.resolutor = new ResolutorCeldas.Seccion(CELDAS_SECCION);
            }
            return this.resolutor;
        }
    }

    /** La paleta de una llamada: `BlockState` (identidad canonica) -> id corto. (o_-) */
    private static final class Paleta {
        private BlockState[] estados = new BlockState[16];
        private int n;

        int id(BlockState estado) {
            for (int i = 0; i < this.n; i++) {
                if (this.estados[i] == estado) {
                    return i;
                }
            }
            if (this.n == this.estados.length) {
                this.estados = java.util.Arrays.copyOf(this.estados, this.n * 2);
            }
            this.estados[this.n] = estado;
            return this.n++;
        }

        BlockState estado(int id) {
            return this.estados[id];
        }

        int tamano() {
            return this.n;
        }
    }

    // ================================================================== instalacion de la seccion (o_o)

    /**
     * Instala UNA seccion de una pasada: paleta (los estados del resolutor + los intactos), indices
     * empaquetados en `SimpleBitStorage` y las tres cuentas movidas por DELTA (la misma aritmetica
     * que `LevelChunkSection.setBlockState`, que es la del camino viejo). (^o^)
     */
    private static void instalarSeccion(ChunkAccess chunk, Nodo n, ResolutorCeldas.Resuelta r,
                                        Paleta estadosChunk) {
        LevelChunkSection seccion = chunk.getSection(n.indice);
        PalettedContainer<BlockState> contenedor = seccion.states;
        int[] mids = r.paleta();
        short[] indices = r.indices();

        Scratch scratch = SCRATCH.get();
        int generacion = scratch.generacion();

        List<BlockState> paleta = new ArrayList<>(mids.length + 8);
        int[] ids = new int[CELDAS_SECCION];
        int noAire = seccion.nonEmptyBlockCount;
        int ticking = seccion.tickingBlockCount;
        int tickingFluido = seccion.tickingFluidCount;

        for (int c = 0; c < CELDAS_SECCION; c++) {
            int lx = c & 15;
            int ly = (c >> 8) & 15;
            int lz = (c >> 4) & 15;
            short local = indices[c];
            int mid;
            BlockState nuevo;
            if (local >= 0) {
                mid = mids[local];
                nuevo = estadosChunk.estado(mid);
                // [DELTA] cuentas por delta, solo en las celdas que el resolutor toco: el estado
                // VIEJO se lee del contenedor, que sigue intacto hasta que se asigna al final. (o_-)
                BlockState viejo = seccion.getBlockState(lx, ly, lz);
                FluidState fluidoViejo = viejo.getFluidState();
                FluidState fluidoNuevo = nuevo.getFluidState();
                if (!viejo.isEmpty()) {
                    noAire--;
                    if (viejo.isRandomlyTicking()) {
                        ticking--;
                    }
                }
                if (!fluidoViejo.isEmpty()) {
                    tickingFluido--;
                }
                if (!nuevo.isEmpty()) {
                    noAire++;
                    if (nuevo.isRandomlyTicking()) {
                        ticking++;
                    }
                }
                if (!fluidoNuevo.isEmpty()) {
                    tickingFluido++;
                }
            } else {
                nuevo = seccion.getBlockState(lx, ly, lz);
                mid = estadosChunk.id(nuevo);
            }
            scratch.preparar(mid + 1); // la paleta crece con los estados INTACTOS de la seccion (o_-)
            if (scratch.sello[mid] != generacion) {
                scratch.sello[mid] = generacion;
                scratch.local[mid] = paleta.size();
                paleta.add(nuevo);
            }
            ids[c] = scratch.local[mid];
        }

        int estados = paleta.size();
        int bits = OrganelliumCoralEscritura.bitsDe(estados);
        int uniforme = bits == 0 ? 0 : -1;
        int valoresPorLong = bits == 0 ? 64 : 64 / bits;
        int longsPorSeccion = bits == 0 ? 0 : (CELDAS_SECCION + valoresPorLong - 1) / valoresPorLong;
        long[] raw = new long[longsPorSeccion];
        if (bits != 0) {
            for (int c = 0; c < CELDAS_SECCION; c++) {
                raw[c / valoresPorLong] |= (long) ids[c] << ((c % valoresPorLong) * bits);
            }
        }
        OrganelliumCoralEscritura.Empaquetado emp = new OrganelliumCoralEscritura.Empaquetado(
                1, 1, 1, bits, longsPorSeccion, new long[][]{raw}, new int[]{uniforme}, new int[]{noAire},
                new int[]{ticking}, new int[]{tickingFluido}, new int[]{0});
        OrganelliumCoralEscritura.instalarEn(contenedor, paleta, emp, 0);
        // [DELTA] las tres cuentas: las de vanilla movidas por delta, no un recalculo de 4096 (o_-)
        seccion.nonEmptyBlockCount = (short) noAire;
        seccion.tickingBlockCount = (short) ticking;
        seccion.tickingFluidCount = (short) tickingFluido;
    }

    // ================================================================== heightmaps (^o^)

    /**
     * Las heightmaps que `ProtoChunk.setBlockState` mantiene, REPLAYADAS en el mismo orden: es lo que
     * ve `Heightmap.update` (que ignora los cambios por debajo de la cima y re-escala hacia abajo
     * cuando se quita la cima, asi que el orden importa). (x_x)
     */
    private static void alturas(ChunkAccess chunk, long[] posiciones, int[] ids, int n,
                                Paleta paleta) {
        if (n == 0) {
            return;
        }
        EnumSet<Heightmap.Types> tipos = chunk.getPersistedStatus().heightmapsAfter();
        EnumSet<Heightmap.Types> faltan = EnumSet.noneOf(Heightmap.Types.class);
        for (Heightmap.Types tipo : tipos) {
            if (!chunk.hasPrimedHeightmap(tipo)) {
                faltan.add(tipo); // vanilla las crea (primidas) en la PRIMERA escritura (o_-)
            }
        }
        if (!faltan.isEmpty()) {
            Heightmap.primeHeightmaps(chunk, faltan);
        }
        List<Heightmap> mapa = new ArrayList<>(tipos.size());
        for (Heightmap.Types tipo : tipos) {
            mapa.add(chunk.getOrCreateHeightmapUnprimed(tipo));
        }
        for (int i = 0; i < n; i++) {
            long p = posiciones[i];
            int x = BlockPos.getX(p) & 15;
            int y = BlockPos.getY(p);
            int z = BlockPos.getZ(p) & 15;
            BlockState estado = paleta.estado(ids[i]);
            for (int h = 0; h < mapa.size(); h++) {
                mapa.get(h).update(x, y, z, estado);
            }
        }
    }

    // ================================================================== utilidades (mu_mu)

    /** Indice de celda de vanilla (`(y << 8) | (z << 4) | x`), el del `SimpleBitStorage`. (o_-) */
    private static int celda(int x, int y, int z) {
        return ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
    }

    /** Mapas id de la paleta -> id local por seccion, con sello (sin borrar el array). (mu_mu) */
    private static final class Scratch {
        int[] sello = new int[0];
        int[] local = new int[0];
        private int generacion;

        void preparar(int tam) {
            if (this.sello.length < tam) {
                // [DELTA] se COPIA: crecer a mitad de seccion no puede perder los sellos de la
                // generacion vigente (si se perdieran, la paleta local se llenaria de duplicados
                // y podria pasarse del tope de la paleta lineal). (x_x)
                int nuevo = Math.max(tam, 16);
                this.sello = java.util.Arrays.copyOf(this.sello, nuevo);
                this.local = java.util.Arrays.copyOf(this.local, nuevo);
            }
        }

        int generacion() {
            if (++this.generacion == 0) {
                // vuelta de signo: el sello 0 dejaria de significar "sin usar" (x_x)
                java.util.Arrays.fill(this.sello, 0);
                this.generacion = 1;
            }
            return this.generacion;
        }
    }

    /** Sonda del tramo (`organellium.gpu.carvers.resolutor.probe`). Nunca dentro de la ventana. (o_O) */
    private static void sonda(ChunkAccess chunk, long nanos, long celdas, int secciones) {
        CELDAS.addAndGet(celdas);
        SECCIONES.addAndGet(secciones);
        NS.addAndGet(nanos);
        long aviso = AVISOS.incrementAndGet();
        if (aviso <= AVISOS_INICIALES || aviso % AVISOS_CADA == 0L) {
            long chunks = CHUNKS.get();
            long media = chunks == 0L ? 0L : NS.get() / chunks / 1_000L;
            LOGGER.info("[carversResolutor] chunk({},{}) celdas={} secciones={} us={} medioUs={}",
                    chunk.getPos().x, chunk.getPos().z, celdas, secciones, nanos / 1_000L, media);
        }
    }
}