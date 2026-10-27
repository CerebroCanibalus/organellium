// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.region;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("VerticalPriority")
class VerticalPriorityTest {

    /** Minimal point type — x/y/z are the centre coordinates. */
    private static final class Point {
        final String name;
        final double x, y, z;

        Point(String name, double x, double y, double z) {
            this.name = name;
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    private static final VerticalPriority.PositionExtractor<Point> POINT_EXTRACTOR =
            new VerticalPriority.PositionExtractor<>() {
                @Override public double x(Point p) { return p.x; }
                @Override public double y(Point p) { return p.y; }
                @Override public double z(Point p) { return p.z; }
            };

    @Test
    @DisplayName("items sort by ascending distance from camera")
    void sortsByProximity() {
        Point[] points = {
                new Point("far", 100, 100, 100),
                new Point("close", 1, 1, 1),
                new Point("middle", 50, 50, 50),
        };
        VerticalPriority.sortByVerticalProximity(points, 0, 0, 0, 1.0, POINT_EXTRACTOR);
        assertArrayEquals(new String[] {"close", "middle", "far"},
                Arrays.stream(points).map(p -> p.name).toArray());
    }

    @Test
    @DisplayName("yWeight biases away from Y when >1")
    void yWeightBias() {
        // Two points: one close in XZ but far in Y, the other close in Y but
        // far in XZ. With yWeight=1.0 they're equal, but with yWeight=100 the
        // Y-close one wins.
        Point[] points = {
                new Point("y_close", 100, 1, 100),
                new Point("xz_close", 1, 100, 1),
        };
        VerticalPriority.sortByVerticalProximity(points, 0, 0, 0, 100.0, POINT_EXTRACTOR);
        assertEquals("y_close", points[0].name,
                "yWeight=100 must rank Y-proximity above XZ-proximity");
    }

    @Test
    @DisplayName("score formula matches dx^2 + W*dy^2 + dz^2")
    void scoreFormula() {
        Point p = new Point("p", 3, 4, 12);
        // Camera at origin, W=1.0: 9 + 16 + 144 = 169.
        double score = VerticalPriority.score(p, 0, 0, 0, 1.0, POINT_EXTRACTOR);
        assertEquals(169.0, score, 1e-9);

        // W=4.0: 9 + 4*16 + 144 = 9 + 64 + 144 = 217.
        double scoreW4 = VerticalPriority.score(p, 0, 0, 0, 4.0, POINT_EXTRACTOR);
        assertEquals(217.0, scoreW4, 1e-9);
    }

    @Test
    @DisplayName("stable sort preserves input order on equal scores")
    void stableSort() {
        // Three points equidistant from the camera (on a circle of radius 1).
        // TimSort must preserve their input order.
        Point[] points = {
                new Point("a", 1, 0, 0),
                new Point("b", 0, 1, 0),
                new Point("c", 0, 0, 1),
        };
        VerticalPriority.sortByVerticalProximity(points, 0, 0, 0, 1.0, POINT_EXTRACTOR);
        // All three have score=1; input order preserved.
        assertArrayEquals(new String[] {"a", "b", "c"},
                Arrays.stream(points).map(p -> p.name).toArray());
    }

    @Test
    @DisplayName("negative yWeight throws AssertionError")
    void negativeWeightRejected() {
        Point[] points = {new Point("p", 0, 0, 0)};
        assertThrows(AssertionError.class, () ->
                VerticalPriority.sortByVerticalProximity(points, 0, 0, 0, -1.0, POINT_EXTRACTOR));
    }

    @Test
    @DisplayName("empty array is a no-op")
    void emptyArray() {
        Point[] points = {};
        VerticalPriority.sortByVerticalProximity(points, 0, 0, 0, 1.0, POINT_EXTRACTOR);
        assertEquals(0, points.length);
    }

    @Test
    @DisplayName("single element is a no-op")
    void singleElement() {
        Point[] points = {new Point("only", 5, 5, 5)};
        VerticalPriority.sortByVerticalProximity(points, 0, 0, 0, 1.0, POINT_EXTRACTOR);
        assertEquals("only", points[0].name);
    }
}