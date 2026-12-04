// [DELTA] (2026-10-30) - Module: neoforge
//
// GATE DEL MODELO DE LA NIEBLA (docs/plans/niebla-gpu.md).
//
// QUE MIDE: los NUMEROS del perfil, no su aspecto. El "aspecto" lo decide el General mirando una
// captura; los numeros los decide este test. Y los numeros son la puerta de cada fase.
//
// LAS PROPIEDADES QUE IMPORTAN (y por que cada una). Las tres primeras son los OBJETIVOS del plan
// (3.2, los tres adjetivos traducidos a numeros); las demas son los invariantes que el modelo no
// puede perder:
//   1. DENSA: el factor a 0,90·V >= 0,75 (el terreno se disuelve en un muro antes del borde).
//   2. EL CAMPO LIMPIO: a 0,50·V no hay niebla (una niebla densa a 30 m del jugador es injugable).
//   3. LA BANDA: >= 25 % de V (la banda de 1.6).
//   4. MONOTONO en la distancia: la niebla nunca se "deshace" al alejarse.
//   5. EL MURO: el perfil llega a 1 en el borde de la vista (el muro liso de 1.6).
//   6. CON LOD, EL MURO CAE EN EL FIN DE LA GEOMETRIA: el LOD se disuelve dentro de la bruma, no
//      se recorta (el perfil NO puede saturar antes del fin del mundo, o el LOD se tapa entero).
//   7. EL HORIZONTE != EL CENIT: el aire es denso a ras de suelo y limpio arriba.
//   8. LA CAIDA POR ALTURA aprieta los valles.
//   9. LA CAPA ES DEL MUNDO, NO DE LA CAMARA.
package team.visceral.organellium.render.fog;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NieblaPerfilTest {

    /** Vista de 32 chunks (512 bloques), como el banco de paisaje. */
    private static final float VISTA = 512.0f;
    /** La extension real del LOD (96 chunks). */
    private static final float FIN_LOD = 1536.0f;

    @BeforeEach
    void fijarDiales() {
        System.setProperty("organellium.fog.inicio", "0.55");
        System.setProperty("organellium.fog.altura", "16");
        System.setProperty("organellium.fog.ominoso", "0.35");
    }

    @AfterEach
    void limpiarDiales() {
        System.clearProperty("organellium.fog.inicio");
        System.clearProperty("organellium.fog.altura");
        System.clearProperty("organellium.fog.ominoso");
        System.clearProperty("organellium.fog.capa");
    }

    /** SIN LOD: el muro de niebla cae en el borde de la vista (el caso de por defecto). */
    private static void actualizar() {
        // El aire es blanco (el color da igual: el perfil no depende del color).
        // La CAPA (el suelo) va a la altura de la camara: con la camara dentro de la capa, el
        // perfil es el de siempre.
        Niebla.actualizar(64.0, VISTA, VISTA, 0.0f, 64.0, 1.0f, 1.0f, 1.0f);
    }

    /** CON LOD: la geometria llega mas alla de la vista y el muro se mueve con ella. */
    private static void actualizarConLod() {
        Niebla.actualizar(64.0, VISTA, VISTA, FIN_LOD, 64.0, 1.0f, 1.0f, 1.0f);
    }

    @Test
    void elTerrenoSeDisuelveEnElBordeDeLaVista() {
        actualizar();
        // El muro llega a 1 en el borde de la vista (el "muro liso" de 1.6).
        float p = Niebla.perfil(VISTA, 0.0f);
        assertTrue(p >= 0.95f, "no hay muro al final de la vista: " + p);
    }

    @Test
    void elCampoDeJuegoQuedaLimpio() {
        actualizar();
        // La mitad de la vista esta por debajo del inicio de la niebla => nada de niebla.
        assertEquals(0.0f, Niebla.perfil(VISTA * 0.5f, 0.0f), 1.0e-6f);
        assertEquals(0.0f, Niebla.perfil(Niebla.inicio(), 0.0f), 1.0e-6f);
    }

    @Test
    void laNieblaEsDensaAntesDelBorde() {
        actualizar();
        // El objetivo del plan (3.2): densa a 0,90·V.
        float p = Niebla.perfil(VISTA * 0.90f, 0.0f);
        assertTrue(p >= 0.75f, "la niebla no es densa antes del borde: " + p);
    }

    @Test
    void laBandaOcupaUnCuartoDeLaVista() {
        actualizar();
        float banda = (Niebla.fin() - Niebla.inicio()) / VISTA;
        assertTrue(banda >= 0.25f, "la banda es demasiado estrecha: " + banda);
    }

    /**
     * [DELTA] (2026-10-30) LA BANDA EMPIEZA DONDE SE LE PIDA, Y CERCA TIENE QUE HABER FOG LIGERO.
     *
     * <p>Este test fija el DIAL, no el default: con la banda al 18 % de la vista (26 bloques a vista
     * 9) el fog te envuelve y la luz de donde estas lo tiñe. Esa era la decision del 30-10 ("mar de
     * niebla" + "que la LUMINA irradie el fog cercano").</p>
     *
     * <p>[DELTA] (2026-10-31) EL DEFAULT YA NO ES 0,18: es <b>0,70</b>, porque la banda tiene que
     * empezar en la frontera real para que el corte chunk/LOD no se vea (landmine 70). Las dos cosas
     * son incompatibles (con 0,18 el campo de juego se lava, medido en `a5f`) y hoy manda la
     * costura. El test se queda porque el dial sigue existiendo y su comportamiento tiene que ser
     * el mismo si alguien lo baja. (o_-)</p>
     */
    @Test
    void conLaBandaCercaHayFogCercaQueIluminar() {
        System.setProperty("organellium.fog.inicio", "0.18");
        actualizar();
        // Antes de la banda: nada de niebla (el campo de juego limpio).
        assertEquals(0.0f, Niebla.perfil(Niebla.inicio() * 0.5f, 0.0f), 1.0e-6f);
        // Justo despues: ya hay niebla (poco: la parte LIGERA, que es la que se ilumina).
        float justoDespues = Niebla.perfil(Niebla.inicio() * 1.5f, 0.0f);
        assertTrue(justoDespues > 0.0f, "no hay fog cerca que iluminar");
        assertTrue(justoDespues < 0.35f,
                "el fog cerca esta demasiado denso (tiene que ser la parte ligera): " + justoDespues);
    }

    @Test
    void elPerfilEsMonotonoEnLaDistancia() {
        actualizar();
        float anterior = -1.0f;
        for (float d = 0.0f; d <= FIN_LOD + 400.0f; d += 16.0f) {
            float p = Niebla.perfil(d, 0.0f);
            assertTrue(p >= anterior - 1.0e-6f,
                    "el perfil baja en d=" + d + " (" + anterior + " -> " + p + ")");
            anterior = p;
        }
    }

    /**
     * [DELTA] (2026-11-01) LA BANDA: **[f*V, V]**, con UNA sola cantidad V = la VISTA.
     *
     * <p><b>POR QUE V Y NO EL FIN DEL LOD</b> (el General: "si activas LOD, empieza desde el final
     * del LOD; si desactivas LOD, desde los chunks visibles"): el final del LOD SOLO vale si el LOD
     * esta DIBUJANDO. MEDIDO 01-11 con el LOD en rewrite (`[lod] ... verts=0 ... (nada que
     * dibujar)`): el LOD no dibujaba nada pero su fin seguia valiendo 512 =&gt; la banda caia en
     * [282, 512], donde NO HAY GEOMETRIA =&gt; con el view distance bajo **no se veia nada de
     * niebla** (lo reporto el General). La niebla tiene que depender de la geometria que EXISTE.
     * Y el borde del LOD lo tapa SU PROPIA niebla (la del LOD, otro subsistema); la solucion de
     * verdad seria dibujar el LOD despues de la niebla (el escalon 2-3 del plan multipass).
     */
    @Test
    void laBandaUsaLaVistaYElMuroCaeEnElBordeDelMundo() {
        // (a) SIN LOD: la banda es [f*V, V] y el muro cae en el borde del mundo (que es lo que la
        // niebla tiene que ocultar: "el view distance es ocultado y maquillado por la niebla").
        actualizar();
        assertEquals(VISTA, Niebla.fin(), 1.0f,
                "la banda debe terminar en la vista (el borde del mundo se oculta)");
        assertEquals(VISTA * 0.55f, Niebla.inicio(), 1.0f,
                "el inicio de la banda es la misma fraccion (f*V) del fin: UNA sola cantidad");
        float enElFin = Niebla.perfil(Niebla.fin(), 0.0f);
        assertTrue(enElFin >= 0.95f, "no hay muro al final del mundo: " + enElFin);

        // (b) CON LOD encendido: la banda NO cambia (el LOD no dibuja todavia y, cuando dibuje, su
        // PROPIA niebla tapa su borde) => la niebla del terreno es la misma en los dos casos.
        actualizarConLod();
        assertEquals(VISTA, Niebla.fin(), 1.0f,
                "con el LOD, la banda del terreno sigue siendo la de la vista (el LOD tiene su "
                        + "propia niebla para su borde)");
        assertEquals(VISTA * 0.55f, Niebla.inicio(), 1.0f,
                "el inicio de la banda es la misma fraccion (f*V) del fin: UNA sola cantidad");
    }
    @Test
    void elHorizonteEsDensoYElCenitLimpio() {
        actualizar();
        float lejos = FIN_LOD * 2.0f;
        float horizonte = Niebla.perfil(lejos, 0.0f);
        float cenit = Niebla.perfil(lejos, 1.0f);
        assertTrue(horizonte > 0.90f, "el horizonte no es un muro: " + horizonte);
        assertTrue(cenit < 0.20f, "el cenit esta tapado de niebla: " + cenit);
    }

    @Test
    void laCaidaPorAlturaAprietaLosValles() {
        actualizar();
        // Tres rayos de la misma longitud desde la capa: uno horizontal, uno que BAJA 30 blocks (un
        // valle) y uno que SUBE 30 (una cima).
        //   - el valle no puede ser mas FINO que la capa: la niebla se acumula abajo. Y no puede ser
        //     mas denso tampoco (la densidad esta topeada en la de diseno: si no, `T` saldria
        //     negativo y la imagen se romperia por debajo).
        //   - la cima es mas FINA: el aire de arriba esta limpio (el "ominoso" del plan, 3.2).
        float horizontal = Niebla.perfil(400.0f, 0.0f);
        float valle = Niebla.perfil(400.0f, -30.0f / 400.0f);
        float cima = Niebla.perfil(400.0f, 30.0f / 400.0f);
        assertTrue(valle >= horizontal - 1.0e-6f,
                "el valle no aprieta la niebla: " + valle + " < " + horizontal);
        assertTrue(cima < horizontal,
                "el aire de arriba no se adelgaza: " + cima + " >= " + horizontal);
    }

    /**
     * [DELTA] (2026-10-30) LA CAPA ES DEL MUNDO, NO DE LA CAMARA (dial = la capa).
     *
     * <p>MEDIDO 30-10: con la referencia de altura en el OJO, subir la camara espesaba la niebla
     * del suelo (3,5x a 20 blocks) y el paisaje se convertia en un muro blanco. Con la referencia
     * en el suelo (el dial), la niebla es una CAPA: el aire de arriba es mas fino, el de abajo mas
     * denso, y subir la camara ya no espesa el valle.</p>
     */
    @Test
    void laCapaEsDelMundoYNoDeLaCamara() {
        System.setProperty("organellium.fog.capa", "1");
        // La camara 24 blocks POR ENCIMA de la capa (el suelo).
        Niebla.actualizar(64.0, VISTA, VISTA, 0.0f, 40.0, 1.0f, 1.0f, 1.0f);
        float arriba = Niebla.perfil(400.0f, 0.0f);
        float hastaLaCapa = Niebla.perfil(400.0f, -24.0f / 400.0f);
        assertTrue(hastaLaCapa > arriba,
                "el rayo que baja a la capa no aprieta la niebla: " + hastaLaCapa + " <= " + arriba);

        // Desde la propia capa, el aire es el de diseno: mas abajo NO se espesa la niebla.
        Niebla.actualizar(40.0, VISTA, VISTA, 0.0f, 40.0, 1.0f, 1.0f, 1.0f);
        float enLaCapa = Niebla.perfil(400.0f, 0.0f);
        assertTrue(enLaCapa > arriba,
                "la niebla no depende de la capa: " + enLaCapa + " <= " + arriba);

        // Sin suelo (el vacio, un mundo sin heightmap): la camara hace de capa y nada revienta.
        Niebla.actualizar(64.0, VISTA, VISTA, 0.0f, Double.NaN, 1.0f, 1.0f, 1.0f);
        float sinCapa = Niebla.perfil(400.0f, 0.0f);
        assertTrue(sinCapa >= 0.0f && sinCapa <= 1.0f, "el perfil sin capa se sale: " + sinCapa);
    }

    /**
     * [DELTA] (2026-10-30) CON EL OJO, LA NIEBLA TE SIGUE (y el valle esta TOPEADO).
     *
     * <p>Es el otro look: el muro de niebla sale al borde de la vista (el de 1.6) y el aire de
     * abajo tiene la MISMA densidad que el de la camara (no mas: si fuera mas denso, `T` saldria
     * negativo y la imagen se romperia).</p>
     */
    @Test
    void conElOjoLaNieblaTeSigue() {
        System.setProperty("organellium.fog.capa", "0");
        // La camara 24 blocks por encima del suelo: con la referencia en el OJO, el aire de la
        // camara es el de diseno y el de abajo esta TOPEADO (no puede ser mas denso).
        Niebla.actualizar(64.0, VISTA, VISTA, 0.0f, 40.0, 1.0f, 1.0f, 1.0f);
        float horizontal = Niebla.perfil(400.0f, 0.0f);
        float valle = Niebla.perfil(400.0f, -24.0f / 400.0f);
        assertEquals(horizontal, valle, 1.0e-6f);
        // Y la cima es mas fina (el aire de arriba esta limpio).
        float cima = Niebla.perfil(400.0f, 24.0f / 400.0f);
        assertTrue(cima < horizontal, "el aire de arriba no se adelgaza: " + cima);
    }
}
