// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/asm/OptionalInterface.java
// Organellium module: neoforge
package team.visceral.organellium.common.asm;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Removes the specified interface from the target class if it doesn't exist.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.CLASS)
public @interface OptionalInterface {
    Class<?>[] value();
}
