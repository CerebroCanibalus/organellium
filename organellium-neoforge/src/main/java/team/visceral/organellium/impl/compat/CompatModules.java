package team.visceral.organellium.impl.compat;

import team.visceral.cytoplasm.compat.CompatibilityManager;

import java.util.List;

/**
 * Registry of Organellium modules for the unified Cytoplasm compatibility manager.
 *
 * <p>Consolidates the KNOWN_MODS previously duplicated in {@code CauceCompatibilityManager}
 * and {@code RenderCompatibilityManager} (2026-08-12: ~99% copy-paste between the two).
 * The Engine module is pre-registered so F8 can extend it with worldgen-specific conflicts.</p>
 */
// [DELTA] — F7: registro de módulos del CompatibilityManager unificado.
final class CompatModules {
    private CompatModules() {
    }

    static CompatibilityManager.CompatModule cauce() {
        return new CompatibilityManager.CompatModule("cauce", List.of(
                // Mods that replace the client chunk storage or lifecycle
                new CompatibilityManager.KnownMod("c2me", CompatibilityManager.CompatibilityLevel.BLOCKING,
                        "C2ME replaces the client chunk cache and chunk lifecycle. Running Cauce alongside it is unsupported."),
                new CompatibilityManager.KnownMod("bobby", CompatibilityManager.CompatibilityLevel.BLOCKING,
                        "Bobby injects fake chunks into the client chunk cache. Cauce snapshots would include unloaded data."),

                // Mods that replace the chunk render pipeline
                new CompatibilityManager.KnownMod("nvidium", CompatibilityManager.CompatibilityLevel.BLOCKING,
                        "Nvidium replaces the chunk renderer with a GPU-driven pipeline. Cauce cannot integrate with it."),
                new CompatibilityManager.KnownMod("distanthorizons", CompatibilityManager.CompatibilityLevel.BLOCKING,
                        "Distant Horizons replaces the distant chunk rendering system. Cauce is incompatible with its LOD pipeline."),
                new CompatibilityManager.KnownMod("voxy", CompatibilityManager.CompatibilityLevel.BLOCKING,
                        "Voxy replaces the chunk rendering system with a voxel LOD engine. Cauce is incompatible with it."),

                // Mods that deeply modify the light engine (snapshots include light data)
                new CompatibilityManager.KnownMod("starlight", CompatibilityManager.CompatibilityLevel.BLOCKING,
                        "Starlight replaces the light engine. Cauce section snapshots may capture incompatible light state."),

                // Shader mods: usually coexist but may reduce Cauce benefits or cause visual issues
                new CompatibilityManager.KnownMod("iris", CompatibilityManager.CompatibilityLevel.WARNING,
                        "Iris shaders may bypass some Cauce optimisations or cause translucency issues."),
                new CompatibilityManager.KnownMod("oculus", CompatibilityManager.CompatibilityLevel.WARNING,
                        "Oculus shaders may bypass some Cauce optimisations or cause translucency issues."),

                // General-purpose optimisers that touch client chunks
                new CompatibilityManager.KnownMod("lithium", CompatibilityManager.CompatibilityLevel.WARNING,
                        "Lithium may modify chunk access patterns. Monitor for unexpected behaviour."),
                new CompatibilityManager.KnownMod("ferritecore", CompatibilityManager.CompatibilityLevel.WARNING,
                        "FerriteCore changes blockstate memory layout. Cauce snapshots remain safe but are less tested.")
        ));
    }

    static CompatibilityManager.CompatModule indirectDraw() {
        return new CompatibilityManager.CompatModule("indirect_draw", List.of(
                // Mods that replace the chunk render pipeline entirely
                new CompatibilityManager.KnownMod("nvidium", CompatibilityManager.CompatibilityLevel.BLOCKING,
                        "Nvidium replaces the chunk renderer with a GPU-driven pipeline. Indirect draw cannot integrate with it."),
                new CompatibilityManager.KnownMod("distanthorizons", CompatibilityManager.CompatibilityLevel.BLOCKING,
                        "Distant Horizons replaces distant chunk rendering. Indirect draw is incompatible with its LOD pipeline."),
                new CompatibilityManager.KnownMod("voxy", CompatibilityManager.CompatibilityLevel.BLOCKING,
                        "Voxy replaces the chunk rendering system with a voxel LOD engine. Indirect draw is incompatible with it."),

                // Shader mods: usually coexist but may bypass or conflict with our SSBO/state
                new CompatibilityManager.KnownMod("iris", CompatibilityManager.CompatibilityLevel.WARNING,
                        "Iris shaders may bypass Organellium's terrain pipeline. Monitor for visual issues."),
                new CompatibilityManager.KnownMod("oculus", CompatibilityManager.CompatibilityLevel.WARNING,
                        "Oculus shaders may bypass Organellium's terrain pipeline. Monitor for visual issues.")
        ));
    }

    /**
     * Engine module (F8). Pre-registered with known worldgen-related conflicts.
     * The {@code affectedSubPart} enables localized compatibility: a conflict disables
     * only e.g. {@code worldgen.structures}, not the whole engine.
     */
    static CompatibilityManager.CompatModule engine() {
        return new CompatibilityManager.CompatModule("engine", List.of(
                // Worldgen engines that would conflict with parallel chunk scheduling
                new CompatibilityManager.KnownMod("c2me", CompatibilityManager.CompatibilityLevel.BLOCKING,
                        "C2ME replaces the chunk scheduler and light engine. Running the Engine alongside it duplicates the work."),
                new CompatibilityManager.KnownMod("fastchunkloading", CompatibilityManager.CompatibilityLevel.WARNING,
                        "FastChunkLoading changes chunk loading behaviour. Monitor for scheduling edge cases."),
                new CompatibilityManager.KnownMod("starlight", CompatibilityManager.CompatibilityLevel.BLOCKING,
                        "Starlight replaces the vanilla light engine. The Engine's light pipeline would conflict.")
        ), "worldgen.scheduler");
    }
}
