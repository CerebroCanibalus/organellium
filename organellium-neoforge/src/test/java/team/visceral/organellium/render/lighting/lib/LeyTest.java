// [DELTA] LUMINA 2.0 (2026-11-17) - puerta de la LEY.
//
// Fija la ley de vanilla tal como esta en `build/_extract/.../LightTexture.java`, para que no vuelva a
// haber tres copias que se desincronicen. Los numeros NO son inventados: cada uno sale de una linea de la
// fuente y esta citado en el test.
package team.visceral.organellium.render.lighting.lib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Locale;

import org.junit.jupiter.api.Test;

class LeyTest {

    private static final float EPS = 1.0e-5f;

    /**
     * `LightTexture.getBrightness`: `f = nivel/15; f1 = f/(4-3f)`. En los extremos y en el medio.
     * (o_-)
     */
    @Test
    void laCurvaDeNivelEsLaDeVanilla() {
        assertEquals(0.0f, Ley.curvaNivel(0.0f), EPS, "nivel 0 tiene que dar 0");
        assertEquals(1.0f, Ley.curvaNivel(1.0f), EPS, "nivel 15 tiene que dar 1");
        assertEquals(0.2f, Ley.curvaNivel(0.5f), EPS, "0,5/(4-1,5) = 0,2");
        float anterior = -1.0f;
        for (int i = 0; i <= 15; i++) {
            float c = Ley.curvaNivel(i / 15.0f);
            assertTrue(c > anterior, "la curva tiene que ser monotona en el nivel " + i);
            anterior = c;
        }
        // y satura fuera de rango en vez de explotar
        assertEquals(1.0f, Ley.curvaNivel(3.0f), EPS);
        assertEquals(0.0f, Ley.curvaNivel(-2.0f), EPS);
    }

    /** El ambiente entra DENTRO de `getBrightness`, no se suma aparte (Nether 0,1 / End 0). (o_-) */
    @Test
    void elAmbienteNoSeSumaDosVeces() {
        assertEquals(0.0f, Ley.brilloDeNivel(0, 0.0f), EPS);
        assertEquals(1.0f, Ley.brilloDeNivel(15, 0.0f), EPS);
        assertEquals(0.1f, Ley.brilloDeNivel(0, 0.1f), EPS, "nivel 0 en el Nether es SU ambiente");
        assertEquals(1.0f, Ley.brilloDeNivel(15, 0.1f), EPS, "el nivel maximo sigue siendo 1");
        for (int n = 0; n <= 15; n++) {
            assertTrue(Ley.brilloDeNivel(n, 0.1f) <= 1.0f, "nunca puede pasar de 1");
            assertTrue(Ley.brilloDeNivel(n, 0.1f) >= 0.1f, "nunca puede bajar del ambiente");
        }
    }

    /**
     * `LightTexture:114-116`: la luz de bloque NO es blanca. A media intensidad el canal rojo manda y el
     * azul se queda muy corto: es el ambar de la antorcha. (o_-)
     */
    @Test
    void laLuzDeBloqueEsAmbar() {
        float[] c = new float[3];
        Ley.colorBloque(0.5f, c);
        assertEquals(0.5f, c[0], EPS, "el rojo es el nivel tal cual");
        assertEquals(0.5f * ((0.5f * 0.6f + 0.4f) * 0.6f + 0.4f), c[1], EPS);
        assertEquals(0.5f * (0.5f * 0.5f * 0.6f + 0.4f), c[2], EPS);
        assertTrue(c[0] > c[1] && c[1] > c[2], "tiene que decrecer: ambar, no blanco");
        float[] maximo = new float[3];
        Ley.colorBloque(1.0f, maximo);
        assertEquals(1.0f, maximo[0], EPS);
        assertEquals(1.0f, maximo[1], EPS, "a tope el ambar se cierra en blanco");
        assertEquals(1.0f, maximo[2], EPS);
    }

