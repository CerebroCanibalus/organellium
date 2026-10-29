// [DELTA] (2026-10-28) - Module: neoforge
//
// STACK CANONICO GLOBAL: una sola bandera (-Dorganellium.stack=gpu|cpu|auto) enciende de golpe
// todos los sistemas YA PROBADOS, en el orden que fija docs/plans/stacks.md.
//
// POR QUE EXISTE (ley L18): las piezas se median sueltas y salian neutras porque aislada se mide
// el hueco que la pieza necesitaba para pagar. El valor esta en la COMBINACION. Esto convierte el
// protocolo ("el stack en AMBOS brazos") en algo que no se puede olvidar: una bandera y el A/B
// mide el sistema, no la pieza. (^o^)
//
// RESPETA LO EXPLICITO: solo escribe una propiedad si el usuario NO la paso. Asi se puede hacer
//   -Dorganellium.stack=gpu -Dorganellium.gpu.carvers=false
// para apagar UNA capa sin perder el resto. Lo que el usuario pisa se reporta como "respetada".
//
// SE APLICA EN EL CONSTRUCTOR DEL MOD, antes de que ninguna clase evalue
// `static final boolean X = Boolean.getBoolean(...)` (landmine 18: hay que escribir el valor
// VIGENTE, no el de un static ya inicializado). (mu_mu)
package team.visceral.organellium.worldgen;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class StackCanonico {

    public static final String FLAG = "organellium.stack";

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Stack");

    /**
     * Stack GPU (docs/plans/stacks.md, capas 1-5) + las tres piezas de la mision 28/10.
     * Orden = el del documento: de abajo arriba, cada capa se puede apagar sola.
     */
    private static final String[][] GPU = {
            // --- capa 1: coral (NOISE en GPU) ---
            {"organellium.coral.enabled", "true"},
            {"organellium.coral.reglas", "true"},
            {"organellium.coral.barba", "true"},
            // --- capa 3: superficie ---
            // [MEDIDO 28/10, NO ENTRA EN EL STACK] `gpu.surface` + `surface.compiledRules` sustituyen
            // el CPU fast path (`SurfaceFastSetter`, 0,249 ms/chunk) por el camino GPU (11,153 ms) y
            // ADEMAS hacen caducar al coral (NOISE salta a 161 ms/chunk = densidad en CPU). Medido:
            // stack CON surface GPU = 12,3 ch/s; stack SIN el = 75,4 ch/s. Es un 45x en un eslabon
            // SERIE (SURFACE esta entre NOISE y CARVERS), no "un poco peor": fuera hasta que el
            // camino GPU de superficie se mida fuera de la cadena o se arregle. (x_x)
            // --- capa 4: construccion de densidad / build ---
            {"organellium.gpu.build.opt.small", "true"},
            // --- mision #1: STRUCTURE_STARTS plano por delante ---
            // Ataca la ESPERA (74 % de la pared medida en promo_aisla_ring0), no el computo.
            {"organellium.fastss.enabled", "true"},
            // --- mision #2: carvers en GPU ---
            // [MEDIDO 28/10, gate 3 reps] FUERA DEL STACK HASTA EL ARBITRO. Con el stack puesto,
            // `CARVERS` = 9,898 ms/chunk contra 3,783 del camino CPU: `grafoEnLote` BLOQUEA al hilo
            // de worldgen (loteMedio 1,2) y el despacho se convierte en latencia DENTRO de la fase,
            // que esta en la cadena. Vuelve cuando exista lote amortizado (A2 de
            // docs/plans/arbitro-gpu.md). (x_x)
            // [DELTA] (2026-10-28) CARVERS EN GPU POR CELDA (decision de General; entra por decision,
            // no por gate: `CARVERS` -8,8 % y pared +26,8 % en la unica corrida con A inusualmente
            // rapida). LAS DOS PUERTAS VAN JUNTAS Y EN ESTE ORDEN:
            //   - `gpu.carvers` habilita `CarveGpu` (sin el, `CarveCelda` produce en CPU: medido
            //     `gpu=0 cpu=100` y pared +13 %).
            //   - `carvers.gpu.celda` hace que el mixin salga ANTES del camino por chunk, que es el
            //     que bloquea al hilo de worldgen (`loteMedio` 1,2 -> `CARVERS` 9,898 ms).
            // Encender solo la primera REACTIVA el camino malo. Juntas, solo corre el camino celda,
            // que bloquea en el hilo PRODUCTOR, no en la fase (L20). (x_x)
            {"organellium.gpu.carvers", "true"},
            {"organellium.carvers.gpu.celda", "true"},
            // [DELTA] (2026-10-28) ARBOLES A GPU (decision de General). Prediccion de posiciones exacta
            // (5.471/5.471, 0 faltantes) y despacho en dos tiempos: `encolar` en el HEAD de
            // `applyBiomeDecoration`, `recoger` al RETURN. La espera en fase cae de 4,13 a 0,67 ms
            // por lote y `FEATURES` queda NEUTRO (+0,8 %). La FORMA del arbol es la nuestra
            // (ArbolGenerador), no la de Mojang: criterio L11-L12. (^o^)
            {"organellium.arboles.gpu", "true"},
            // [DELTA] (2026-10-28) ESTRUCTURAS (decision de General). Las CINCO puertas van juntas:
            // sin cualquiera de ellas el candado suelto mata el worldgen (medido: crash al cargar el
            // mundo con `fillStartsForStructure` en vanilla). Rompe la barrera de piramide
            // (`SS->SR` 8.580 -> 12 ms, `PhaseWork` -24 %) aunque la pared queda neutra porque el
            // paralelismo baja de 1,50 a 1,12 (L2). (x_x)
            {"organellium.estructuras.gpu.refs", "true"},
            {"organellium.piramide.features.starts", "true"},
            {"organellium.estructuras.refs.sombra", "true"},
            {"organellium.piramide.ss8", "false"},
            {"organellium.estructuras.producto.plano", "true"},
            // [DELTA] (2026-10-29) MONSTER ROOM: arreglo de la anticorrelacion (ver
            // docs/analysis/monster-room-anticorrelacion.md). Pasa de **0 a 43 salas** en 1089 chunks
            // (1 cada 25) y ademas cuesta la MITAD (220 -> 107 ms) porque valida dos planos y el
            // perimetro en vez del volumen entero. Esto no es una apuesta de rendimiento: es un bug.
            {"organellium.features.monsterroom.anticorrelacion", "true"},
            // --- LO QUE **NO** ENTRA, y por que (para que nadie lo "pruebe" en tres semanas) ---
            // threading.pool=4          : NEUTRO medido (pared +0,6 %, PhaseWork -1,5 %) con la
            //                             barrera ya rota. El 2 del 26/10 sigue valiendo.
            // features.chunkmemo        : funciona SOLO. Junto a ribosome.placeloop TUMBA EL
            //                             ARRANQUE (medido: muere antes de armar el pregen). No entra
            //                             hasta entender la interaccion.
            // ribosome.placeloop        : idem. Individualmente arranca; en pareja no.
            // organellium.polisoma      : es CPU (el kernel de menas NO esta escrito) y cambia el
            //                             mundo (CBRNG). Su propio diseno predice neutral o peor.
            // organellium.arboles.copia : el hilo de copia tarda 2,87 ms en ARRANCAR y esa latencia
            //                             cae dentro de la ventana. El dos-tiempos inline es mejor.
            // --- luz G1 seeding: misma razon ---
            // Compite por el device y contribuye a que el coral caduque: con ella, `NOISE` =
            // 5,076 ms/chunk contra 0,243 del default. Vuelve con el arbitro (A1). (x_x)
            // {"organellium.gpu.luz.seeding", "true"},
            // --- mision #3: memo de altura en WorldGenRegion ---
            // Mata las 10.893.711 llamadas a getChunk de las features (OreFeature.getHeight).
            {"organellium.features.heightmemo", "true"},
            // --- CARVERS EN CPU (decision 28/10): la version optimizada de Marx ---
            // Resolutor por SECCIONES en vez de bloque a bloque (ADR-0024). Es camino CPU: no usa
            // el device y por eso va en LOS DOS stacks. El carver GPU queda pendiente a futuro
            // (con lote 1 no puede ganar a los 5,1 ms de CPU: ver docs/plans/arbitro-gpu.md §7).
            {"organellium.gpu.carvers.resolutor", "true"},
            // --- capa 5: cadencia (bomba) ---
            {"organellium.pastor.bomba", "true"},
    };

    /** Stack CPU: lo que no necesita device. Mismas capas salvo las que exigen OpenCL. (o_-) */
    private static final String[][] CPU = {
            // cadencia: la palanca mas grande que no necesita GPU
            {"organellium.pastor.bomba", "true"},
            // fill
            {"organellium.fill.cellbounds", "true"},
            {"organellium.fill.sharednoise", "true"},
            {"organellium.fill.indexedloops", "true"},
            // acuifero / alocaciones / beardifier / superficie / sampler
            {"organellium.aquifer.highair", "true"},
            {"organellium.allocs.reduce", "true"},
            {"organellium.beardifier.fast", "true"},
            {"organellium.surface.uniformBiome", "true"},
            {"organellium.surface.noAllocBiome", "true"},
            {"organellium.sampler.memo", "true"},
            // mision #1 y #3 (no necesitan device)
            {"organellium.fastss.enabled", "true"},
            {"organellium.features.heightmemo", "true"},
            // OJO: `carvers.resolutor` NO va aqui. Es camino GPU (Lenin) y en Marx (CPU) es
            // perjudicial por criterio del General (28/10). Solo en el stack GPU. (x_x)
    };

    /** Bandera cuyo valor NO es booleano y se deriva del hardware. (o_O) */
    private static final String HILOS_BOMBA = "organellium.pastor.bomba.hilos";

    private static volatile boolean aplicado = false;

    private StackCanonico() {
    }

    /**
     * Idempotente. Se llama desde el constructor del mod; llamarlo otra vez no hace nada.
     *
     * @return el modo efectivo ({@code off}, {@code gpu}, {@code cpu}) o {@code null} si el mod
     *         no lo aplico (bandera ausente o apagada)
     */
    public static synchronized String aplicar() {
        if (aplicado) {
            return ultimoModo;
        }
        aplicado = true;

        String pedido = System.getProperty(FLAG, "").trim().toLowerCase(Locale.ROOT);
        if (pedido.isEmpty() || pedido.equals("off") || pedido.equals("false") || pedido.equals("0")) {
            ultimoModo = null;
            return null;
        }

        boolean cpu = pedido.equals("cpu");
        if (!cpu && !pedido.equals("gpu") && !pedido.equals("auto") && !pedido.equals("true")) {
            LOGGER.warn("[stack] modo '{}' desconocido; se usa 'gpu'. Valores: gpu | cpu | auto | off",
                    pedido);
        }

        String[][] tabla = cpu ? CPU : GPU;
        String modo = cpu ? "cpu" : "gpu";

        List<String> aplicadas = new ArrayList<>();
        List<String> respetadas = new ArrayList<>();

        for (String[] kv : tabla) {
            if (poner(kv[0], kv[1])) {
                aplicadas.add(kv[0] + "=" + kv[1]);
            } else {
                respetadas.add(kv[0] + "=" + System.getProperty(kv[0]));
            }
        }

        // Derivadas del hardware (APC respeta -XX:ActiveProcessorCount).
        int nucleos = Math.max(1, Runtime.getRuntime().availableProcessors());
        if (poner(HILOS_BOMBA, Integer.toString(Math.max(1, nucleos - 1)))) {
            aplicadas.add(HILOS_BOMBA + "=" + Math.max(1, nucleos - 1));
        } else {
            respetadas.add(HILOS_BOMBA + "=" + System.getProperty(HILOS_BOMBA));
        }

        ultimoModo = modo;
        // L9/L18: el valor de cada bandera va en el log. Sin esto el brazo miente.
        LOGGER.info("[stack] modo={} aplicadas={} respetadas={} | aplicadas: {} | respetadas: {}",
                modo, aplicadas.size(), respetadas.size(),
                String.join(" ", aplicadas), respetadas.isEmpty() ? "-" : String.join(" ", respetadas));
        return modo;
    }

    /** Escribe la propiedad SOLO si el usuario no la paso. true = la puso el stack. (o_-) */
    private static boolean poner(String clave, String valor) {
        if (System.getProperty(clave) != null) {
            return false;
        }
        System.setProperty(clave, valor);
        return true;
    }

    private static volatile String ultimoModo;

    public static String modo() {
        return ultimoModo;
    }
}