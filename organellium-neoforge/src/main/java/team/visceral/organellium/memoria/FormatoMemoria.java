// [DELTA] MEMORIA (2026-12-10) - LEER BYTES EN SU UNIDAD, SIN PERDER EL ORDEN DE MAGNITUD.
//
// Es la unica aritmetica no trivial del medidor y por eso vive aparte y con puerta: un "128.0M" que
// en realidad son 134.217.728 bytes se puede fijar con un numero conocido. Las funciones son puras:
// no leen relojes ni sumideros. (o_-)
//
// ASCII puro.
package team.visceral.organellium.memoria;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * [DELTA] MEMORIA (2026-12-10) Formato y agrupacion de las lecturas. (o_-)
 */
public final class FormatoMemoria {

    private static final String[] UNIDAD = {"B", "K", "M", "G", "T", "P"};

    private FormatoMemoria() {
    }

    /**
     * Bytes legibles en base 1024 con una decimal: `1536` -> `1.5K`. Un negativo es "no disponible"
     * y se escribe `?` (nunca `0`, que seria una mentira). (o_-)
     */
    public static String bytes(long b) {
        if (b < 0) {
            return "?";
        }
        if (b < 1024) {
            return b + "B";
        }
        double v = b;
        int u = 0;
        while (v >= 1024 && u < UNIDAD.length - 1) {
            v /= 1024;
            u++;
        }
        return String.format(Locale.ROOT, "%.1f%s", v, UNIDAD[u]);
    }

    /**
     * Suma por DOMINIO y devuelve `lumina=786.0M lod=80.0M`, de mayor a menor.
     *
     * <p>El orden es el contrato: la primera palabra es siempre el que mas traga, que es la
     * pregunta. Descartar las lecturas no disponibles es parte del contrato (mejor hueco que cero).
     * (o_-)</p>
     */
    public static String resumenPorDominio(List<Entrada> es) {
        Map<Dominio, Long> suma = new EnumMap<>(Dominio.class);
        for (Entrada e : es) {
            if (e.actual() >= 0) {
                suma.merge(e.dominio(), e.actual(), Long::sum);
            }
        }
        StringBuilder sb = new StringBuilder(96);
        suma.entrySet().stream()
                .filter(x -> x.getValue() > 0)
                .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                .forEach(x -> {
                    if (sb.length() > 0) {
                        sb.append(' ');
                    }
                    sb.append(x.getKey().name().toLowerCase(Locale.ROOT)).append('=')
                            .append(bytes(x.getValue()));
                });
        return sb.toString();
    }

    /** Una entrada del informe de detalle. (o_-) */
    public static String entrada(Entrada e) {
        return "sumidero " + e.nombre() + " " + e.tipo().etiqueta() + "/"
                + e.dominio().name().toLowerCase(Locale.ROOT)
                + " actual=" + bytes(e.actual()) + " pico=" + bytes(e.pico());
    }
}