    /** `LightTexture:106`: el cielo es AZULADO cuando no es pleno dia. (o_-) */
    @Test
    void elCieloEsAzulado() {
        float[] pleno = new float[3];
        Ley.colorCielo(1.0f, 1.0f, pleno);
        assertEquals(1.0f, pleno[0], EPS);
        assertEquals(1.0f, pleno[2], EPS);
        float[] noche = new float[3];
        Ley.colorCielo(0.2f, 1.0f, noche);
        assertTrue(noche[2] > noche[0], "de noche el cielo tira a azul");
        assertEquals(1.0f, noche[2], EPS);
    }

    /**
     * LA COMPOSICION. Sin cielo y sin bloque, vanilla NO da negro: los dos `lerp(0,75,0,04)` dejan 0,0588
     * y la opcion de brillo (`LightTexture:151-155`) lo sube a <b>0,1371</b>. Es el "el mundo nunca es
     * negro del todo" del juego, y hay que reproducirlo ENTERO: quedarse en 0,0588 era terminar dos pasos
     * antes que el texel. (o_-)
     */
    @Test
    void elSueloDeLaLuzEsElDeVanillaYNoCero() {
        float[] c = new float[3];
        Ley.luzDeNiveles(0, 0, 0.0f, 0.0f, false, 1.0f, c);
        assertEquals(0.0995f, c[0], 2.0e-4f, "el suelo es el paso a gris + la opcion de brillo + paso a gris");
        assertEquals(c[0], c[1], EPS);
        assertEquals(c[0], c[2], EPS);
        assertEquals(c[0], Ley.sueloAcabado(), 1.0e-6f, "y es el mismo `sueloAcabado()` que resta el campo");
    }

    /**
     * **LA OPCION DE BRILLO ES PARTE DEL TEXEL, Y NO ES MONOTONA EN LA FORMA QUE PARECE.**
     *
     * <p>Sin ella, el TERMINO de bloque valia entre el 48 % y el 60 % del de vanilla (medido en la
     * escena `sala` con la GI apagada) y el charco se apagaba antes de su radio. Aqui se fija el numero,
     * no la intencion: a nivel 6 el texel de vanilla es 0,459 y la tabla pura 0,214.</p>
     */
    @Test
    void laOpcionDeBrilloLlevaElTexelDondeEstaVanilla() {
        float[] c = new float[3];
        Ley.luzDeNiveles(6, 0, 0.0f, 0.0f, false, 1.0f, c);
        System.out.printf(Locale.ROOT, "[ley] nivel 6: texel=%.4f (tabla+ganancia=%.4f)%n",
                c[0], Math.min(1.0f, Math.min(1.0f, Ley.brilloDeNivel(6, 0.0f) * Ley.GANANCIA)));
        assertEquals(0.4594f, c[0], 2.0e-3f,
                "el rojo del texel a nivel 6: 0,459 (con la opcion de brillo), no 0,214 (la tabla pura)");
        // y el nivel 0 NO es cero: el suelo
        float[] z = new float[3];
        Ley.luzDeNiveles(0, 0, 0.0f, 0.0f, false, 1.0f, z);
        assertTrue(z[0] > 0.09f, "el suelo tiene que estar (0,0995), no 0,0588 ni 0");
    }

    /** La oclusion solo puede quitar luz del termino de bloque, y es monotona. (o_-) */
    @Test
    void laOclusionSoloBajaElTerminoDeBloque() {
        float[] libre = new float[3];
        float[] tapado = new float[3];
        float[] soloCielo = new float[3];
        Ley.luzDeNiveles(14, 8, 0.0f, 1.0f, false, 1.0f, libre);
        Ley.luzDeNiveles(14, 8, 0.0f, 1.0f, false, 0.0f, tapado);
        Ley.luzDeNiveles(0, 8, 0.0f, 1.0f, false, 1.0f, soloCielo);
        assertTrue(libre[0] > tapado[0], "tapado tiene que ser mas oscuro");
        assertEquals(soloCielo[0], tapado[0], 2.0e-3f,
                "con oclusion 0 el termino de bloque desaparece: queda el cielo, igual que con bloque 0");
        for (float o = 0.0f; o <= 1.0f; o += 0.125f) {
            float[] c = new float[3];
            Ley.luzDeNiveles(14, 0, 0.0f, 1.0f, false, o, c);
            assertTrue(c[0] <= libre[0] + EPS, "mas oclusion no puede dar mas luz");
        }
    }

