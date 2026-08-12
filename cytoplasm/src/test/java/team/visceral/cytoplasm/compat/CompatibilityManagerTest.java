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
}
