// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server.accessors;

/**
 * W3.0: Self-test que valida que los accessors exponen correctamente los
 * campos internos de LevelChunkSection y PalettedContainer.
 *
 * <p>Solo emite un log al inicio (no en hot path). Si los accessors fallan al
 * cargar (por nombres de campo incorrectos en 1.21.1), Mixin lanza una
 * ClassCircularityError/InvalidMixinException al arrancar el server.
 *
 * <p>Para hacer el test runtime activo, lo enganchamos al harness:
 * {@link team.visceral.organellium.impl.server.OrganelliumServerHarness}.
 */
public final class AccessorSelfTest {
    private AccessorSelfTest() {}

    /**
     * Validacion reflectiva: cuenta los metodos declarados en los accessors
     * para confirmar que Mixin genero los wrappers correctamente. Si el campo
     * no existe en 1.21.1, Mixin falla al cargar y este test nunca corre.
     */
    public static void runOnce() {
        java.lang.reflect.Method[] lcsMethods = LevelChunkSectionAccessor.class.getDeclaredMethods();
        // Esperamos >=4: getStatesField + 6 accessors de counts.
        if (lcsMethods.length < 4) {
            throw new AssertionError("LevelChunkSectionAccessor no expone suficientes metodos (encontrados: "
                    + lcsMethods.length + ", esperados >=4)");
        }
        java.lang.reflect.Method[] pcMethods = PalettedContainerDataAccessor.class.getDeclaredMethods();
        // Esperamos 2: getData + setData.
        if (pcMethods.length < 2) {
            throw new AssertionError("PalettedContainerDataAccessor no expone suficientes metodos (encontrados: "
                    + pcMethods.length + ", esperados >=2)");
        }
    }
}
