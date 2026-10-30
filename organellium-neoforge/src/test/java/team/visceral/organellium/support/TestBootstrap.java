// [DELTA] 2026-10-20: EL ARRANQUE DE VANILLA PARA LOS TESTS (con NeoForge 21.1.264).
//
// EL PROBLEMA (medido el 2026-10-20, al subir de NeoForge 21.1.61 a 21.1.264): 14 tests rotos
// con `NoClassDefFoundError: Could not initialize class net.minecraft.world.level.block.Blocks`.
// La cadena real es:
//
//   Blocks.<clinit> -> BlockBehaviour$Properties.<init> -> FeatureFlags.<clinit>
//     -> FeatureFlagLoader.loadModdedFlags() -> LoadingModList.get()  ==> NULL en un test JUnit
//        (el arranque de FML no corrio) ==> NPE ==> `Blocks` no se inicializa.
//
// O sea: en 21.1.264 el `FeatureFlags` de vanilla depende de la LISTA DE MODS CARGADA. En el juego
// eso no pasa (FML ya arranco); en un test JUnit, si.
//
// LA SOLUCION: poner una `LoadingModList` VACIA antes del arranque de vanilla. Es el mismo estado
// que el juego tiene antes de cargar los mods (la lista vacia = sin flags de mods) => el `FeatureFlags`
// se inicializa con los flags de vanilla y los tests siguen igual de válidos.
//
// POR QUE UN HELPER Y NO EL TRAMO EN CADA TEST: nueve tests hacen el mismo arranque; si el shim
// cambia, tiene que cambiar en un solo sitio (y que el forget lo digan).
package team.visceral.organellium.support;

import java.util.List;
import java.util.Map;

public final class TestBootstrap {

    private static boolean done;

    private TestBootstrap() {
    }

    /**
     * Arranca vanilla (version + bootstrap) con el contexto de FML minimo que NeoForge 21.1.264+
     * exige. Es idempotente: llamarlo dos veces no hace nada la segunda.
     */
    public static synchronized void vanilla() {
        if (done) {
            return;
        }
        done = true;
        net.minecraft.SharedConstants.tryDetectVersion();
        // [DELTA] 2026-10-20: la `LoadingModList` vacia (ver el cabecera del archivo).
        if (net.neoforged.fml.loading.LoadingModList.get() == null) {
            net.neoforged.fml.loading.LoadingModList.of(List.of(), List.of(), List.of(), List.of(), Map.of());
        }
        net.minecraft.server.Bootstrap.bootStrap();
        registrarBlockStates();
    }

    /**
     * [DELTA] (2026-10-30) LLENA `Block.BLOCK_STATE_REGISTRY`, QUE SIN FML QUEDA VACIO.
     *
     * <p>En NeoForge ese registro es `GameData.getBlockStateIDMap()` (`Block.java:68`) y el `add` de
     * vanilla esta COMENTADO (`Blocks.java:7810`): lo llena FML al congelar los registros. En un
     * test JUnit, sin FML, queda en `size()==0` e `getId()` devuelve <b>-1 para todo</b> — con los
     * bloques perfectamente vivos. El sintoma es "blockstate fuera del registro:
     * Block{minecraft:stone}", que despista. (o_O)</p>
     *
     * <p>Aqui se reproduce lo que hace FML: recorrer el registro de bloques y anadir todos sus
     * estados. Se hace UNA vez, en el arranque, para que cualquier test que traduzca
     * BlockState&lt;-&gt;id funcione sin su propio shim.</p>
     */
    private static void registrarBlockStates() {
        for (net.minecraft.world.level.block.Block bloque
                : net.minecraft.core.registries.BuiltInRegistries.BLOCK) {
            for (net.minecraft.world.level.block.state.BlockState estado
                    : bloque.getStateDefinition().getPossibleStates()) {
                if (net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY.getId(estado) < 0) {
                    net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY.add(estado);
                }
            }
        }
    }
}
