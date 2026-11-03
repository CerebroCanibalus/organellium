// [DELTA] (2026-11-03) - Module: neoforge
//
// LA PUERTA DEL CAMPO COMPARTIDO DE SUPERFICIES. Lo que hay que demostrar es UNA cosa: heredar el
// halo de la celda vecina no cambia ni un nivel. El campo es una optimizacion de CANTIDAD (cuantas
// veces se evalua la densidad), asi que la puerta compara VALORES, no tiempos: si el valor cambia,
// el terreno cambia. Y aparte, que el campo no crezca sin freno (la version vieja no tenia tope).
package team.visceral.organellium.gpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.core.QuartPos;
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

import team.visceral.organellium.worldgen.gpu.OrganelliumCampoSuperficie;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralRinon;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

class CampoSuperficieTest {

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    /** [DELTA] (2026-11-03) Espera el build ASINCRONO del arbol de densidad (si no, no hay lote). (o_-) */
    static boolean esperarPrograma(net.minecraft.world.level.levelgen.NoiseRouter router) {
        // OJO: NO sirve `OrganelliumCoralSuperficieGpu.funcion(router)`: ese compila la funcion
        // `sup_densidad` (una FUNCION, no un kernel) y `prepare` intenta crear el kernel `df_eval`
        // => `createKernel -46` (CL_INVALID_KERNEL_NAME) y `PROGRAMS` se queda vacio para siempre.
        // Se calienta por el camino REAL: `densidadDirecta`, que es lo que llama `loteDensidad`.
        var df = router.initialDensityWithoutJaggedness();
        int[] x = {0, 0};
        int[] y = {64, 68};
        int[] z = {0, 0};
        for (int i = 0; i < 400; i++) {
            if (team.visceral.organellium.worldgen.gpu.OrganelliumCoralRuidosGpu
                    .densidadDirecta(df, x, y, z) != null) {
                return true;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /** [DELTA] El campo NO puede crecer sin freno: el desalojo por generacion lo mantiene. (o_-) */
    @Test
    void elCampoEstaAcotadoYDesalojaPorGeneracion() {
        OrganelliumCampoSuperficie campo = new OrganelliumCampoSuperficie(1024);
        for (int i = 0; i < 5000; i++) {
            campo.marcar(i * 4, 0, 40 + i);
        }
        assertTrue(campo.columnas() <= 1024,
                "el campo se paso del tope: " + campo.columnas() + " > " + campo.tope());
        assertTrue(campo.desalojos() >= 1, "no desalojo ni una vez en 5000 inserciones");
        // Lo que queda sigue siendo coherente: el mismo valor que se escribio.
        int quedan = 0;
        for (int i = 0; i < 5000; i++) {
            int v = campo.superficie(i * 4, 0);
            if (v != Integer.MIN_VALUE) {
                assertEquals(40 + i, v, "valor corrupto en la columna " + (i * 4));
                quedan++;
            }
        }
        assertEquals(campo.columnas(), quedan, "el censo y la lectura no coinciden");
    }

    /** [DELTA] Un tablero sin campo (flag apagado) no escribe NADA en el campo. (o_-) */
    @Test
    void elTableroAisladoNoTocaElCampo() {
        OrganelliumCampoSuperficie campo = new OrganelliumCampoSuperficie();
        var aislado = new OrganelliumCoralRinon.Tablero(0, 0, 64, 64, 32, 4, 49, 320);
        aislado.marcar(4, 4, 70);
        assertEquals(70, aislado.superficie(4, 4), "el tablero aislado no se entera");
        assertEquals(0, campo.columnas(), "un tablero sin campo escribio en el campo");
        assertEquals(Integer.MIN_VALUE, campo.superficie(4, 4), "el campo no deberia tener nada");
    }

    /**
     * [DELTA] LA PUERTA: la celda vecina hereda el halo, gasta MENOS columnas y da EXACTAMENTE lo
     * mismo que un tablero aislado de la misma geometria. (^o^)
     */
    @Test
    void laCeldaVecinaHeredaElHaloYDaElMismoNivel() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay batch");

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
        var estado = RandomState.create(settings,
                provider.lookupOrThrow(Registries.NOISE), 1024L);
        var params = OrganelliumCoralRinon.parametros(settings);
        // [DELTA] (2026-11-03) EL BUILD DEL DFCL ES ASINCRONO: sin esperarlo, `loteDensidad`
        // devuelve null, `precargarSuperficies` devuelve 0 y la puerta compara MIN_VALUE con
        // MIN_VALUE (o sea, pasa sin probar nada). Es el patron de `GruesoParidadTest` hoy:
        // imprime `fino=0 grueso=0` y "EXACTO". (x_x)
        Assumptions.assumeTrue(esperarPrograma(estado.router()),
                "el programa DFCL no compilo en este JVM");

        int cellH = Math.max(1, params.cellHeight());
        int nivelesY = (params.altura() / cellH) + 1;
        int yTop = params.minY() + params.altura();
        int bx0 = 128;
        int bz0 = 0;

        OrganelliumCampoSuperficie campo = new OrganelliumCampoSuperficie();

        var a = new OrganelliumCoralRinon.Tablero(bx0, bz0, 64, 64, 32, 4, nivelesY, yTop, campo);
        int cargadasA = OrganelliumCoralRinon.precargarSuperficies(estado.router(), params, a);
        assertEquals(a.columnas(), cargadasA,
                "la PRIMERA celda no puede heredar nada (el campo estaba vacio)");

        var b = new OrganelliumCoralRinon.Tablero(bx0 + 64, bz0, 64, 64, 32, 4, nivelesY, yTop, campo);
        int cargadasB = OrganelliumCoralRinon.precargarSuperficies(estado.router(), params, b);
        assertTrue(cargadasB < b.columnas(),
                "la vecina no heredo NADA (" + cargadasB + " de " + b.columnas()
                        + "): el halo se sigue pagando dos veces");

        var aislado = new OrganelliumCoralRinon.Tablero(bx0 + 64, bz0, 64, 64, 32, 4, nivelesY, yTop);
        OrganelliumCoralRinon.precargarSuperficies(estado.router(), params, aislado);

        int nx = (64 + 64) / 4 + 1;
        int qx0 = QuartPos.toBlock(QuartPos.fromBlock(bx0 + 64 - 32));
        int qz0 = QuartPos.toBlock(QuartPos.fromBlock(bz0 - 32));
        int comparadas = 0;
        for (int cz = 0; cz < nx; cz++) {
            for (int cx = 0; cx < nx; cx++) {
                int qx = qx0 + cx * 4;
                int qz = qz0 + cz * 4;
                assertEquals(aislado.superficie(qx, qz), b.superficie(qx, qz),
                        "el halo heredado cambio el nivel en (" + qx + "," + qz + ")");
                comparadas++;
            }
        }
        System.out.printf("[campo] A=%d/%d B=%d/%d (heredadas=%d) columnas=%d VALORES EXACTOS%n",
                cargadasA, a.columnas(), cargadasB, b.columnas(), b.columnas() - cargadasB, comparadas);
    }
}
