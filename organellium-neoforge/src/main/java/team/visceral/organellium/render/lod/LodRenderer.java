// [DELTA] (2026-10-29) - Module: neoforge
//
// L2: EL LOD DEL WORLDGEN, DIBUJADO. Este fichero es el cable que faltaba.
//
// QUE HACE: coge las rejillas que produce `LodMotor` (hilo del servidor), las convierte en malla con
// `LodMalla`, las sube a la arena de `CalderaBridge` y las dibuja una vez por frame. Nada mas. La
// malla, la arena, el indirect y el culling ya existian; aqui solo se juntan.
//
// POR QUE UN SOLO `draw()` POR FRAME Y NO UNO POR ANILLO: `CalderaBridge` agrupa hasta 1023 celdas
// por lote, pero cada anillo se dibuja con UN handle y UN origen (la base de su rejilla), asi que un
// anillo = un comando. Los tres anillos son tres comandos, y caben de sobra en el mismo lote.
//
// CUANDO SE RECONSTRUYE: cuando cambia la IDENTIDAD del array de rejillas. `LodMotor` publica un
// array NUEVO en cada reconstruccion (`toArray`), asi que comparar la referencia basta y no hay que
// inventar un contador de generacion. Si el jugador no cruza de chunk, esto no hace nada: ni una
// comparacion de mas que un `if`.
//
// LO QUE CUESTA Y NO SE ESCONDE: la construccion de la malla corre en el HILO DE RENDER (una vez por
// cambio de chunk) y son ~1,7 MB de vertices para 20.000 celdas. Eso es un tiron cuando ocurre. Se
// cronometra y se publica en el log (`[lod] mallas: ... ms=`), porque la alternativa (meshear en
// otro hilo y subir desde alli) necesita sincronizacion de la cola de subida y no se hace hasta
// saber cuanto mide este. (o_o)
//
// COLOR: provisional por altura (ver `LodMalla.colorDe`). Con L1.1 (bloque superficial + tinte de
// bioma) el LOD dejara de parecer una maqueta. Hasta entonces esto es un andamio que se MIRA, no una
// feature que se ensena.
package team.visceral.organellium.render.lod;

import net.vulkanmod.Initializer;
import net.vulkanmod.api.CalderaBridge;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.ArrayList;
import java.util.List;

import team.visceral.organellium.worldgen.gpu.LodMalla;
import team.visceral.organellium.worldgen.gpu.LodMotor;
import team.visceral.organellium.worldgen.gpu.LodProductor;

/**
 * Dibuja el LOD del worldgen. Ver la cabecera del fichero.
 */
public final class LodRenderer {

    /**
     * [DELTA] (2026-10-29) Bandera PROPIA del dibujo, separada de `organellium.lod.enabled` (que es
     * el productor). Dos banderas y no una porque son dos costes distintos y se miden por separado:
     * producir sin dibujar dice cuanto cuesta el campo; dibujar necesita lo producido. (o_o)
     */
    /**
     * [DELTA] (2026-10-30) ENCENDIDO POR DEFECTO, por lo mismo que `LodMotor.ON`: en juego normal
     * nadie pasaba esta propiedad y el dibujante no se ejecutaba, asi que el LOD no aparecia y el
     * corte de distancia era el de vanilla. `=false` sigue apagandolo. (x_x)
     */
    public static final boolean ON = Boolean.parseBoolean(System.getProperty("organellium.lod.draw", "false"));

    /**
     * [DELTA] (2026-10-29) L1.1: el resolvedor de sprites del atlas. Vive aqui (cliente) y no en
     * `LodMalla` (worldgen) porque el atlas es de `Minecraft`; ver `AtlasLod`. (o_-)
     */
    private static final AtlasLod ATLAS = new AtlasLod();

    /**
     * [DELTA] (2026-10-29) L1.2-a: bandera de la niebla del LOD. Encendida (default) el anillo se
     * funde al color del cielo en su borde exterior; apagada se ve el terreno crudo. Existe para
     * separar "no hay geometria" de "la niebla se la comio", que desde una captura se parecen. (o_-)
     */
    private static final boolean NIEBLA =
            !"false".equals(System.getProperty("organellium.lod.fog", "true"));

