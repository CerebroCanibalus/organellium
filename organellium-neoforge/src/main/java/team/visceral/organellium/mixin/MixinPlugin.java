// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.mixin;

import team.visceral.organellium.common.util.Backend;
import net.neoforged.fml.ModLoadingIssue;
import team.visceral.organellium.OrganelliumPreLaunch;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLLoader;
import net.neoforged.fml.loading.moddiscovery.ModFile;
import net.neoforged.fml.loading.moddiscovery.ModFileInfo;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import team.visceral.organellium.common.asm.AnnotationProcessingEngine;
import team.visceral.organellium.glue.config.ConfigMigrator;
import team.visceral.organellium.common.integrity.MixinTaintDetector;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.service.MixinService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static team.visceral.organellium.Organellium.MODNAME;

@SuppressWarnings("unused")
public class MixinPlugin implements IMixinConfigPlugin {
    private static final String MOD_ID = "organellium";

    /**
     * R3: un config por dominio, cada uno con su `package`. El plugin deriva el dominio del
     * paquete que Mixin le pasa en onLoad; el nombre relativo que devuelve getMixins() se
     * resuelve contra ESE paquete.
     *
     * <p>El `package` de un config NO puede ser un ancestro con clases normales: Mixin lanza
     * "X is in a defined mixin package" al cargar cualquier no-mixin de ahi (medido 2026-10-15).
     * Por eso son 3 configs y no uno con package=team.visceral.organellium.</p>
     */
    private static final Map<String, String> DOMAIN_PACKAGES = Map.of(
            "render", "team.visceral.organellium.render.mixin",
            "worldgen", "team.visceral.organellium.worldgen.mixin",
            "glue", "team.visceral.organellium.glue.mixin");

    /**
     * R3: el dominio `render` es CLIENTE: sus targets viven en net.minecraft.client.* y no
     * existen en un server dedicado.
     */
    private static final String CLIENT_DOMAIN = "render";

    /**
     * Camino GL: solo el dominio render pelea con el renderer Vulkan de Volcanic. Prefijos
     * relativos al paquete del config render.
     */
    private static final String[] GL_PATH_PREFIXES = {
            "render/", "gui/", "model/", "postprocess/", "options/", "post/", "shader/",
            "textures/", "workarounds/context_creation/", "workarounds/event_loop/"
    };

    private final Logger logger = LogManager.getLogger(MODNAME);
    private MixinConfig config;
    /** R3: dominio de ESTE config ("render"|"worldgen"|"glue") + prefijo de su paquete. */
    private String domain;
    private String mixinPackagePrefix;

