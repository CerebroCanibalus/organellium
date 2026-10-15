// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.glue.bootstrap;

import java.lang.reflect.Method;

/**
 * This is the class you should run to launch Organellium on top of the Phi platform.
 */
public class OrganelliumPhiBootstrap {
    public static void main(String[] args) throws Throwable {
        Class<?> phiBootstrap = Class.forName("org.embeddedt.phi.PhiBootstrap");
        Method mainMethod = phiBootstrap.getDeclaredMethod("main", String[].class);
        mainMethod.invoke(null, (Object)args);
    }
}
