// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.region;

import team.visceral.cytoplasm.scheduler.util.StatusAssertions;

import java.util.Arrays;
import java.util.Objects;

/**
 * FASE 1.E — generic vertical-proximity prioritisation.
 *
 * <p>Given a list of objects whose spatial position can be extracted via a
 * {@link PositionExtractor}, compute
 * {@code score = dx^2 + W * dy^2 + dz^2} for each object relative to a
 * camera point, and sort the array by ascending score. Items closest to the
 * camera (with Y weighted by {@code W}) come first.</p>
 *
 * <p>This is the algorithm at the heart of {@code VertigoPriority} (Cauce
 * client-side rebuild queues). Extracted here so it is unit-testable
 * without Minecraft types (no {@code RenderSection} dependency), and so
 * server-side worldgen schedulers can use the same prioritisation when
 * deciding which chunks to advance first (FASE 1.E / VERTIGO server).</p>
 *
 * <p>TimSort is stable — items with identical scores retain the input order,
 * which preserves any prior traversal ordering the caller wants to keep.</p>
 */
public final class VerticalPriority {

    private VerticalPriority() {
    }

    /** Extracts a 3D position from any object the caller wants to sort. */
    public interface PositionExtractor<T> {
        /** X coordinate (chunk-section centre or world block). */
        double x(T item);

        /** Y coordinate. */
        double y(T item);

        /** Z coordinate. */
        double z(T item);
    }

    /**
     * Sort {@code items} in-place by ascending distance-from-camera, with the
     * Y axis weighted by {@code yWeight}.
     *
     * @param items        the array to sort (modified in place)
     * @param cameraX      reference X
     * @param cameraY      reference Y
     * @param cameraZ      reference Z
     * @param yWeight      multiplier applied to the Y term (1.0 = isotropic, >1 biases away from Y)
     * @param extractor    extracts X/Y/Z from each item
     * @param <T>          element type
     * @return the same array reference, for chaining
     */
    public static <T> T[] sortByVerticalProximity(
            T[] items,
            double cameraX, double cameraY, double cameraZ,
            double yWeight,
            PositionExtractor<? super T> extractor) {
        Objects.requireNonNull(items, "items");
        Objects.requireNonNull(extractor, "extractor");
        StatusAssertions.assertTrue(yWeight >= 0.0, "yWeight must be >= 0, got " + yWeight);
        final double cx = cameraX, cy = cameraY, cz = cameraZ;
        Arrays.sort(items, (a, b) -> Double.compare(
                score(a, cx, cy, cz, yWeight, extractor),
                score(b, cx, cy, cz, yWeight, extractor)));
        return items;
    }

    /** Compute the priority score for {@code item} (lower = closer = sooner). */
    public static <T> double score(
            T item,
            double cameraX, double cameraY, double cameraZ,
            double yWeight,
            PositionExtractor<? super T> extractor) {
        double dx = extractor.x(item) - cameraX;
        double dy = extractor.y(item) - cameraY;
        double dz = extractor.z(item) - cameraZ;
        return dx * dx + yWeight * dy * dy + dz * dz;
    }
}