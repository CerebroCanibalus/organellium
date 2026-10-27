// [DELTA] Organellium (2026-10-23) - Module: neoforge
package team.visceral.organellium.gpu;

import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opencl.CL10;
import org.lwjgl.system.MemoryUtil;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralRinon;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralSuperficieGpu;
import team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * [DELTA] MATRIZ DE AISLAMIENTO DEL KERNEL (2026-10-23): <b>que parte del kernel es la que el driver
 * rechaza</b>.
 *
 * <p>LA AFIRMACION A PROBAR: "un kernel con el arbol dentro de un bucle es rechazado; el mismo arbol
 * evaluado una vez por work-item corre". Tiene cuatro confundidores y cada variante mata uno:
 *
 * <table>
 *   <tr><td><b>A</b></td><td>bucle de {@code nivelesY} con {@code break}, <b>SIN arbol</b></td>
 *       <td>control: prueba que un bucle normal SI corre</td></tr>
 *   <tr><td><b>B</b></td><td>arbol <b>UNA vez</b>, sin bucle</td>
 *       <td>control: prueba que mi kernel, sus buffers y sus args estan bien</td></tr>
 *   <tr><td><b>C</b></td><td>arbol <b>+ bucle de 2</b> iteraciones con {@code return}</td>
 *       <td>prueba el numero de iteraciones</td></tr>
 *   <tr><td><b>D</b></td><td>arbol <b>+ bucle completo SIN break</b></td>
 *       <td>prueba el {@code break} / el control de flujo</td></tr>
 * </table>
 *
 * <p>Las cuatro van en el MISMO programa (un build) y se lanzan en orden A, B, C, D. Si una mata el
 * dispositivo, las siguientes no sirven — por eso el orden va de "mas probable que corra" a "menos".
 * Cada kernel escribe una marca en {@code out} para distinguir "corrio" de "no corrio".
 */
class KernelAislamientoTest {

    /** N = numero de work-items de cada variante. */
    private static final int N = 8;          // 8 work-items: nada que ver con el tamano
    private static final int YTOP = -64 + 384;
    private static final int PASO = 8;
    private static final int NIVELES = 384 / 8 + 1;

    /** Los cuatro kernels, cada uno con su marca. El arbol entra por `SUP_EXPR`. */
    private static final String VARIANTES = """

            // A: bucle + break, SIN arbol. El control de "un bucle normal corre".
            __kernel void v_a(__global int *out, const int nivelesY, const int yTop,
                              const int paso) {
                int gid = get_global_id(0);
                int nivel = -1;
                for (int k = 0; k < nivelesY; k++) {
                    int v = yTop - k * paso;
                    if (v < 0) { nivel = v; break; }
                }
                out[gid] = 1000 + nivel;
            }

            // B: el arbol UNA vez, sin bucle. Control del cableado (buffers, args, indices).
            __kernel void v_b(__global int *out, const int qx0,
                              __global const uchar *allPerms,
                              __global const float *allOxys,
                              __global const float *allAmps,
                              __global const float *leafParams) {
                int gid = get_global_id(0);
                int qx = qx0 + gid * 4;
                int y = 64;
                int qz = 0;
                float v = (float)(SUP_EXPR);
                out[gid] = 2000 + (int)(v * 1000.0f);
            }

            // C: el arbol con un bucle de DOS iteraciones y salida por return.
            __kernel void v_c(__global int *out, const int qx0, const int yTop, const int paso,
                              __global const uchar *allPerms,
                              __global const float *allOxys,
                              __global const float *allAmps,
                              __global const float *leafParams) {
                int gid = get_global_id(0);
                int qx = qx0 + gid * 4;
                int qz = 0;
                for (int k = 0; k < 2; k++) {
                    int y = yTop - k * paso;
                    float v = (float)(SUP_EXPR);
                    if (v > 0.390625f) { out[gid] = 3000 + y; return; }
                }
                out[gid] = 3999;
            }

            // D: el arbol con el bucle COMPLETO y sin break (guarda el primero que cumple).
            __kernel void v_d(__global int *out, const int qx0, const int yTop, const int paso,
                              const int nivelesY,
                              __global const uchar *allPerms,
                              __global const float *allOxys,
                              __global const float *allAmps,
                              __global const float *leafParams) {
                int gid = get_global_id(0);
                int qx = qx0 + gid * 4;
                int qz = 0;
                int nivel = -1;
                for (int k = 0; k < nivelesY; k++) {
                    int y = yTop - k * paso;
                    float v = (float)(SUP_EXPR);
                    if (v > 0.390625f && nivel < 0) { nivel = y; }
                }
                out[gid] = 4000 + nivel;
            }
            """;

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    private record Mundo(RandomState estado, NoiseGeneratorSettings ajustes) {
    }

