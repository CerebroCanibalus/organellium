// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.engine.bridge;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import team.visceral.cytoplasm.scheduler.executor.AsyncTask;
import team.visceral.cytoplasm.scheduler.ticket.TicketType;
import team.visceral.cytoplasm.scheduler.util.Cancellable;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for FASE 2.2 — CytoplasmChunkStatus interface + ChunkPhaseRegistry.
 *
 * <p>Pure JUnit (no Minecraft). Verifies:
 * <ul>
 *   <li>CytoplasmChunkStatus metadata contract (name, vanillaPriority, lane)</li>
 *   <li>Default impl behavior (isParallelizable, dependsOn)</li>
 *   <li>ChunkPhaseRegistry register / unregister / get / all</li>
 *   <li>registerDefaults sets up the documented vanilla phase set</li>
 *   <li>Thread-safe concurrent registration</li>
 *   <li>report() output format</li>
 * </ul>
 */
class CytoplasmChunkStatusTest {

    private ChunkPhaseRegistry registry;

    @BeforeEach
    void setUp() {
        registry = ChunkPhaseRegistry.getInstance();
        registry.clear();
    }

    @Test
    void registryIsSingleton() {
        ChunkPhaseRegistry a = ChunkPhaseRegistry.getInstance();
        ChunkPhaseRegistry b = ChunkPhaseRegistry.getInstance();
        assertSame(a, b, "registry is singleton");
    }

    @Test
    void rejectsNullStatus() {
        assertThrows(IllegalArgumentException.class,
                () -> registry.register(null));
    }

    @Test
    void rejectsStatusWithEmptyName() {
        CytoplasmChunkStatus<Object> bad = new CytoplasmChunkStatus<>() {
            @Override public String name() { return ""; }
            @Override public int vanillaPriority() { return 0; }
            @Override public AsyncTask.Lane preferredLane() { return AsyncTask.Lane.BUILD; }
            @Override public CompletableFuture<Void> upgrade(Object ctx, Cancellable c) {
                return CompletableFuture.completedFuture(null);
            }
            @Override public TicketType ticketTypeForDependencies() { return TicketType.DEPENDENCY; }
        };
        assertThrows(IllegalArgumentException.class, () -> registry.register(bad));
    }

    @Test
    void rejectsStatusWithNullName() {
        CytoplasmChunkStatus<Object> bad = new CytoplasmChunkStatus<>() {
            @Override public String name() { return null; }
            @Override public int vanillaPriority() { return 0; }
            @Override public AsyncTask.Lane preferredLane() { return AsyncTask.Lane.BUILD; }
            @Override public CompletableFuture<Void> upgrade(Object ctx, Cancellable c) {
                return CompletableFuture.completedFuture(null);
            }
            @Override public TicketType ticketTypeForDependencies() { return TicketType.DEPENDENCY; }
        };
        assertThrows(IllegalArgumentException.class, () -> registry.register(bad));
    }

    @Test
    void registerStoresAndRetrievesByName() {
        ChunkPhaseRegistry.DefaultChunkPhase biomes = new ChunkPhaseRegistry.DefaultChunkPhase(
                "BIOMES", 2, AsyncTask.Lane.GPU, true, Set.of());
        assertTrue(registry.register(biomes));
        assertSame(biomes, registry.get("BIOMES"));
        assertEquals(1, registry.size());
    }

    @Test
    void registerIsIdempotentReplacesOnSecondCall() {
        ChunkPhaseRegistry.DefaultChunkPhase first = new ChunkPhaseRegistry.DefaultChunkPhase(
                "NOISE", 3, AsyncTask.Lane.GPU, true, Set.of("BIOMES"));
        ChunkPhaseRegistry.DefaultChunkPhase second = new ChunkPhaseRegistry.DefaultChunkPhase(
                "NOISE", 3, AsyncTask.Lane.BUILD, true, Set.of("BIOMES"));
        assertTrue(registry.register(first));
        assertFalse(registry.register(second),
                "second register returns false (replacement, not new)");
        assertSame(second, registry.get("NOISE"),
                "second register replaces first");
        assertEquals(AsyncTask.Lane.BUILD, registry.get("NOISE").preferredLane());
    }

