package team.visceral.organellium.impl.render.thinl;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight, categorized counters for ThinGL redundant-state elimination.
 *
 * <p>Metrics are only collected when {@link ThinGLConfig#metrics()} is enabled, to avoid
 * adding overhead to the hot render loop in production builds.</p>
 */
// [DELTA] — Módulo ThinGL: contadores de llamadas GL evitadas/redundantes.
public final class ThinGLMetrics {
    public enum Category {
        PROGRAM,
        TEXTURE,
        VAO,
        BUFFER,
        BLEND,
        DEPTH,
        CULL,
        SCISSOR,
        VIEWPORT,
        COLOR_MASK
    }

    private final AtomicLong totalRedundant = new AtomicLong();
    private final AtomicLong totalIssued = new AtomicLong();
    private final Map<Category, AtomicLong> redundantByCategory = new EnumMap<>(Category.class);
    private final Map<Category, AtomicLong> issuedByCategory = new EnumMap<>(Category.class);

    public ThinGLMetrics() {
        for (Category category : Category.values()) {
            this.redundantByCategory.put(category, new AtomicLong());
            this.issuedByCategory.put(category, new AtomicLong());
        }
    }

    public void recordRedundant(Category category) {
        if (ThinGLConfig.metrics()) {
            this.totalRedundant.incrementAndGet();
            this.redundantByCategory.get(category).incrementAndGet();
        }
    }

    public void recordIssued(Category category) {
        if (ThinGLConfig.metrics()) {
            this.totalIssued.incrementAndGet();
            this.issuedByCategory.get(category).incrementAndGet();
        }
    }

    public long redundantCalls() {
        return this.totalRedundant.get();
    }

    public long issuedCalls() {
        return this.totalIssued.get();
    }

    public long redundantCalls(Category category) {
        return this.redundantByCategory.get(category).get();
    }

    public long issuedCalls(Category category) {
        return this.issuedByCategory.get(category).get();
    }

    public void reset() {
        this.totalRedundant.set(0);
        this.totalIssued.set(0);

        for (Category category : Category.values()) {
            this.redundantByCategory.get(category).set(0);
            this.issuedByCategory.get(category).set(0);
        }
    }

    public double savedRatio() {
        long issued = this.totalIssued.get();
        long redundant = this.totalRedundant.get();
        long total = issued + redundant;

        return total == 0 ? 0.0 : (double) redundant / total;
    }

    public double savedRatio(Category category) {
        long issued = this.issuedByCategory.get(category).get();
        long redundant = this.redundantByCategory.get(category).get();
        long total = issued + redundant;

        return total == 0 ? 0.0 : (double) redundant / total;
    }
}
