// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/compatibility/checks/Configuration.java
// Organellium module: neoforge
package team.visceral.organellium.compat.compatibility.checks;

/**
 * "Checks" are used to determine whether the environment we are running within is actually reasonable. Most often,
 * failing checks will crash the game and prompt the user for intervention.
 */
class Configuration {
    public static final boolean WIN32_RTSS_HOOKS = configureCheck("win32.rtss", true);

    private static boolean configureCheck(String name, boolean defaultValue) {
        var propertyValue = System.getProperty(getPropertyKey(name), null);

        if (propertyValue == null) {
            return defaultValue;
        }

        return Boolean.parseBoolean(propertyValue);
    }

    private static String getPropertyKey(String name) {
        return "sodium.checks." + name;
    }
}