    @Test
    void getByVanillaPriorityReturnsRegisteredStatus() {
        ChunkPhaseRegistry.DefaultChunkPhase status = new ChunkPhaseRegistry.DefaultChunkPhase(
                "SURFACE", 4, AsyncTask.Lane.BUILD, true, Set.of("NOISE"));
        registry.register(status);
        assertSame(status, registry.getByVanillaPriority(4));
        assertNull(registry.getByVanillaPriority(99));
    }

    @Test
    void unregisterRemovesByName() {
        ChunkPhaseRegistry.DefaultChunkPhase status = new ChunkPhaseRegistry.DefaultChunkPhase(
                "LIGHT", 8, AsyncTask.Lane.BUILD, false, Set.of());
        registry.register(status);
        assertTrue(registry.unregister("LIGHT"));
        assertNull(registry.get("LIGHT"));
        assertFalse(registry.unregister("LIGHT"), "double unregister returns false");
    }

    @Test
    void allReturnsImmutableSnapshot() {
        registry.register(new ChunkPhaseRegistry.DefaultChunkPhase(
                "BIOMES", 2, AsyncTask.Lane.GPU, true, Set.of()));
        registry.register(new ChunkPhaseRegistry.DefaultChunkPhase(
                "NOISE", 3, AsyncTask.Lane.GPU, true, Set.of("BIOMES")));
        List<CytoplasmChunkStatus<?>> snap = registry.all();
        assertEquals(2, snap.size());
        assertThrows(UnsupportedOperationException.class,
                () -> snap.add(new ChunkPhaseRegistry.DefaultChunkPhase(
                        "FAKE", 99, AsyncTask.Lane.BUILD, false, Set.of())),
                "snapshot must be immutable");
    }

    @Test
    void namesReturnsImmutableSet() {
        registry.register(new ChunkPhaseRegistry.DefaultChunkPhase(
                "BIOMES", 2, AsyncTask.Lane.GPU, true, Set.of()));
        Set<String> names = registry.names();
        assertTrue(names.contains("BIOMES"));
        assertThrows(UnsupportedOperationException.class,
                () -> names.add("FAKE"));
    }

    @Test
    void defaultChunkPhaseMetadataContract() {
        ChunkPhaseRegistry.DefaultChunkPhase phase = new ChunkPhaseRegistry.DefaultChunkPhase(
                "FEATURES", 6, AsyncTask.Lane.BUILD, true, Set.of("SURFACE"));
        assertEquals("FEATURES", phase.name());
        assertEquals(6, phase.vanillaPriority());
        assertEquals(AsyncTask.Lane.BUILD, phase.preferredLane());
        assertTrue(phase.isParallelizable());
        assertEquals(Set.of("SURFACE"), phase.dependsOn());
    }

    @Test
    void defaultUpgradeReturnsCompletedFuture() {
        ChunkPhaseRegistry.DefaultChunkPhase phase = new ChunkPhaseRegistry.DefaultChunkPhase(
                "TEST", 99, AsyncTask.Lane.BUILD, false, Set.of());
        CompletableFuture<Void> result = phase.upgrade(null, new Cancellable());
        assertNotNull(result);
        assertTrue(result.isDone());
        assertFalse(result.isCompletedExceptionally());
    }

    @Test
    void defaultTicketTypeIsDependency() {
        ChunkPhaseRegistry.DefaultChunkPhase phase = new ChunkPhaseRegistry.DefaultChunkPhase(
                "TEST", 99, AsyncTask.Lane.BUILD, false, Set.of());
        assertEquals(TicketType.DEPENDENCY, phase.ticketTypeForDependencies());
        assertEquals(TicketType.DEPENDENCY, phase.defaultTicketType());
    }

    @Test
    void dependsOnReturnsImmutableSet() {
        ChunkPhaseRegistry.DefaultChunkPhase phase = new ChunkPhaseRegistry.DefaultChunkPhase(
                "SURFACE", 4, AsyncTask.Lane.BUILD, true, Set.of("BIOMES", "NOISE"));
        Set<String> deps = phase.dependsOn();
        assertThrows(UnsupportedOperationException.class,
                () -> deps.add("FAKE"));
    }

