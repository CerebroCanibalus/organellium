// [DELTA] (2026-10-28) LUZ/G1 - ORACULO del seeding de cielo: la MISMA semantica y el MISMO orden
// que el camino CPU de la casa, sin mixin y sin mundo.
//
// PARA QUE. El gate de paridad (`LuzSeedingGpuTest`) necesita el resultado CPU de referencia; sacarlo
// del mixin no se puede (necesita LightEngine, DataLayer, storage y un chunk vivo). Esta clase es la
// TRANSCRIPCION literal de `SkyLightSeedingMixin.propagateLightSources` (bloque de secciones,
// lineas 150-240) y de `SkyLightEngine.propagateLightSources` de vanilla (L309-346):
//   por seccion (techo -> fondo), por rz, por rx, y DESCENDENTE desde el techo de la seccion hasta
//   max(baseSeccion, src), escribiendo nibble 15 y marcando las celdas con `y == src || y < nMax`.
//
// EL CONTRATO DE PARIDAD VIVE AQUI. Si el mixin cambia, esta clase cambia en el mismo commit: es el
// unico sitio donde el orden de vanilla esta escrito dos veces (mixin y oraculo) y por eso la copia
// esta aislada, en una clase sin dependencias y con el mapeo de indices documentado. (o_-)
package team.visceral.organellium.worldgen.light;

/**
 * Seeding de cielo en CPU: puro (arrays entran, arrays salen), determinista y sin vanilla.
 * Se usa como oraculo del kernel y para poder razonar el reparto sin arrancar Minecraft. (^o^)
 */
public final class SeedingCpu {

    /** Celdas por seccion (16x16). (o_-) */
    public static final int CELDAS = 256;
    /** Bytes de un DataLayer (16*16*16 nibbles). (o_-) */
    public static final int BYTES_SECCION = 2048;
    /**
     * Bytes de BANDERAS por seccion: un byte por CELDA (16*16*16 = 4096), no por byte de nibble.
     * Confundir los dos tamanios es un desbordamiento silencioso de 2x, pagado una vez. (x_x)
     */
    public static final int BYTES_BANDERAS_SECCION = 4096;
    /** Flujo de alturas por chunk: [self][z-][z+][x-][x+]. (o_-) */
    public static final int FUENTES_POR_CHUNK = 5 * CELDAS;

    private SeedingCpu() {
    }

    /**
     * Resultado del oraculo: el DataLayer sembrado por seccion (nSecciones * 2048 B) y las
     * banderas de enqueue por celda, con el MISMO indexado que el kernel. (mu_mu)
     */
    public record Salida(byte[] dl, byte[] banderas, int nSecciones, int seccionAlta) {

        /** Nivel de luz de cielo de la celda (0..15). (o_-) */
        public int nivel(int s, int relY, int rz, int rx) {
            int bi = s * BYTES_SECCION + (relY << 7) + (rz << 3) + (rx >> 1);
            int b = dl[bi] & 0xFF;
            int shift = (rx & 1) << 2;
            return (b >> shift) & 15;
        }

        /**
         * Booleanos de enqueue: bit0 down (y == src), bit1 north (z-), bit2 south (z+),
         * bit3 west (x-), bit4 east (x+). (o_-)
         */
        public int bandera(int s, int relY, int rz, int rx) {
            return banderas[s * BYTES_BANDERAS_SECCION + (relY << 8) + (rz << 4) + rx] & 0xFF;
        }
    }

    /**
     * Siembra el rango [seccionBaja, seccionAlta) de un chunk.
     *
     * @param fuentes    5*256 alturas de superficie (self, z-, z+, x-, x+)
     * @param seccionBaja seccion Y mas baja que procesa el engine (incluida)
     * @param seccionAlta topSectionY del engine (exclusiva)
     * @param dlViejo    nibbles previos, nSecciones * 2048 B; puede ser todo ceros
     * @return DL sembrado (copia de dlViejo con los 15 aplicados) + banderas
     */
    public static Salida sembrar(int[] fuentes, int seccionBaja, int seccionAlta, byte[] dlViejo) {
        int nSec = seccionAlta - seccionBaja;
        if (nSec <= 0 || fuentes == null || fuentes.length < FUENTES_POR_CHUNK) {
            return null;
        }
        if (dlViejo == null || dlViejo.length != nSec * BYTES_SECCION) {
            return null;
        }
        byte[] dl = dlViejo.clone();
        byte[] banderas = new byte[nSec * BYTES_BANDERAS_SECCION];

        // [DELTA] Las 5 vistas del flujo de alturas, igual que los campos srcSelf/srcZm/... (o_-)
        int baseSelf = 0;
        int baseZm = CELDAS;
        int baseZp = 2 * CELDAS;
        int baseXm = 3 * CELDAS;
        int baseXp = 4 * CELDAS;

        for (int s = 0; s < nSec; s++) {
            int sectionY = seccionAlta - 1 - s;
            int yBase = sectionY * 16;
            int yTop = yBase + 15;
            boolean anyBelow = false;
            int secByte = s * BYTES_SECCION;
            int secByteBan = s * BYTES_BANDERAS_SECCION;
            int zmRow = 15 << 4; // fila 15 del chunk vecino z-1 (borde rz == 0) (mu_mu)

            for (int rz = 0; rz < 16; rz++) {
                int rowZ = rz << 4;
                for (int rx = 0; rx < 16; rx++) {
                    int src = fuentes[baseSelf + rowZ + rx];
                    if (src > yTop) {
                        continue;
                    }
                    int nZm = rz == 0 ? fuentes[baseZm + zmRow + rx] : fuentes[baseSelf + rowZ - 16 + rx];
                    int nZp = rz == 15 ? fuentes[baseZp + rx] : fuentes[baseSelf + rowZ + 16 + rx];
                    int nXm = rx == 0 ? fuentes[baseXm + rowZ + 15] : fuentes[baseSelf + rowZ + rx - 1];
                    int nXp = rx == 15 ? fuentes[baseXp + rowZ] : fuentes[baseSelf + rowZ + rx + 1];
                    int nMax = Math.max(Math.max(nZm, nZp), Math.max(nXm, nXp));

                    int cell = rowZ + rx;
                    int byteBase = cell >> 1;
                    int shift = (cell & 1) << 2;
                    int keepMask = ~(0xF << shift);
                    int fillValue = 15 << shift;

                    int yLow = Math.max(yBase, src);
                    for (int y = yTop; y >= yLow; y--) {
                        int relY = y - yBase;
                        // Equivalente byte a byte de DataLayer.set(rx, relY, rz, 15). (o_-)
                        int bi = secByte + byteBase + (relY << 7);
                        dl[bi] = (byte) ((dl[bi] & keepMask) | fillValue);

                        if (y == src || y < nMax) {
                            int fl = 0;
                            if (y == src) {
                                fl |= 1; // down
                            }
                            if (y < nZm) {
                                fl |= 2; // north (z-)
                            }
                            if (y < nZp) {
                                fl |= 4; // south (z+)
                            }
                            if (y < nXm) {
                                fl |= 8; // west (x-)
                            }
                            if (y < nXp) {
                                fl |= 16; // east (x+)
                            }
                            banderas[secByteBan + (relY << 8) + cell] = (byte) fl;
                        }
                    }
                    if (src < yBase) {
                        anyBelow = true;
                    }
                }
            }
            // Misma salida temprana que el mixin: si ninguna columna baja de la base de esta
            // seccion, ninguna seccion inferior escribe nada. (o_-)
            if (!anyBelow) {
                break;
            }
        }
        return new Salida(dl, banderas, nSec, seccionAlta);
    }
}