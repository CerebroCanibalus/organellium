// [DELTA] Organellium (2026-12-03) - Module: neoforge
package team.visceral.organellium.common.util;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * [DELTA] 2026-12-03 (CRASH DEL PLAYTEST) **NINGUNA CLASE DE FFM SE TOCA SIN SABER ANTES SI CARGA.**
 *
 * <p>Ferrumius y Ribosome escriben sus puentes FFM con la API {@code java.lang.foreign}, que en
 * Java 21 es PREVIEW: javac marca esos .class con version {@code 65.65535} y el JVM se NIEGA a
 * definirlos si no se arranca con {@code --enable-preview}
 * ({@code UnsupportedClassVersionError: Preview features are not enabled}). En DEV el run de
 * Gradle pone el flag; el jugador que mete el jar en {@code mods/} NO, asi que la primera llamada
 * a {@code FerrumiusFFM.isLoaded()} desde {@code FerrumiusSurfaceMixin} reventaba la generacion
 * de chunks ENTERA (medido 03-12 16:32 en el .minecraft del General: "Exception chunk
 * generation/loading" en {@code buildSurface}). (x_x)</p>
 *
 * <p>Esta sonda carga la clase SIN inicializarla ({@code initialize=false}) y se come el
 * {@link Throwable}: si el JVM no admite preview, responde false y el mixin cae a vanilla en vez
 * de matar el mundo. El resultado se cachea: una llamada por clase en toda la sesion. (o_-)</p>
 */
public final class PreviewFfm {
    private static final Map<String, Boolean> CACHE = new ConcurrentHashMap<>();

    private PreviewFfm() {
    }

    /** ¿Se puede DEFINIR esta clase en el JVM actual? (false si exige --enable-preview y falta). (^-^) */
    public static boolean disponible(String fqcn) {
        return CACHE.computeIfAbsent(fqcn, PreviewFfm::probar);
    }

    private static boolean probar(String fqcn) {
        try {
            Class.forName(fqcn, false, PreviewFfm.class.getClassLoader());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