    @Test
    void isParallelizableDefaultsToFalse() {
        CytoplasmChunkStatus<Object> custom = new CytoplasmChunkStatus<>() {
            @Override public String name() { return "TEST"; }
            @Override public int vanillaPriority() { return 99; }
            @Override public AsyncTask.Lane preferredLane() { return AsyncTask.Lane.BUILD; }
            @Override public CompletableFuture<Void> upgrade(Object ctx, Cancellable c) {
                return CompletableFuture.completedFuture(null);
            }
            @Override public TicketType ticketTypeForDependencies() { return TicketType.DEPENDENCY; }
        };
        assertFalse(custom.isParallelizable(), "default isParallelizable must be false (conservative)");
        assertTrue(custom.dependsOn().isEmpty(), "default dependsOn must be empty");
    }

    @Test
    void registerDefaultsSetsUpVanillaPhases() {
        registry.registerDefaults();
        assertEquals(6, registry.size());
        // Verify the documented phase set
        assertNotNull(registry.get("STRUCTURE_STARTS"));
        assertNotNull(registry.get("BIOMES"));
        assertNotNull(registry.get("NOISE"));
        assertNotNull(registry.get("SURFACE"));
        assertNotNull(registry.get("CARVERS"));
        assertNotNull(registry.get("FEATURES"));
        // Verify lane routing
        assertEquals(AsyncTask.Lane.GPU, registry.get("BIOMES").preferredLane());
        assertEquals(AsyncTask.Lane.GPU, registry.get("NOISE").preferredLane());
        assertEquals(AsyncTask.Lane.BUILD, registry.get("SURFACE").preferredLane());
        assertEquals(AsyncTask.Lane.BUILD, registry.get("FEATURES").preferredLane());
        // Verify dependencies
        assertEquals(Set.of("STRUCTURE_STARTS"), registry.get("BIOMES").dependsOn());
        assertEquals(Set.of("BIOMES"), registry.get("NOISE").dependsOn());
        assertEquals(Set.of("NOISE"), registry.get("SURFACE").dependsOn());
        assertEquals(Set.of("SURFACE"), registry.get("CARVERS").dependsOn());
        assertEquals(Set.of("SURFACE"), registry.get("FEATURES").dependsOn());
    }

    @Test
    void registerDefaultsOverwritesExisting() {
        // Pre-register a custom version
        registry.register(new ChunkPhaseRegistry.DefaultChunkPhase(
                "BIOMES", 2, AsyncTask.Lane.BUILD, false, Set.of()));
        // Now register defaults — BIOMES should be replaced (GPU, parallel)
        registry.registerDefaults();
        assertEquals(AsyncTask.Lane.GPU, registry.get("BIOMES").preferredLane());
        assertTrue(registry.get("BIOMES").isParallelizable());
    }

    @Test
    void reportFormatIncludesAllRegistered() {
        registry.registerDefaults();
        String report = registry.report();
        assertTrue(report.startsWith("ChunkPhaseRegistry["));
        assertTrue(report.contains("6 phases"));
        assertTrue(report.contains("BIOMES=GPU"));
        assertTrue(report.contains("NOISE=GPU"));
        assertTrue(report.contains("SURFACE=BUILD"));
        assertTrue(report.contains("FEATURES=BUILD"));
    }

    @Test
    void reportEmptyRegistryIsCompact() {
        String report = registry.report();
        assertEquals("ChunkPhaseRegistry[0 phases]", report);
    }