    /**
     * [DELTA] (2026-10-30) Banda de niebla que NO ALCANZA: `smoothstep(1e6, 2e6, dist)` da 0 para
     * cualquier distancia real, o sea "sin niebla". Existe porque pasar una banda degenerada
     * ({@code 0..0}) NO apaga la niebla: la pone al 100 % y el LOD desaparece contra el cielo. (x_x)
     */
    private static final float SIN_NIEBLA = 1.0e6f;

    /**
     * [DELTA] (2026-10-29) L1.1: bandera del camino TEXTURIZADO. Apagada, el LOD se dibuja con el
     * formato plano de siempre (16 B y la rampa de color): es el respaldo que ya se probo.
     * Encendida, cada celda lleva su sprite y su tinte de bioma.
     *
     * <p>Se puede apagar sin recompilar: {@code -Dorganellium.lod.textura=false}. Existe porque es
     * una pieza nueva y el respaldo tiene que poder volver en un arranque, no en un build. (x_x)</p>
     */
    private static final boolean TEXTURA =
            !"false".equals(System.getProperty("organellium.lod.textura", "true"));

    /**
     * [DELTA] (2026-10-29) Vertices de la arena que NO se tocan: la comparte el camino del LOD
     * externo (`ExternalLod*`), y comersela entera dejaria a ese consumidor sin sitio. Un cuarto de
     * 16 MB son 209.715 vertices, que es exactamente lo que tenia la arena antes de subirla.
     */
    private static final long RESERVA_VERTICES = LodMalla.ARENA_VERTICES / 4L;

    /** Un anillo subido y listo para dibujar. `baseX/baseZ` = origen de su rejilla en el mundo. (o_-) */
    /**
     * [DELTA] (2026-10-31) `clave` = el NODO del LOD que es esta columna (`LodSeccion.clave(...)`),
     * para que la cobertura que mida la GPU se pueda atar a su nodo. 0 = el camino de alturas, que
     * no tiene nodos (y no pide medida). (o_-)
     */
    private record Anillo(int handle, double baseX, double baseZ, int celdas, int vertices, long clave) {
    }

    private static LodProductor.Rejilla[] ultimas;
    private static Anillo[] anillos = new Anillo[0];
    private static int pase = CalderaBridge.PASS_FLAT_OPAQUE;
    private static boolean ultimoTexturado;
    /** [DELTA] (2026-10-29) L1.2: rango de niebla del anillo, en bloques (ver `draw`). (o_-) */
    private static float fogDesde;
    private static float fogHasta;

    /**
     * [DELTA] (2026-10-29, noche) UNA NIEBLA PARA LAS DOS COSAS. La del LOD vive en sus uniformes,
     * pero la de los chunks REALES la pone vanilla en `RenderSystem.setShaderFog*`. Si los dos rangos
     * no son el mismo, se ve el corte: los chunks se apagan en su borde (a la vista de chunks, ~128
     * bloques) y el LOD aparece nitido detras, con lo que la niebla "cullea" justo el terreno bueno.
     * `LodFog` lee estos dos numeros y los aplica al evento `ViewportEvent.RenderFog`, asi que la
     * niebla empieza a la MITAD del LOD y se lleva por delante las dos mitades por igual. (o_-)
     *
     * <p>[DELTA] (2026-10-30) LOS NUMEROS LOS TIENE EL DUENO (`team.visceral.organellium.render.fog.
     * Niebla`): esta clase ya no calcula la banda, la LEE. Con el motor de la niebla en la GPU
     * encendido, la banda del LOD es INERTE (la aplica el pase de pantalla completa, que ya cubre
     * el LOD): si no, habria DOS nieblas (la del shader del LOD y la del pase).</p>
     */
    public static float nieblaDesde() {
        return fogDesde;
    }

    public static float nieblaHasta() {
        return fogHasta;
    }

    /** Hay un rango de niebla que aplicar? (falso mientras no se haya construido ningun anillo) */
    public static boolean nieblaActiva() {
        return NIEBLA && fogDesde > 0.0f && fogHasta > fogDesde;
    }

