package team.visceral.cytoplasm.compat;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link CompatibilityManager} — the unified compat core (F7).
 * Invariants: blocking conflicts disable whole modules; localized sub-part conflicts
 * only restrict the sub-part; warnings never disable; force override bypasses everything.
 */
class CompatibilityManagerTest {

    private static CompatibilityManager managerWith(Set<String> loaded, boolean force) {
        var manager = new CompatibilityManager(loaded::contains, force);
        manager.registerModule(new CompatibilityManager.CompatModule("worldgen", List.of(
                new CompatibilityManager.KnownMod("c2me", CompatibilityManager.CompatibilityLevel.BLOCKING,
                        "C2ME replaces the chunk scheduler."),
                new CompatibilityManager.KnownMod("lithium", CompatibilityManager.CompatibilityLevel.WARNING,
                        "Lithium may touch chunk access.")
        )));
        // Localized module: c2me only affects the "worldgen.scheduler" sub-part.
        manager.registerModule(new CompatibilityManager.CompatModule("worldgen_scheduler", List.of(
                new CompatibilityManager.KnownMod("c2me", CompatibilityManager.CompatibilityLevel.BLOCKING,
                        "C2ME replaces the chunk scheduler.")
        ), "worldgen.scheduler"));
        manager.registerModule(new CompatibilityManager.CompatModule("render", List.of(
                new CompatibilityManager.KnownMod("nvidium", CompatibilityManager.CompatibilityLevel.BLOCKING,
                        "Nvidium replaces the chunk renderer.")
        )));
        return manager;
    }

    @Test
    void blockingDisablesWholeModule() {
        var manager = managerWith(Set.of("c2me"), false);
        assertFalse(manager.isModuleCompatible("worldgen"));
        assertTrue(manager.isModuleCompatible("render")); // nvidium not loaded
    }

    @Test
    void localizedConflictOnlyBlocksSubPart() {
        var manager = managerWith(Set.of("c2me"), false);
        // worldgen_scheduler has a localized sub-part: the module itself is allowed,
        // only its sub-part is blocked.
        assertTrue(manager.isModuleCompatible("worldgen_scheduler"));
        assertEquals("worldgen.scheduler", manager.blockedSubPart("worldgen_scheduler"));
        assertNull(manager.blockedSubPart("render"));
    }

    @Test
    void warningNeverDisables() {
        var manager = managerWith(Set.of("lithium"), false);
        assertTrue(manager.isModuleCompatible("worldgen"));
    }

    @Test
    void forceOverrideBypassesBlocking() {
        var manager = managerWith(Set.of("c2me", "nvidium"), true);
        assertTrue(manager.isModuleCompatible("worldgen"));
        assertTrue(manager.isModuleCompatible("render"));
        assertNull(manager.blockedSubPart("worldgen_scheduler"));
        assertTrue(manager.isForced());
    }

    @Test
    void scanReportsIssuesWithSubPart() {
        var manager = managerWith(Set.of("c2me", "lithium"), false);
        var issues = manager.scan();
        // c2me aparece en 2 módulos (worldgen + worldgen_scheduler) + lithium en worldgen = 3
        assertEquals(3, issues.size());
        assertTrue(issues.stream().anyMatch(i -> i.modId().equals("c2me")
                && i.moduleId().equals("worldgen")
                && i.level() == CompatibilityManager.CompatibilityLevel.BLOCKING
                && i.subPart() == null));
        assertTrue(issues.stream().anyMatch(i -> i.modId().equals("c2me")
                && i.moduleId().equals("worldgen_scheduler")
                && i.subPart() != null));
        assertTrue(issues.stream().anyMatch(i -> i.modId().equals("lithium")
                && i.level() == CompatibilityManager.CompatibilityLevel.WARNING));
    }

    @Test
    void reportIsHumanReadable() {
        var manager = managerWith(Set.of(), false);
        assertTrue(manager.report().contains("no known conflicts"));
        var manager2 = managerWith(Set.of("c2me"), false);
        assertTrue(manager2.report().contains("c2me"));
        assertTrue(manager2.report().contains("BLOCKING"));
    }

    // ----------------------------------------------------------------------
    // FASE 2.5 — per-sub-part blocking checks (multiplayer-first compat).
    // ----------------------------------------------------------------------

