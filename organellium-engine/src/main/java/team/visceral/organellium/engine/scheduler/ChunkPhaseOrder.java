package team.visceral.organellium.engine.scheduler;

import team.visceral.cytoplasm.telemetry.ServerChunkMetrics;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The vanilla chunk-status chain (12 phases, 1.21.1) as an ordered list.
 *
 * <p>The single source of truth is {@link ServerChunkMetrics#vanillaChunkStatusPhases()}
 * from Cytoplasm — do NOT duplicate the 12-phase chain anywhere else (AGENTS.md F8).
 * The Engine maps the MC {@code ChunkStatus} enum onto these opaque names via the
 * NeoForge bridge in {@code impl/server/}.</p>
 */
// [DELTA] — Organellium Engine (F8): cadena de statuses 1.21.1.
public final class ChunkPhaseOrder {
    private static final List<String> PHASES =
            Collections.unmodifiableList(Arrays.asList(ServerChunkMetrics.vanillaChunkStatusPhases()));

    private ChunkPhaseOrder() {
    }

    /** All 12 phases in worldgen order (EMPTY → FULL). */
    public static List<String> phases() {
        return PHASES;
    }

    /** Index of a phase in the chain, or -1 if unknown. */
    public static int indexOf(String phaseName) {
        return PHASES.indexOf(phaseName);
    }

    /** The phase that directly precedes {@code phaseName}, or null for EMPTY. */
    public static String previous(String phaseName) {
        int idx = indexOf(phaseName);
        return idx <= 0 ? null : PHASES.get(idx - 1);
    }
}