    /**
     * [DELTA] (2026-10-31, F1) DONDE EMPIEZA LA GEOMETRIA DEL LOD, en bloques. 0 = no hay LOD.
     *
     * <p>POR QUE EXISTE: `NieblaEvento` le preguntaba a `LodMotor` (el camino VIEJO,
     * `organellium.lod.enabled`) por la extension del LOD. Con el camino del ALMACEN ese motor esta
     * apagado, asi que el dueno de la niebla recibia `borde=0, fin=0` y cerraba el muro en la VISTA
     * DE CHUNKS (192 bloques) mientras el LOD llegaba a 512 => **todo el LOD quedaba dentro de la
     * niebla**. Eso es exactamente "el LOD esta desconectado del fog": no era la curva, era el
     * numero. La extension la sabe esta clase, que resuelve los dos caminos; que la pregunte el
     * dueno, no el motor viejo. (x_x)</p>
     */
    public static float bordeReal() {
        if (!ON) {
            return 0.0f;
        }
        if (FuenteAlmacen.ON) {
            // Con el almacen, el LOD arranca donde acaban los chunks (el `fueraDeLosChunks` de
            // `FuenteAlmacen` filtra justo eso). (o_-)
            try {
                return Math.max(0, net.minecraft.client.Minecraft.getInstance()
                        .options.getEffectiveRenderDistance()) * 16.0f;
            } catch (Throwable t) {
                return 0.0f;
            }
        }
        return LodMotor.getInstance().desdeBloques();
    }

    /** [DELTA] (2026-10-31, F1) Hasta donde llega REALMENTE la geometria dibujada. 0 = no hay LOD. */
    public static float finReal() {
        if (!ON) {
            return 0.0f;
        }
        if (FuenteAlmacen.ON) {
            return FuenteAlmacen.extensionBloques();
        }
        return LodMotor.getInstance().hastaBloques();
    }

    private static int draws;
    private static int fallos;
    private static int sinSitio;
    private static long ultimoMeshingNs;
    private static int ultimosVertices;
    private static int reconstrucciones;

    /**
     * [DELTA] (2026-10-30) Intentos seguidos en que el almacen no dio NADA que dibujar. Existe para
     * publicar la sonda tambien en ese caso (con throttle): el silencio del log no distinguia "no
     * hay datos" de "el camino no corrio". (o_-)
     */
    private static int vacios;
    private static boolean avisoFallado;

    private LodRenderer() {
    }

