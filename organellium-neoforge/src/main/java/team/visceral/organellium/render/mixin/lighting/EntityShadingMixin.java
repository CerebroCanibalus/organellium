// [DELTA] Organellium (2026-10-19) - Module: neoforge
package team.visceral.organellium.render.mixin.lighting;

import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import team.visceral.organellium.render.chunk.shader.SunDirectional;

/**
 * [DELTA] L1 (luz-vigente §4.1/§7): <b>sombreado direccional de MODELOS/entidades</b>.
 *
 * <p><b>Lo que se descubrio leyendo el extract</b> (y que hace que esto sea UN mixin, ⊘shader
 * nuevo): los shaders de entidad de vanilla <b>ya</b> hacen NdotL por cara con el atributo
 * {@code Normal} y las uniformes {@code Light0_Direction}/{@code Light1_Direction}; lo unico "mal"
 * es que esas dos direcciones son <b>CONSTANTES FIJAS</b>:</p>
 *
 * <pre>
 *   LevelRenderer:973   -> Lighting.setupLevel()                       (una vez por frame)
 *   Lighting:11-12      -> DIFFUSE_LIGHT_0 = (0.2, 1.0, -0.7).normalize()   &lt;- no mira el sol
 *                          DIFFUSE_LIGHT_1 = (-0.2, 1.0, 0.7).normalize()
 *   Lighting:23         -> RenderSystem.setupLevelDiffuseLighting(a, b)
 *   GlStateManager:418  -> RenderSystem.setShaderLights(viewA, viewB)   (transforma a vista)
 * </pre>
 *
 * <p><b>La MEZCLA (y por que no hay caso especial)</b>: el shader de vanilla combina las dos luces
 * con pesos FIJOS (no hay uniform de intensidad por luz), asi que "sol o luna" dejaria una entidad
 * nocturna tan direccional como una diurna ✗. En cambio:</p>
 *
 * <pre>
 *   L0 = normalize(VANILLA_L0 + sunDir  * K * sunStrength)
 *   L1 = normalize(VANILLA_L1 + moonDir * K * moonStrength)
 * </pre>
 *
 * <p>Con el sol bajo el horizonte {@code sunStrength = 0} ⇒ <b>L0 es EXACTAMENTE la constante de
 * vanilla</b> ⇒ el peor caso nocturno es vanilla, no un look raro. Y de dia L0 apunta al sol ⇒ las
 * caras de los modelos se encienden del lado correcto, igual que el terreno con Q-1.</p>
 *
 * <p><b>Gate</b>: {@code organellium.render.entityShading} (default FALSE: el look cambia la cara
 * visual de MC ⇒ opt-in + preset, nunca default silencioso). (o^_^o)</p>
 */
@Mixin(Lighting.class)
public abstract class EntityShadingMixin {

    @Unique
    private static final boolean ORGANELLIUM$ENABLED =
            Boolean.getBoolean("organellium.render.entityShading");

    /** Cuanto pesa el sol en la mezcla. Con 0 la direccion seria la constante de vanilla. */
    @Unique
    private static final float ORGANELLIUM$K = 0.8f;

    @Unique
    private static final Vector3f ORGANELLIUM$VANILLA_L0 = new Vector3f(0.2f, 1.0f, -0.7f).normalize();
    @Unique
    private static final Vector3f ORGANELLIUM$VANILLA_L1 = new Vector3f(-0.2f, 1.0f, 0.7f).normalize();

    /**
     * Reemplaza la llamada de {@code setupLevel} por la version que apunta al sol/luna.
     * Tipos EXACTOS (retorno y parametros) - landmine de MixinExtras/@Redirect: si un tipo no
     * coincide, COMPILA igual y explota solo al encender el flag.
     */
    @Redirect(
            method = "setupLevel",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/systems/RenderSystem;setupLevelDiffuseLighting("
                            + "Lorg/joml/Vector3f;Lorg/joml/Vector3f;)V"))
    private static void organellium$sunAimedLights(Vector3f vanillaL0, Vector3f vanillaL1) {
        Minecraft mc = Minecraft.getInstance();
        if (!ORGANELLIUM$ENABLED || mc == null || mc.level == null) {
            RenderSystem.setupLevelDiffuseLighting(vanillaL0, vanillaL1);
            return;
        }
        float angle = SunDirectional.angleRad(mc.level.getDayTime());
        float[] sun = new float[3];
        SunDirectional.dir(angle, sun);
        float sunStrength = SunDirectional.strength(angle);
        // La luna es la direccion OPUESTA al sol (identidad geometrica de Q-1b): si el sol esta
        // abajo, la luna esta arriba. Su fuerza es la elevacion de la luna.
        float moonStrength = Math.max(0.0f, -sun[1]);

        Vector3f l0 = new Vector3f(ORGANELLIUM$VANILLA_L0);
        Vector3f l1 = new Vector3f(ORGANELLIUM$VANILLA_L1);
        // Mezcla a mano: con la fuerza en 0 los sumandos son 0 y quedan EXACTAMENTE las constantes
        // de vanilla. (JOML: `x/y/z` son campos publicos; `fma` no tiene la firma escalar-vector.)
        float ws = ORGANELLIUM$K * sunStrength;
        float wm = ORGANELLIUM$K * moonStrength;
        l0.x += ws * sun[0];
        l0.y += ws * sun[1];
        l0.z += ws * sun[2];
        l1.x += wm * -sun[0];
        l1.y += wm * -sun[1];
        l1.z += wm * -sun[2];
        RenderSystem.setupLevelDiffuseLighting(l0.normalize(), l1.normalize());
    }
}