    /** La inversa sirve para leer un brillo de vuelta a nivel (la usan las puertas y el horneado). (o_-) */
    @Test
    void laInversaDevuelveElNivel() {
        for (int n = 0; n <= 15; n++) {
            float b = Ley.brilloDeNivel(n, 0.0f);
            assertEquals((float) n, Ley.nivelDeBrillo(b, 0.0f), 1.0e-3f, "la inversa falla en el nivel " + n);
        }
        for (int n = 0; n <= 15; n++) {
            float b = Ley.brilloDeNivel(n, 0.1f);
            assertEquals((float) n, Ley.nivelDeBrillo(b, 0.1f), 1.0e-3f, "la inversa falla con ambiente en " + n);
        }
    }

    /** El rayo sube el techo del cielo a 1 sin cambiar la ley (LightTexture:87-91). (o_-) */
    @Test
    void elRayoSubeElCieloAlMaximo() {
        assertEquals(1.0f, Ley.factorDeSol(0.2f, true), EPS);
        assertEquals(0.2f * 0.95f + 0.05f, Ley.factorDeSol(0.2f, false), EPS);
    }

    /**
     * [DELTA] LUMINA 2.0 P5 (2026-11-18): **EL DIFUSO DE UNA ENTIDAD SOLO PUEDE REDUCIR (G8).**
     *
     * <p>Tres propiedades, y la tercera es la que protege la puerta del charco:</p>
     * <ol>
     *   <li>con {@code N.L = 1} devuelve EXACTAMENTE 1,0 => la cara que mira a la fuente no se toca;</li>
     *   <li>con {@code N.L = -1} la cara de espaldas se queda al 10 % (deja de parecer plastico);</li>
     *   <li>y NUNCA pasa de 1,0: el difuso no puede SUMAR luz, asi que el charco de una entidad no
     *       puede superar al de la fuente que lo alumbra.</li>
     * </ol>
     */
    @Test
    void elDifusoDeLaEntidadSoloPuedeReducir() {
        assertEquals(1.0f, Ley.difusoEntidad(1.0f), 1.0e-6f,
                "la cara que mira a la fuente queda intacta (si se tocara, el mob perderia brillo sin motivo)");
        assertEquals(0.10f, Ley.difusoEntidad(-1.0f), 1.0e-6f,
                "la cara de espaldas se queda al 10 %: es lo que deja de parecer plastico");
        assertEquals(0.55f, Ley.difusoEntidad(0.0f), 1.0e-6f,
                "de canto, el ambiente (0,55)");
        for (int i = -20; i <= 20; i++) {
            float ndl = i / 10f;
            float v = Ley.difusoEntidad(ndl);
            assertTrue(v <= 1.0f + 1.0e-6f && v >= 0.0f,
                    "el difuso tiene que quedar en 0..1 (no puede sumar luz: G8)");
        }
        assertTrue(Ley.DIFUSO_AMBIENTE + Ley.DIFUSO_DIRECTO <= 1.0f + 1.0e-6f,
                "ambiente + directo = 1,00: el maximo del difuso es el 100 % del aporte, no mas");
        System.out.printf(Locale.ROOT, "[p5] difuso: N.L=-1 => %.2f ; N.L=0 => %.2f ; N.L=1 => %.2f%n",
                Ley.difusoEntidad(-1f), Ley.difusoEntidad(0f), Ley.difusoEntidad(1f));
    }

