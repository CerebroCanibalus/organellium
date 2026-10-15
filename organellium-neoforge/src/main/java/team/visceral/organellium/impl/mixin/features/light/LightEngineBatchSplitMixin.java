// [DELTA] Organellium (2026-10-08) - Module: neoforge
package team.visceral.organellium.impl.mixin.features.light;

import org.apache.logging.log4j.LogManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import team.visceral.organellium.worldgen.light.LightBatchConfig;

/**
 * [DELTA] W4.1 ataque 3 - parte el batch del light engine (vanilla = 1000 tareas).
 *
 * <p>Los DOS literales reales (verificado con javap en
 * {@code neoforge-21.1.61-merged.jar}) se reescriben juntos al valor de
 * {@code organellium.light.batchSize} (clamp 32..1000, ver {@link LightBatchConfig}):</p>
 * <ul>
 *   <li>{@code lambda$addTask$15}: {@code if (lightTasks.size() >= 1000)} = trigger
 *       del lote (javac extrajo el cuerpo del lambda de {@code addTask} a un metodo
 *       sintetico - por eso el selector NO es {@code addTask}; el primer intento con
 *       el descriptor de addTask fallo {@code Scanned 0 target(s)} y se corrigio
 *       con javap, no adivinando);</li>
 *   <li>{@code runUpdate}: {@code Math.min(size, 1000)} = ventana procesada.</li>
 * </ul>
 *
 * <p>El field {@code taskPerBatch} (sipush 1000 en el ctor) NO se toca: grep en todo
 * el extract = sin usos (vanilla vestigio). {@code DEFAULT_BATCH_SIZE} es
 * {@code static final} con ConstantValue (sin instruccion en esta clase) - tampoco.</p>
 *
 * <p><b>Gate</b>: {@code MixinPlugin.FLAG_GATED_MIXINS} con
 * {@code organellium.light.batchSplit} (default OFF = vanilla puro, sin siquiera
 * reescribir el bytecode). CON el gate ON y {@code batchSize=1000} la reescritura es
 * 1000->1000 = util como lado A "mixin presente, valor vanilla" en el A/B.</p>
 *
 * <p><b>Por que Mixin y no AT/Evento</b>: jerarquia AT > Evento > Mixin > Reflection -
 * un literal no tiene punto de extension (AT solo mueve visibilidad; no hay evento de
 * batching); @ModifyConstant es el punto minimo de intervencion. Efecto medido en la
 * sonda: [LightStats] BATCH hist (la cola del hilo de luz).</p>
 */
@Mixin(targets = "net.minecraft.server.level.ThreadedLevelLightEngine")
public abstract class LightEngineBatchSplitMixin {

    /**
     * Trigger de acumulacion. NO es {@code addTask}: el cuerpo del lambda vive en el
     * metodo sintetico {@code lambda$addTask$15} (verificado con javap -c; el selector
     * con descriptor de addTask dio {@code Scanned 0 target(s)} en smoke).
     */
    private static final String TRIGGER = "lambda$addTask$15";

    @ModifyConstant(method = TRIGGER, constant = @Constant(intValue = 1000))
    private int organellium$batchTrigger(int original) {
        return LightBatchConfig.current();
    }

    /** Ventana de procesamiento en runUpdate(). */
    @ModifyConstant(method = "runUpdate", constant = @Constant(intValue = 1000))
    private int organellium$batchWindow(int original) {
        int v = LightBatchConfig.current();
        // Trazabilidad: sin esta linea un NEUTRAL y "el flag nunca llego" son
        // indistinguibles (leccion de los 23 flags). Los handlers de @ModifyConstant
        // corren UNA vez por JVM (en la transformacion de la clase), no por lote.
        if (!windowLogged) {
            windowLogged = true;
            LogManager.getLogger("Organellium/LightStats")
                    .info("[LightBatch] batchSplit={} size={} (vanilla={})",
                            LightBatchConfig.isEnabled(), v, LightBatchConfig.VANILLA);
        }
        return v;
    }

    @Unique
    private static boolean windowLogged;
}