    @Override
    public void onLoad(String mixinPackage) {
        // [DELTA] (2026-12-16): asegurar el backend antes de leer la propiedad. (^o^)
        team.visceral.organellium.common.util.Backend.asegurar();
        // [DELTA] (2026-10-28) STACK CANONICO (ley L18/L19) ANTES QUE NADA. Los gates de mixin se
        // evaluan en el arranque de Mixin, ANTES del constructor del mod: si el stack se aplicara
        // alli, `ChunkGenerationTaskCamadaMixin`/`ChunkMapBombaMixin` ya habrian decidido con el
        // default (medido 28/10: `[MixinGate] ... pastor.bomba=false` 8 segundos ANTES de
        // `[stack] modo=gpu`, la bomba aplicada y el mixin sin enganchar). Aqui llega a tiempo
        // para todas las banderas gateadas. Idempotente, asi que el constructor puede repetirlo.
        team.visceral.organellium.worldgen.StackCanonico.aplicar(); // (^o^)

        this.domain = DOMAIN_PACKAGES.entrySet().stream()
                .filter(e -> e.getValue().equals(mixinPackage))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        MODNAME + ": MixinPlugin llamado con un package desconocido: " + mixinPackage));
        this.mixinPackagePrefix = mixinPackage + ".";

        try {
            this.config = MixinConfig.load(ConfigMigrator.handleConfigMigration("organellium-mixins.properties").toFile(), this.domain);
        } catch (Exception e) {
            throw new RuntimeException("Could not load configuration file for " + MODNAME, e);
        }

        this.logger.info("[R3] MixinConfig dominio={} package={}", this.domain, mixinPackage);

        // [DELTA] M2 (2026-10-12): trazabilidad one-shot del backend. Aparece SIEMPRE en el
        // log: con gl se ve "gl" aqui y en vulkanmod.mixins.json; el flag nunca-llegado y el
        // no-efecto quedan distinguibles (leccion de los 23 flags).
        this.logger.info("[VulkanBackend] organellium.render.backend={} (con vulkan se apagan los mixins del camino GL)",
                Backend.actual());

        this.logger.info("Loaded configuration file for " + MODNAME + ": {} options available, {} override(s) found",
                this.config.getOptionCount(), this.config.getOptionOverrideCount());

        OrganelliumPreLaunch.onPreLaunch();

        MixinTaintDetector.initialize();

        // Detect known bypasses of the taint detector
        try {
            // https://github.com/dima-dencep/NanoLiveConfig/commit/841e17eacca2d3a1e12b025fc490f392d202ea73
            if(MixinService.getService().getBytecodeProvider().getClassNode("net.caffeinemc.caffeineconfig.AdvancedEmbeddiumHackery") != null) {
                FMLLoader.getLoadingModList().getModLoadingIssues().add(ModLoadingIssue.error("Rubidium/Embeddium Extra by dima_dencep hacks Embeddium-derived mods to prevent accurate detection of mods causing game issues, it is not supported"));
            }
        } catch (ClassNotFoundException | IOException ignored) {
            // no problem
        }
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    /**
     * [DELTA] Mixins gateados por flag de runtime: FQN -> flag.
     *
     * <p>shouldApplyMixin() los consulta Y los loguea. Sin esta senal, un resultado
     * NEUTRAL y "el mixin nunca se aplico" son INDISTINGUIBLES en el log - que es
     * exactamente el modo de fallo que ya nos quemo con los 23 flags que no se
     * reenviaban (ver AGENTS.md, BUG SISTEMICO DE FLAGS). El A/B parsea la linea
     * [MixinGate] para DEMOSTRAR que el tratamiento se aplico (o no).</p>
     */
    private static final Map<String, String> FLAG_GATED_MIXINS = Map.ofEntries(
            // [DELTA] MODULOS (2026-12-19): los cuatro modulos nuevos, con kill-switch propio
            // (prefijo `?` = default ON; `-D...=false` => el mixin NI SE APLICA y vanilla exacto).
            Map.entry("team.visceral.organellium.glue.mixin.pulso.ChunkMapPulsoAccessor",
                    "?organellium.pulso"),
            Map.entry("team.visceral.organellium.glue.mixin.pulso.ServerChunkCachePulsoMixin",
                    "?organellium.pulso"),
            Map.entry("team.visceral.organellium.glue.mixin.pulso.ServerLevelPulsoMixin",
                    "?organellium.pulso"),
            Map.entry("team.visceral.organellium.glue.mixin.mate.MthMateMixin",
                    "?organellium.mate"),
            Map.entry("team.visceral.organellium.glue.mixin.ritmo.BlockableEventLoopRitmoAccessor",
                    "?organellium.ritmo"),
            Map.entry("team.visceral.organellium.glue.mixin.ritmo.MinecraftServerRitmoMixin",
                    "?organellium.ritmo"),
            Map.entry("team.visceral.organellium.glue.mixin.ritmo.ChunkMapTrackedEntityRitmoMixin",
                    "?organellium.ritmo"),
            Map.entry("team.visceral.organellium.glue.mixin.ritmo.SlimeRitmoMixin",
                    "?organellium.ritmo"),
            Map.entry("team.visceral.organellium.render.mixin.ligero.FallbackResourceManagerLigeroMixin",
                    "?organellium.ligero"),
            Map.entry("team.visceral.organellium.render.mixin.ligero.FallbackResourceManagerPackEntryLigeroAccessor",
                    "?organellium.ligero"),
            Map.entry("team.visceral.organellium.render.mixin.ligero.ReloadableResourceManagerLigeroMixin",
                    "?organellium.ligero"),
            Map.entry("team.visceral.organellium.render.mixin.ritmo.MinecraftRitmoMixin",
                    "?organellium.ritmo"),
            Map.entry("team.visceral.organellium.render.mixin.ritmo.DeltaTrackerTimerRitmoMixin",
                    "?organellium.ritmo"),
            Map.entry("team.visceral.organellium.render.mixin.ritmo.IntegratedServerRitmoMixin",
                    "?organellium.ritmo"),
            Map.entry("team.visceral.organellium.render.mixin.ritmo.BodyRotationControlRitmoMixin",
                    "?organellium.ritmo"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.SurfaceRulesContextMixin",
            "organellium.surface.noAllocBiome"),
            Map.entry("team.visceral.organellium.worldgen.mixin.world.chunk.PalettedContainerWriteLockMixin",
            "organellium.section.lock"),
            // W4.0 sonda de luz (2026-10-08): timer del BFS real + su batch.
            Map.entry("team.visceral.organellium.worldgen.mixin.light.LightEngineStatsMixin",
            "organellium.light.stats"),
            Map.entry("team.visceral.organellium.worldgen.mixin.light.ThreadedLevelLightEngineStatsMixin",
            "organellium.light.stats"),
            // W4.1 ataque 3 (2026-10-08): corte del batch 1000 -> batchSize.
            Map.entry("team.visceral.organellium.worldgen.mixin.light.LightEngineBatchSplitMixin",
            "organellium.light.batchSplit"),
            // W4.1 gate de diseno 2a (2026-10-08): probe de hit/miss de getLayer.
            Map.entry("team.visceral.organellium.worldgen.mixin.light.LightLayerProbeMixin",
            "organellium.light.layerProbe"),
            // LUX-1.1 (ADR 0013, 2026-10-08): seeding de cielo columnar.
            Map.entry("team.visceral.organellium.worldgen.mixin.light.SkyLightSeedingMixin",
            "organellium.lux.skySeeding"),
            // L7 (noche 2026-10-18): luz diferida en pregen (autorizado por el General, con
            // kill-switch). Prefijo `?` = KILL-SWITCH (default TRUE): `-D...=false` hace que el
            // mixin NI SE APLIQUE (vanilla exacto, cero overhead) y la linea [MixinGate] lo prueba.
            // Solo actua con un pregen activo (OrganelliumPregenDriver.isActive()).
            Map.entry("team.visceral.organellium.worldgen.mixin.light.PregenDeferLightMixin",
            "?organellium.light.deferPregen"),
            // L1+L2 (noche 2026-10-18): disciplina de drenaje del motor de luz. Prefijo `?` =
            // KILL-SWITCH (default TRUE): `-Dorganellium.light.drain=false` => el mixin NI SE APLICA.
            // L2 es ademas CORRECCION: el auto-drenaje inline corria el BFS de luz en el hilo del
            // SORTER (worldgen) sobre un ObjectArrayList que el hilo `light` tambien toca = carrera.
            Map.entry("team.visceral.organellium.worldgen.mixin.light.LightEngineDrainMixin",
            "?organellium.light.drain"),
            // L1 (2026-10-19): sombreado direccional de MODELOS/entidades. Default OFF (el look cambia
            // la cara visual de MC => opt-in + preset, nunca default silencioso).
            Map.entry("team.visceral.organellium.render.mixin.lighting.EntityShadingMixin",
            "organellium.render.entityShading"),
            // MEMORIA (2026-12-10): el indice de capas de luz pasa a un mapa concurrente de escritor
            // unico y `copy()` deja de clonarlo. Prefijo `?` = KILL-SWITCH (default ON): con
            // `-Dorganellium.light.mapaConcurrente=false` los mixins NI SE APLICAN (vanilla exacto)
            // y eso es el lado A del A/B. (o_-)
            Map.entry("team.visceral.organellium.worldgen.mixin.light.MapaDeLuzMixin",
            "?organellium.light.mapaConcurrente"),
            Map.entry("team.visceral.organellium.worldgen.mixin.light.MapaDeLuzCieloMixin",
            "?organellium.light.mapaConcurrente"),
            Map.entry("team.visceral.organellium.worldgen.mixin.light.MapaDeLuzBloqueMixin",
            "?organellium.light.mapaConcurrente"),
            // LUX-1.G0 (ADR 0013, 2026-10-08): procedencia de enqueues (2 mixins:
            // contexto en SkyLightEngine + counters en LightEngine base).
            Map.entry("team.visceral.organellium.worldgen.mixin.light.LightProvenanceContextMixin",
            "organellium.lux.skyProbe"),
            Map.entry("team.visceral.organellium.worldgen.mixin.light.LightProvenanceCountMixin",
            "organellium.lux.skyProbe"),
            // G0 (2026-10-17): memo del climate sampler del NoiseChunk (43% del paso BIOMES medido).
            Map.entry("team.visceral.organellium.worldgen.mixin.server.NoiseChunkSamplerCacheMixin",
            "organellium.sampler.memo"),
            // GPU-R noche (2026-10-18): relajacion de la barrera de capa de ChunkGenerationTask.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.ChunkGenerationTaskBarrierMixin",
            "organellium.barrier.relax"),
            // S3-d (2026-10-27): ROBO DE COHORTE - el wake del DAG deja de ser depth-first
            // serial; una barrida mueve el bloque 4x4 (Little: W = capas x drenaje de cola).
            // 2 mixins comparten flag: el wrap de ChunkMap + el observador de tasks.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.ChunkMapCohortStealMixin",
            "organellium.dispatch.cohorte"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.ChunkGenerationTaskCohortObserveMixin",
            "organellium.dispatch.cohorte"),
            // S3-e (2026-10-27): sonda de wait-set - cuando un task se aparca, quien bloquea
            // su cuadrado y en que estado (lectura pura; corrida diagnostica).
            Map.entry("team.visceral.organellium.worldgen.mixin.server.ChunkGenerationTaskWaitSetProbeMixin",
            "organellium.probe.waitset"),
            // GPU-R noche (2026-10-18): vectorizacion del fill de densidad (hot loop per-bloque).
            Map.entry("team.visceral.organellium.worldgen.mixin.server.NoiseChunkVectorFillMixin",
            "?organellium.fill.vector"),
            // F1c (2026-10-18): evaluador PLANO (CPU) del arbol de densidad. El eval por bloque es
            // 36,4% del fill y el fill ~80% de la CPU del pregen (medido con [ProcessCpu] +
            // organellium.stepwork.fill). Default FALSE: es una reescritura del camino caliente.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.DensityFunctionAp2ProgramMixin",
            "organellium.df.cpuprogram"),
            // F1b.9 (2026-10-18): sonda del acuifero (2 nanoTime por LLAMADA, no por bloque). El
            // acuifero estaba identificado como el costo del eval POR ELIMINACION; esto lo mide.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.AquiferProbeMixin",
            "organellium.aquifer.probe"),
            // F1b.13 (2026-10-18): contador de evaluaciones de interpolador. Decide si
            // `fill.vector` cubre el camino del CacheAllInCell o si el lerp3 sigue vivo.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.NoiseInterpolatorComputeCountMixin",
            "organellium.fill.probe.interp"),
            // F1b.13 (2026-10-18): hoisting del lerp3 en el interpolador. El segundo CacheAllInCell
            // (raiz = arbol completo) no lo cubre `fill.vector` y deja 7 lerps + 3 divisiones POR
            // BLOQUE. A/B dependen solo de (fx, fy) => bit-exacto.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.NoiseInterpolatorLerp3HoistMixin",
            "organellium.fill.lerp3hoist"),
            // F1b.14 (2026-10-18): sonda del CacheAllInCell (lectura de array vs fallback).
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.CacheAllInCellProbeMixin",
            "organellium.fill.probe.interp"),
            // F1b.15 (2026-10-18): salida temprana del acuifero (port MIT de C2ME/FastChunkGen).
            // Ataca el 29,2% del fill: 99.099 llamadas/chunk, 69% al cuerpo caro.
            // OR: ademas implementa el contrato IHighAir que el SALTEO DE CELDAS necesita
            // (`allHighAir`), y ese contrato debe existir aunque el atajo por bloque este apagado.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.AquiferHighAirMixin",
            "organellium.aquifer.highair|organellium.fill.cellbounds"),
            // F1b.16 (2026-10-18): drenaje mid-tick (port MIT de C2ME). Rompe el park del hilo
            // server esperando futuros que su PROPIA cola debe completar.
            // F1b.24 (2026-10-18): CellBounds — contrato de acceso a las esquinas del interpolador.
            // Va con el MISMO flag que la feature: no es una pieza aparte, es su puente.
            // CONTRATOS PUROS (regla vacia = SIEMPRE encendidos): solo agregan getters que devuelven
            // campos, no cambian comportamiento. Gatearlos por consumidor se rompe en cuanto aparece
            // un consumidor nuevo, y el sintoma es un ClassCastException en plena generacion.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.NoiseInterpolatorCornersMixin",
            ""),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.CacheAllInCellAccessorMixin",
            ""),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.CacheOnceAccessorMixin",
            ""),
            // LA PIEZA QUE DECIDE: acotar el Beardifier. Sin esto el arbol queda sin veredicto en el
            // 99,4% de las celdas (su infinito se SUMA y contamina todo el arbol).
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.BeardifierBoundsMixin",
            "organellium.fill.cellbounds|organellium.fill.cellbounds.probe"),
            // LA FEATURE: el salteo real. Solo modo AIRE y con la prueba del acuifero.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.CellBoundsSkipMixin",
            "organellium.fill.cellbounds"),
            // LA PIEZA GRANDE: `doFill` con salteo. Es vanilla VERBATIM + un `continue` cuando la celda
            // esta probada aire => evita el loop POR BLOQUE (el "loop interno" 27-29% del fill, el mayor
            // item sin atacar). Requiere el mixin del salteo (de ahi lee el modo) => mismo flag.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.NoiseBasedChunkGeneratorFillMixin",
            "organellium.fill.cellbounds"),
            // F1b.29 (2026-10-18): sharing de slices entre chunks vecinos (10,6% del fill, advanceCellX).
            // El riesgo no esta aca sino en NoisePurity: el cache solo se toca si la clasificacion lo
            // aprobo. Default OFF hasta medir.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.NoiseChunkSharedNoiseMixin",
            "organellium.fill.sharednoise"),
            // F1b.28 (2026-10-18): loops indexados en updateForY/X/Z. Evita la lambda que captura,
            // llamada POR BLOQUE (98.304 x 3 por chunk). Bit-exacto: mismo orden, mismo trabajo.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.NoiseChunkIndexedLoopsMixin",
            "organellium.fill.indexedloops"),
            // Sondeo: NO saltea nada, solo compila las cotas y CUENTA cuantas celdas se saltearian.
            // Separado de la feature a proposito: primero se mide, despues se actua. Si el arbol
            // compila a null o las cotas nunca deciden, el salteo daria 0 y un A/B posterior diria
            // "NEUTRO" cuando en realidad seria "no midio nada".
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.CellBoundsProbeMixin",
            "organellium.fill.cellbounds.probe"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.MidTickDrainMixin",
            "organellium.midtick.drain"),
            // RETIRADO 2026-10-18: `DensityFunctionHashCacheMixin` (cache de `hashCode` del arbol).
            // POR QUE NO SIRVE: cacheaba el hash, o sea la MITAD del costo de `computeIfAbsent`
            // (el `equals` contra los candidatos del bucket tambien recursa el subarbol), y lo pagaba
            // con un campo por nodo + 15 mixins. Su techo, ademas, era ~0,01-0,05% del fill: `wrap`
            // se llama una vez por nodo por recorrido y `mapAll` corre ~8 veces por chunk sobre
            // arboles de ~100-500 nodos => 3N lookups, no 98k bloques. Lo reemplaza
            // `NoiseChunkIdentityMapMixin`, que elimina AMBOS terminos con un solo punto de inyeccion.
            // (2026-10-18) Preservacion de IDENTIDAD en `mapAll` (port MIT de FastChunkGen). Devuelve
            // `this` cuando los hijos mapeados no cambiaron => evita una alocacion por nodo por
            // recorrido del arbol. NO arregla el mapa `wrapped` (ya acierta por `equals` estructural):
            // su efecto es SOLO menos basura, y es PEQUENO. Por eso va gateado aparte del hash.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.DensityFunctionIdentityMixin_Clamp",
            "?organellium.df.identity"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.DensityFunctionIdentityMixin_BlendDensity",
            "?organellium.df.identity"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.DensityFunctionIdentityMixin_Noise",
            "?organellium.df.identity"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.DensityFunctionIdentityMixin_Shift",
            "?organellium.df.identity"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.DensityFunctionIdentityMixin_ShiftA",
            "?organellium.df.identity"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.DensityFunctionIdentityMixin_ShiftB",
            "?organellium.df.identity"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.DensityFunctionIdentityMixin_ShiftedNoise",
            "?organellium.df.identity"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.DensityFunctionIdentityMixin_RangeChoice",
            "?organellium.df.identity"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.DensityFunctionIdentityMixin_Spline",
            "?organellium.df.identity"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.DensityFunctionIdentityMixin_WeirdScaledSampler",
            "?organellium.df.identity"),
            // (2026-10-18) Los 6 que faltaban. Estaban bloqueados por tipos package-private que el AT
            // YA exponia: el bloqueo era no haberlo mirado.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.DensityFunctionIdentityMixin_Mapped",
            "?organellium.df.identity"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.DensityFunctionIdentityMixin_Ap2",
            "?organellium.df.identity"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.DensityFunctionIdentityMixin_MulOrAdd",
            "?organellium.df.identity"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.DensityFunctionIdentityMixin_HolderHolder",
            "?organellium.df.identity"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.DensityFunctionIdentityMixin_SplineCoordinate",
            "?organellium.df.identity"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.DensityFunctionIdentityMixin_CubicSplineMultipoint",
            "?organellium.df.identity"),
            // (2026-10-18) Busqueda por IDENTIDAD en el mapa `wrapped` del NoiseChunk.
            // MISMO FLAG que los 16 de identidad a proposito: son UN mecanismo. La identidad garantiza
            // que el mismo nodo logico es el mismo objeto en cada recorrido; el mapa por identidad
            // explota eso para no hashear ni comparar el subarbol (HashMap hacia O(subarbol) en
            // `hashCode` Y en `equals` => O(N^2) por chunk). Con la identidad apagada crearia
            // envoltorios duplicados: correcto pero con trabajo de mas.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.NoiseChunkIdentityMapMixin",
            "?organellium.df.identity"),
            // RETIRADO 2026-10-18: `NoiseChunkWrapMapMixin` (saltear el mapa para nodos no-Marker).
            // POR QUE NO SIRVE: la logica estaba BIEN (verificado en el extract: `wrapNew` devuelve el
            // mismo nodo para todo lo que no sea `Marker`, asi que el mapa guardaba `df -> df`), pero
            // su techo es ~0,01-0,05% del fill: saltea ~3N lookups de HashMap por chunk (N ~100-500
            // nodos), no 98k bloques. Medido: -5,5% con SEM del contraste ~4,5% => 1,2 SEM, o sea
            // indistinguible de ruido. Se puede portar de nuevo si algun dia el cuello vuelve a la
            // CONSTRUCCION del chunk; hoy el cuello es el fill.
            // (2026-10-18) Beardifier por arrays (port MIT de C2ME, adaptado a 1.21.1). `compute`
            // corre UNA VEZ POR BLOQUE y vanilla rebobina dos `ObjectListIterator` por llamada.
            // Coexiste con BeardifierBoundsMixin (ambos HEAD cancelable; las dos respuestas son
            // correctas en cualquier orden). Default OFF hasta medir.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.BeardifierFastComputeMixin",
            "organellium.beardifier.fast"),
            // RETIRADO 2026-10-18: `RandomInstanceRedirectMixin` ⊕ `RandomInstanceRedirectStaticMixin`
            // (RNG no atomico). POR QUE NO SIRVE: los sitios que redirige son FRIOS. Contados en el
            // extract: `ChunkGenerator:495` (1/chunk) ⊕ `NoiseBasedChunkGenerator:285,453` (~2/chunk) ⊕
            // los 4 estaticos de `StructurePlacement` ⊕ `getPotentialStructureChunk` (~decenas/chunk
            // entre ambos). Total ~50 creaciones por chunk a ~10 ns => ~0,001% del fill. Y el RNG
            // CALIENTE ya era no atomico: `RandomSource.create()` (82 usos en el extract) devuelve
            // `SingleThreadedRandomSource` desde 1.21.1. No habia nada que ganar donde duele.
            // (2026-10-18) Reduccion de alocaciones (port MIT de FastChunkGen opts-allocs, 1.21.1).
            // Los dos primeros corren POR BLOQUE en SURFACE. El de `Feature.place` reusa el
            // `FeaturePlaceContext` que vanilla aloca por colocacion. Default OFF hasta medir.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.SequenceRuleArrayMixin",
            "organellium.allocs.reduce"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.MaterialRuleListArrayMixin",
            "organellium.allocs.reduce"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.SequenceRuleSourceFastPathMixin",
            "organellium.allocs.reduce"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.OreFeatureBitSetMixin",
            "organellium.allocs.reduce"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.fastnoise.FeaturePlaceContextPoolMixin",
            "organellium.allocs.reduce"),
            // (2026-10-18) Cache de celdas cuartales uniformes para el biome getter del SURFACE
            // (port MIT de FastChunkGen). El chequeo mira las MISMAS 8 celdas que `BiomeManager.getBiome`
            // considera; si son iguales, el resultado no depende de cual gane. Default OFF hasta medir.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.surface.UniformCellBiomeMixin",
            "organellium.surface.uniformBiome"),
            // [DELTA] 2026-10-20 - SONDA SERVER-SIDE del pipeline de chunks + WATCHDOG de atasco.
            //
            // POR QUE (es la leccion de la semana): el numero que se citaba como "la espera del
            // worldgen" (`received->ready` p50 242ms / p95 3,6s) es de CAUCE = el pipeline de
            // MALLADO DEL CLIENTE (ChunkLifecycleMetrics.recordChunkReceived(ClientLevel...)).
            // Con el se atribuyo al servidor un problema que puede ser del cliente
            // (docs/architecture/worldgen-cuello-2026-10-17.md s9). Y el cuelgue de
            // `MinecraftServer.setInitialSpawn` (build/_jstack_f3.txt) se diagnostico a mano con
            // un jstack: la leccion del propio proyecto es "no gastar corridas cuando la respuesta
            // esta a UN GREP".
            //
            // Estos dos mixins son la version PERMANENTE de esa leccion:
            //   - `MixinServerChunkCacheWait` mide el intervalo del server thread dentro de
            //     `getChunk` (o sea, la espera real) y arranca el watchdog.
            //   - `MixinChunkMapPipelineProbe` cierra la latencia (request -> FULL) en el servidor.
            // Prefijo `?` = KILL-SWITCH (default TRUE): son instrumentos, no features, asi que van
            // encendidos; el switch existe para poder comparar contra el build sin ellos.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.MixinServerChunkCacheWait",
            "?organellium.probe.pipeline"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.MixinChunkMapPipelineProbe",
            "?organellium.probe.pipeline"),
            // El "request" de la sonda: `GenerationChunkHolder.scheduleChunkGenerationTask` con
            // status FULL (UNA vez por chunk pedido). La primera version uso
            // `ChunkMap.scheduleGenerationTask`, que se llama una vez POR CAPA (el status SS de
            // un cuadrado de radio 8 = 289 chunks) => mezclaba poblaciones y la Ley de Little
            // daba DESCUADRE (medido: vuelo=241 vs L=27 predicho).
            Map.entry("team.visceral.organellium.worldgen.mixin.server.MixinGenerationChunkHolderPipeline",
            "?organellium.probe.pipeline"),
            // LA VALVULA (F1 del Corazon, 2026-10-21): el SS en sombra. El status
            // STRUCTURE_REFERENCES exige los STRUCTURE_STARTS de un cuadrado de RADIO 8 (17x17 =
            // 289 chunks) => cada tarea espera al mas lento => LA OLA (p95 server-side = 11,6 s).
            // El SS es PURO (no toca el StructureCheck) => se puede calcular EN SOMBRA, en el chunk
            // del vecino, sin esperar a su holder => el SR del centro deja de depender del status
            // SS de los vecinos. Default OFF (el gate es el flag, SIN prefijo `?`): la paridad la
            // decide el volcado de paridad, no el flag.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.ChunkGeneratorValvulaMixin",
            "organellium.corazon.valvula"),
            // [DELTA] (2026-10-28) ADR-0021 v2 BOMBA: N drains sobre la tarea de vanilla.
            // Gate por bandera: con OFF los mixins NI SE APLICAN (vanilla byte a byte). Con ON
            // el primer arranque ES el test de la inyeccion (defaultRequire 1 => falla ruidoso). (x_x)
            Map.entry("team.visceral.organellium.worldgen.mixin.server.ChunkMapBombaMixin",
            "organellium.pastor.bomba"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.ChunkGenerationTaskCamadaMixin",
            "organellium.pastor.bomba"),
            // [DELTA] (2026-10-28) F0-bis: CENSO de features por tipo (dos nanoTime, sin pilas).
            // SIN prefijo `?`: con la bandera ausente el gate da FALSE y los mixins NI SE APLICAN,
            // asi que el coste es cero de verdad. El `FeaturesProfiler` costaba la MITAD de la
            // tasa (31,1 vs 56,5 ch/s, medido) por muestrear la pila: L5 en estado puro. (^o^)
            Map.entry("team.visceral.organellium.worldgen.mixin.server.ConfiguredFeatureCensoMixin",
            "organellium.features.censo"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.PlacedFeatureCensoMixin",
            "organellium.features.censo"),
            // [DELTA] (2026-10-28) S2/arboles: contadores de I/O del WorldGenRegion (getBlockState,
            // setBlock, getChunk). Mismo criterio SIN `?`: ausente = FALSE = el mixin ni se aplica.
            // Existe porque `ribosome.regionio` (H3) resulto ser una BANDERA FANTASMA sin consumidor:
            // primero se instrumenta, despues se escribe el arreglo. (x_x)
            Map.entry("team.visceral.organellium.worldgen.mixin.server.WorldGenRegionIoCensoMixin",
            "organellium.features.iocenso"),
            // [DELTA] (2026-10-28) 2.3 de la revision: la CAPTURA de bloques estaba siempre aplicada y
            // hacia una lectura de ThreadLocal por cada `setBlock`, aunque nadie capturase. Es coste
            // puro en la ruta mas caliente del worldgen. Gateada: con la bandera apagada NI SE APLICA.
            Map.entry("team.visceral.organellium.worldgen.mixin.server.WorldGenRegionCapturaMixin",
            "organellium.features.captura"),
            // [DELTA] (2026-11-12) Fase 1 de las menas en GPU: el ORACULO corre al lado de
            // vanilla y se comparan las escrituras (difs=0). Diagnostico puro: con la
            // bandera apagada el mixin NI SE APLICA. (o_-)
            Map.entry("team.visceral.organellium.worldgen.mixin.server.OreFeatureSombraMixin",
            "organellium.menas.sombra"),
            // [DELTA] (2026-11-13) INSTRUMENTO para el veredicto: el camino GPU completo
            // (reparto + vaciado por feature) con el DESPACHADOR. Se queda solo si el A/B
            // paga; si no, se vuelve a quitar. (o_-)
            Map.entry("team.visceral.organellium.worldgen.mixin.server.OreFeatureMenasGpuMixin",
            "organellium.menas.gpu"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.PlacedFeatureLoteMixin",
            "organellium.menas.gpu"),
            // [DELTA] (2026-11-13) El EXPERIMENTO del coste: el lote de menas se cierra
            // DENTRO de la decoracion (6,2 vaciados/chunk en vez de 15,1). Reordena el mundo
            // donde mena y otra feature se pisan: el limite del ADR, resuelto alli con clave
            // de orden. Va aparte y apagado. (o_o)
            Map.entry("team.visceral.organellium.worldgen.mixin.server.MenasPorChunkMixin",
            "organellium.menas.porChunk"),
            // [DELTA] (2026-11-13) La sonda del PLAN POR PASO: comprueba si el indice de
            // `setFeatureSeed` indexa la lista del bioma. Diagnostico: si sale KO, el plan
            // por paso no es viable y no se escribe. (o_o)
            Map.entry("team.visceral.organellium.worldgen.mixin.server.WorldgenRandomSemillaMixin",
            "organellium.menas.plan.sonda"),
            Map.entry("team.visceral.organellium.worldgen.mixin.server.PlacedFeaturePlanSondaMixin",
            "organellium.menas.plan.sonda"));

    /**
     * [DELTA] Gate por flag de runtime. Loguea SIEMPRE (aplicado o no): sin esta senal, un
     * resultado NEUTRAL y "el mixin nunca se aplico" son indistinguibles.
     *
     * <p><b>OJO: el gate efectivo vive aca (getMixins), NO en shouldApplyMixin.</b> Los
     * mixins que el plugin agrega via getMixins() no pasan por shouldApplyMixin -
     * verificado 2026-09-21: la linea [MixinGate] puesta ahi jamas aparecio, y los dos A/B
     * de S1 dieron "neutral" con AMBOS lados corriendo el mixin (codigo identico). Es la
     * misma clase de bug que los 23 flags, un piso mas arriba.</p>
     */
    private boolean isFlagGateEnabled(String mixin) {
        String flag = FLAG_GATED_MIXINS.get(this.mixinPackagePrefix + mixin);
        if (flag == null) {
            return true;
        }
        // REGLA VACIA = SIEMPRE ENCENDIDO. Se usa para los mixins de CONTRATO PURO (accessors que solo
        // agregan getters y no cambian comportamiento). Gatearlos por consumidor es fragil: enumerar a
        // los consumidores se rompe en cuanto aparece uno nuevo, y el sintoma es un ClassCastException
        // en plena generacion (paso DOS veces: F1b.27 y F1b.30). Un contrato puro no tiene por que
        // apagarse nunca.
        if (flag.isEmpty()) {
            String simple = mixin.substring(mixin.lastIndexOf('.') + 1);
            this.logger.info("[MixinGate] {} APLICADO (contrato puro, sin gate)", simple);
            return true;
        }
        boolean on = evaluateFlag(flag);
        String simple = mixin.substring(mixin.lastIndexOf('.') + 1);
        this.logger.info("[MixinGate] {} {} (flag {}={})",
                simple, on ? "APLICADO" : "NO APLICADO", flag, on);
        return on;
    }

    /**
     * Evalua UNA regla de flag, con OR por `|`. Compartida por el gate y por el reporte a proposito:
     * si divergen, el log MIENTE (el gate dice aplicado y el reporte dice false) — y un log que miente
     * es justo la clase de problema que este proyecto paga caro (^o^)
     */
    private static boolean evaluateFlag(String flag) {
        if (flag.indexOf('|') >= 0) {
            for (String part : flag.split("\\|")) {
                if (evaluateFlag(part.trim())) {
                    return true;
                }
            }
            return false;
        }
        // [DELTA] (2026-10-18) PREFIJO `?` = KILL-SWITCH (default TRUE).
        //
        // POR QUE EXISTE: el gate usa `Boolean.getBoolean` => AUSENTE = FALSE, mientras el codigo
        // suele leer el flag con `parseBoolean(getProperty(f, "true"))` => AUSENTE = TRUE. Son
        // defaults OPUESTOS, y el gate decide PRIMERO. Un flag declarado "default ON en el codigo"
        // cuyo mixin este gateado con `Boolean.getBoolean` queda APAGADO en produccion si nadie lo
        // pasa a mano. Medido hoy: `organellium.fill.vector` (declarado default-ON, en el STACK) esta
        // gateado asi => estaba OFF. El patron CORRECTO ya lo usan `ferrumius.enabled` y
        // `threading.features.lock`: SIN entrada en el gate (el mixin siempre aplica) y el flag se
        // lee en el codigo. `?flag` da lo mismo sin mover la logica al codigo. (o^_^o)
        if (flag.startsWith("?")) {
            return Boolean.parseBoolean(System.getProperty(flag.substring(1), "true"));
        }
        return Boolean.getBoolean(flag);
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        // El gate por flag vive en getMixins() -> isFlagGateEnabled. Aca no se puede gatear:
        // los mixins agregados por el plugin via getMixins() no pasan por este metodo.
        return true;
    }

    private boolean isMixinEnabled(String mixin) {
        MixinOption option = this.config.getEffectiveOptionForMixin(mixin);

        if (option == null) {
            // Missing modcompat options are fine
            if(!mixin.startsWith("modcompat.")) {
                this.logger.error("No rules matched mixin '{}', treating as foreign and disabling!", mixin);
            }

            return false;
        }

        if (option.isOverridden()) {
            String source = "[unknown]";

            if (option.isUserDefined()) {
                source = "user configuration";
            } else if (option.isModDefined()) {
                source = "mods [" + String.join(", ", option.getDefiningMods()) + "]";
            }

            if (option.isEnabled()) {
                this.logger.warn("Force-enabling mixin '{}' as rule '{}' (added by {}) enables it", mixin,
                        option.getName(), source);
            } else {
                this.logger.warn("Force-disabling mixin '{}' as rule '{}' (added by {}) disables it and children", mixin,
                        option.getName(), source);
            }
        }

        return option.isEnabled();
    }
    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {

    }

    private static String mixinClassify(Path baseFolder, Path path) {
        try {
            String className = baseFolder.relativize(path).toString().replace('/', '.').replace('\\', '.');
            return className.substring(0, className.length() - 6);
        } catch(RuntimeException e) {
            throw new IllegalStateException("Error relativizing " + path + " to " + baseFolder, e);
        }
    }

    @Override
    public List<String> getMixins() {
        ModFileInfo modFileInfo = FMLLoader.getLoadingModList().getModFileById(MOD_ID);

        if (modFileInfo == null) {
            // Probably a load error
            logger.error("Could not find organellium mod, there is likely a dependency error. Skipping mixin application.");
            return null;
        }

        ModFile modFile = modFileInfo.getFile();
        // R3: el dominio de ESTE config decide todo. `render` es cliente: en un server dedicado
        // sus targets (net.minecraft.client.*) no existen, asi que el config entero no aporta nada.
        boolean isClient = FMLLoader.getDist() == Dist.CLIENT;
        if (CLIENT_DOMAIN.equals(this.domain) && !isClient) {
            this.logger.info("[R3] dominio render en server dedicado: 0 mixins (targets de cliente)");
            return new ArrayList<>();
        }

        Path domainRoot = modFile.findResource("team", "visceral", "organellium", this.domain, "mixin");
        if (!Files.exists(domainRoot)) {
            this.logger.error("[R3] no existe el arbol del dominio {}: {}", this.domain, domainRoot);
            return new ArrayList<>();
        }
        Path domainRootAbs = domainRoot.toAbsolutePath();

        Set<String> possibleMixinClasses = new HashSet<>();
        try (Stream<Path> mixinStream = Files.find(domainRootAbs, Integer.MAX_VALUE,
                (path, attrs) -> attrs.isRegularFile() && path.getFileName().toString().endsWith(".class"))) {
            mixinStream
                    .map(Path::toAbsolutePath)
                    .filter(MixinClassValidator::isMixinClass)
                    // [DELTA] M2: con backend=vulkan, apagar el camino GL (Volcanic reemplaza
                    // todo el renderer - doble dueno de un target = crash). Solo afecta a render.
                    .filter(path -> !isVulkanBackend() || !isGlPathMixin(path, domainRootAbs))
                    .map(path -> mixinClassify(domainRootAbs, path))
                    .filter(this::isMixinEnabled)
                    .filter(this::isFlagGateEnabled)
                    .forEach(possibleMixinClasses::add);
        } catch (IOException e) {
            e.printStackTrace();
        }

        List<String> result = new ArrayList<>(possibleMixinClasses);
        // [DELTA] Diagnostico inequivoco: sin esto, "el mixin no se aplico" y "el mixin no
        // estaba en la lista" son indistinguibles. Solo se reportan los flags de ESTE dominio.
        for (Map.Entry<String, String> e : FLAG_GATED_MIXINS.entrySet()) {
            String fqn = e.getKey();
            if (!fqn.startsWith(this.mixinPackagePrefix)) {
                continue;
            }
            String relative = fqn.substring(this.mixinPackagePrefix.length());
            String simple = fqn.substring(fqn.lastIndexOf('.') + 1);
            this.logger.info("[MixinGate] {} en lista final: {} (flag {}={})",
                    simple, result.contains(relative), e.getValue(),
                    evaluateFlag(e.getValue()));
        }
        this.logger.info("Mixin list: {} clase(s) [dominio {}]", result.size(), this.domain);
        return result;
    }

    /**
     * [DELTA] M2 (2026-10-12): true si el backend efectivo es vulkan (flag de sesion
     * organellium.render.backend, default vulkan desde 2026-11-15; `=gl` = camino legacy).
     */
    private static boolean isVulkanBackend() {
        return "vulkan".equalsIgnoreCase(Backend.actual());
    }

    private static boolean isGlPathMixin(Path classPath, Path rootPath) {
        Path relative = rootPath.relativize(classPath);
        String relativeStr = relative.toString().replace('\\', '/');
        for (String prefix : GL_PATH_PREFIXES) {
            if (relativeStr.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {

    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        if(targetClassName.startsWith("team.visceral.organellium.")) {
            AnnotationProcessingEngine.processClass(targetClass);
        }
    }
}