    /**
     * Y la otra mitad: **LAS 11 SHADERS DE ENTIDAD LO USAN, Y SOLO SOBRE EL TERMINO PROPIO.**
     *
     * <p>El defecto de P5 no es el `N.L`: es aplicarlo al total (el cielo y la luz de bloque de
     * vanilla ya los sombrea `minecraft_mix_light`, y multiplicarlos otra vez fue el bug de "las
     * entidades estan bugeadas de luz"). Esta puerta lee los ficheros: si alguien aplica el difuso a
     * `lightMapColor` en vez de a `orgPropio`, se pone roja.</p>
     */
    @Test
    void lasShadersDeEntidadAplicanElDifusoSoloAlTerminoPropio() throws Exception {
        String[] carpetas = {"rendertype_entity_cutout", "rendertype_entity_cutout_no_cull",
                "rendertype_entity_cutout_no_cull_z_offset", "rendertype_entity_smooth_cutout",
                "rendertype_entity_solid", "rendertype_entity_translucent",
                "rendertype_armor_cutout_no_cull", "rendertype_entity_decal",
                "rendertype_entity_no_outline", "rendertype_entity_translucent_cull"};
        int n = 0;
        for (String c : carpetas) {
            String ruta = "src/main/resources/assets/vulkanmod/shaders/minecraft/core/" + c + "/" + c + ".vsh";
            String src = new String(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(ruta)),
                    java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(src.contains("orgDifusoEntidad("),
                    c + ": tiene que aplicar el difuso del emisor dominante (P5)");
            assertTrue(src.contains("orgPropio(") && src.indexOf("orgDifusoEntidad(") > src.indexOf("orgPropio("),
                    c + ": el difuso se aplica AL TERMINO PROPIO (`orgPropio(...) * orgDifusoEntidad(...)`)");
            assertFalse(src.contains("lightMapColor = vec4(orgSky * orgDifusoEntidad"),
                    c + ": el difuso NO se aplica al cielo (su sombreado ya lo hace vanilla)");
            n++;
        }
        System.out.printf(Locale.ROOT, "[p5] %d shaders de entidad con el difuso en el termino propio%n", n);
        // 10 y no 11: `rendertype_item_entity_translucent_cull` (el OBJETO EN LA MANO) queda FUERA a
        // proposito. Medido en el A/B de P5: el difuso apagaba el item de la mano un 39,6 % (0,4964 ->
        // 0,2998) porque su `Normal` vive en el marco de la camara y su luz es la del jugador, no el
        // gradiente del campo en el cuerpo. Sombreado por un dato que no le corresponde.
        assertEquals(10, n, "son 10 las shaders de entidad que aplican el difuso (la emisiva, la alpha"
                + " y el objeto de la mano no)");
    }