    /**
     * Dibuja el LOD. Se llama UNA vez por frame, dentro del pase principal y despues del terreno
     * opaco (ver el gancho en `WorldRenderer.renderSectionLayer`).
     *
     * <p>No lanza: si algo falla se cuenta y el frame sigue. Un LOD que revienta el render es peor
     * que un LOD que no aparece.</p>
     */
    public static void draw(VkCommandBuffer commandBuffer) {
        if (!ON) {
            return;
        }

        // [DELTA] (2026-10-31, F1b) AQUI HABIA UNA COMPUERTA TODO-O-NADA Y ERA EL BUG.
        //
        // Decia: "el LOD no se adelanta al worldgen", y no se dibujaba hasta que 8 puntos del
        // CONTORNO de chunks (radio `vista-2`) estaban cargados. Nacio para el camino VIEJO (mapas
        // de altura), que era rapidisimo y aparecia antes que el terreno real. Con el camino del
        // ALMACEN los datos llegan LENTOS (una celda son ~0,5 s de kombinat), asi que la compuerta
        // solo conseguia lo contrario de lo que buscaba: el LOD esperaba a que los chunks
        // terminaran y entonces aparecia **de golpe**, en vez de irse rellenando. Reportado por el
        // General: "aparece de repente y no conforme los chunks se van construyendo".
        //
        // La proteccion buena ya existe y es POR COLUMNA (`FuenteAlmacen.fueraDeLosChunks`): una
        // columna que los chunks cubren enteros no se dibuja, y una sin datos tampoco. Asi el LOD
        // crece como crece el mundo, que es lo que hace Voxy. (o_O)
        sincronizar();

        Anillo[] actuales = anillos;

        if (actuales.length == 0 || commandBuffer == null) {
            return;
        }

        try {
            // [DELTA] (2026-10-29) L1.2: LA NIEBLA ESCALA CON EL LOD. Se fija AQUI, justo antes del
            // `beginLodDraw` (que es quien escribe los uniformes), y no al construir: asi ningun otro
            // consumidor del puente la pisa en el mismo frame, y el rango es el del ANILLO (de donde
            // empieza el LOD a donde acaba) en vez del de la vista de chunks. Sin esto el LOD se
            // dibujaba sin niebla ninguna y su borde exterior era un corte duro contra el cielo.
            // Es lo que hace que el LOD entre en el paisaje en vez de flotar encima. (o_-)
            if (NIEBLA) {
                // [DELTA] (2026-10-30) Y LA BANDA LA TIENE EL DUENO (`render.fog.Niebla`), no esta
                // clase: se centra en el borde de los chunks (60 % de la vista) y acaba en la
                // extension real del LOD, que es lo que hace que el circulo de chunks se disuelva
                // en vez de recortarse. Con el motor de la niebla en la GPU encendido la banda es
                // INERTE: la aplica el pase de pantalla completa (que ya cubre el LOD) => una sola
                // niebla, no dos. Se calcula CADA frame (no solo al reconstruir las mallas:
                // `sincronizar()` vuelve pronto cuando las rejillas no cambian => se quedaria vieja).
                // La banda (con el motor encendido ya sale INERTE de ahi: lo decide el dueno, no
                // esta clase => un solo sitio decide si hay una niebla o dos).
                // [DELTA] (2026-10-30) LA BANDA LA SIGUE DECIDIENDO EL DUENO (`Niebla`), y con el
                // motor de niebla APAGADO devuelve 0 => el LOD no se niebla. Probado 30-10 a
                // poner aqui la banda de la fuente activa (vista..extension): el LOD salio como una
                // MANCHA BLANCA gigante, porque `Niebla.aireR/G/B` devuelve blanco sin motor. Un
                // LOD blanco es peor que un LOD sin niebla: el borde duro al menos es honesto, y la
                // niebla lo tapara cuando su dueno la encienda. (x_x)
                fogDesde = team.visceral.organellium.render.fog.Niebla.bandaLodDesde();
                fogHasta = team.visceral.organellium.render.fog.Niebla.bandaLodHasta();
                // [DELTA] (2026-10-30) EL COLOR ES UN PARAMETRO ZOMBI. `CalderaBridge.setLodFog`
                // guarda r/g/b en `fogRed/Green/Blue` y NINGUN uniform los lee: `writeFogUniforms`
                // escribe `FOG_COLOR` desde `VRenderSystem.getShaderFogColor()`, o sea el color de
                // niebla VANILLA del frame. Se deja el color correcto por si algun dia se cablea, y
                // se avisa aqui porque un parametro que se acepta y se ignora cuesta una tarde. (o_-)
                // [DELTA] (2026-10-30) Y AHORA EL COLOR SI ES EL DEL AIRE. `Niebla` lo lee del color de
                // niebla vanilla del frame y lo oscurece con el dial de "ominoso" (trampa 39: antes
                // r/g/b se aceptaban y se tiraban).
                //
                // [DELTA] (2026-10-30, EL BUG QUE TAPABA EL LOD) UNA BANDA DEGENERADA NO ES "SIN
                // NIEBLA": ES NIEBLA TOTAL. El shader hace
                // `mix(color, fogColor, smoothstep(fogStart, fogEnd, dist))` (`lod_common.glsl:6`) y
                // con `fogStart == fogEnd` el smoothstep es INDEFINIDO (division por cero): en la GTX
                // devuelve 1 => el LOD se pinta ENTERO del color de la niebla, que es el del cielo =>
                // **el LOD desaparece**. MEDIDO 30-10: la sonda publicaba `band=0.0..0.0` (porque
                // `Niebla` calcula la banda con la extension del camino VIEJO, vacia con el almacen)
                // y no se veia un solo pixel de LOD desde 120 bloques de altura. Cuando la banda no
                // vale se manda una que NO ALCANZA. (x_x)
                if (fogHasta > fogDesde && fogDesde > 0.0f) {
                    CalderaBridge.setLodFog(fogDesde, fogHasta,
                            team.visceral.organellium.render.fog.Niebla.aireR(),
                            team.visceral.organellium.render.fog.Niebla.aireG(),
                            team.visceral.organellium.render.fog.Niebla.aireB());
                } else {
                    CalderaBridge.setLodFog(SIN_NIEBLA, SIN_NIEBLA * 2.0f,
                            team.visceral.organellium.render.fog.Niebla.aireR(),
                            team.visceral.organellium.render.fog.Niebla.aireG(),
                            team.visceral.organellium.render.fog.Niebla.aireB());
                }
            }

            // [DELTA] (2026-10-30) EL DITHER DE ENTRADA NO ES NUESTRO. `clipDistance` lo fija el OTRO
            // consumidor del puente y su semantica en `lod_tex.fsh` es un fundido de ENTRADA: descarta
            // fragmentos por debajo de `clip*0.85` con un bayer. Como el LOD arranca a la vista de
            // chunks, heredaba ese descarte y su mitad interior salia PUNTEADA (medido en la captura:
            // el punteado estaba justo en el anillo de dentro). Nosotros ya tenemos niebla propia que
            // hace el fundido por el OTRO extremo, asi que aqui se apaga. Se pone antes de
            // `beginLodDraw` porque es quien escribe los uniformes. (x_x)
            CalderaBridge.setClipDistance(0.0f);

            if (!CalderaBridge.beginLodDraw(pase)) {
                fallos++;

                return;
            }

            try {
                for (int i = 0; i < actuales.length; i++) {
                    Anillo a = actuales[i];
                    CalderaBridge.drawLodCell(a.handle(), a.baseX(), a.baseZ(), a.clave());
                }
            } finally {
                CalderaBridge.endLodDraw();
            }

            draws++;

            // Linea periodica: el numero tiene que estar en el log del brazo, no deducirse. (o_-)
            if (draws % 240 == 0) {
                Initializer.LOGGER.info("[lod] {}", report());
            }
        } catch (Throwable t) {
            fallos++;

            if (!avisoFallado) {
                avisoFallado = true;
                Initializer.LOGGER.error("[lod] el dibujo del LOD fallo; el frame sigue sin el", t);
            }
        }
    }