    /**
     * FASE 2.5 — helper that registers two engine sub-modules with distinct
     * affectedSubPart values: one for threading (Lithium), one for light (Starlight).
     */
    private static CompatibilityManager managerFase25(Set<String> loaded, boolean force) {
        var manager = new CompatibilityManager(loaded::contains, force);
        // engine.worldgen.threading sub-part
        manager.registerModule(new CompatibilityManager.CompatModule("engine", List.of(
                new CompatibilityManager.KnownMod("lithium", CompatibilityManager.CompatibilityLevel.BLOCKING,
                        "Lithium modifies chunk access patterns.")
        ), "worldgen.threading"));
        // engine.worldgen.light sub-part
        manager.registerModule(new CompatibilityManager.CompatModule("engine", List.of(
                new CompatibilityManager.KnownMod("starlight", CompatibilityManager.CompatibilityLevel.BLOCKING,
                        "Starlight replaces the light engine.")
        ), "worldgen.light"));
        return manager;
    }

    @Test
    void fase25LithiumBlocksThreadingSubPart() {
        var manager = managerFase25(Set.of("lithium"), false);
        // The module is fine (only sub-part is blocked)
        assertTrue(manager.isModuleCompatible("engine"));
        // The threading sub-part is blocked
        assertTrue(manager.isSubPartBlocked("engine", "worldgen.threading"));
        // The light sub-part is NOT blocked (Starlight not present)
        assertFalse(manager.isSubPartBlocked("engine", "worldgen.light"));
    }

    @Test
    void fase25StarlightBlocksLightSubPart() {
        var manager = managerFase25(Set.of("starlight"), false);
        assertTrue(manager.isModuleCompatible("engine"));
        assertFalse(manager.isSubPartBlocked("engine", "worldgen.threading"));
        assertTrue(manager.isSubPartBlocked("engine", "worldgen.light"));
    }

    @Test
    void fase25BothModsBlockBothSubParts() {
        var manager = managerFase25(Set.of("lithium", "starlight"), false);
        assertTrue(manager.isModuleCompatible("engine"));
        assertTrue(manager.isSubPartBlocked("engine", "worldgen.threading"));
        assertTrue(manager.isSubPartBlocked("engine", "worldgen.light"));
        // allBlockedSubParts returns both
        var all = manager.allBlockedSubParts("engine");
        assertEquals(2, all.size());
        assertTrue(all.contains("worldgen.threading"));
        assertTrue(all.contains("worldgen.light"));
    }

    @Test
    void fase25ForceModeShortCircuitsSubPartBlock() {
        var manager = managerFase25(Set.of("lithium", "starlight"), true);
        assertTrue(manager.isModuleCompatible("engine"));
        // forceOverride=true -> NO sub-parts blocked
        assertFalse(manager.isSubPartBlocked("engine", "worldgen.threading"));
        assertFalse(manager.isSubPartBlocked("engine", "worldgen.light"));
        assertTrue(manager.allBlockedSubParts("engine").isEmpty());
    }

    @Test
    void fase25UnknownSubPartIsNotBlocked() {
        var manager = managerFase25(Set.of("lithium"), false);
        assertFalse(manager.isSubPartBlocked("engine", "worldgen.something_else"));
        assertFalse(manager.isSubPartBlocked("engine", null));
    }

    @Test
    void fase25AllBlockedSubPartsReturnsEmptyWhenNoConflicts() {
        var manager = managerFase25(Set.of(), false);
        assertTrue(manager.allBlockedSubParts("engine").isEmpty());
    }

    @Test
    void fase25ReportIncludesAllSubPartIssues() {
        var manager = managerFase25(Set.of("lithium", "starlight"), false);
        String report = manager.report();
        // Both mods' sub-parts must appear in the report
        assertTrue(report.contains("lithium"));
        assertTrue(report.contains("starlight"));
        assertTrue(report.contains("worldgen.threading"));
        assertTrue(report.contains("worldgen.light"));
        // BLOCKING shown twice (one per mod)
        long blockingCount = report.lines()
                .filter(line -> line.contains("BLOCKING"))
                .count();
        assertEquals(2, blockingCount);
    }
}
