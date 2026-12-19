// [DELTA] L2-Vulkan: luz dinamica/coloreada - LA FUENTE UNICA del calculo (backend-agnostica).
package team.visceral.organellium.render.chunk;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fc;
import org.joml.Vector3f;

import team.visceral.organellium.render.lighting.DynLightCandidates;
import team.visceral.organellium.render.lighting.GlintLight;
import team.visceral.organellium.render.lighting.OrganelliumField;
import team.visceral.organellium.render.lighting.PaseLuz;
import team.visceral.organellium.render.lighting.TransientLightSources;

import java.util.Arrays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * [DELTA] L2-Vulkan (2026-10-19): el calculo de la luz dinamica, en UN SOLO lugar.
 *
 * <p><b>Por que se extrajo</b>: hasta hoy el calculo vivia dentro de
 * {@code DefaultChunkRenderer.setupSunUniforms}, que es el renderer de chunks del camino <b>OpenGL</b>
 * (Embeddium). El backend <b>Vulkan</b> (canonico) NO pasa por ahi: dibuja el terreno con
 * {@code net.vulkanmod.render.chunk.WorldRenderer} y ademas el {@code MixinPlugin} apaga los mixins
 * del camino GL con {@code organellium.render.backend=vulkan} => {@code DynLightState} quedaba
 * <b>vacio para siempre</b> y cualquier uniform que lo leyera habria escrito ceros en silencio.
 * Dos copias del calculo serian dos fuentes de verdad => este archivo es la unica.</p>
 *
 * <p>[DELTA] L2-Vulkan MULTI-FUENTE (2026-10-19): calcula hasta {@link DynLightState#MAX_SOURCES}
 * fuentes (K = 8) - la de la MANO si emite, mas los emisores COLOCADOS mas cercanos - y publica en
 * {@link DynLightState} DOS cosas: el <b>par primario</b> (la fuente mas cercana, para el camino GL
 * y para el par `u_DynLight`/`u_DynLightParams`) y los <b>K arrays</b> que el shader ACUMULA. Antes
 * era UNA sola fuente y con 2+ luces el emisor SALTABA de una a otra (parpadeo / apagado).</p>
 *
 * <p><b>Contrato de salida</b>: el arreglo devuelto es {@code {x, y, z, intensidad, r, g, b}} de la
 * fuente PRIMARIA con la posicion en <b>ESPACIO DE VISTA</b> (rotada: es contra lo que la comparan
 * los shaders del camino GL) e intensidad {@code 0} = INERTE (look exactamente vanilla). Los K
 * arrays de {@link DynLightState} van en <b>mundo relativo a camara SIN rotar</b>, que es el espacio
 * de los fragment shaders del backend VULKAN (no tienen ModelViewMat).</p>
 *
 * <p><b>Flags</b> (los mismos de siempre, ya reenviados en {@code build.gradle.kts}):
 * {@code organellium.render.dynamicLight} (default OFF: es un cambio de look) y
 * {@code organellium.render.dynamicLight.gain} (perilla de brillo sin recompilar). (o^_^o)</p>
 */
public final class DynLightSource {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium");

    /** Traza one-shot de la POLITICA (que fuentes entran): sin esto, "el campo las lleva" y "no hay
     * ninguna fuente" se ven IDENTICO en el log (cero fuentes). */
    private static boolean tracedPolicy;

    /** Resultado reusado: 7 floats, sin allocaciones por frame. Indices = {x,y,z,int,r,g,b}. */
    private static final float[] OUT = new float[7];

    /** [DELTA] P10: cuantas fuentes quedaron empaquetadas para el SPLAT este frame. (o_-) */
    private static int splatCount;

    /** Scratch de la direccion camara->fuente antes de rotarla a espacio de vista. */
    private static final Vector3f SCRATCH = new Vector3f();

    /**
     * [DELTA] LUMINA 2.0 P10 (2026-11-18): EL EMPAQUETADO ES DEL SPLAT (64), no del UBO (8).
     *
     * <p>La lista es UNA: se calcula una vez por frame y la consumen dos sitios con presupuestos
     * distintos -el SPLAT del campo (todas, hasta {@code DynLightSplatSources.MAX}) y el UBO del
     * fragment (las 8 primeras, que son las de mas score)-. Separar el ALMACEN del CONSUMO es lo que
     * permite 64 fuentes sin tocar 16 shaders ni el layout std140.</p>
     */
    public static final int SPLAT_MAX = team.visceral.organellium.render.lighting.DynLightSplatSources.MAX;

    /** Empaquetado de las fuentes (4 floats c/u) para {@link DynLightState#setSources} y el splat. */
    private static final float[] POS = new float[SPLAT_MAX * 4];
    private static final float[] PARAMS = new float[SPLAT_MAX * 4];

    /**
     * [DELTA] L3 (2026-10-19): kill-switch de los emisores EN ENTIDADES (mob con antorcha, item
     * tirado, mob ardiendo). Patron `?` = default TRUE: el flag âŠ˜existe para apagar la feature, existe
     * para poder aislarla en un A/B. Ver docs/plans/luz-fases.md.
     */
    private static final boolean ENTITY_SOURCES =
            !"false".equalsIgnoreCase(System.getProperty("organellium.light.entitySources", "true"));

    /** Scratch del top-K (indices de candidatos, de mayor a menor score). */
    private static final int[] TOP = new int[SPLAT_MAX];

    /** Color de un mob ARDIENDO: no lleva nada en la mano y aun asi emite. (^o^) */
    private static final float FLAME_R = 1.0f;
    private static final float FLAME_G = 0.55f;
    private static final float FLAME_B = 0.20f;

    // [DELTA] LUMINA (2026-10-21): LOS EMISORES DINAMICOS "DE LORE" (los que el General pidio que
    // iluminen porque tienen sentido en el mundo, aunque vanilla no les de luz). Son FUENTES
    // MOVILES O TRANSITORIAS => van por el SPLAT (la misma autoridad que la antorcha en la mano).
    //
    // EL WARDEN: muy leve (es un sentido, no una lampara), verde.
    // [DELTA] LUMINA (2026-10-21, tarde): el General lo cambio: "deberia ser azul 'alma' como la soul
    // lantern" => AZUL ALMA (no verde).
    private static final float WARDEN_R = 0.30f;
    private static final float WARDEN_G = 0.55f;
    private static final float WARDEN_B = 1.00f;
    /** El cristal del End (entidad): el haz de luz, violeta. */
    private static final float CRYSTAL_R = 0.80f;
    private static final float CRYSTAL_G = 0.62f;
    private static final float CRYSTAL_B = 1.00f;
    /** El aliento de dragon: la nube, gris-violeta. */
    private static final float BREATH_R = 0.62f;
    private static final float BREATH_G = 0.50f;
    private static final float BREATH_B = 0.78f;
    /** La cubeta de lava: magma liquido, naranja. */
    private static final float LAVA_R = 1.00f;
    private static final float LAVA_G = 0.45f;
    private static final float LAVA_B = 0.10f;

    /**
     * [DELTA] L2b/P8-ter (2026-10-21): Flag de la luz dinamica. Default OFF (es un cambio de look).
     *
     * <p>[DELTA] P8-ter (2026-10-21): se lee con {@code OrganelliumFlags} =&gt; el <b>-D explicito
     * manda</b> y, si no hay, el <b>archivo del jugador</b>
     * ({@code config/organellium-engine.properties}). POR QUE: el camino de pruebas pasa los flags
     * por Gradle, y el CACHE DE CONFIGURACION de Gradle puede reusar una configuracion vieja =&gt; el
     * cliente recibe el valor de otra corrida (medido el 2026-10-21).</p>
     */
    public static final String FLAG = "organellium.render.dynamicLight";

    /**
     * [DELTA] S4-undecies (2026-11-22) <b>ON POR DEFECTO, Y CON INTERRUPTOR EN EL MENU.</b>
     *
     * <p>El General lo reporto jugando ("no me estaba funcionando la luz dinamica: ir con una
     * antorcha en la mano") y el motivo era el de la landmine 102: el flag vivia SOLO en el archivo
     * del motor, con default OFF, y la pagina de LUMINA tenia el radio y el brillo pero NO el
     * interruptor. Un camino que solo se enciende editando un archivo no existe.</p>
     *
     * <p>El valor efectivo sale de {@link OrganelliumFlags} (el {@code -D} explicito manda y el
     * arnes lo usa) con el default de fabrica ON. Es un {@code static final}: se aplica al
     * reiniciar, como el resto de la pagina. (o_-)</p>
     */
    private static final boolean ENABLED =
            team.visceral.organellium.glue.config.LuminaConfig.engineEnabled()
                    && team.visceral.organellium.glue.config.OrganelliumFlags.getBoolean(FLAG, true);

    /**
     * El valor EFECTIVO del flag, releido del archivo (lo que muestra el interruptor del menu).
     *
     * <p>NO se puede leer {@link #ENABLED}: es {@code static final} y el jugador acaba de tocar el
     * boton; el archivo es la verdad que sobrevive al reinicio. Mismo contrato que
     * {@code LuminaConfig.bloom3dEnabled()}. (o_-)</p>
     */
    public static boolean dynamicLightEnabled() {
        return team.visceral.organellium.glue.config.LuminaConfig.engineEnabled()
                && team.visceral.organellium.glue.config.OrganelliumFlags.getBoolean(FLAG, true);
    }

    /** Escribe el interruptor en el archivo del motor (la proxima sesion lo lee al cargar la clase). (o_-) */
    public static void setDynamicLightEnabled(boolean on) {
        try {
            team.visceral.organellium.glue.config.EngineAutoConfig
                    .writeUserValue(FLAG, Boolean.toString(on));
        } catch (java.io.IOException e) {
            org.apache.logging.log4j.LogManager.getLogger("Organellium")
                    .warn("[DynLight] no pude guardar {}={}", FLAG, on, e);
        }
    }

    /**
     * [DELTA] L2b: GANANCIA de la luz dinamica. Es la unica perilla de brillo y se lee de una
     * propiedad para poder ajustarla SIN recompilar (la iteracion visual cuesta una corrida entera
     * por captura, asi que la perilla tiene que estar fuera del build).
     *
     * <p>[DELTA] P2 (2026-10-20): PUBLICA. El splat del campo (`DynLightSplatSources`) la necesita
     * para deshacer la ganancia y recuperar el NIVEL de vanilla de la fuente (la emision del bloque):
     * `nivel = intensidad * 15 / GAIN`. Sin eso, la luz de la mano tendria un alcance arbitrario.
     */
    public static final float GAIN =
            Float.parseFloat(System.getProperty("organellium.render.dynamicLight.gain", "0.45"));

    private DynLightSource() {
    }

    /**
     * Calcula las fuentes de este frame y las publica en {@link DynLightState}. Devuelve el MISMO
     * arreglo reusado (nunca {@code null}; con el flag OFF o sin fuente queda en ceros).
     *
     * @param modelView matriz model-view del frame (se usa SOLO su rotacion: {@code mulDirection}).
     */
    public static float[] update(Matrix4fc modelView) {
        Arrays.fill(OUT, 0.0f);
        int n = 0;

        if (ENABLED) {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player != null) {
                Vec3 cam = mc.gameRenderer.getMainCamera().getPosition();
                // [DELTA] L2: el color sale de PROMEDIAR la textura del bloque que se tiene en la mano
                // (EmitterColor) => cualquier bloque de cualquier mod emite SU color, sin tablas.
                // [DELTA] LUMINA (2026-10-21): el ITEM de la mano (no solo su BlockState) => la
                // CUBETA DE LAVA (que no es un bloque) ilumina tambien.
                ItemStack heldStack = bestHandItem(mc.player);
                int emit = handLevel(heldStack);
                // [DELTA] L2d: ORIGEN de la fuente de la mano: el pecho del jugador.
                //
                // [DELTA] LUMINA PERF (2026-12-03) **LA LUZ SALE DE ARRIBA DEL CUERPO, NO DE LOS PIES.**
                // Reporte del General: "la luz dinamica sale de abajo de los jugadores y entidades en
                // vez de arriba, es decir, de sus pies". El ancla estaba a +0,9 (la CADERA): el charco
                // caia en el suelo a los pies y el cuerpo quedaba por encima de la fuente. Ahora va a
                // la ALTURA DE LOS OJOS (`getEyeY()`), que es donde va el fuego de la antorcha en la
                // mano y donde el ojo espera que este la luz. Las entidades usan la MISMA regla con su
                // caja (ver `ey` mas abajo). Medido en el banco con un zombi con antorcha: el perfil
                // vertical da el maximo de la fuente en `posVista.y` = eye - camara. (^o^)
                if (emit > 0) {
                    double hx = mc.player.getX();
                    double hy = mc.player.getEyeY();
                    double hz = mc.player.getZ();
                    n = addSourceColored(n, hx, hy, hz, (emit / 15.0f) * GAIN,
                            handColor(heldStack, hx, hy, hz), cam, modelView);
                }
                // [DELTA] L3 (2026-10-19): COLOCADOS + ENTIDADES, puntuados y ordenados.
                // Lo anterior tomaba "los K mas cercanos" (una antorcha a 3 bloques DETRAS de una
                // pared le robaba la ranura a una al frente) y ademas solo veia la MANO del jugador:
                // un mob con antorcha no iluminaba. Ver docs/plans/luz-fases.md.
                if (mc.level != null && n < SPLAT_MAX) {
                    n = addScoredSources(n, mc, cam, modelView);
                }
            }
        }

        // [DELTA] L2-Vulkan multi-fuente: publica SIEMPRE (tambien con n = 0) para que no quede el
        // frame anterior pegado; las ranuras no usadas quedan en CERO (w = 0 => INERTE).
        // [DELTA] P10: al UBO del FRAGMENT solo las 8 primeras (las de mas score); el splat lee la
        // lista entera de `splatPos()`.
        DynLightState.setSources(Math.min(n, DynLightState.MAX_SOURCES), POS, PARAMS);
        splatCount = n;
        // [DELTA] L2c: el MISMO dato primario va al estado compartido, que alimenta los shaders de
        // VANILLA (entidad, sombra, particula) desde el mixin de `ShaderInstance#apply` y ahora
        // tambien el par `u_DynLight`/`u_DynLightParams` del UBO de Vulkan. Una sola fuente para los
        // dos backends. Intensidad 0 => apagado (vanilla exacto).
        DynLightState.set(OUT[0], OUT[1], OUT[2], OUT[3], OUT[4], OUT[5], OUT[6]);
        return OUT;
    }

    /** [DELTA] P10: cuantas fuentes se empaquetaron este frame para el SPLAT (puede ser > 8). (o_-) */
    public static int splatCount() {
        return splatCount;
    }

    /** [DELTA] P10: la lista del SPLAT, en mundo relativo a camara (4 floats por fuente). (o_-) */
    public static float[] splatPos() {
        return POS;
    }

    /** [DELTA] P10: radio + rgb de la lista del SPLAT (4 floats por fuente). (o_-) */
    public static float[] splatParams() {
        return PARAMS;
    }

    /**
     * Agrega una fuente a la ranura {@code n} de {@link #POS}/{@link #PARAMS} (mundo relativo a
     * camara, SIN rotar) y, si es la PRIMARIA (n = 0), llena {@link #OUT} en espacio de VISTA y el
     * estado del par. Devuelve {@code n + 1}.
     */
    private static int addSource(int n, double srcX, double srcY, double srcZ, BlockState state,
                                 int emit, Vec3 cam, Matrix4fc modelView) {
        // [DELTA] P7 (2026-10-20): EL COLOR CON TINTE, EN LA POSICION DE LA FUENTE.
        //
        // POR QUE: el color de un bloque puede depender de su POSICION (el tinte del bioma, o el
        // color propio del mod). Con el promedio de la textura (el camino de antes) la luz en la MANO
        // salia BLANCA (el reporte del General) y el color "se quedaba" en un solo valor.
        // Con el tinte resuelto en la posicion de la fuente, la luz lleva el color que se VE.
        float[] color = EmitterColor.of(state, nivel(), (int) Math.floor(srcX), (int) Math.floor(srcY),
                (int) Math.floor(srcZ));
        return addSourceRaw(n, srcX, srcY, srcZ, (emit / 15.0f) * GAIN,
                color[0], color[1], color[2], cam, modelView);
    }

    /**
     * [DELTA] LUMINA (2026-10-21): la ranura con el color YA resuelto (para las fuentes que no son
     * un bloque: la cubeta de lava, que no tiene BlockState).
     */
    private static int addSourceColored(int n, double srcX, double srcY, double srcZ, float intensity,
                                        float[] color, Vec3 cam, Matrix4fc modelView) {
        return addSourceRaw(n, srcX, srcY, srcZ, intensity, color[0], color[1], color[2], cam, modelView);
    }

    /** El nivel del cliente (para el tinte del bioma). Null si no hay. */
    private static net.minecraft.world.level.Level nivel() {
        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            return mc == null ? null : mc.level;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * [DELTA] L3: la ranura con intensidad y color YA resueltos.
     *
     * <p>Existe porque la politica de seleccion elige entre fuentes de origenes distintos (bloque
     * colocado, mano, entidad) y despues de elegir ya <b>no hay</b> un {@code BlockState} del que
     * sacar el color: el candidato elegido solo tiene posicion, intensidad y color.
     */
    private static int addSourceRaw(int n, double srcX, double srcY, double srcZ, float intensity,
                                    float colR, float colG, float colB, Vec3 cam, Matrix4fc modelView) {
        // [DELTA] LUMINA 2.0 (2026-11-19, T5) **EL MISMO COLOR QUE LOS COLOCADOS: PURO, SIN
        // COMPENSAR POR CANAL.**
        //
        // Aqui vivia `PaseLuz.tonoCompensado` (2026-11-17, noche 8) porque la antorcha en la MANO se veia
        // mas apagada que la colocada en el suelo. La razon sigue siendo buena, la cuenta no: dividir el
        // color por su luminancia hay que hacerlo como ESCALAR y en la composicion (`orgPropio`), no
        // canal a canal en el color, porque el color acaba en 8 bits y el recorte por canal pone el
        // verde de una antorcha al 93 % del rojo ("casi verdosas", el reporte del 19-11). Este es el
        // UNICO punto de entrada de la luz dinamica (mano, colocados, entidades, llama), asi que la
        // perilla `organellium.luz.croma` se aplica aqui y los cuatro se ven igual. (⌒‿⌒)
        float[] tn = PaseLuz.tonoSaturado(colR, colG, colB);
        colR = tn[0];
        colG = tn[1];
        colB = tn[2];
        int o = n * 4;
        POS[o] = (float) (srcX - cam.x);
        POS[o + 1] = (float) (srcY - cam.y);
        POS[o + 2] = (float) (srcZ - cam.z);
        POS[o + 3] = intensity;

        PARAMS[o] = DynLightState.radius();
        PARAMS[o + 1] = colR;
        PARAMS[o + 2] = colG;
        PARAMS[o + 3] = colB;

        if (n == 0) {
            // [DELTA] L2-Vulkan: el vector CAMARA -> fuente SIN rotar es el que consume el UBO del
            // backend Vulkan (sus fragmentos estan en mundo relativo a camara, sin rotar). El camino
            // GL sigue leyendo la forma ROTADA (view space) de DynLightState.data().
            DynLightState.setWorld(POS[o], POS[o + 1], POS[o + 2]);
            // Vector CAMARA -> fuente transformado por la rotacion de la vista
            // (`mulDirection` ignora la traslacion: exactamente lo que se quiere aca).
            SCRATCH.set(POS[o], POS[o + 1], POS[o + 2]).mulDirection(modelView);
            OUT[0] = SCRATCH.x;
            OUT[1] = SCRATCH.y;
            OUT[2] = SCRATCH.z;
            OUT[3] = intensity;
            OUT[4] = colR;
            OUT[5] = colG;
            OUT[6] = colB;
        }
        return n + 1;
    }

    /**
     * [DELTA] L3 (2026-10-19): junta TODOS los candidatos (emisores COLOCADOS + emisores en
     * ENTIDADES), los PUNTUA y llena las ranuras con los mejores.
     *
     * <p><b>Por que no "los K mas cercanos"</b>: el score mide lo que la fuente va a aportar a la
     * PANTALLA (intensidad x visibilidad x falloff), no la distancia. Una antorcha a 3 bloques
     * DETRAS de una pared puntua bajo y deja la ranura libre para una al frente.
     *
     * <p><b>Por que las entidades importan</b>: hasta hoy la unica fuente de entidad era la MANO del
     * jugador. Un mob con antorcha, un item tirado o un mob ardiendo no iluminaban nada: no era un
     * detalle visual, era el sistema sin ver una clase entera de fuentes.
     */
    private static int addScoredSources(int n, Minecraft mc, Vec3 cam, Matrix4fc modelView) {
        float radius = DynLightState.radius();
        Vec3 look = mc.player.getViewVector(1.0f);
        DynLightCandidates.reset();

        // (a) emisores COLOCADOS. Se piden MAS que K para que la puntuacion tenga de donde elegir.
        //
        // [DELTA] C2-fix (2026-10-19): LOS COLOCADOS SOLO ENTRAN SI EL CAMPO NO LOS LLEVA.
        //
        // MEDIDO (con captura, y es la causa de los 3 reportes mas graves del General): los emisores
        // colocados entraban por DOS lados -- el CAMPO (horneado, con color y oclusion) Y este camino
        // (por fragmento, con `organellium_apply_light`). La consecuencia no era "un poco mas de luz":
        //   (1) `kSum` sumaba las 8 fuentes y SATURABA en 1,0 sobre TODO el cuarto (radio 32 + 4a
        //       potencia no alcanza cuando hay 5 emisores juntos) => el modelo HSV subia el VALOR a
        //       0,98 en toda la superficie => una NIEBLA GRIS pareja sin color ni falloff (el "fog raro
        //       que no se quita ni iluminando");
        //   (2) el mismo termino bajaba la SATURACION (ver el fix de `hsv.y` en organellium_light.glsl)
        //       => los colores salian lavados;
        //   (3) al saturar el valor, las SOMBRAS del campo (que si existen) quedaban tapadas.
        // => UNA AUTORIDAD POR TERMINO: los emisores COLOCADOS los lleva el CAMPO; este camino se queda
        // con las fuentes que NO pueden estar horneadas (la MANO y las ENTIDADES: un mob con antorcha,
        // un item tirado, un mob ardiendo) => ya no hay doble cuenta y lo que se suma es LEGITIMO.
        if (!OrganelliumField.SAMPLE) {
            BlockPos[] near = WorldLightSource.nearestK(mc.level, mc.player, DynLightCandidates.MAX_CANDIDATES);
            for (BlockPos p : near) {
                if (p == null) {
                    continue;
                }
                BlockState state = mc.level.getBlockState(p);
                int e = state.getLightEmission();
                if (e <= 0) {
                    continue;
                }
                float[] c = EmitterColor.of(state, mc.level, p.getX(), p.getY(), p.getZ());
                // Centro del bloque: la luz sale de donde esta la fogata, no del jugador.
                DynLightCandidates.offer(p.getX() + 0.5, p.getY() + 0.5, p.getZ() + 0.5,
                        (e / 15.0f) * GAIN, c[0], c[1], c[2],
                        radius, cam.x, cam.y, cam.z, (float) look.x, (float) look.y, (float) look.z);
            }
        } else if (!tracedPolicy) {
            tracedPolicy = true;
            LOGGER.info("[DynLight] politica: los emisores COLOCADOS los lleva el CAMPO "
                    + "(organellium.light.field.sample=true) => este camino solo aporta MANO y ENTIDADES "
                    + "(sin doble cuenta). Con el muestreo apagado, vuelven a entrar aca.");
        }

        // [DELTA] LUMINA (2026-10-21): LA CUBETA DE LAVA EN LA MANO (lore: lleva magma dentro).
        // No es un bloque (es un ITEM) => `heldBlockState` no la ve => se ofrece a mano. Cuando se
        // USA, coloca lava (que ya ilumina como bloque).
        if (mc.player.getMainHandItem().is(net.minecraft.world.item.Items.LAVA_BUCKET)
                || mc.player.getOffhandItem().is(net.minecraft.world.item.Items.LAVA_BUCKET)) {
            // [DELTA] LUMINA PERF (2026-12-03): la MISMA regla que la antorcha en la mano (altura de
            // los ojos), no la cadera. (^o^)
            DynLightCandidates.offer(mc.player.getX(), mc.player.getEyeY(), mc.player.getZ(),
                    (15 / 15.0f) * GAIN, LAVA_R, LAVA_G, LAVA_B, radius, cam.x, cam.y, cam.z,
                    (float) look.x, (float) look.y, (float) look.z);
        }

        // [DELTA] LUMINA PERF (2026-12-03): **EL JUGADOR CON ARMADURA/ARMA ENCANTADA SUE(L)TA LUZ.**
        // Va aqui (y no en el bucle de entidades) porque `mc.player` se SALTA alli: su mano ya ocupa
        // la ranura 0. El punto es la altura de los OJOS, la misma regla que la antorcha en la mano,
        // para que el charco no salga de los pies. El color lo pone el glint del resourcepack
        // (`GlintLight.color()`). Se ofrece UN candidato por jugador aunque lleve varias piezas: la
        // luz es del PORTADOR, no de cada casco. (^o^)
        if (GlintLight.ACTIVO) {
            float glintNivel = GlintLight.nivel(mc.player);
            if (glintNivel > 0.0f) {
                float[] gc = GlintLight.color();
                DynLightCandidates.offer(mc.player.getX(), mc.player.getEyeY(), mc.player.getZ(),
                        (glintNivel / 15.0f) * GAIN, gc[0], gc[1], gc[2], radius,
                        cam.x, cam.y, cam.z, (float) look.x, (float) look.y, (float) look.z);
            }
        }

        // [DELTA] LUMINA (2026-10-21): LAS FUENTES TRANSITORIAS (las EXPLOSIONES: el General las
        // pidio por lore). No son ni un bloque ni una entidad => viven en su propia lista, con
        // vida, y se ofrecen al MISMO top-K que las demas => van por el SPLAT (la misma autoridad
        // que la antorcha en la mano).
        TransientLightSources.tick();
        for (int i = 0; i < TransientLightSources.count(); i++) {
            DynLightCandidates.offer(
                    TransientLightSources.x(i),
                    TransientLightSources.y(i),
                    TransientLightSources.z(i),
                    TransientLightSources.intensity(i),
                    TransientLightSources.r(i),
                    TransientLightSources.g(i),
                    TransientLightSources.b(i),
                    TransientLightSources.radius(i),
                    cam.x, cam.y, cam.z, (float) look.x, (float) look.y, (float) look.z);
        }

        // (b) emisores en ENTIDADES. Este scan SI corre por frame (las entidades se mueven) => el
        // filtro por RADIO va ANTES de tocar el inventario, que es lo caro. Un solo getBbHeight y un
        // solo distanceToSqr por entidad es lo que mantiene esto barato con cientos de entidades.
        if (ENTITY_SOURCES) {
            double r2 = (double) radius * radius;
            for (Entity ent : mc.level.entitiesForRendering()) {
                if (ent == mc.player) {
                    continue; // la mano del jugador ya ocupa la ranura 0
                }
                if (ent.distanceToSqr(cam.x, cam.y, cam.z) >= r2) {
                    continue;
                }
                // [DELTA] LUMINA PERF (2026-12-03) **LA MISMA REGLA QUE LA MANO: LA LUZ SALE DE ARRIBA
                // DEL CUERPO, NO DE LOS PIES.** `getY() + bbHeight*0.6` era la cadera (y en un mob
                // bajo, casi el suelo): el charco caia a los pies. Ahora el 85 % de la caja: el pecho
                // alto / la cabeza (1,66 en un zombi de 1,95; 1,10 en una oveja de 1,30). Un item
                // tirado cae en su propia caja, que es donde esta. (^o^)
                double ey = ent.getY() + ent.getBbHeight() * 0.85;
                // [DELTA] LUMINA (2026-10-21): el ITEM (no solo su BlockState) => la CUBETA DE
                // LAVA ilumina tambien cuando la TIRAS (el General: "cuando la tiro no ilumina").
                ItemStack heldStack = null;
                if (ent instanceof LivingEntity living) {
                    heldStack = bestHandItem(living);
                } else if (ent instanceof ItemEntity item) {
                    heldStack = item.getItem();
                }
                if (heldStack != null) {
                    int e = handLevel(heldStack);
                    if (e > 0) {
                        float[] c = handColor(heldStack, ent.getX(), ey, ent.getZ());
                        DynLightCandidates.offer(ent.getX(), ey, ent.getZ(), (e / 15.0f) * GAIN,
                                c[0], c[1], c[2], radius, cam.x, cam.y, cam.z,
                                (float) look.x, (float) look.y, (float) look.z);
                    }
                }
                // [DELTA] LUMINA PERF (2026-12-03): **LA ENTIDAD CON ARMADURA/ARMA ENCANTADA.**
                // Mismo criterio que el jugador (manos + las cuatro piezas, color del glint del pack),
                // en la MISMA altura `ey` del cuerpo. Sirve para mobs, aldeanos y OTROS jugadores del
                // multijugador (todos son `LivingEntity`). Un item TIRADO no entra: lo que el usuario
                // pidio es "llevar" armaduras o armas. (^-^)
                if (GlintLight.ACTIVO && ent instanceof LivingEntity livGlint) {
                    float glintNivel = GlintLight.nivel(livGlint);
                    if (glintNivel > 0.0f) {
                        float[] gc = GlintLight.color();
                        DynLightCandidates.offer(ent.getX(), ey, ent.getZ(),
                                (glintNivel / 15.0f) * GAIN, gc[0], gc[1], gc[2], radius,
                                cam.x, cam.y, cam.z, (float) look.x, (float) look.y, (float) look.z);
                    }
                }
                // Un mob ARDIENDO emite aunque no lleve nada: sin esto, el fuego no ilumina. (^o^)
                // [DELTA] (2026-12-18) **EL MOB ARDIENDO ALUMBRA COMO EL BLOQUE DE FUEGO: NIVEL 15.**
                //
                // MEDIDO en `mobFuego3` (zombi con `Fire` en la oscuridad, sonda en su cabeza): con
                // (10/15)*GAIN*0.6 = nivel 6 y factor 0,4 el compuesto daba `0xff03070d` (luma 0,031)
                // y la llama se veia marron oscuro. La causa: desde R2/R3 la entidad compone con
                // NUESTRO campo (el lightmap 15 que vanilla pone al sprite de fuego se ignora dentro
                // de la caja) y un nivel 6, tras el suelo de `orgPropio` (0,0995), no llega ni a
                // verse. El fuego es un fuego: el bloque emite 15, el mob da 15. (o_o)
                if (ent.isOnFire()) {
                    DynLightCandidates.offer(ent.getX(), ey, ent.getZ(), (15 / 15.0f) * GAIN,
                            FLAME_R, FLAME_G, FLAME_B, radius, cam.x, cam.y, cam.z,
                            (float) look.x, (float) look.y, (float) look.z);
                }
                // [DELTA] LUMINA (2026-10-21): LOS EMISORES DE LORE (moviles/transitorios => SPLAT).
                //
                // EL WARDEN: "muy leve" (lo pidio el General), pero el 2026-10-21 (tarde) dijo que
                // "ilumina demasiado poquito" => subio de nivel 3 a 6 (sigue siendo la fuente mas
                // tenue de todas, pero se ve). Verde (el color de su eco).
                if (ent instanceof net.minecraft.world.entity.monster.warden.Warden) {
                    DynLightCandidates.offer(ent.getX(), ey, ent.getZ(), (6 / 15.0f) * GAIN,
                            WARDEN_R, WARDEN_G, WARDEN_B, radius, cam.x, cam.y, cam.z,
                            (float) look.x, (float) look.y, (float) look.z);
                }
                // EL CRISTAL DEL END (la entidad): el haz de luz violeta. OJO: en 1.21.1 el cristal del
                // End es SOLO la entidad (`net.minecraft.world.entity.boss.enderdragon.EndCrystal`):
                // NO existe `Blocks.END_CRYSTAL` (el General lo corrigio el 2026-10-21).
                if (ent instanceof net.minecraft.world.entity.boss.enderdragon.EndCrystal) {
                    DynLightCandidates.offer(ent.getX(), ey, ent.getZ(), (10 / 15.0f) * GAIN,
                            CRYSTAL_R, CRYSTAL_G, CRYSTAL_B, radius, cam.x, cam.y, cam.z,
                            (float) look.x, (float) look.y, (float) look.z);
                }
                // EL ALIENTO DE DRAGON: la nube (un AreaEffectCloud con la particula de aliento). Es
                // una ENTIDAD con vida => el bucle de entidades ya la ve, sin ninguna lista de vida.
                if (ent instanceof net.minecraft.world.entity.AreaEffectCloud cloud
                        && cloud.getParticle() == net.minecraft.core.particles.ParticleTypes.DRAGON_BREATH) {
                    DynLightCandidates.offer(ent.getX(), ey, ent.getZ(), (7 / 15.0f) * GAIN,
                            BREATH_R, BREATH_G, BREATH_B, radius, cam.x, cam.y, cam.z,
                            (float) look.x, (float) look.y, (float) look.z);
                }
                // EL ALIENTO DE DRAGON, "EL OBJETO" (2026-10-21, tarde): el General aclaro que se
                // referia al OBJETO (la bola de fuego que lanza el dragon: la `DragonFireball`) y que
                // la nube tambien valia. Las dos: la bola (nivel 10, el color de su fuego) y la nube.
                if (ent instanceof net.minecraft.world.entity.projectile.DragonFireball) {
                    DynLightCandidates.offer(ent.getX(), ey, ent.getZ(), (10 / 15.0f) * GAIN,
                            CRYSTAL_R, BREATH_G, BREATH_B, radius, cam.x, cam.y, cam.z,
                            (float) look.x, (float) look.y, (float) look.z);
                }
            }
        }

        int got = DynLightCandidates.topK(SPLAT_MAX - n, TOP);
        for (int i = 0; i < got; i++) {
            int c = TOP[i];
            // El candidato guarda la posicion RELATIVA a la camara => se le vuelve a sumar la camara.
            n = addSourceRaw(n,
                    cam.x + DynLightCandidates.x(c),
                    cam.y + DynLightCandidates.y(c),
                    cam.z + DynLightCandidates.z(c),
                    DynLightCandidates.intensity(c),
                    DynLightCandidates.r(c), DynLightCandidates.g(c), DynLightCandidates.b(c),
                    cam, modelView);
        }
        return n;
    }

    /** El emisor mas fuerte de las dos manos de una entidad viva, o {@code null}. */
    private static BlockState bestHand(LivingEntity living) {
        BlockState main = blockStateOf(living.getMainHandItem());
        BlockState off = blockStateOf(living.getOffhandItem());
        if (main == null) {
            return off;
        }
        if (off == null) {
            return main;
        }
        return off.getLightEmission() > main.getLightEmission() ? off : main;
    }

    /**
     * [DELTA] LUMINA (2026-10-21): EL NIVEL DE EMISION DE UN <b>ITEM</b> (0 = no ilumina).
     *
     * <p>Cubre los dos caminos: un item que es un BLOQUE (una antorcha: por
     * {@code getLightEmission()}) y un item que es una FUENTE SIN SER BLOQUE (la cubeta de lava, que
     * antes no iluminaba ni en la mano ni tirada).</p>
     */
    private static int handLevel(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return 0;
        }
        BlockState state = blockStateOf(stack);
        if (state != null) {
            return state.getLightEmission();
        }
        return team.visceral.organellium.render.lighting.LoreEmitters.itemLevel(stack);
    }

    /** El color de un item emisor (el de su bloque, o el de la regla de lore). */
    private static float[] handColor(ItemStack stack, double srcX, double srcY, double srcZ) {
        BlockState state = blockStateOf(stack);
        if (state != null) {
            return EmitterColor.of(state, nivel(), (int) Math.floor(srcX), (int) Math.floor(srcY),
                    (int) Math.floor(srcZ));
        }
        float[] lore = team.visceral.organellium.render.lighting.LoreEmitters.itemColor(stack);
        return lore != null ? lore : new float[] { 1.0f, 1.0f, 1.0f };
    }

    /**
     * [DELTA] LUMINA (2026-10-21): el item de la mano que mas ilumina (o null). Cubre los items que
     * NO son bloques (la cubeta de lava), que antes se perdian por el camino de solo-BlockItem.
     */
    private static ItemStack bestHandItem(LivingEntity living) {
        ItemStack main = living.getMainHandItem();
        ItemStack off = living.getOffhandItem();
        int e1 = handLevel(main);
        int e2 = handLevel(off);
        if (e1 <= 0) {
            return e2 > 0 ? off : null;
        }
        if (e2 <= 0) {
            return main;
        }
        return e2 > e1 ? off : main;
    }

    /**
     * [DELTA] L4/L2: el {@code BlockState} de lo que el jugador tiene en la mano, o {@code null}.
     */
    private static BlockState heldBlockState(Player player) {
        return bestHand(player);
    }

    /**
     * [DELTA] L3: el {@code BlockState} emisor de un stack, o {@code null}. Se extrajo de
     * {@link #heldBlockState} para reusarlo con las ENTIDADES (mob con antorcha, item tirado).
     * Generico a proposito: de aca salen TANTO la emision (brillo) como el color promedio de la
     * textura, asi que un bloque de un mod funciona sin ninguna lista hardcodeada.
     */
    private static BlockState blockStateOf(ItemStack stack) {
        if (stack.getItem() instanceof net.minecraft.world.item.BlockItem blockItem) {
            BlockState state = blockItem.getBlock().defaultBlockState();
            return state.getLightEmission() > 0 ? state : null;
        }
        return null;
    }
}
