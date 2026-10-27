// [DELTA] Organellium (2026-10-19) - F-SUN: LA SOMBRA DEL SOL/LUNA (CSM del vendor) en el terreno.
//
// QUE ES ESTO: el vendor YA TIENE un cascaded shadow map del sol/luna (`net.vulkanmod.vulkan.pass.
// ShadowMap`: 3 cascadas, radios 24/48/48 bloques, resolucion 1024..2560, y las ENTIDADES YA ENTRAN
// => la silueta de los mobs sale GRATIS). El pase se renderiza en FRAME_START (antes del terreno) pero
// con un gate (`postShaderActive()`) que en nuestra config esta APAGADO (el camino de post-proceso del
// vendor). Esta clase:
//
//   1) expone el flag `-Dorganellium.render.sunShadow` que abre ese gate (el camino del vendor queda
//      EXACTAMENTE igual),
//   2) bindea las 3 imagenes de profundidad de las cascadas a los slots 7/8/9 (SON POR FRAME),
//   3) da el valor del uniform `u_OrgSunShadow` (0/1) que lee el shader.
//
// POR QUE UN CSM Y NO EL CAMPO (voxel-lite): el campo se HORNEA (2.07 ms por seccion => 256 secciones =
// 0.53 s) y su resolucion es de 1 bloque => la silueta de una entidad saldria como una escalera de
// bloques, habria que re-hornear 30-60 secciones POR FRAME (4-8x el presupuesto) y la sombra iria con
// retraso de frames (=> el sintoma de "fluctua", causado por diseno). El CSM ya esta escrito, es por
// pixel y no invalida nada. Ver `docs/plans/luz-f-sun.md` y `docs/plans/luz-arquitectura-final.md` §7.
//
// REGLAS FIJAS (requisitos del General, 2026-10-19):
//   - la sombra del sol se aplica SOLO al termino de CIELO => nunca al termino por pixel de la entidad
//     => un mob NO se oscurece con su propia silueta (el "self-shadow" tipico),
//   - el DDA por pixel recorre la grilla de BLOQUES => las entidades no estan en ella => un mob ya no
//     se sombrea a si mismo con su propia antorcha.
//
// LANDMINE: las imagenes de las cascadas son POR FRAME (`Renderer.getCurrentFrame()`) => hay que
// re-bindearlas cada frame o la sombra arrastra un frame (visible al girar la camara).
// LANDMINE: `bindShaderTextures` (del vendor) pisa los slots con la textura BLANCA cuando no hay una
// textura GL => los slots 7/8/9 se marcan como "de Organellium" (`bindOwnedTexture`) para que no los
// pise (mismo mecanismo que los slots 5/6 del campo y de la grilla).

package team.visceral.organellium.render.lighting;

import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.pass.DefaultMainPass;
import net.vulkanmod.vulkan.pass.MainPass;
import net.vulkanmod.vulkan.texture.VulkanImage;
import net.vulkanmod.vulkan.texture.VTextureSelector;

public final class SunShadow {

