// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/util/ListUtil.java
// Organellium module: neoforge
package team.visceral.organellium.common.util;

import java.util.Collection;

public class ListUtil {
    public static <T> void updateList(Collection<T> collection, Collection<T> before, Collection<T> after) {
        if (!before.isEmpty()) {
            collection.removeAll(before);
        }

        if (!after.isEmpty()) {
            collection.addAll(after);
        }
    }

}