    /**
     * **R3: LA ENTIDAD ENTREGA UNA SOLA LEY, CON LA MISMA BANDA QUE EL TERRENO.**
     *
     * <p>Los 11 shaders de entidad que componen luz hacian `mix(vanilla*tono, nuestro, cobertura)`: en el
     * borde de la caja (cobertura entre 0 y 1) las DOS leyes se sumaban, que es el "la luz se ve
     * sobrepuesta" del reporte y la misma clase de defecto que R2 cerro en el terreno. Ahora el traspaso
     * es la BANDA del dueno (`orgPesoDueno`, 2026-12-01; antes un corte seco en 0,5): donde manda el campo se entrega nuestro termino
     * (con el difuso por cara), donde no, la luz de bloque de vanilla TAL CUAL, sin `tono`.</p>
     *
     * <p>Se vigilan las dos formas del codigo: la explicita (`lightMapColor = ...`) y la del ayudante
     * `orgLuzEntidad(...)` que comparten los cinco shaders con la luz en UNA funcion.</p>
     */
    @Test
    void lasEntidadesEntreganUnaSolaLeyConElCorteDelTerreno() throws Exception {
        String[] carpetas = {"rendertype_entity_cutout", "rendertype_entity_cutout_no_cull",
                "rendertype_entity_cutout_no_cull_z_offset", "rendertype_entity_smooth_cutout",
                "rendertype_entity_solid", "rendertype_entity_translucent",
                "rendertype_entity_no_outline", "rendertype_entity_translucent_cull",
                "rendertype_armor_cutout_no_cull", "rendertype_entity_decal",
                "rendertype_item_entity_translucent_cull"};
        int n = 0;
        for (String c : carpetas) {
            String ruta = "src/main/resources/assets/vulkanmod/shaders/minecraft/core/" + c + "/" + c + ".vsh";
            String src = new String(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(ruta)),
                    java.nio.charset.StandardCharsets.UTF_8);
            String codigo = src.replaceAll("(?m)//.*$", "");
            assertTrue(codigo.contains("mix(block, propio, orgPesoDueno(fld.a))")
                            || codigo.contains("mix(orgBlock, orgOwn, orgPesoDueno(orgFld.a))"),
                    c + ": falta la BANDA del dueno por cobertura (`mix(vanilla, nuestro, orgPesoDueno)`),"
                            + " que es la MISMA que la del terreno");
            assertTrue(codigo.contains("mix(block, propio") || codigo.contains("mix(orgBlock, orgOwn"),
                    c + ": la mezcla tiene que llevar la ley de VANILLA como primer extremo (TAL CUAL)"
                            + " y el termino propio de la entidad como el otro");
            assertTrue(codigo.contains("propio") || codigo.contains("orgOwn"),
                    c + ": la rama NUESTRA tiene que entregar el termino propio de la entidad");
            assertFalse(codigo.contains("mix(block * tono"),
                    c + ": vuelve la mezcla `mix(vanilla*tono, nuestro, cobertura)`: dos leyes a la vez");
            assertFalse(codigo.contains("* cobertura"),
                    c + ": la cobertura no puede MULTIPLICAR una de las dos leyes (eso es la rama)");
            n++;
        }
        assertEquals(11, n, "son 11 los shaders de entidad que componen luz");
        System.out.printf(Locale.ROOT, "[r3] %d shaders de entidad con UNA ley y la banda del dueno%n", n);
    }

    /**
     * **[DELTA] R3-particulas (2026-11-30): LA PARTICULA ENTREGA UNA SOLA LEY, CON LA MISMA BANDA.**
     *
     * <p>El shader de particulas tambien escribe la luz en el VERTICE (`vertexColor` en vez de
     * `lightMapColor`), asi que es donde se cuela una segunda ley sin que nadie lo note: si multiplica
     * el campo por la cobertura o mezcla vanilla con `tono`, el humo de una antorcha y el suelo que pisa
     * se apagan distinto.</p>
     *
     * <p>Se vigila lo mismo que en las entidades: la banda del dueno por cobertura, la ley de vanilla TAL
     * CUAL, el termino propio en la rama nuestra, y que la cobertura no MULTIPLIQUE ninguna de las dos.
     * Los comentarios se quitan antes de mirar (landmine 240).</p>
     */
    @Test
    void laParticulaEntregaUnaSolaLeyConElCorteDelTerreno() throws Exception {
        String ruta = "src/main/resources/assets/vulkanmod/shaders/minecraft/core/particle/particle.vsh";
        String src = new String(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(ruta)),
                java.nio.charset.StandardCharsets.UTF_8);
        String codigo = src.replaceAll("(?m)//.*$", "");
        assertTrue(codigo.contains("mix(bloque, propio, orgPesoDueno(fld.a))"),
                "particle.vsh: falta la BANDA del dueno por cobertura"
                        + " (`mix(bloque, propio, orgPesoDueno(fld.a))`)");
        assertTrue(codigo.contains("vec3 propio = orgPropio(fld.rgb);"),
                "particle.vsh: el termino NUESTRO tiene que ser `orgPropio(fld.rgb)`");
        assertFalse(codigo.contains("* cobertura"),
                "particle.vsh: la cobertura no puede MULTIPLICAR una de las dos leyes (eso es la rama)");
        assertTrue(codigo.contains("orgPlenaLuz"),
                "particle.vsh: falta el gate de PLENA LUZ (lo full-bright no lleva campo)");
        System.out.println("[r3] la particula entrega UNA ley con la banda del terreno");
    }
}
