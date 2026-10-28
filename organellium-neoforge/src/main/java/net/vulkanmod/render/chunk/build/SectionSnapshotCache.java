// [DELTA] (2026-10-28) - Module: neoforge
package net.vulkanmod.render.chunk.build;

import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.PalettedContainer;
import team.visceral.organellium.render.bridge.cauce.vk.CauceVkConfig;
import team.visceral.organellium.render.bridge.cauce.vk.CauceVkStats;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;

/**
 * C1 de Cauce-V: {@code SectionSnapshotCache} reapuntado a Lenin.
 *
 * <p>Hoy {@link RenderRegionBuilder#createRegion} copia <b>27</b> {@code PalettedContainer}
 * (16x16x16 estados cada uno) cada vez que se reconstruye una seccion, aunque la seccion no haya
 * cambiado y aunque se este reconstruyendo el mismo chunk por tercera vez. Eso es trabajo del hilo
 * de render puro y duro (ley L10: es capacidad, no latencia): se paga por reconstruccion, no por
 * bloque editado.</p>
 *
 * <p>Lo que se porta de Cauce: la copia se <b>cachea por seccion</b> con TTL, y se invalida en el
 * mismo enganche que ya existe ({@code WorldRenderer.setSectionDirty} -&gt;
 * {@code RenderRegionBuilder.remove(x, z)}), que es por donde pasan los cambios de bloque y las
 * actualizaciones de luz de vanilla.</p>
 *
 * <p>Lo que NO se porta (y por que): {@code SectionSnapshot} copia tambien {@code ModelData} y los
 * {@code BlockEntity}; en Lenin el {@code RenderRegion} recibe el mapa de block entities del chunk
 * central en vivo. Copiarlo cambiaria el contrato de {@code RenderRegion} y es campana aparte. La
 * luz se cachea <b>por referencia</b> (igual que hoy: {@code RenderRegion} ya lee el
 * {@code DataLayer} vivo), asi que no anade staleness nueva.</p>
 */
public final class SectionSnapshotCache {

    /** Copia inmutable (de facto) de lo que un worker necesita de una seccion. */
    public static final class Snapshot {
        final PalettedContainer<BlockState> states;
        final DataLayer[] light;
        final long stamp;

        Snapshot(PalettedContainer<BlockState> states, DataLayer[] light, long stamp) {
            this.states = states;
            this.light = light;
            this.stamp = stamp;
        }

        public PalettedContainer<BlockState> states() {
            return this.states;
        }

        public DataLayer[] light() {
            return this.light;
        }
    }

    private final Long2ObjectOpenHashMap<Snapshot> snapshots = new Long2ObjectOpenHashMap<>();
    private final long ttlNanos;

    private long hits;
    private long misses;
    private long copiedBytes;
    private int peak;

    public SectionSnapshotCache() {
        this.ttlNanos = Math.max(1L, CauceVkConfig.SNAPSHOTS_TTL_MS) * 1_000_000L;

        // Solo se instrumenta si la capa esta encendida: con la bandera apagada no debe salir ni
        // una linea nueva en el log. (o_o)
        if (CauceVkConfig.SNAPSHOTS) {
            CauceVkStats.register(this::statsAndReset);
        }
    }

    public static boolean enabled() {
        return CauceVkConfig.SNAPSHOTS;
    }

    /**
     * Devuelve la copia de la seccion si sigue viva; null si hay que copiarla.
     * Contar el acierto aqui es lo que mide de verdad el ahorro: en un acierto NO se copia ni se
     * toca el motor de luz.
     */
    public Snapshot peek(SectionPos pos) {
        long key = pos.asLong();
        long now = System.nanoTime();

        Snapshot cached = this.snapshots.get(key);

        if (cached != null && now - cached.stamp <= this.ttlNanos) {
            this.hits++;
            return cached;
        }

        return null;
    }

    /** Guarda (o reemplaza) la copia recien hecha de una seccion. */
    public Snapshot store(SectionPos pos, PalettedContainer<BlockState> states, DataLayer[] light) {
        this.misses++;

        Snapshot snapshot = new Snapshot(states, light, System.nanoTime());

        if (states != null) {
            this.copiedBytes += 4096L * 2L;
        }

        this.snapshots.put(pos.asLong(), snapshot);

        if (this.snapshots.size() > this.peak) {
            this.peak = this.snapshots.size();
        }

        evictIfNeeded();

        return snapshot;
    }

    /** Copia sin cache (camino de hoy), para no bifurcar el bucle del llamante. */
    public static Snapshot uncached(PalettedContainer<BlockState> states, DataLayer[] light) {
        return new Snapshot(states, light, 0L);
    }

    private void evictIfNeeded() {
        int max = Math.max(64, CauceVkConfig.SNAPSHOTS_MAX);

        if (this.snapshots.size() <= max) {
            return;
        }

        // Eviccion barata y sin reloj: se tira todo. La cache se repuebla sola en un frame y
        // mantener una LRU aqui seria pagar por lo mismo que se quiere ahorrar. (o_o)
        this.snapshots.clear();
    }

    /** Invalida la columna completa (mismo enganche que usa hoy RenderRegionBuilder). */
    public void invalidateColumn(int chunkX, int chunkZ) {
        if (this.snapshots.isEmpty()) {
            return;
        }

        LongArrayList doomed = new LongArrayList();

        for (long key : this.snapshots.keySet()) {
            if (SectionPos.x(key) == chunkX && SectionPos.z(key) == chunkZ) {
                doomed.add(key);
            }
        }

        for (int i = 0; i < doomed.size(); i++) {
            this.snapshots.remove(doomed.getLong(i));
        }
    }

    public void clear() {
        this.snapshots.clear();
    }

    public int size() {
        return this.snapshots.size();
    }

    private String statsAndReset() {
        long hits = this.hits;
        long total = hits + this.misses;
        double ratio = total == 0 ? 0.0d : (hits * 100.0d) / total;

        String line = String.format("[cauce] snapshots=%d/%d aciertos=%.1f%% copias_bytes=%d",
                this.snapshots.size(), this.peak, ratio, this.copiedBytes);

        this.hits = 0L;
        this.misses = 0L;
        this.copiedBytes = 0L;

        return line;
    }
}