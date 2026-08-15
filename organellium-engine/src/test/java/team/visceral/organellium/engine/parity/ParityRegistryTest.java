package team.visceral.organellium.engine.parity;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ParityRegistry tests (F8.3b) — pure registry: defaults, register/exclude/
 * include, config CSV parsing.
 */
class ParityRegistryTest {

    @Test
    void defaultsCoverVanillaDimensions() {
        ParityRegistry registry = new RegistryHarness().registry;
        assertTrue(registry.shouldCheck("minecraft:overworld"));
        assertTrue(registry.shouldCheck("minecraft:the_nether"));
        assertTrue(registry.shouldCheck("minecraft:the_end"));
        assertEquals(3, registry.activeProfiles().size());
    }

    @Test
    void registerAddsModdedDimension() {
        ParityRegistry registry = new RegistryHarness().registry;
        registry.register(new ParityProfile("modid:dim", 42L, 1, -2, 4));
        assertTrue(registry.shouldCheck("modid:dim"));
        ParityProfile p = registry.get("modid:dim");
        assertNotNull(p);
        assertEquals(42L, p.seed());
        assertEquals(1, p.chunkX());
        assertEquals(-2, p.chunkZ());
    }

    @Test
    void excludeFiltersWithoutRemovingProfile() {
        ParityRegistry registry = new RegistryHarness().registry;
        registry.exclude("minecraft:the_end");
        assertFalse(registry.shouldCheck("minecraft:the_end"));
        // Profile still present (excludes are a filter).
        assertNotNull(registry.get("minecraft:the_end"));
        assertEquals(2, registry.activeProfiles().size());
        assertTrue(registry.excludedKeys().contains("minecraft:the_end"));
    }

    @Test
    void includeReactivatesExcludedDimension() {
        ParityRegistry registry = new RegistryHarness().registry;
        registry.exclude("minecraft:the_nether");
        registry.include("minecraft:the_nether");
        assertTrue(registry.shouldCheck("minecraft:the_nether"));
        assertTrue(registry.excludedKeys().isEmpty());
    }

    @Test
    void registerClearsExclusion() {
        ParityRegistry registry = new RegistryHarness().registry;
        registry.exclude("modid:dim");
        registry.register(new ParityProfile("modid:dim", 7L, 0, 0, 4));
        assertTrue(registry.shouldCheck("modid:dim"));
    }

    @Test
    void configCsvAddsAndExcludes() {
        ParityRegistry registry = new RegistryHarness().registry;
        registry.applyConfigCsv("+modid:a,-minecraft:the_end,+modid:b");
        assertTrue(registry.shouldCheck("modid:a"));
        assertTrue(registry.shouldCheck("modid:b"));
        assertFalse(registry.shouldCheck("minecraft:the_end"));
        assertEquals(4, registry.activeProfiles().size());
    }

    @Test
    void configCsvBareKeyEnsuresPresence() {
        ParityRegistry registry = new RegistryHarness().registry;
        registry.applyConfigCsv("modid:bare");
        assertTrue(registry.shouldCheck("modid:bare"));
    }

    @Test
    void configCsvBlankIsNoop() {
        ParityRegistry registry = new RegistryHarness().registry;
        registry.applyConfigCsv(null);
        registry.applyConfigCsv("  ");
        assertEquals(3, registry.activeProfiles().size());
    }

    @Test
    void profileValidationRejectsEmptyKey() {
        assertThrows(IllegalArgumentException.class,
            () -> new ParityProfile("", 1L, 0, 0, 4));
        assertThrows(NullPointerException.class,
            () -> new ParityProfile(null, 1L, 0, 0, 4));
    }

    @Test
    void profileValidationRejectsNonPositiveStep() {
        assertThrows(IllegalArgumentException.class,
            () -> new ParityProfile("modid:dim", 1L, 0, 0, 0));
        assertThrows(IllegalArgumentException.class,
            () -> new ParityProfile("modid:dim", 1L, 0, 0, -3));
    }

    @Test
    void describeIsReadable() {
        ParityProfile p = new ParityProfile("minecraft:overworld", 1024L, 0, 0, 4);
        assertTrue(p.describe().contains("minecraft:overworld"));
        assertTrue(p.describe().contains("seed=1024"));
    }

    /** Fresh registry per test (the singleton carries state across tests). */
    private static final class RegistryHarness {
        final ParityRegistry registry = new ParityRegistry(true);
    }
}