    @Test
    void concurrentRegistrationNoLostUpdates() throws Exception {
        int threads = 8;
        int perThread = 50;
        java.util.concurrent.ExecutorService exec = java.util.concurrent.Executors.newFixedThreadPool(threads);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(threads);
        java.util.concurrent.atomic.AtomicInteger errors = new java.util.concurrent.atomic.AtomicInteger();
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            exec.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        ChunkPhaseRegistry.DefaultChunkPhase status = new ChunkPhaseRegistry.DefaultChunkPhase(
                                "PHASE_" + tid + "_" + i, 100 + tid * 100 + i,
                                AsyncTask.Lane.BUILD, false, Set.of());
                        if (!registry.register(status)) {
                            errors.incrementAndGet();
                        }
                }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(10, java.util.concurrent.TimeUnit.SECONDS));
        exec.shutdown();
        assertEquals(0, errors.get(), "all registrations should succeed (no overwrites)");
        assertEquals(threads * perThread, registry.size());
    }

    @Test
    void clearRemovesAllRegistrations() {
        registry.registerDefaults();
        assertTrue(registry.size() > 0);
        registry.clear();
        assertEquals(0, registry.size());
        assertTrue(registry.names().isEmpty());
    }

    // ----------------------------------------------------------------------
    // FASE 2.2.X — ChunkPhaseRegistry.markSeen observation counters
    // ----------------------------------------------------------------------

    @Test
    void markSeenIncrementsCounter() {
        registry.registerDefaults();
        long before = registry.seenCount("BIOMES");
        long after = registry.markSeen("BIOMES", "5,3", "requested");
        assertEquals(before + 1, after);
        assertEquals(after, registry.seenCount("BIOMES"));
    }

    @Test
    void markSeenUnknownPhaseReturnsZero() {
        registry.registerDefaults();
        long count = registry.markSeen("UNKNOWN_PHASE", "0,0", "hint");
        assertEquals(0L, count);
        assertEquals(0L, registry.seenCount("UNKNOWN_PHASE"));
    }

    @Test
    void markSeenNullOrEmptyIgnored() {
        registry.registerDefaults();
        assertEquals(0L, registry.markSeen(null, "0,0", "hint"));
        assertEquals(0L, registry.markSeen("", "0,0", "hint"));
    }

    @Test
    void markSeenStoresLastSeenTuple() {
        registry.registerDefaults();
        registry.markSeen("BIOMES", "12,-7", "gpu-submitted");
        String[] ls = registry.lastSeen("BIOMES");
        assertNotNull(ls);
        assertEquals("12,-7", ls[0]);
        assertEquals("gpu-submitted", ls[1]);
    }

    @Test
    void lastSeenOnNeverTouchedPhaseReturnsNull() {
        registry.registerDefaults();
        assertNull(registry.lastSeen("STRUCTURE_STARTS"));
    }

    @Test
    void clearAlsoWipesObservationCounters() {
        registry.registerDefaults();
        registry.markSeen("BIOMES", "1,1", "x");
        registry.markSeen("NOISE", "2,2", "y");
        assertTrue(registry.seenCount("BIOMES") > 0);
        registry.clear();
        assertEquals(0L, registry.seenCount("BIOMES"));
        assertEquals(0L, registry.seenCount("NOISE"));
        assertNull(registry.lastSeen("BIOMES"));
    }

    @Test
    void unregisterWipesObservationCounters() {
        registry.registerDefaults();
        registry.markSeen("BIOMES", "1,1", "x");
        assertTrue(registry.seenCount("BIOMES") > 0);
        registry.unregister("BIOMES");
        assertEquals(0L, registry.seenCount("BIOMES"));
        assertNull(registry.lastSeen("BIOMES"));
    }

    @Test
    void markSeenConcurrentIncrementIsExact() throws Exception {
        registry.registerDefaults();
        int threads = 8;
        int perThread = 1000;
        var exec = java.util.concurrent.Executors.newFixedThreadPool(threads);
        var start = new java.util.concurrent.CountDownLatch(1);
        var done = new java.util.concurrent.CountDownLatch(threads);
        for (int i = 0; i < threads; i++) {
            exec.submit(() -> {
                try {
                    start.await();
                    for (int j = 0; j < perThread; j++) {
                        registry.markSeen("NOISE", "x", "y");
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(10, java.util.concurrent.TimeUnit.SECONDS));
        exec.shutdown();
        assertEquals((long) threads * perThread, registry.seenCount("NOISE"));
    }

    @Test
    void reportIncludesObservationTallyWhenNonEmpty() {
        registry.registerDefaults();
        registry.markSeen("BIOMES", "5,3", "gpu-submitted");
        registry.markSeen("NOISE", "5,3", "gpu-submitted");
        String r = registry.report();
        // Format: "ChunkPhaseRegistry[N phases: BIOMES=GPU, ...]:[BIOMES x 1 ...]"
        assertTrue(r.contains(":["), "report must include observation tally block: " + r);
        assertTrue(r.contains("BIOMES x 1"), "report must include BIOMES x 1: " + r);
        assertTrue(r.contains("NOISE x 1"), "report must include NOISE x 1: " + r);
    }

    @Test
    void reportOmitsObservationTallyWhenZero() {
        registry.registerDefaults();
        String r = registry.report();
        assertFalse(r.contains(":["), "empty observation should not include tally block: " + r);
    }
}