    /**
     * Reconstruye las mallas si `LodMotor` publico rejillas nuevas.
     *
     * <p>La comparacion es de IDENTIDAD y no de contenido a proposito: `LodMotor` crea un array
     * nuevo en cada reconstruccion, asi que la referencia ES la generacion. Comparar contenido
     * costaria recorrer 20.000 celdas por frame para descubrir que son las mismas.</p>
     */
    private static void sincronizar() {
        // [DELTA] (2026-10-30, GOSPLAN A3) LA FUENTE NUEVA: el almacen de VOXELS. Con la bandera
        // puesta, el LOD deja de mirar `LodMotor` (que saca mapas de altura de chunks ya generados) y
        // mesea secciones del almacen, que incluye lo que produjo el `Paseador` sin crear chunk.
        // Apagada, el camino de siempre: es el respaldo que ya se probo. (o_O)
        if (FuenteAlmacen.ON) {
            sincronizarAlmacen();
            return;
        }

        LodProductor.Rejilla[] vivas = LodMotor.getInstance().anillos();

        if (vivas == ultimas) {
            return;
        }

        ultimas = vivas;

        liberar();

        if (vivas.length == 0) {
            return;
        }

        long t0 = System.nanoTime();
        int nivelMar = LodMotor.getInstance().nivelMar();
        int maxTexturado = (int) (LodMalla.ARENA_VERTICES_TEX - RESERVA_VERTICES);
        int maxPlano = (int) (LodMalla.ARENA_VERTICES - RESERVA_VERTICES);
        List<Anillo> nuevos = new ArrayList<>(vivas.length);
        boolean texturado = false;

        for (LodProductor.Rejilla r : vivas) {
            if (r == null || r.nX() <= 0 || r.nZ() <= 0) {
                continue;
            }

            // [DELTA] (2026-10-29) L1.1: primero el camino TEXTURIZADO (sprite + tinte de bioma) y
            // si no cabe se cae al plano. El orden importa: el respaldo tiene que ser el camino
            // probado, no al reves. (o_-)
            LodMalla.Malla malla = null;
            boolean tex = false;

            if (TEXTURA) {
                malla = LodMalla.construirTexturado(r, maxTexturado, nivelMar, ATLAS);
                tex = malla != null;
            }

            if (malla == null) {
                malla = LodMalla.construir(r, maxPlano, nivelMar);
            }

            if (malla == null) {
                // No cabe: mejor no dibujar ese anillo que dibujarlo a medias. Se cuenta y se dice,
                // porque un anillo que desaparece en silencio se lee como "el LOD no funciona". (x_x)
                sinSitio++;
                Initializer.LOGGER.warn(
                        "[lod] anillo({},{}) paso={} NO CABE en la arena: {} vertices disponibles",
                        r.baseX(), r.baseZ(), r.paso(), Math.max(maxTexturado, maxPlano));

                continue;
            }

            if (malla.nVertices() <= 0 || malla.nIndices() <= 0) {
                continue;
            }

            int handle = tex
                    ? CalderaBridge.uploadTexturedMesh(malla.vertices(), malla.nVertices(),
                            malla.indices(), malla.nIndices(), true)
                    : CalderaBridge.uploadMesh(malla.vertices(), malla.nVertices(),
                            malla.indices(), malla.nIndices(), true);

            if (tex) {
                texturado = true;
            }

            if (handle == 0) {
                fallos++;
                Initializer.LOGGER.warn("[lod] la arena rechazo la malla del anillo({},{})",
                        r.baseX(), r.baseZ());

                continue;
            }

            nuevos.add(new Anillo(handle, r.baseX(), r.baseZ(), malla.celdas(), malla.nVertices(), 0L));
        }

        anillos = nuevos.toArray(new Anillo[0]);
        reconstrucciones++;
        ultimoMeshingNs = System.nanoTime() - t0;

        // [DELTA] (2026-10-29) L1.1: el pase lo decide el FORMATO que se subio. Mezclar planos y
        // texturados en el mismo `beginLodDraw` es imposible (pipeline distinto), asi que si algun
        // anillo cayo al respaldo se dibuja todo plano: se pierde el sprite, no el frame. (x_x)
        pase = texturado ? CalderaBridge.PASS_TEX_OPAQUE : CalderaBridge.PASS_FLAT_OPAQUE;
        ultimoTexturado = texturado;

        // [DELTA] (2026-10-29) L1.2: el rango de niebla es el del ANILLO, no el de la vista de
        // chunks. Se recalcula con cada reconstruccion porque `desde` depende de la vista del
        // cliente (el hueco es max(desde, vista)) y la vista cambia sin reconstruir el anillo.
        //
        // [DELTA] (2026-10-30) LA NIEBLA AL ULTIMO CUARTO Y AL 100 % EN EL BORDE.
        //
        // Reportado por el General: "no noto ninguno de los niveles de LOD, creo que la niebla otra
        // vez los tapa". El rango anterior era 0.50..1.30 sobre `hasta`=1536, o sea 768..1996: el LOD
        // de 192 a 768 se veia limpio y de 768 a 1536 se iba lavando hasta el 62 %. Resultado: la
        // mitad UTIL del LOD se disolvia en azul (y con el campo diciendo oceano, aun mas) y el borde
        // de 1536 quedaba al 62 %, que es un corte duro con cielo detras.
        //
        // 0.80..1.02 hace las dos cosas de una: el LOD se ve entero hasta 1229 y se disuelve en los
        // ultimos ~300 bloques, llegando practicamente al 100 % justo donde acaba la geometria. Si
        // aun asi se quiere ver SIN niebla, `-Dorganellium.lod.fog=false` la apaga entera. (o_-)
        // [DELTA] (2026-10-30) LA NIEBLA LA CALCULA EL DUENO (`render.fog.Niebla`), NO ESTA CLASE.
        // OJO: la banda se calcula en `draw()` (CADA frame), NO aqui: `sincronizar()` vuelve
        // pronto cuando las rejillas no cambian => la banda se quedaria vieja (y el motor de la
        // niebla se puede encender y apagar desde el menu).
        int vertices = 0;
        int celdas = 0;

        for (Anillo a : anillos) {
            vertices += a.vertices();
            celdas += a.celdas();
        }

        ultimosVertices = vertices;

        // [DELTA] (2026-10-29) ESTA linea es la medida que el plan pedia: vertices REALES por celda
        // con faldones. Sin ella el radio se elige a ojo, y elegir el radio a ojo es como se llega a
        // "no cabe" despues de haber escrito el dibujo. (o_-)
        Initializer.LOGGER.info(
                "[lod] mallas: anillos={} celdas={} vertices={} vert/celda={} ms={} nivelMar={}"
                        + " textura={} niebla={}..{}",
                anillos.length, celdas, vertices,
                celdas > 0 ? String.format("%.2f", vertices / (double) celdas) : "0",
                ultimoMeshingNs / 1_000_000L, nivelMar, texturado,
                (int) fogDesde, (int) fogHasta);
    }

