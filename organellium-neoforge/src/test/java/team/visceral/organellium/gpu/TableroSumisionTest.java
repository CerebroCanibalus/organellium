// [DELTA] (2026-11-03) - Module: neoforge
//
// LA PUERTA DEL TABLERO EN LA MISMA SUMISION. Lo que hay que demostrar es UNA cosa: partir el
// barrido en dos mitades (preparar + cerrar) y colar su lote GRUESO en la sumision de las hojas
// NO cambia ni un nivel del tablero. Si cambia, cambia la superficie del acuifero y el agua sube o
// baja un bloque: es un cambio de terreno, no de rendimiento.
//
// Y la propiedad de la que depende el atajo: `marcarTodo` marca TODAS las columnas del rectangulo,
// que es lo que permite decidir la mesa de faltantes por GEOMETRIA antes de que el tablero este
// relleno. Si algun dia deja de marcarlas todas, esta puerta se pone roja.
package team.visceral.organellium.gpu;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralRinon;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

class TableroSumisionTest {

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    /** El router del overworld de siempre (mismo patron que `CampoSuperficieTest`). (o_-) */
    private record Mundo(NoiseGeneratorSettings settings, RandomState estado) { }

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
        return new Mundo(settings, RandomState.create(settings,
                provider.lookupOrThrow(Registries.NOISE), 1024L));
    }

    /**
     * [DELTA] (2026-11-03) LA PUERTA PRINCIPAL: el tablero partido (preparar + cerrar) da EXACTAMENTE
     * los mismos niveles y el mismo censo que `precargarSuperficies` (el camino de siempre). (^o^)
     */
    @Test
    void elTableroPartidoDaElMismoNivelQueElDeSiempre() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay lote");
        var m = mundo();
        var estado = m.estado();
        var params = OrganelliumCoralRinon.parametros(m.settings());
        Assumptions.assumeTrue(CampoSuperficieTest.esperarPrograma(estado.router()),
                "el programa DFCL no compilo en este JVM");

        int cellH = Math.max(1, params.cellHeight());
        int nivelesY = (params.altura() / cellH) + 1;
        int yTop = params.minY() + params.altura();
        int bx0 = -256;
        int bz0 = 256;

        var a = new OrganelliumCoralRinon.Tablero(bx0, bz0, 64, 64, 32, 4, nivelesY, yTop);
        int cargadasA = OrganelliumCoralRinon.precargarSuperficies(estado.router(), params, a);
        assertTrue(cargadasA > 0, "el camino de siempre no marco nada: la puerta pasaria en vacio");

        var b = new OrganelliumCoralRinon.Tablero(bx0, bz0, 64, 64, 32, 4, nivelesY, yTop);
        var p = OrganelliumCoralRinon.prepararBarrido(params, b);
        assertNotNull(p, "el tablero partido no encontro columnas que faltaran");
        int cargadasB = OrganelliumCoralRinon.cerrarBarrido(estado.router(), params, b,
                b.origenX(), b.origenZ(), b.nx(), b.nz(), b.lado(), p);

        assertEquals(cargadasA, cargadasB, "el tablero partido marca otra cantidad de columnas");
        assertArrayEquals(a.niveles(), b.niveles(), "el tablero partido cambio algun nivel");
        System.out.printf("[tablero] %d columnas partido == entero EXACTO (%d puntos)%n",
                cargadasA, p.puntos);
    }

    /**
     * [DELTA] (2026-11-03) LA MISMA PUERTA, CON EL LOTE GRUESO VIAJANDO EN LA SUMISION DE LAS HOJAS:
     * lo unico que cambia es de donde vienen los valores gruesos. (^o^)
     */
    @Test
    void elTableroEnLaSumisionDeLasHojasDaElMismoNivel() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay lote");
        var m = mundo();
        var estado = m.estado();
        var params = OrganelliumCoralRinon.parametros(m.settings());
        Assumptions.assumeTrue(CampoSuperficieTest.esperarPrograma(estado.router()),
                "el programa DFCL no compilo en este JVM");

        int cellH = Math.max(1, params.cellHeight());
        int nivelesY = (params.altura() / cellH) + 1;
        int yTop = params.minY() + params.altura();
        int bx0 = -256;
        int bz0 = 256;

        var a = new OrganelliumCoralRinon.Tablero(bx0, bz0, 64, 64, 32, 4, nivelesY, yTop);
        int cargadasA = OrganelliumCoralRinon.precargarSuperficies(estado.router(), params, a);
        assertTrue(cargadasA > 0, "el camino de siempre no marco nada: la puerta pasaria en vacio");

        var b = new OrganelliumCoralRinon.Tablero(bx0, bz0, 64, 64, 32, 4, nivelesY, yTop);
        var p = OrganelliumCoralRinon.prepararBarrido(params, b);
        assertNotNull(p, "el tablero partido no encontro columnas que faltaran");

        // El lote del tablero, SOLO, viajando con las 5 hojas de una rejilla cualquiera.
        var compania = new OrganelliumCoralRinon.Compania(
                java.util.List.of(estado.router().initialDensityWithoutJaggedness()),
                java.util.List.of(p.gx), java.util.List.of(p.gy), java.util.List.of(p.gz));
        compania.idxTablero = 0;
        var mem = new OrganelliumCoralRinon.Memoria();
        var hojas = OrganelliumCoralRinon.loteHojasTodo(0, 0, 0, 6, 6, 6,
                estado.router(), estado.aquiferRandom(), mem, compania);
        assertNotNull(hojas, "la sumision compartida no corrio");
        assertNotNull(compania.res, "la compania no devolvio su lote");
        assertEquals(1, compania.res.size(), "el lote del tablero no viajo en la sumision");

        p.grueso = compania.res.get(0);
        int cargadasB = OrganelliumCoralRinon.cerrarBarrido(estado.router(), params, b,
                b.origenX(), b.origenZ(), b.nx(), b.nz(), b.lado(), p);

        assertEquals(cargadasA, cargadasB, "la sumision del tablero marca otra cantidad de columnas");
        assertArrayEquals(a.niveles(), b.niveles(),
                "la sumision del tablero cambio algun nivel");
        System.out.printf("[tablero] %d columnas: sumision con las hojas == lote propio EXACTO%n",
                cargadasA);
    }

    /**
     * [DELTA] (2026-11-03) LA PROPIEDAD DE LA QUE DEPENDE EL ATAJO: tras cerrar, el tablero tiene
     * TODAS sus columnas marcadas. Por eso la mesa de faltantes puede decidirse por geometria antes
     * del relleno y da el mismo conjunto. (o_-)
     */
    @Test
    void elTableroCerradoMarcaTodasSusColumnas() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay lote");
        var m = mundo();
        var estado = m.estado();
        var params = OrganelliumCoralRinon.parametros(m.settings());
        Assumptions.assumeTrue(CampoSuperficieTest.esperarPrograma(estado.router()),
                "el programa DFCL no compilo en este JVM");

        int cellH = Math.max(1, params.cellHeight());
        int nivelesY = (params.altura() / cellH) + 1;
        int yTop = params.minY() + params.altura();
        var tab = new OrganelliumCoralRinon.Tablero(0, 0, 64, 64, 32, 4, nivelesY, yTop);
        var p = OrganelliumCoralRinon.prepararBarrido(params, tab);
        assertNotNull(p, "no hay columnas que faltaran");
        OrganelliumCoralRinon.cerrarBarrido(estado.router(), params, tab,
                tab.origenX(), tab.origenZ(), tab.nx(), tab.nz(), tab.lado(), p);

        int sinMarcar = 0;
        int total = tab.nx() * tab.nz();
        for (int idx = 0; idx < total; idx++) {
            if (tab.superficie(tab.qxDe(idx), tab.qzDe(idx)) == Integer.MIN_VALUE) {
                sinMarcar++;
            }
        }
        assertEquals(0, sinMarcar, "el tablero dejo " + sinMarcar + " de " + total
                + " columnas sin marcar: la mesa de faltantes por geometria dejaria huecos");
        assertEquals(total, tab.listas(), "el censo del tablero no cuadra con su geometria");
    }
}
