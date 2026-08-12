package team.visceral.organellium.impl.cauce.snapshot;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

// [DELTA] — Módulo Cauce: caché de snapshots de sección por coordenadas.
// Reutiliza SectionSnapshot para evitar re-copiar secciones sin cambios entre
// rebuilds (clave: posición de sección long-packed).
public final class SectionSnapshotCache {
    private static final int MAX_CHUNKS = 1024;
    private static final long MAX_AGE_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final long CLEANUP_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final ClientLevel level;
    private final ChunkSnapshotProvider provider;

    private final ConcurrentHashMap<Long, AtomicReference<ChunkSnapshot>> snapshots = new ConcurrentHashMap<>();

    private volatile int cameraChunkX;
    private volatile int cameraChunkZ;

    // Predictive prefetch state
    private volatile float cameraYaw;
    private volatile float cameraPitch;
    private volatile double velocityX;
    private volatile double velocityY;
    private volatile double velocityZ;

    private volatile long lastCameraUpdate = System.nanoTime();

    private volatile long lastCleanup = System.nanoTime();

    public SectionSnapshotCache(ClientLevel level) {
        this.level = level;
        this.provider = new ChunkSnapshotProvider(level);
    }

    public @Nullable ChunkSnapshot acquire(int chunkX, int chunkZ) {
        long key = ChunkPos.asLong(chunkX, chunkZ);

        AtomicReference<ChunkSnapshot> ref = this.snapshots.get(key);
        ChunkSnapshot snapshot = ref != null ? ref.get() : null;

        if (snapshot != null && !isExpired(snapshot)) {
            return snapshot;
        }

        snapshot = this.provider.takeSnapshot(chunkX, chunkZ);

        if (snapshot == null) {
            return null;
        }

        AtomicReference<ChunkSnapshot> newRef = new AtomicReference<>(snapshot);
        AtomicReference<ChunkSnapshot> existing = this.snapshots.putIfAbsent(key, newRef);

        if (existing != null) {
            existing.set(snapshot);
            return existing.get();
        }

        return snapshot;
    }

    public void updateCamera(double x, double y, double z) {
        long now = System.nanoTime();
        long deltaNanos = now - this.lastCameraUpdate;

        if (deltaNanos > 0) {
            double deltaSeconds = (double) deltaNanos / (double) TimeUnit.SECONDS.toNanos(1);

            if (deltaSeconds > 0.0) {
                double newVelocityX = (SectionPos.blockToSectionCoord(x) - this.cameraChunkX) / deltaSeconds;
                double newVelocityZ = (SectionPos.blockToSectionCoord(z) - this.cameraChunkZ) / deltaSeconds;
                double newVelocityY = (SectionPos.blockToSectionCoord(y) - SectionPos.blockToSectionCoord(0)) / deltaSeconds; // unused

                // Exponential moving average to smooth jitter
                this.velocityX = 0.3 * newVelocityX + 0.7 * this.velocityX;
                this.velocityZ = 0.3 * newVelocityZ + 0.7 * this.velocityZ;
            }
        }

        this.cameraChunkX = SectionPos.blockToSectionCoord(x);
        this.cameraChunkZ = SectionPos.blockToSectionCoord(z);
        this.lastCameraUpdate = now;
    }

    public void updateCamera(double x, double y, double z, float yaw, float pitch) {
        updateCamera(x, y, z);
        this.cameraYaw = yaw;
        this.cameraPitch = pitch;
    }

    /**
     * Returns predicted chunk positions the camera is moving toward, sorted by priority.
     */
    public List<ChunkPos> predictPrefetchTargets(int maxDistance) {
        List<ChunkPos> targets = new ArrayList<>();

        int baseX = this.cameraChunkX;
        int baseZ = this.cameraChunkZ;

        // Normalize velocity to direction; if nearly stationary, fall back to view direction
        double dirX = this.velocityX;
        double dirZ = this.velocityZ;
        double length = Math.hypot(dirX, dirZ);

        if (length < 0.01) {
            double yawRad = Math.toRadians(this.cameraYaw);
            dirX = -Math.sin(yawRad);
            dirZ = -Math.cos(yawRad);
            length = 1.0;
        }

        dirX /= length;
        dirZ /= length;

        for (int d = 1; d <= maxDistance; d++) {
            int px = baseX + (int) Math.round(dirX * d);
            int pz = baseZ + (int) Math.round(dirZ * d);

            // Add a small cone around the primary direction
            for (int offset = -1; offset <= 1; offset++) {
                int ox = px + (int) Math.round(-dirZ * offset * Math.max(1, d / 2));
                int oz = pz + (int) Math.round(dirX * offset * Math.max(1, d / 2));
                targets.add(new ChunkPos(ox, oz));
            }
        }

        return targets;
    }

    public void cleanup() {
        long now = System.nanoTime();

        if (now - this.lastCleanup < CLEANUP_INTERVAL_NANOS) {
            return;
        }

        this.lastCleanup = now;

        this.snapshots.values().removeIf(ref -> {
            ChunkSnapshot snapshot = ref.get();
            return snapshot == null || isExpired(snapshot);
        });

        if (this.snapshots.size() <= MAX_CHUNKS) {
            return;
        }

        int removeCount = this.snapshots.size() - MAX_CHUNKS;
        Long2ObjectMap<ChunkSnapshot> candidates = new Long2ObjectOpenHashMap<>();

        for (var entry : this.snapshots.entrySet()) {
            ChunkSnapshot snapshot = entry.getValue().get();
            if (snapshot != null) {
                candidates.put(entry.getKey(), snapshot);
            }
        }

        var entries = new ObjectArrayList<Long2ObjectMap.Entry<ChunkSnapshot>>(candidates.long2ObjectEntrySet());
        entries.sort(Comparator.comparingDouble((Long2ObjectMap.Entry<ChunkSnapshot> e) -> distanceToCameraSquared(e.getValue().getPos())).reversed());

        for (int i = 0; i < removeCount && i < entries.size(); i++) {
            this.snapshots.remove(entries.get(i).getLongKey());
        }
    }

    public void invalidate(int chunkX, int chunkZ) {
        this.snapshots.remove(ChunkPos.asLong(chunkX, chunkZ));
    }

    public void clear() {
        this.snapshots.clear();
    }

    public int size() {
        return this.snapshots.size();
    }

    private boolean isExpired(ChunkSnapshot snapshot) {
        return System.nanoTime() - snapshot.getTimestamp() > MAX_AGE_NANOS;
    }

    private double distanceToCameraSquared(ChunkPos pos) {
        long dx = pos.x - this.cameraChunkX;
        long dz = pos.z - this.cameraChunkZ;
        return (double) (dx * dx + dz * dz);
    }
}
