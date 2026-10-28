// [DELTA] Campana "Lenin hoy" (2026-10-28) - Module: neoforge
//
// E2 - GATE DE PARIDAD EXACTA. Tres conjuntos de datos, dos comparaciones:
//
//   vanilla  `StructurePlacement.isStructureChunk(state, cx, cz)`  <- el juez
//   cpu      `EstructurasLcg` (oraculo propio)
//   gpu      kernel OpenCL
//
//   difsCpuVan = cpu != vanilla   -> si falla, el ALGORITMO esta mal (aritmetica entera)
//   difsGpuCpu = gpu != cpu       -> si falla, el TRANSPORTE esta mal (buffers, args, LCG ulong)
//
// Es aritmetica entera: no hay tolerancia. `[estructuras] difs=0` o hay un bug. (mu_mu)
package team.visceral.organellium.worldgen.estructuras;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

public final class EstructurasParidad {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Estructuras");

    private EstructurasParidad() {
    }

    /**
     * Corre el gate sobre un cuadrado Chebyshev de `radio` chunks centrado en (0,0).
     * radio 16 => 33x33 = 1089 chunks, que es la cifra del gate de la campana. (o_-)
     */
    public static void correr(ServerLevel nivel, int radio) {
        EstructurasRegistro registro = EstructurasRegistro.de(nivel);
        ChunkGeneratorStructureState estado = nivel.getChunkSource().getGeneratorState();
        List<net.minecraft.core.Holder<StructureSet>> conjuntos = estado.possibleStructureSets();
        int lado = EstructurasFlags.ladoCelda();
        int halo = EstructurasFlags.halo();

        int celdaMinX = Math.floorDiv(-radio, lado);
        int celdaMaxX = Math.floorDiv(radio, lado);
        int celdaMinZ = Math.floorDiv(-radio, lado);
        int celdaMaxZ = Math.floorDiv(radio, lado);

        long t0 = System.nanoTime();
        int chunks = 0;
        int pares = 0;
        int difsCpuVan = 0;
        int difsGpuCpu = 0;
        int gpuOk = 0;
        int gpuNulo = 0;
        int registrosGpu = 0;
        int ejemplos = 0;

        for (int ccx = celdaMinX; ccx <= celdaMaxX; ccx++) {
            for (int ccz = celdaMinZ; ccz <= celdaMaxZ; ccz++) {
                int celdaChunkX = ccx * lado;
                int celdaChunkZ = ccz * lado;

                EstructurasProducto cpu = EstructurasStartCpu.producir(registro, celdaChunkX,
                        celdaChunkZ, lado, halo);
                EstructurasProducto gpu = EstructurasStartGpu.producir(registro, celdaChunkX,
                        celdaChunkZ, lado, halo);
                if (gpu == null) {
                    gpuNulo++;
                } else {
                    gpuOk++;
                    registrosGpu += gpu.n();
                }

                int ladoReticula = lado + 2 * halo;
                boolean[] marcaCpu = new boolean[ladoReticula * ladoReticula * conjuntos.size()];
                boolean[] marcaGpu = new boolean[marcaCpu.length];
                marcar(cpu, marcaCpu, conjuntos.size());
                marcar(gpu, marcaGpu, conjuntos.size());

                for (int lx = 0; lx < ladoReticula; lx++) {
                    for (int lz = 0; lz < ladoReticula; lz++) {
                        int cx = celdaChunkX - halo + lx;
                        int cz = celdaChunkZ - halo + lz;
                        int local = lx + ladoReticula * lz;
                        for (int s = 0; s < conjuntos.size(); s++) {
                            // El gate solo compara conjuntos que el camino GPU reclama.
                            if (!registro.soportado(s)) {
                                continue;
                            }
                            boolean enCpu = marcaCpu[local * conjuntos.size() + s];
                            boolean enGpu = marcaGpu[local * conjuntos.size() + s];

                            boolean enRegion = cx >= -radio && cx <= radio
                                    && cz >= -radio && cz <= radio;
                            if (!enRegion) {
                                // Fuera de la region: solo tiene sentido GPU vs CPU.
                                if (gpu != null && enGpu != enCpu) {
                                    difsGpuCpu++;
                                }
                                continue;
                            }

                            StructurePlacement placement = conjuntos.get(s).value().placement();
                            boolean enVanilla = placement.isStructureChunk(estado, cx, cz);

                            if (enCpu != enVanilla) {
                                difsCpuVan++;
                                if (ejemplos++ < 5) {
                                    LOGGER.warn("[estructuras] DIF cpu-vanilla chunk={},{} set={} cpu={} vanilla={}",
                                            cx, cz, s, enCpu, enVanilla);
                                }
                            }
                            if (gpu != null && enGpu != enCpu) {
                                difsGpuCpu++;
                                if (ejemplos++ < 5) {
                                    LOGGER.warn("[estructuras] DIF gpu-cpu chunk={},{} set={} gpu={} cpu={}",
                                            cx, cz, s, enGpu, enCpu);
                                }
                            }
                            pares++;
                        }
                        if (lx >= halo && lx < halo + lado && lz >= halo && lz < halo + lado) {
                            chunks++;
                        }
                    }
                }
            }
        }

        int difs = difsCpuVan + difsGpuCpu;
        LOGGER.info("[estructuras] difs={} n={} pares={} difsCpuVan={} difsGpuCpu={} celdasGpu={}"
                        + " celdasGpuNulas={} registrosGpu={} conjuntos={} soportados={} ms={}",
                difs, chunks, pares, difsCpuVan, difsGpuCpu, gpuOk, gpuNulo, registrosGpu,
                conjuntos.size(), registro.nSoportados(), (System.nanoTime() - t0) / 1_000_000L);
        if (difs != 0) {
            LOGGER.error("[estructuras] PARIDAD ROTA: difs={} (aritmetica entera, no hay tolerancia)",
                    difs);
        }
    }

    private static void marcar(EstructurasProducto producto, boolean[] destino, int nConjuntos) {
        if (producto == null) {
            return;
        }
        int ladoReticula = producto.ladoReticula();
        int[] datos = producto.datos();
        int n = producto.n();
        for (int k = 0; k < n; k++) {
            int local = datos[k * EstructurasProducto.PASO];
            int set = datos[k * EstructurasProducto.PASO + 3];
            if (local < 0 || local >= ladoReticula * ladoReticula || set < 0 || set >= nConjuntos) {
                continue;
            }
            destino[local * nConjuntos + set] = true;
        }
    }
}