    private static Mundo mundo() {
        var base = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        var clonerFactory = new net.minecraft.core.Cloner.Factory();
        net.neoforged.neoforge.registries.DataPackRegistriesHooks
                .getDataPackRegistriesWithDimensions()
                .forEach(entry -> entry.runWithArguments(clonerFactory::addCodec));
        var patched = new net.minecraft.core.RegistrySetBuilder()
                .add(Registries.NOISE, net.minecraft.data.worldgen.NoiseData::bootstrap)
                .add(Registries.DENSITY_FUNCTION,
                        net.minecraft.world.level.levelgen.NoiseRouterData::bootstrap)
                .add(Registries.NOISE_SETTINGS, NoiseGeneratorSettings::bootstrap)
                .buildPatch(base, base, clonerFactory);
        var provider = patched.full();
        ResourceKey<NoiseGeneratorSettings> key = ResourceKey.create(
                Registries.NOISE_SETTINGS, ResourceLocation.withDefaultNamespace("overworld"));
        NoiseGeneratorSettings settings = provider.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(key).value();
        return new Mundo(RandomState.create(settings, provider.lookupOrThrow(Registries.NOISE), 1024L),
                settings);
    }

    @Test
    @org.junit.jupiter.api.Disabled("INSEGURO DE CORRER: construye UN programa con TRES copias del"
            + " arbol de densidad (variantes B, C y D). Medido el 2026-10-23: el build optimizado no"
            + " converge (>14 min, 8,8 GB de RAM del host) y hay que matarlo. La pregunta que"
            + " respondia ('es el bucle o el tipo de puntero') YA ESTA CERRADA: era el TIPO DE"
            + " PUNTERO (ver docs/plans/acuifero-gpu.md, 'cierre del barrio de superficies'). Queda"
            + " como documento; si alguien lo quiere correr, que sea con perro guardian y de a UNA"
            + " variante por JVM.")
    void queRechazaElDriver() {
        var dev = OrganelliumGpuDevice.get();
        Assumptions.assumeTrue(dev.isAvailable(), "sin GPU no hay matriz");
        var mundo = mundo();
        OrganelliumDfClCompiler.Compiled expr = OrganelliumCoralSuperficieGpu.funcion(
                mundo.estado().router());
        Assumptions.assumeTrue(expr != null, "no se pudo compilar la expresion");

        long ctx = dev.context();
        long queue = dev.queue();
        IntBuffer err = BufferUtils.createIntBuffer(1);
        String fuente = expr.kernelSource + VARIANTES;

        long t0 = System.nanoTime();
        long prog = CL10.clCreateProgramWithSource(ctx, new CharSequence[]{fuente}, err);
        long msCompile = (System.nanoTime() - t0) / 1_000_000L;
        PointerBuffer devs = MemoryUtil.memCallocPointer(1);
        devs.put(0, dev.device());
        long t1 = System.nanoTime();
        int buildErr = CL10.clBuildProgram(prog, devs, "", null, 0);
        long msBuild = (System.nanoTime() - t1) / 1_000_000L;
        MemoryUtil.memFree(devs);
        if (buildErr != CL10.CL_SUCCESS) {
            // [DELTA] el log de build es la unica prueba de "que dijo el compilador": sin esto un
            // fallo de build se confunde con un fallo de lanzamiento.
            ByteBuffer log = BufferUtils.createByteBuffer(65536);
            PointerBuffer ret = MemoryUtil.memCallocPointer(1);
            CL10.clGetProgramBuildInfo(prog, dev.device(), CL10.CL_PROGRAM_BUILD_LOG, log, ret);
            int nLen = (int) Math.min(ret.get(0), 65536);
            byte[] lb = new byte[nLen];
            log.get(lb);
            MemoryUtil.memFree(ret);
            fail("el programa de la matriz NO compila (err=" + buildErr + "): "
                    + new String(lb).trim());
        }
        System.out.printf("[matriz] programa: %.1f KB, compile %d ms, build %d ms%n",
                fuente.length() / 1024.0, msCompile, msBuild);

        long bufPerms = buf(ctx, expr.perms, err);
        long bufOxys = bufF(ctx, floats(expr.oxys), err);
        long bufAmps = bufF(ctx, floats(expr.amps), err);
        long bufLeaf = bufF(ctx, floats(expr.leafParams), err);
        long bufOut = CL10.clCreateBuffer(ctx, (long) CL10.CL_MEM_READ_WRITE, (long) N * 4L, err);
        IntBuffer salida = BufferUtils.createIntBuffer(N);

        String[] nombres = {"v_a", "v_b", "v_c", "v_d"};
        String[] que = {"A bucle+break SIN arbol", "B arbol UNA vez", "C arbol + bucle de 2",
                "D arbol + bucle completo SIN break"};
        StringBuilder tabla = new StringBuilder("\n[matriz] resultado\n");
        for (int v = 0; v < nombres.length; v++) {
            long kern = CL10.clCreateKernel(prog, nombres[v], err);
            if (kern == 0) {
                tabla.append(String.format("  %-38s : NO SE PUDO CREAR EL KERNEL%n", que[v]));
                continue;
            }
            int a = 0;
            CL10.clSetKernelArg1p(kern, a++, bufOut);
            if (v == 0) {
                CL10.clSetKernelArg1i(kern, a++, NIVELES);
                CL10.clSetKernelArg1i(kern, a++, YTOP);
                CL10.clSetKernelArg1i(kern, a++, PASO);
            } else {
                CL10.clSetKernelArg1i(kern, a++, 0);            // qx0
                if (v >= 2) {                                   // C y D llevan yTop/paso
                    CL10.clSetKernelArg1i(kern, a++, YTOP);
                    CL10.clSetKernelArg1i(kern, a++, PASO);
                }
                if (v == 3) {
                    CL10.clSetKernelArg1i(kern, a++, NIVELES);  // D lleva nivelesY
                }
                CL10.clSetKernelArg1p(kern, a++, bufPerms);
                CL10.clSetKernelArg1p(kern, a++, bufOxys);
                CL10.clSetKernelArg1p(kern, a++, bufAmps);
                CL10.clSetKernelArg1p(kern, a++, bufLeaf);
            }
            PointerBuffer gws = MemoryUtil.memCallocPointer(1);
            gws.put(0, N);
            PointerBuffer lws = MemoryUtil.memCallocPointer(1);
            lws.put(0, 1);
            long t2 = System.nanoTime();
            int e1 = CL10.clEnqueueNDRangeKernel(queue, kern, 1, null, gws, lws, null, null);
            int e2 = CL10.clEnqueueReadBuffer(queue, bufOut, true, 0L, salida, null, null);
            long ms = (System.nanoTime() - t2) / 1_000_000L;
            MemoryUtil.memFree(gws);
            MemoryUtil.memFree(lws);
            CL10.clReleaseMemObject(kern);
            if (e1 != 0 || e2 != 0) {
                tabla.append(String.format("  %-38s : FALLA enqueue=%d lectura=%d (%d ms)%n",
                        que[v], e1, e2, ms));
                System.out.println(tabla);
                fail("la variante '" + que[v] + "' falla: enqueue=" + e1 + " lectura=" + e2
                        + " a los " + ms + " ms");
                return;
            }
            tabla.append(String.format("  %-38s : OK (%d ms) primer valor=%d%n", que[v], ms,
                    salida.get(0)));
        }
        System.out.println(tabla);
    }

    private static float[] floats(double[] a) {
        float[] o = new float[a.length];
        for (int i = 0; i < a.length; i++) {
            o[i] = (float) a[i];
        }
        return o;
    }

    private static long buf(long ctx, byte[] a, IntBuffer err) {
        ByteBuffer bb = BufferUtils.createByteBuffer(Math.max(1, a.length));
        bb.put(a);
        bb.position(0);
        return CL10.clCreateBuffer(ctx,
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, bb, err);
    }

    private static long bufF(long ctx, float[] a, IntBuffer err) {
        ByteBuffer bb = BufferUtils.createByteBuffer(Math.max(4, a.length * 4));
        bb.asFloatBuffer().put(a);
        return CL10.clCreateBuffer(ctx,
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, bb, err);
    }
}
