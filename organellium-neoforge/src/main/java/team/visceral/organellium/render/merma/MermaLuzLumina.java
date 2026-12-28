// [DELTA] MERMA (2026-12-23) - Module: neoforge
//
// ENGANCHE CON LUMINA: los emisores del anillo que alimentan la luz lejana de MERMA se toman de
// la MISMA lista que usa el campo/el bloom de LUMINA (`SectionEmitters`: por seccion, pares de
// uint con `u0 = x | (y << 4) | (z << 8) | (nivel << 12)`, sello de seccion por slot del anillo).
// Solo se leen las secciones que LUMINA tiene AL DIA (`slotAlDia`) dentro del rectangulo de la
// foto; lo que queda fuera (fuera de su caja o sin barrer aun) lo sigue aportando el barrido de
// `MermaCercano`; `fusionar` quita duplicados por posicion. (o_-)
package team.visceral.organellium.render.merma;

import java.util.Arrays;
import java.util.HashSet;
import team.visceral.organellium.render.lighting.SectionEmitters;

public final class MermaLuzLumina {

    private static final boolean LUZ_LUMINA =
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getBoolean("organellium.merma.luzLumina", true);

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium");
    private static volatile int ultimoConteo;
    private static volatile int[] cache;
    private static boolean avisado;

    private MermaLuzLumina() {
    }

    /**
     * Refresca la copia de emisores de LUMINA dentro del rectangulo (hilo de render, cada pocos
     * frames): lee `SectionEmitters` y publica un array inmutable para que el trabajador de MERMA
     * lo lea sin tocar el staging de LUMINA. (o_-)
     */
    public static void refrescar(int minX, int minZ, int ladoX, int ladoZ) {
        if (!LUZ_LUMINA) {
            return;
        }
        int[] arr = recolectar(minX, minZ, ladoX, ladoZ);
        cache = arr;
        int n = arr == null ? 0 : arr.length / 4;
        if (n != ultimoConteo) {
            ultimoConteo = n;
        }
        if (n > 0 && !avisado) {
            avisado = true;
            LOGGER.info("[merma] lumina: {} emisores del anillo desde SectionEmitters", n);
        }
    }

    /**
     * Emisores de LUMINA que caen en una tesela (con 16 bloques de margen), ya en cuartetos
     * (x, z, y, nivel); null si no hay. (o_-)
     */
    static int[] paraTesela(int x0, int z0) {
        int[] arr = cache;
        if (arr == null || arr.length < 4) {
            return null;
        }
        int minX = x0 - 16;
        int minZ = z0 - 16;
        int maxX = x0 + Merma.LADO + 16;
        int maxZ = z0 + Merma.LADO + 16;
        int[] out = null;
        int n = 0;
        for (int k = 0; k + 3 < arr.length; k += 4) {
            int x = arr[k];
            int z = arr[k + 1];
            if (x < minX || x > maxX || z < minZ || z > maxZ) {
                continue;
            }
            if (out == null) {
                out = new int[32];
            } else if (n + 4 > out.length) {
                out = Arrays.copyOf(out, out.length * 2);
            }
            out[n++] = arr[k];
            out[n++] = arr[k + 1];
            out[n++] = arr[k + 2];
            out[n++] = arr[k + 3];
        }
        return out == null ? null : Arrays.copyOf(out, n); // (o_-)
    }

    /**
     * Decodifica un emisor empaquetado de `SectionEmitters` a cuarteto de MERMA
     * (x, z, y, nivel) en bloques de mundo; null si el nivel es 0. (o_-)
     */
    public static int[] decodificar(int sx, int sy, int sz, int u0) {
        int nivel = (u0 >>> 12) & 15;
        if (nivel <= 0) {
            return null;
        }
        int x = sx * 16 + (u0 & 15);
        int y = sy * 16 + ((u0 >>> 4) & 15);
        int z = sz * 16 + ((u0 >>> 8) & 15);
        return new int[]{x, z, y, nivel}; // (o_-)
    }

