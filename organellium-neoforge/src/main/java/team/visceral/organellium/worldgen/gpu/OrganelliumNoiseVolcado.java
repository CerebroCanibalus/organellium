// [DELTA] Organellium (2026-10-28) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;

import team.visceral.organellium.worldgen.corazon.G0;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * [DELTA] G2-bis: EL VOLCADO POR SECCIONES DE NOISE.
 *
 * <p><b>EL PROBLEMA</b>: el campo de densidad de NOISE ya se calcula en la GPU (el coral/DFCL), y
 * lo que queda caro es COPIAR el resultado al {@code ProtoChunk}. El camino viejo de la casa
 * recorria la seccion bloque a bloque con {@code PalettedContainer.set} (4096 veces por seccion) y
 * despues pagaba {@code recalcBlockCounts} (otros 4096 {@code get} por seccion). Aqui la seccion se
 * escribe ENTERA: se empaqueta en el MISMO formato que el juego serializa ({@code long[]} de ids de
 * paleta) y se asigna de una vez, con las tres cuentas de vanilla ya calculadas. (o_O)</p>
 *
 * <p><b>DECISION CON EL CODIGO DELANTE</b> (no es una preferencia): el producto puede llegar de dos
 * formas y cada una tiene su camino barato. (^-^)</p>
 * <ul>
 *   <li><b>Ya paletizado</b> ({@code cuadro.secciones() != null}, el pipeline residente de
 *       {@code OrganelliumCoralGpu}): la GPU dejo las secciones en {@code long[]}. Aqui NO se
 *       recorre ni un bloque: se delega en el memcpy que ya existe
 *       ({@code OrganelliumCoralEscritura.volcarEmpaquetado}), que copia cada seccion a
 *       {@code SimpleBitStorage} y la asigna. Cero trabajo por bloque.
 *       Nota: con la bandera ON este camino se usa SIEMPRE, aunque
 *       {@code organellium.coral.volcar.empaquetado=false}; esa bandera es el kill-switch del camino
 *       POR DEFECTO, pero un producto paletizado no trae ids, asi que no hay otra forma de
 *       volcarlo. (o_O)</li>
 *   <li><b>Ids por bloque</b> ({@code cuadro.secciones() == null}, el camino {@code ensamblar} que
 *       se usa con {@code organellium.coral.gpu.residente=false}): hay un id por bloque y nadie los
 *       empaqueto. Aqui se empaqueta la seccion en la CPU (una pasada de 4096 ids, aritmetica de
 *       bits) y se instala ENTERA. Se evita el {@code set} por bloque y, sobre todo, el
 *       {@code recalcBlockCounts} de vanilla: las cuentas salen de la misma pasada. (o_O)</li>
 * </ul>
 *
 * <p><b>SEMANTICA</b>: es una COPIA, no una generacion. Con la bandera APAGADA esta clase devuelve
 * exactamente la llamada de siempre ({@link OrganelliumCoralEscritura#volcar}), asi que el camino
 * de produccion no cambia ni un byte. Con la bandera ENCENDIDA el resultado tiene que ser el mismo
 * bloque en la misma posicion, la misma seccion y las mismas cuentas: lo vigila
 * {@code VolcadoSeccionesTest} comparando los dos caminos sobre el mismo cuadro. (x_x)</p>
 *
 * <p><b>LO QUE NO HACE (declarado)</b>: no toca la luz, ni los vecinos, ni las alturas (igual que
 * el camino viejo: el volcado entra por la seccion, no por el mundo); y no cambia la paleta ni el
 * ancho en bits, que salen de {@link OrganelliumCoralEscritura#bitsDe(int)} porque al LEER vanilla
 * deduce la paleta del byte de bits. (mu_mu)</p>
 *
 * <p><b>COSTE DECLARADO (hay que medirlo, no suponerlo)</b>: el ancho en bits de la seccion sale de
 * la paleta ENTERA del cuadro ({@code bitsDe(paleta.tamano())}), igual que en el camino empaquetado
 * que ya esta en produccion. Con una paleta de 256 estados eso son 8 bits = 4 KB por seccion, mas
 * que los 4-6 bits a los que suele crecer el camino por bloque. Es el mismo trueque que ya paga el
 * residente; si la memoria aprieta, el arreglo es una paleta COMPACTA por seccion (no hecho aqui:
 * cambia el contrato del producto). (mu_mu)</p>
 *
 * <p><b>CONCURRENCIA</b>: {@code PalettedContainer} aborta si dos hilos lo tocan, y esta clase no
 * anade sincronizacion: escribe {@code contenedor.data} (una asignacion volatil) y las tres cuentas
 * de la seccion, exactamente igual que el camino empaquetado que ya esta en produccion. El contrato
 * es el de siempre: UN chunk lo vuelca UN hilo de worldgen; si eso deja de ser cierto, el problema
 * es de quien llama, no de aqui. (x_x)</p>
 */
public final class OrganelliumNoiseVolcado {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** [DELTA] Sonda: bloques que el volcado dejo escritos. */
    public static final AtomicLong BLOQUES = new AtomicLong();

    /** [DELTA] Sonda: secciones instaladas ENTERAS de una vez. */
    public static final AtomicLong SECCIONES = new AtomicLong();

    /** [DELTA] Sonda: secciones salteadas (aire sobre aire: mismo mundo, cero trabajo). */
    public static final AtomicLong SECCIONES_SALTADAS = new AtomicLong();

    /** [DELTA] Sonda: nanosegundos acumulados DENTRO del tramo de volcado (sin el log). */
    public static final AtomicLong NS = new AtomicLong();

    /** [DELTA] Sonda: chunks volcados por este camino. */
    public static final AtomicLong CHUNKS = new AtomicLong();

    /** [DELTA] Sonda: cuantas lineas de log se han emitido (para no inundar). */
    private static final AtomicInteger AVISOS = new AtomicInteger();

    /** [DELTA] Cuantas lineas de la sonda se emiten al principio (el arranque es lo que se mira). */
    private static final int AVISOS_INICIALES = 8;

    /** [DELTA] Cada cuantas lineas se emite una mas (el resto del pregen). */
    private static final int AVISOS_CADA = 256;

    private OrganelliumNoiseVolcado() {
    }

    /**
     * [DELTA] El interruptor del camino nuevo, LEIDO EN CADA LLAMADA.
     *
     * <p>POR QUE no un {@code static final}: la casa ya pago el precio de un flag horneado al cargar
     * la clase (landmine 18) - si otro codigo lo cambia antes del primer uso, el valor leido una vez
     * manda para siempre y el A/B corre dos veces la misma configuracion. El coste de preguntarlo
     * por chunk es un {@code getProperty} (decenas de ns) contra 98.304 bloques. (o_o)</p>
     */
    private static boolean activo() {
        return Boolean.parseBoolean(System.getProperty("organellium.noise.volcado", "false"));
    }

    /** [DELTA] La sonda nace con SU bandera, separada del interruptor (regla L5). (^-^) */
    private static boolean sonda() {
        return Boolean.parseBoolean(System.getProperty("organellium.noise.volcado.probe", "false"));
    }

    /**
     * [DELTA] EL VOLCADO de una celda a las secciones de UN chunk.
     *
     * @param cuadro el producto (paleta + ids por bloque, o las secciones ya empaquetadas)
     * @param chunk  el chunk destino (tiene que caer DENTRO del cuadro)
     * @return las posiciones con fluido, para que el llamador las marque en el post-proceso (o_o)
     */
    public static List<BlockPos> volcar(OrganelliumCoralEscritura.Cuadro cuadro,
                                        ChunkAccess chunk) {
        // [DELTA] (2026-10-30, G0) EL VOLCADO: la escritura del producto en las secciones del
        // chunk (los 98.304 bloques). Es el `aplicar` de la etapa NOISE y hasta ahora solo se
        // media en milisegundos ACUMULADOS (`MS_VOLCAR`), sin llamadas ni media por chunk. (o_-)
        long g0 = G0.t0();
        try {
            if (!activo()) {
                // [DELTA] OFF = el camino actual, la MISMA llamada (ni un byte de diferencia) (x_x)
                return OrganelliumCoralEscritura.volcar(cuadro, chunk);
            }
            boolean cuenta = sonda();
            Cuenta c = cuenta ? new Cuenta() : null;
            long t0 = System.nanoTime();
            List<BlockPos> fluidos = volcarSecciones(cuadro, chunk, c);
            long t1 = System.nanoTime();
            if (cuenta) {
                // [DELTA] La sonda mide FUERA de la ventana: el tiempo ya esta tomado en t1 (L5) (o_O)
                sonda(cuadro, chunk, fluidos, t1 - t0, c);
            }
            return fluidos;
        } finally {
            G0.marcar("volcar", g0);
        }
    }

    /** [DELTA] El reparto de caminos: producto paletizado -> memcpy; ids -> empaquetar e instalar. */
    private static List<BlockPos> volcarSecciones(OrganelliumCoralEscritura.Cuadro cuadro,
                                                  ChunkAccess chunk, Cuenta cuenta) {
        List<BlockPos> fluidos;
        if (cuadro.secciones() != null) {
            // [DELTA] Ya viene en el formato del juego: no hay ids que recorrer (una asignacion
            // por seccion). Es el candidato B del plan, probado por `SeccionEmpaquetadaTest` y por
            // la paridad del residente. (^o^)
            if (cuenta != null) {
                // [DELTA] Se cuenta ANTES de volcar: despues del volcado `hasOnlyAir` ya no dice lo
                // que se encontro el volcado (una seccion de aire recien instalada tambien lo es). (o_O)
                empaquetado(cuadro, chunk, cuenta);
            }
            fluidos = OrganelliumCoralEscritura.volcarEmpaquetado(cuadro, chunk);
        } else {
            fluidos = volcarDesdeIds(cuadro, chunk, cuenta);
        }
        if (cuenta != null) {
            BLOQUES.addAndGet(cuenta.bloques);
            SECCIONES.addAndGet(cuenta.secciones);
            SECCIONES_SALTADAS.addAndGet(cuenta.saltadas);
        }
        return fluidos;
    }

    /** [DELTA] La ruta de ids por bloque: se empaqueta cada seccion en la CPU y se instala entera. (mu_mu) */
    private static List<BlockPos> volcarDesdeIds(OrganelliumCoralEscritura.Cuadro cuadro,
                                                 ChunkAccess chunk, Cuenta cuenta) {
        int baseX = chunk.getPos().getMinBlockX();
        int baseZ = chunk.getPos().getMinBlockZ();
        if (baseX < cuadro.startX() || baseX + 15 >= cuadro.startX() + cuadro.blocksX()
                || baseZ < cuadro.startZ() || baseZ + 15 >= cuadro.startZ() + cuadro.blocksZ()) {
            throw new IllegalArgumentException("el chunk " + chunk.getPos() + " no cae dentro del "
                    + "cuadro de la celda [" + cuadro.startX() + ".."
                    + (cuadro.startX() + cuadro.blocksX() - 1) + "] x [" + cuadro.startZ() + ".."
                    + (cuadro.startZ() + cuadro.blocksZ() - 1) + "] (o_O)");
        }
        Tablas tablas = new Tablas(cuadro);
        int xBase = baseX - cuadro.startX();
        int zBase = baseZ - cuadro.startZ();
        List<BlockPos> fluidos = new ArrayList<>();
        int minSeccion = chunk.getMinSection();
        int maxSeccion = chunk.getMaxSection();
        // [DELTA] Mismo recorrido y MISMO ORDEN que el camino viejo: de abajo a arriba (mu_mu)
        for (int ySeccion = minSeccion * 16; ySeccion <= (maxSeccion - 1) * 16; ySeccion += 16) {
            if (ySeccion + 15 < cuadro.startY()
                    || ySeccion > cuadro.startY() + cuadro.blocksY() - 1) {
                continue;
            }
            LevelChunkSection seccion = chunk.getSection(chunk.getSectionIndex(ySeccion));
            int escritos = volcarSeccion(cuadro, tablas, seccion, xBase, ySeccion, zBase, fluidos,
                    cuenta);
            if (cuenta != null && escritos > 0) {
                cuenta.bloques += escritos;
            }
        }
        return fluidos;
    }

    /**
     * [DELTA] EL VOLCADO DE UNA SECCION (la unidad que se prueba).
     *
     * <p>Se construyen las tablas en la llamada: es la version comoda para las puertas y para un
     * chunk suelto. El camino caliente usa la variante que las recibe ya hechas. (^-^)</p>
     *
     * @return cuantos bloques quedaron escritos ({@code 0} =&gt; se salteo)
     */
    public static int volcarSeccion(OrganelliumCoralEscritura.Cuadro cuadro,
                                    LevelChunkSection seccion, int xBase, int ySeccion, int zBase,
                                    List<BlockPos> fluidos) {
        return volcarSeccion(cuadro, new Tablas(cuadro), seccion, xBase, ySeccion, zBase, fluidos,
                null);
    }

    /** [DELTA] El volcado de una seccion con las tablas de la paleta ya calculadas. */
    private static int volcarSeccion(OrganelliumCoralEscritura.Cuadro cuadro, Tablas tablas,
                                     LevelChunkSection seccion, int xBase, int ySeccion, int zBase,
                                     List<BlockPos> fluidos, Cuenta cuenta) {
        if (cuadro.ids() == null) {
            throw new IllegalStateException("el cuadro vino EMPAQUETADO: no hay ids que empaquetar "
                    + "(usa la ruta de secciones) (o_O)");
        }
        // [DELTA] SECCION A MEDIAS: el cuadro no la cubre entera, asi que instalar la seccion
        // ENTERA borraria los bloques de fuera del cuadro (el camino viejo los deja intactos).
        // Esa seccion se delega en el camino por bloque: misma semantica por construccion. (mu_mu)
        if (ySeccion < cuadro.startY()
                || ySeccion + 16 > cuadro.startY() + cuadro.blocksY()) {
            int escritos = OrganelliumCoralEscritura.enSeccion(cuadro, seccion, xBase, ySeccion,
                    zBase, fluidos);
            if (cuenta != null) {
                cuenta.delegadas++;
            }
            return escritos;
        }
        int longs = tablas.longsPorSeccion;
        int vpl = tablas.valoresPorLong;
        long[] raw = new long[longs];
        int primero = -1;
        boolean uniforme = true;
        boolean todoAire = true;
        int noAire = 0;
        int ticking = 0;
        int tickingFluido = 0;
        int conFluido = 0;
        int startX = cuadro.startX();
        int startY = cuadro.startY();
        int startZ = cuadro.startZ();
        byte[] ids = cuadro.ids();
        int blocksX = cuadro.blocksX();
        int blocksY = cuadro.blocksY();
        // [DELTA] UN SOLO RECORRIDO. El indice `i` ES el de vanilla: `(y << 8) | (z << 4) | x`,
        // asi que iterar `i` de 0 a 4095 produce ademas el orden del camino viejo (y, z, x) en la
        // lista de fluidos, sin reordenar nada. (^-^)
        for (int i = 0; i < 4096; i++) {
            int lx = xBase + (i & 15);
            int ly = ySeccion + (i >> 8) - startY;
            int lz = zBase + ((i >> 4) & 15);
            int id = ids[lx + blocksX * (ly + blocksY * lz)] & 0xFF;
            if (primero < 0) {
                primero = id;
            } else if (id != primero) {
                uniforme = false;
            }
            if (!tablas.aire[id]) {
                todoAire = false;
            }
            noAire += tablas.pesoNoAire[id];
            ticking += tablas.ticking[id] ? 1 : 0;
            tickingFluido += tablas.tickingFluido[id] ? 1 : 0;
            raw[i / vpl] |= (long) id << ((i % vpl) * tablas.bits);
            if (tablas.fluido[id]) {
                conFluido++;
                if (fluidos != null) {
                    fluidos.add(new BlockPos(startX + lx, ySeccion + (i >> 8), startZ + lz));
                }
            }
        }
        // [DELTA] AIRE SOBRE AIRE NO SE ESCRIBE: mismo mundo, cero trabajo. Es la misma regla que
        // el camino empaquetado (`uniforme == aire && hasOnlyAir`) y la del camino por bloque
        // (`SKIP_AIRE && soloAire`). (^o^)
        if (todoAire && seccion.hasOnlyAir()) {
            if (cuenta != null) {
                cuenta.saltadas++;
            }
            return 0;
        }
        int uni = uniforme ? primero : -1;
        OrganelliumCoralEscritura.Empaquetado emp = new OrganelliumCoralEscritura.Empaquetado(
                1, 1, 1, tablas.bits, uni >= 0 ? 0 : longs, new long[][]{uni >= 0 ? new long[0] : raw},
                new int[]{uni}, new int[]{noAire}, new int[]{ticking}, new int[]{tickingFluido},
                new int[]{conFluido});
        OrganelliumCoralEscritura.instalarEn(seccion.states, tablas.estados, emp, 0);
        // [DELTA] Las tres cuentas de vanilla, YA contadas en el recorrido: es el
        // `recalcBlockCounts` (4096 `get` por seccion) que deja de pagarse. (o_o)
        seccion.nonEmptyBlockCount = (short) noAire;
        seccion.tickingBlockCount = (short) ticking;
        seccion.tickingFluidCount = (short) tickingFluido;
        if (cuenta != null) {
            cuenta.secciones++;
        }
        return 4096;
    }

    /**
     * [DELTA] Las tablas de la paleta del cuadro: cuatro preguntas por ESTADO (no por bloque) que el
     * recorrido consulta por id. Se calculan UNA vez por cuadro y las comparten sus 16 chunks.
     *
     * <p>Las reglas son las de vanilla, copiadas de {@code LevelChunkSection.recalcBlockCounts}:
     * un bloque NO vacio suma a {@code nonEmptyBlockCount} y un estado con fluido SUMA OTRA VEZ
     * (el agua cuenta doble: es el comportamiento del juego, no un error de aqui). Y
     * {@code tickingBlockCount}/{@code tickingFluidCount} son los dos "tick aleatorio" separados.
     * (mu_mu)</p>
     */
    static final class Tablas {
        final List<BlockState> estados;
        final int bits;
        final int valoresPorLong;
        final int longsPorSeccion;
        final int[] pesoNoAire;
        final boolean[] ticking;
        final boolean[] tickingFluido;
        final boolean[] fluido;
        final boolean[] aire;

        Tablas(OrganelliumCoralEscritura.Cuadro cuadro) {
            this.estados = cuadro.paleta().estados();
            this.bits = OrganelliumCoralEscritura.bitsDe(this.estados.size());
            // [DELTA] con 0 bits (paleta de UN estado) no hay nada que empaquetar: 64 por long (o_O)
            this.valoresPorLong = this.bits == 0 ? 64 : 64 / this.bits;
            this.longsPorSeccion = (4096 + this.valoresPorLong - 1) / this.valoresPorLong;
            int n = this.estados.size();
            this.pesoNoAire = new int[n];
            this.ticking = new boolean[n];
            this.tickingFluido = new boolean[n];
            this.fluido = new boolean[n];
            this.aire = new boolean[n];
            for (int i = 0; i < n; i++) {
                BlockState e = this.estados.get(i);
                boolean vacio = e.isEmpty();
                boolean conFluido = !e.getFluidState().isEmpty();
                // [DELTA] vanilla suma por bloque y por fluido, por separado (el agua: 2) (o_O)
                this.pesoNoAire[i] = (vacio ? 0 : 1) + (conFluido ? 1 : 0);
                this.ticking[i] = e.isRandomlyTicking();
                this.tickingFluido[i] = conFluido && e.getFluidState().isRandomlyTicking();
                // [DELTA] la lista de fluidos del camino viejo exige NO aire ADEMAS de fluido (^-^)
                this.fluido[i] = !e.isAir() && conFluido;
                this.aire[i] = e.isAir();
            }
        }
    }

    /** [DELTA] Los contadores de un chunk, para la sonda (null = la sonda esta apagada). */
    private static final class Cuenta {
        long bloques;
        long secciones;
        long saltadas;
        long delegadas;
    }

    /** [DELTA] Contabilidad de la ruta empaquetada: lo que el producto cubre menos lo salteado. */
    private static void empaquetado(OrganelliumCoralEscritura.Cuadro cuadro, ChunkAccess chunk,
                                    Cuenta c) {
        OrganelliumCoralEscritura.Empaquetado e = cuadro.secciones();
        int cx = (chunk.getPos().getMinBlockX() - cuadro.startX()) / 16;
        int cz = (chunk.getPos().getMinBlockZ() - cuadro.startZ()) / 16;
        int aire = cuadro.paleta().buscar(Blocks.AIR.defaultBlockState());
        for (int sy = 0; sy < e.secY(); sy++) {
            int indices = chunk.getSectionIndex(cuadro.startY() + sy * 16);
            if (indices < 0 || indices >= chunk.getSectionsCount()) {
                continue;
            }
            int sec = e.seccion(cx, cz, sy);
            if (e.uniforme()[sec] == aire && chunk.getSection(indices).hasOnlyAir()) {
                c.saltadas++;
            } else {
                c.secciones++;
            }
        }
        c.bloques = 4096L * c.secciones;
    }

    /**
     * [DELTA] LA SONDA (`organellium.noise.volcado.probe`): bloques volcados y tiempo del tramo.
     *
     * <p>En la ruta por ids el numero sale del propio recorrido. En la ruta empaquetada no se
     * recorre ningun bloque, asi que se cuenta lo que el producto cubre descontando las secciones
     * salteadas: es un numero de diagnostico, no un dato de correccion. (x_x)</p>
     */
    private static void sonda(OrganelliumCoralEscritura.Cuadro cuadro, ChunkAccess chunk,
                              List<BlockPos> fluidos, long nanos, Cuenta c) {
        CHUNKS.incrementAndGet();
        NS.addAndGet(nanos);
        int aviso = AVISOS.incrementAndGet();
        if (aviso <= AVISOS_INICIALES || aviso % AVISOS_CADA == 0) {
            LOGGER.info("[volcado] chunk({},{}) via={} secciones={} delegadas={} saltadas={}"
                            + " bloques={} fluidos={} us={}",
                    chunk.getPos().x, chunk.getPos().z,
                    cuadro.secciones() != null ? "empaquetado" : "ids",
                    c.secciones, c.delegadas, c.saltadas, c.bloques, fluidos.size(),
                    nanos / 1_000L);
        }
    }
}