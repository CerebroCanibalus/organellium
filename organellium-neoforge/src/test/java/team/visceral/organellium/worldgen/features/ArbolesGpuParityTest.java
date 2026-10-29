// [DELTA] (2026-10-28) - Module: neoforge
//
// B1: LA PUERTA DEL KERNEL DE ARBOLES. `difs=0` contra el oraculo CPU.
//
// Es la misma forma que `EstructurasLcgParityTest.kernelCoincideConElOraculoCpu` (alli: n=1024,
// CPU=28, GPU=28). Aqui el juez es `ArbolGenerador` — NUESTRO oraculo, no vanilla. El arbol es
// nuestro por decision de diseno; lo que se exige es que CPU y GPU den LO MISMO, no que se parezca a
// Mojang.
//
// DOS DETALLES QUE IMPORTAN:
//  - Se compara como CONJUNTO, no como lista: el kernel reparte por `atomic_inc`, asi que el orden de
//    los bloques NO es estable (y no tiene por que serlo: son escrituras independientes).
//  - Cada arbol lleva un margen DISJUNTO (una celda de 32x32), para que la reatribucion de bloques a
//    su arbol no sea ambigua. Si los margenes se solapasen, esta prueba mediria otra cosa.
//
// Si no hay device, el test se SALTA (no se finge un verde): en una maquina sin OpenCL la puerta no
// se puede pasar, y decirlo es parte del contrato. (x_x)
package team.visceral.organellium.worldgen.features;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

class ArbolesGpuParityTest {

    private static final ArbolGenerador.Tipo ROBLE =
            new ArbolGenerador.Tipo("roble", 4, 6, 2, 3, 100, 200);

    private static final int LADO = 32;

    @Test
    void elKernelDaExactamenteLoMismoQueElOraculoCpu() {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        Assumptions.assumeTrue(dev != null && dev.isAvailable(), "sin device OpenCL: puerta no aplicable");

        int lado = 16; // 256 arboles
        List<ArbolesGpu.Peticion> peticiones = new ArrayList<>(lado * lado);
        for (int cx = 0; cx < lado; cx++) {
            for (int cz = 0; cz < lado; cz++) {
                int x = cx * LADO;
                int z = cz * LADO;
                // semilla POSICIONAL, como en el juego: (seedChunk, indice, x, z)
                long semilla = ArbolGenerador.semillaDe(1024L + cx, cz, x, z);
                peticiones.add(new ArbolesGpu.Peticion(semilla, x, 64, z, ROBLE,
                        x - LADO / 2, 0, z - LADO / 2, x + LADO / 2, 319, z + LADO / 2));
            }
        }

        List<List<ArbolGenerador.Bloque>> gpu = ArbolesGpu.producirDirecto(peticiones);
        assertNotNull(gpu, "el kernel no devolvio nada: " + ArbolesGpu.motivoFallo());

        int difs = 0;
        long bloquesCpu = 0;
        long bloquesGpu = 0;
        for (int i = 0; i < peticiones.size(); i++) {
            ArbolesGpu.Peticion p = peticiones.get(i);
            ArbolGenerador.Salida cpu = ArbolGenerador.generar(p.semilla(), p.x(), p.y(), p.z(),
                    p.tipo(), p.minX(), p.minY(), p.minZ(), p.maxX(), p.maxY(), p.maxZ());
            Set<Long> conjuntoCpu = new HashSet<>(cpu.bloques().size() * 2);
            for (ArbolGenerador.Bloque b : cpu.bloques()) {
                conjuntoCpu.add(b.pos() * 31L + b.estado());
            }
            List<ArbolGenerador.Bloque> delGpu = gpu.get(i);
            Set<Long> conjuntoGpu = new HashSet<>(delGpu.size() * 2);
            for (ArbolGenerador.Bloque b : delGpu) {
                conjuntoGpu.add(b.pos() * 31L + b.estado());
            }
            bloquesCpu += conjuntoCpu.size();
            bloquesGpu += conjuntoGpu.size();
            // diferencia SIMETRICA: lo que sobra en uno o falta en el otro cuenta igual
            Set<Long> soloCpu = new HashSet<>(conjuntoCpu);
            soloCpu.removeAll(conjuntoGpu);
            Set<Long> soloGpu = new HashSet<>(conjuntoGpu);
            soloGpu.removeAll(conjuntoCpu);
            difs += soloCpu.size() + soloGpu.size();
            if (difs > 0 && difs <= 8) {
                System.out.println("[arboles] arbol " + i + " soloCpu=" + soloCpu.size()
                        + " soloGpu=" + soloGpu.size());
            }
        }
        System.out.println("[arboles] kernel difs=" + difs + " n=" + peticiones.size()
                + " bloquesCpu=" + bloquesCpu + " bloquesGpu=" + bloquesGpu);
        assertEquals(0, difs, "el kernel y el oraculo CPU tienen que dar EXACTAMENTE lo mismo");
        assertTrue(bloquesCpu > 0, "no se genero ni un bloque: la prueba no estaria midiendo nada");
    }

