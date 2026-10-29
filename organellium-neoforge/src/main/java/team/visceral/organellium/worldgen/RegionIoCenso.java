// [DELTA] (2026-10-28) - Module: neoforge
//
// S2 / arboles: CENSO DE I/O DEL WorldGenRegion. Cuenta, no opina.
//
// POR QUE: medido con `FeaturesCenso` (run F0bis_hijos), un ARBOL cuesta **722 us** por colocacion
// (1327 ms = 38 % de FEATURES, 1838 colocaciones), mientras una vena de mineral cuesta 14,8 us. Un
// roble escribe ~40 bloques: 722 us es patologico y hay que saber SI es lectura, escritura o
// reintento fallido antes de tocar nada.
//
// LA TRAMPA DE ADIVINAR YA LA PAGAMOS: `ribosome.regionio` (H3) existe como bandera desde hace
// semanas y **no tiene consumidor** (auditado 28/10). Se creia "acceso directo a seccion" y no hace
// nada. Por eso aqui se instrumenta PRIMERO. Si el coste viene de reintentos fallidos de
// `PlacedFeature`, una memo de lecturas no arregla NADA y se habria escrito en balde. (x_x)
//
// El `n` de exitos/fallos lo da gratis `ConfiguredFeature.place`, que devuelve boolean: si hay 1838
// colocaciones y pocos arboles plantados, el coste esta en el REINTENTO, no en la escritura.
//
// Kill switch: -Dorganellium.features.iocenso=true (default OFF => el mixin ni se aplica). (o_-)
package team.visceral.organellium.worldgen;

import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;

public final class RegionIoCenso {

    public static final boolean ON = Boolean.getBoolean("organellium.features.iocenso");

    private static final LongAdder LEIDOS = new LongAdder();
    private static final LongAdder ESCRITOS = new LongAdder();
    private static final LongAdder CHUNKS = new LongAdder();

    private RegionIoCenso() {
    }

    public static void leido() {
        LEIDOS.increment();
    }

    /** Lecturas acumuladas (para atribuir I/O a una feature concreta por diferencia). (o_-) */
    public static long leidos() {
        return LEIDOS.sum();
    }

    /** Escrituras acumuladas. (o_-) */
    public static long escritos() {
        return ESCRITOS.sum();
    }

    /** Resoluciones de chunk acumuladas. (o_-) */
    public static long chunks() {
        return CHUNKS.sum();
    }

    public static void escrito() {
        ESCRITOS.increment();
    }

    /** Cada `getChunk` de la region: si esto explota, el coste es RESOLUCION, no almacenamiento. (o_-) */
    public static void chunk() {
        CHUNKS.increment();
    }

    public static String resumen() {
        long l = LEIDOS.sum();
        long e = ESCRITOS.sum();
        long c = CHUNKS.sum();
        return String.format(Locale.ROOT,
                "getBlockState=%d setBlock=%d getChunk=%d (chunks por lectura=%.2f)",
                l, e, c, l == 0L ? 0.0 : (double) c / l);
    }
}