    /**
     * Emisores (x, z, y, nivel) de las secciones que LUMINA tiene al dia dentro del rectangulo
     * [minX, minX+ladoX) x [minZ, minZ+ladoZ); null si no hay ninguno. (o_-)
     */
    static int[] emisoresEn(int minX, int minZ, int ladoX, int ladoZ) {
        int[] r = recolectar(minX, minZ, ladoX, ladoZ);
        if (r != null) {
            ultimoConteo = r.length / 4;
        }
        return r;
    }

    private static int[] recolectar(int minX, int minZ, int ladoX, int ladoZ) {
        if (!LUZ_LUMINA) {
            return null;
        }
        try {
            int[] out = new int[64];
            int n = 0;
            int[] sec = new int[3];
            int maxX = minX + ladoX - 1;
            int maxZ = minZ + ladoZ - 1;
            int slots = SectionEmitters.SECTIONS;
            for (int slot = 0; slot < slots; slot++) {
                if (!SectionEmitters.seccionDeSlot(slot, sec)) {
                    continue;
                }
                int sx = sec[0];
                int sy = sec[1];
                int sz = sec[2];
                if (sx * 16 > maxX || sx * 16 + 15 < minX || sz * 16 > maxZ || sz * 16 + 15 < minZ) {
                    continue;
                }
                if (!SectionEmitters.slotAlDia(slot, sx, sy, sz)) {
                    continue;
                }
                int c = SectionEmitters.count(slot);
                if (c <= 0) {
                    continue;
                }
                if (c > SectionEmitters.MAX_PER_SECTION) {
                    c = SectionEmitters.MAX_PER_SECTION;
                }
                for (int e = 0; e < c; e++) {
                    int[] q = decodificar(sx, sy, sz, SectionEmitters.packed(slot, 1 + e * 2));
                    if (q == null) {
                        continue;
                    }
                    if (q[0] < minX || q[0] > maxX || q[1] < minZ || q[1] > maxZ) {
                        continue;
                    }
                    if (n + 4 > out.length) {
                        out = Arrays.copyOf(out, out.length * 2);
                    }
                    out[n++] = q[0];
                    out[n++] = q[1];
                    out[n++] = q[2];
                    out[n++] = q[3];
                }
            }
            if (n == 0) {
                return null;
            }
            return Arrays.copyOf(out, n); // (o_-)
        } catch (Throwable t) {
            return null;
        }
    }

    /** Cuantos emisores aporta LUMINA en la ultima recolecta (para la sonda). (o_-) */
    public static int ultimoConteo() {
        return ultimoConteo;
    }

    /**
     * Fusiona dos listas de cuartetos (x, z, y, nivel) sin repetir posicion: la primera (`a`,
     * LUMINA) manda en el nivel; los de la segunda que ya estaban no se anaden. null si vacio. (o_-)
     */
    static int[] fusionar(int[] a, int[] b) {
        if (a == null || a.length < 4) {
            return b == null || b.length < 4 ? null : b;
        }
        if (b == null || b.length < 4) {
            return a;
        }
        HashSet<Long> vistas = new HashSet<>();
        int[] tmp = new int[a.length + b.length];
        int n = 0;
        for (int[] src : new int[][]{a, b}) {
            for (int k = 0; k + 3 < src.length; k += 4) {
                long clave = (((long) src[k] & 0x1FFFFF) << 42)
                        | (((long) src[k + 1] & 0x1FFFFF) << 21)
                        | (src[k + 2] & 0x1FFFFF);
                if (!vistas.add(clave)) {
                    continue;
                }
                tmp[n++] = src[k];
                tmp[n++] = src[k + 1];
                tmp[n++] = src[k + 2];
                tmp[n++] = src[k + 3];
            }
        }
        return n == 0 ? null : Arrays.copyOf(tmp, n); // (o_-)
    }
}