    /**
     * Flag de sesion (reenviado en build.gradle.kts).
     *
     * <p>[DELTA] 2026-10-19: **OFF por defecto (REVERTIDO)**. Se puso ON para que el General lo viera
     * en juego normal y el reporte fue: *"las sombras producidas por el sol y noche estan muy
     * bugeadas, a veces se ven bien, a veces muy mal"*. Con capturas: un corte diagonal gigante
     * cruzando el paisaje (el borde de la cascada 0 del CSM aplicado como si fuera una sombra) y
     * manchas oscuras en el agua. O sea: el CSM del vendor, tal cual, NO es integrable tal cual en
     * nuestro terreno (el extent/depth de la cascada y el reparto de cascadas hay que ajustarlo).
     * ⇒ **El mundo NO puede quedar peor que antes**: apagado por defecto, con kill-switch para
     * experimentally.
     *
     * <p>[DELTA] 2026-10-19 (tarde): **EL DIAGNOSTICO Y EL ARREGLO**. Las tres causas, con numeros
     * (el detalle en `docs/plans/luz-f-sun.md`):
     * <ol>
     *   <li>**La posicion de la busqueda**: el mapa de sombras esta en el espacio RELATIVO A LA
     *       CAMARA DE SOMBRA y el fragmento llega relativo a la camara de PANTALLA. El paso de uno al
     *       otro es `rel + (FogCameraPos - FogShadowCameraPos)`, pero `FogCameraPos` NO se capturaba
     *       nunca con nuestra config (`captureWorldViewMatrix` del vendor solo corre con su
     *       post-proceso o el TAA) =&gt; `FogCameraPos = (0,0,0)` =&gt; se buscaba en `rel - camara`
     *       =&gt; la sombra salia desplazada y el corte de la cascada caia en cualquier parte.</li>
     *   <li>**El borde de la cascada**: la ortho de cada cascada es un CUADRADO de lado `2R`
     *       (R = 24/48/48) centrado en la camara =&gt; su borde son 4 rectas =&gt; en el mundo se ven
     *       como LINEAS. ARREGLO: la sombra se apaga de forma progresiva en la franja exterior del
     *       mapa (`ORG_SUN_EDGE_FADE` en `organellium_sun.glsl`).</li>
     *   <li>**El sesgo y el offset por normal**: dependian de `FogSunDir` (= 0, misma causa que 1)
     *       =&gt; `ndl` caia al minimo (0.05) =&gt; el sesgo era el maximo (0.001 en ndc = 0.48
     *       bloques con el rango de profundidad del vendor) =&gt; la sombra se despega.</li>
     * </ol>
     * El extent (la ortho cubre el radio exacto) y el rango de profundidad (+/-120 bloques en el eje
     * del sol, que sobran para los oclusores de una cascada de 48) NO hubo que tocarlos: MEDIDOS.
     *
     * <p>Para reactivarlo: {@code -Dorganellium.render.sunShadow=true}.
     */
    /**
     * [DELTA] LUMINA (2026-10-21): EL F-SUN **NO** ES UNA PERILLA DE LUMINA.
     *
     * <p>POR QUE (decision del General, 2026-10-21): "las sombras del SUN-F no deben estar anadidas
     * ni activables porque quedaron hechas a medias". Este sistema (el CSM del vendor: 3 cascadas,
     * PCF, y el fade del borde) esta a MEDIAS: nunca se ha visto con relieve y su_encoder no esta
     * previsto. => LUMINA NO lo expone y NO lo activa (sigue siendo OFF, con su flag de
     * desarrollo aparte). Las sombras de bloques de LUMINA son las del CAMPO DE IRRADIANCIA (la
     * oclusion de los muros), que es otra cosa.</p>
     *
     * <p>Se deja el flag propio (OFF) para que el experimentally se pueda mirar a mano.</p>
     */
    public static final boolean ENABLED = "true".equalsIgnoreCase(
            System.getProperty("organellium.render.sunShadow", "false"));

    /** Slot del selector de texturas = binding del `@Sampler` en TerrainPipelineBase. */
    public static final int SLOT_CASCADE0 = 7;
    public static final int SLOT_CASCADE1 = 8;
    public static final int SLOT_CASCADE2 = 9;

    /** El valor del uniform `u_OrgSunShadow` (0 = apagado, 1 = la sombra se aplica). */
    public static float value() {
        return ENABLED ? 1.0f : 0.0f;
    }

    /**
     * Bindea las 3 cascadas del CSM a los slots 7/8/9. UNA VEZ POR FRAME, antes de dibujar el terreno
     * (lo mismo que el feed de luz dinamica).
     */
    public static void bindCascades() {
        if (!ENABLED) {
            return;
        }
        MainPass mainPass = Renderer.getInstance().getMainPass();
        if (!(mainPass instanceof DefaultMainPass pass)) {
            return;
        }
        VulkanImage c0 = pass.getCascadeDepthImage(0);
        bind(SLOT_CASCADE0, c0);
        bind(SLOT_CASCADE1, pass.getCascadeDepthImage(1));
        bind(SLOT_CASCADE2, pass.getCascadeDepthImage(2));
        // Traza one-shot: sin esto, "el flag no llego" y "llego pero el mapa de sombras no esta" se
        // ven igual (pantalla sin sombra) y mandan a buscar el bug al lugar equivocado.
        if (!traced) {
            traced = true;
            net.vulkanmod.Initializer.LOGGER.info(
                    "[F-SUN] sombra del sol/luna ON: cascada0={} (null = el pase de sombras no ha "
                            + "corrido todavia: el gate del vendor o `shadowsEnabled` de la config)",
                    c0 == null ? "null" : "ok");
        }
    }

    private static boolean traced;

    private static void bind(int slot, VulkanImage image) {
        if (image == null) {
            return;                       // el shadow map todavia no esta listo => el shader no muestrea
        }
        VTextureSelector.bindOwnedTexture(slot, image);
    }

    private SunShadow() {
    }
}