    /**
     * [DELTA] (2026-10-30, GOSPLAN A3) La reconstruccion del camino del ALMACEN.
     *
     * <p>Se libera TODO y se vuelve a subir. Es tosco a proposito: mesear 81 columnas son ~16 M de
     * voxels y eso se paga una vez cada `cada` frames, no por frame. El paso siguiente (cachear la
     * malla por columna y reusar la que no cambio) necesita saber primero cuanto mide esto, y el
     * numero sale en la linea `[lod] almacen=...`. (x_x)</p>
     */
    private static void sincronizarAlmacen() {
        if (!FuenteAlmacen.toca()) {
            return;
        }

        // [DELTA] (2026-10-30) AQUI NO SE LIBERA NADA: `FuenteAlmacen` es el dueno de los handles,
        // los reusa cuando la firma de la columna no cambio y suelta el suyo cuando se va del anillo.
        // Llamar a `liberar()` aqui seria liberar handles que la cache sigue creyendo vivos
        // (use-after-free en la arena, y el sintoma seria terreno que desaparece sin error). (x_x)

        // [DELTA] (2026-10-31) LA COBERTURA MEDIDA, ANTES DE PLANIFICAR.
        //
        // El compute del cull midio en el frame ANTERIOR cuanto ocupa en pantalla cada nodo que se
        // dibujo (su caja proyectada, en pixeles). Eso es lo que el arbol usa para decidir el nivel:
        // la densidad REAL de pixeles, con el escorzo y la proyeccion del frame, en vez de
        // `focal / distancia` con un coseno a mano. Un frame de latencia no se nota (el terreno no se
        // mueve y el nivel solo cambia en los bordes del arbol). (o_O)
        FuenteAlmacen.recibirCobertura(CalderaBridge.coverageKeys(), CalderaBridge.coverageAreas(),
                CalderaBridge.coverageCount());

        List<FuenteAlmacen.Pieza> piezas = FuenteAlmacen.construir();

        if (piezas.isEmpty()) {
            pase = CalderaBridge.PASS_FLAT_OPAQUE;
            // [DELTA] (2026-10-30) LA SONDA TAMBIEN CUANDO NO HAY NADA. Antes este `return` se
            // llevaba el `report()` consigo y el log se quedaba MUDO justo en el caso que hay que
            // diagnosticar: "no se ve el LOD" era indistinguible de "el camino del almacen ni
            // corrio". MEDIDO 30-10: una corrida entera a nivel 0 sin una sola linea `[lod]`, y el
            // motivo era que el deposito tira el nivel 0 (`sinDatos`) y `piezas` salia vacio. Con
            // throttle para no inundar: 1 de cada 5 intentos (~8 s). (x_x)
            if (++vacios % 5 == 1) {
                Initializer.LOGGER.info("[lod] {} (nada que dibujar)", FuenteAlmacen.report());
            }
            return;
        }

        Anillo[] nuevos = new Anillo[piezas.size()];
        int vertices = 0;

        for (int i = 0; i < nuevos.length; i++) {
            FuenteAlmacen.Pieza p = piezas.get(i);
            nuevos[i] = new Anillo(p.handle(), p.baseX(), p.baseZ(), p.secciones(), p.vertices(), p.clave());
            vertices += p.vertices();
        }

        anillos = nuevos;
        ultimosVertices = vertices;
        reconstrucciones++;
        pase = CalderaBridge.PASS_FLAT_OPAQUE;
        ultimoTexturado = false;

        // La sonda dice QUE corrio (nivel, radio, columnas, saltadas, verts, ms): sin eso, "no se ve
        // nada" no distingue entre el almacen vacio y la arena llena. (o_-)
        Initializer.LOGGER.info("[lod] {}", FuenteAlmacen.report());
    }

