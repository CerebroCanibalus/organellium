// [DELTA] Ported from FerriteCore 9.0.0 (MIT) — BlockState cache dedup (VoxelShape dedup).
// Mejorado con arquitectura Organellium: sin mutacion compartida, kill-switch, cache thread-safe.
package team.visceral.organellium.worldgen.voxeldedup;

import com.google.common.base.Suppliers;
import it.unimi.dsi.fastutil.booleans.BooleanArrays;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenCustomHashMap;
import team.visceral.organellium.worldgen.voxeldedup.BlockStateCacheAccess;
import team.visceral.organellium.worldgen.voxeldedup.hash.ArrayVoxelShapeHash;
import team.visceral.organellium.worldgen.voxeldedup.hash.VoxelShapeHash;
import net.minecraft.world.level.block.state.BlockBehaviour.BlockStateBase;
import net.minecraft.world.phys.shapes.ArrayVoxelShape;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

public class BlockStateCacheImpl {

    /** Kill-switch: -Dorganellium.voxeldedup.enabled=false desactiva todo. */
    private static final boolean ENABLED = Boolean.parseBoolean(
            System.getProperty("organellium.voxeldedup.enabled", "false"));

    // Caches globales thread-safe (sincronizados).
    public static final Map<ArrayVoxelShape, ArrayVoxelShape> CACHE_COLLIDE =
            Collections.synchronizedMap(new Object2ObjectOpenCustomHashMap<>(ArrayVoxelShapeHash.INSTANCE));
    public static final Map<boolean[], boolean[]> CACHE_FACE_STURDY =
            Collections.synchronizedMap(new Object2ObjectOpenCustomHashMap<>(BooleanArrays.HASH_STRATEGY));

    private static final Supplier<Function<BlockStateBase, BlockStateCacheAccess>> GET_CACHE = Suppliers.memoize(() -> {
        try {
            final String cacheName = "cache";
            final java.lang.reflect.Field cacheField = BlockStateBase.class.getDeclaredField(cacheName);
            cacheField.setAccessible(true);
            java.lang.invoke.MethodHandle getter = java.lang.invoke.MethodHandles.lookup().unreflectGetter(cacheField);
            return state -> {
                try {
                    return (BlockStateCacheAccess) getter.invoke(state);
                } catch (Throwable throwable) {
                    throw new RuntimeException(throwable);
                }
            };
        } catch (NoSuchFieldException | IllegalAccessException e) {
            throw new RuntimeException(e);
        }
    });

    // ThreadLocal con cleanup (remove en finally) para evitar stale en worldgen threads.
    private static final ThreadLocal<BlockStateCacheAccess> LAST_CACHE = new ThreadLocal<>();

    public static void deduplicateCachePre(BlockStateBase state) {
        if (!ENABLED) return;
        LAST_CACHE.set(GET_CACHE.get().apply(state));
    }

    public static void deduplicateCachePost(BlockStateBase state) {
        if (!ENABLED) return;
        BlockStateCacheAccess newCache = GET_CACHE.get().apply(state);
        if (newCache != null) {
            final BlockStateCacheAccess oldCache = LAST_CACHE.get();
            deduplicateCollisionShape(newCache, oldCache);
            deduplicateFaceSturdyArray(newCache, oldCache);
            LAST_CACHE.remove();
        }
    }

    private static void deduplicateCollisionShape(
            BlockStateCacheAccess newCache, @Nullable BlockStateCacheAccess oldCache
    ) {
        VoxelShape dedupedCollisionShape;
        if (oldCache != null && VoxelShapeHash.INSTANCE.equals(
                oldCache.getCollisionShape(), newCache.getCollisionShape()
        )) {
            dedupedCollisionShape = oldCache.getCollisionShape();
        } else {
            VoxelShape current = newCache.getCollisionShape();
            if (current instanceof ArrayVoxelShape access) {
                // computeIfAbsent sin mutar: solo asignar referencia deduplicada.
                ArrayVoxelShape deduped = CACHE_COLLIDE.computeIfAbsent(access, Function.identity());
                dedupedCollisionShape = deduped;
            } else {
                dedupedCollisionShape = current;
            }
        }
        // Asignar referencia (sin mutar internals) — evita corrupcion de shapes compartidos.
        newCache.setCollisionShape(dedupedCollisionShape);
    }

    private static void deduplicateFaceSturdyArray(
            BlockStateCacheAccess newCache, @Nullable BlockStateCacheAccess oldCache
    ) {
        boolean[] dedupedFaceSturdy;
        if (oldCache != null && Arrays.equals(oldCache.getFaceSturdy(), newCache.getFaceSturdy())) {
            dedupedFaceSturdy = oldCache.getFaceSturdy();
        } else {
            dedupedFaceSturdy = CACHE_FACE_STURDY.computeIfAbsent(newCache.getFaceSturdy(), Function.identity());
        }
        newCache.setFaceSturdy(dedupedFaceSturdy);
    }
}