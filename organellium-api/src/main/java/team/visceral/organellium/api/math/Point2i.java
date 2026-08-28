// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/api/math/Point2i.java
// Organellium module: api
package team.visceral.organellium.api.math;

public interface Point2i {
    Point2i ZERO = new Point2i() {
        @Override
        public int x() {
            return 0;
        }
        @Override
        public int y() {
            return 0;
        }
    };

    int x();

    int y();
}