    @Test
    void elKernelAguantaUnLoteGrandeYCoincideIgual() {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        Assumptions.assumeTrue(dev != null && dev.isAvailable(), "sin device OpenCL: puerta no aplicable");

        int lado = 32; // 1024 arboles
        List<ArbolesGpu.Peticion> peticiones = new ArrayList<>(lado * lado);
        for (int cx = 0; cx < lado; cx++) {
            for (int cz = 0; cz < lado; cz++) {
                int x = cx * LADO;
                int z = cz * LADO;
                long semilla = ArbolGenerador.semillaDe(7L * cx + 1, cz, x, z);
                peticiones.add(new ArbolesGpu.Peticion(semilla, x, 64, z, ROBLE,
                        x - LADO / 2, 0, z - LADO / 2, x + LADO / 2, 319, z + LADO / 2));
            }
        }
        List<List<ArbolGenerador.Bloque>> gpu = ArbolesGpu.producirDirecto(peticiones);
        assertNotNull(gpu, "lote grande: " + ArbolesGpu.motivoFallo());
        long totalGpu = 0;
        long totalCpu = 0;
        int difs = 0;
        for (int i = 0; i < peticiones.size(); i++) {
            ArbolesGpu.Peticion p = peticiones.get(i);
            ArbolGenerador.Salida cpu = ArbolGenerador.generar(p.semilla(), p.x(), p.y(), p.z(),
                    p.tipo(), p.minX(), p.minY(), p.minZ(), p.maxX(), p.maxY(), p.maxZ());
            totalCpu += cpu.bloques().size();
            totalGpu += gpu.get(i).size();
            if (cpu.bloques().size() != gpu.get(i).size()) {
                difs += Math.abs(cpu.bloques().size() - gpu.get(i).size());
            }
        }
        System.out.println("[arboles] lote grande n=" + peticiones.size()
                + " bloquesCpu=" + totalCpu + " bloquesGpu=" + totalGpu + " difsTam=" + difs);
        assertEquals(0, difs, "el tamano por arbol tiene que coincidir en 1024 arboles");
        assertTrue(totalCpu > 50000, "el lote grande tiene que generar volumen de verdad");
    }

    @Test
    void unArbolQueDesbordaElBufferSeRecalculaEnCpuYNoPierdeUnBloque() {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        Assumptions.assumeTrue(dev != null && dev.isAvailable(), "sin device OpenCL: puerta no aplicable");

        // SECUOYA: copa de radio 8 y tronco de hasta 24 => cientos de bloques, cerca del tope.
        ArbolGenerador.Tipo secuoya =
                new ArbolGenerador.Tipo("secuoya", 18, 24, 8, 10, 103, 203);
        List<ArbolesGpu.Peticion> peticiones = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            int x = i * LADO;
            long semilla = ArbolGenerador.semillaDe(555L + i, i, x, 0);
            peticiones.add(new ArbolesGpu.Peticion(semilla, x, 64, 0, secuoya,
                    x - LADO / 2, 0, -LADO / 2, x + LADO / 2, 319, LADO / 2));
        }
        List<List<ArbolGenerador.Bloque>> gpu = ArbolesGpu.producirDirecto(peticiones);
        assertNotNull(gpu, "secuoya: " + ArbolesGpu.motivoFallo());

        long totalCpu = 0;
        long totalGpu = 0;
        for (int i = 0; i < peticiones.size(); i++) {
            ArbolesGpu.Peticion p = peticiones.get(i);
            ArbolGenerador.Salida cpu = ArbolGenerador.generar(p.semilla(), p.x(), p.y(), p.z(),
                    p.tipo(), p.minX(), p.minY(), p.minZ(), p.maxX(), p.maxY(), p.maxZ());
            totalCpu += cpu.bloques().size();
            totalGpu += gpu.get(i).size();
            assertEquals(cpu.bloques().size(), gpu.get(i).size(),
                    "arbol " + i + " perdio bloques: CPU=" + cpu.bloques().size()
                            + " GPU=" + gpu.get(i).size());
        }
        System.out.println("[arboles] secuoya bloquesCpu=" + totalCpu + " bloquesGpu=" + totalGpu);
        assertTrue(totalCpu > 8 * 200, "la secuoya tiene que ser grande de verdad: " + totalCpu);
    }
}