    /** Suelta las mallas del frame anterior en la arena. Una malla que no se libera es una fuga. (x_x) */
    private static void liberar() {
        for (int i = 0; i < anillos.length; i++) {
            CalderaBridge.freeMesh(anillos[i].handle());
        }

        anillos = new Anillo[0];
        ultimosVertices = 0;
    }

    public static String report() {
        int celdas = 0;

        for (int i = 0; i < anillos.length; i++) {
            celdas += anillos[i].celdas();
        }

        // [DELTA] (2026-10-30) DIAGNOSTICO DEL "NO SE VE". `draws` subiendo con la malla subida y
        // cero pixeles en pantalla significa que el problema esta en DONDE cae la geometria, no en si
        // se dibuja. Estos cuatro numeros lo separan: `desde`/`hasta` dicen donde empieza y acaba el
        // LOD, `prof` es el plano lejano de la proyeccion vanilla (`renderDistance * 4`) y `cam` la
        // altura de la camara. Si `hasta > prof` el anillo exterior se lo come el clip, y si `desde`
        // es menor que el borde de los chunks el LOD se dibuja encima de terreno real. (x_x)
        String cam = "?";
        String prof = "?";

        try {
            var mc = net.minecraft.client.Minecraft.getInstance();

            if (mc != null && mc.gameRenderer != null && mc.gameRenderer.getMainCamera() != null) {
                cam = String.format("%.0f,%.0f,%.0f", mc.gameRenderer.getMainCamera().getPosition().x,
                        mc.gameRenderer.getMainCamera().getPosition().y,
                        mc.gameRenderer.getMainCamera().getPosition().z);
                prof = String.format("%.0f", mc.gameRenderer.getDepthFar());
            }
        } catch (Throwable t) {
            cam = "err";
        }

        // [DELTA] (2026-10-30) SONDA DEL DITHER HEREDADO. `ExternalLodRenderParams` es el MISMO
        // buffer que rellena `ExternalTerrainRenderBridge` desde los uniformes GL
        // (`uClipDistance` / `uDitherExternalLodRendering`). Si `y > 0` y `w != 0`, `lod_tex.fsh`
        // descarta con bayer entre `0.85*y` y `1.7*y`, que es el tablero de ajedrez que se ve en la
        // captura justo pegado a los chunks. Publicarlo aqui es la unica forma de saber si el
        // `setClipDistance(0)` llega o lo pisa el otro consumidor. (x_x)
        String params = "?";

        try {
            var rp = net.vulkanmod.compat.external.ExternalTerrainRenderBridge.getRenderParams();
            var fp = CalderaBridge.getFogParams();
            // [DELTA] (2026-10-30) SE PUBLICAN TAMBIEN `fogStart..fogEnd` (x/y). Sin ese par, una
            // banda degenerada se veia como `band=0.0..0.0` y parecia "sin niebla" cuando era
            // "niebla al 100 %" — el bug que dejo el LOD invisible una tarde entera. (x_x)
            params = String.format("%.2f,%.2f,%.2f,%.2f|band=%.1f..%.1f|fog=%.1f..%.1f",
                    rp.getFloat(0), rp.getFloat(4), rp.getFloat(8), rp.getFloat(12),
                    fp.getFloat(8), fp.getFloat(12), fp.getFloat(0), fp.getFloat(4));
        } catch (Throwable t) {
            params = "err";
        }

        // [DELTA] (2026-10-30) LOS NUMEROS QUE SE PUBLICAN SON LOS DE LA FUENTE ACTIVA. Antes esta
        // linea imprimia los de `LodMotor` incluso con el almacen encendido: decia `desde=192
        // hasta=256` mientras dibujaba hasta 512, y esa mentira es la que costo una corrida entera
        // (la niebla se comia el LOD y la sonda decia que el anillo acababa donde no acababa). (x_x)
        int desde = FuenteAlmacen.ON ? 0 : LodMotor.getInstance().desdeBloques();
        int hasta = FuenteAlmacen.ON ? FuenteAlmacen.extensionBloques()
                : LodMotor.getInstance().hastaBloques();

        return String.format(
                "on=%s anillos=%d celdas=%d vertices=%d reconstrucciones=%d meshingMs=%d"
                        + " textura=%s draws=%d saltados=%d fallos=%d"
                        + " desde=%d hasta=%d prof=%s cam=%s params=%s",
                ON, anillos.length, celdas, ultimosVertices, reconstrucciones,
                ultimoMeshingNs / 1_000_000L, ultimoTexturado, draws, sinSitio, fallos,
                desde, hasta, prof, cam, params);
    }
}
