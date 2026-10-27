// [DELTA] Organellium (2026-10-22) - LA PANTALLA DE CARGA ES NUESTRA: membrana que respira, vasos que
// crecen con el progreso, celulas flotando y la barra como electrocardiograma. Solo fill/blit.
package team.visceral.organellium.render.gui.splash;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.util.Mth;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * La escena de la pantalla de carga, tematica de organo/visceral.
 *
 * POR QUE VIVE FUERA DEL MIXIN: el mixin del vendor (`LoadingOverlayM`) solo engancha los tres puntos
 * (fondo, render, drawProgressBar) y delega aqui; asi el arte no queda enterrado en un fichero que hay
 * que diffear contra Volcanic.
 *
 * PRESUPUESTO: todo son `fill` (quads de la GUI), sin texturas nuevas salvo el sello de la esquina. El
 * peor caso son ~1.300 quads por frame (720 vasos + ~540 trazo + ~200 celulas) mientras se cargan
 * recursos. NO medido en juego todavia. Kill-switch: -Dorganellium.render.loading.visceral=false. (o_o)
 */
@OnlyIn(Dist.CLIENT)
public final class SplashVisceral {

    /** Color del fondo. Va a `BRAND_BACKGROUND`, que es lo que pinta las TRES rutas del overlay. (-_-) */
    public static final int BACKGROUND = 0xFF0E0203;

    /** Kill-switch: apagado, la barra vuelve a la de vanilla y no se dibuja nada nuestro. (u_u) */
    public static final boolean ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("organellium.render.loading.visceral", "true"));

    private static final float TWO_PI = (float) (Math.PI * 2.0);

    // --- Paleta: oscura y sanguinolenta, casi de terror. Nada de naranja fuego. (T_T)

    private static final int INK_RGB = 0x050102;      // el negro de la cavidad
    private static final int VESSEL_RGB = 0x6E0C12;   // rojo venoso
    private static final int VESSEL_HOT_RGB = 0xA8161C; // la punta que crece
    private static final int GLOW_RGB = 0x3A0608;     // el resplandor del centro
    private static final int[] CELL_RGB = {0x7A0E12, 0x560A0F, 0x8C1216}; // sangre seca / fresca
    private static final int NUCLEUS_RGB = 0xC22A30;
    private static final int TRACE_RGB = 0xC4382F;    // el trazo del electro
    private static final int TRACE_HEAD_RGB = 0xF2C4B4; // la cabeza de escaneo (lo unico claro)
    private static final int FLAT_RGB = 0x5A0C10;     // lo que falta por cargar (linea muerta)
    private static final int GROOVE_TOP_RGB = 0x3A0709;
    private static final int GROOVE_BOT_RGB = 0x120203;
    private static final int RIM_RGB = 0x8E1418;

    private static final int MAX_VESSEL_POINTS = 2600;
    private static final int VESSEL_ROOTS_PER_SIDE = 5;
    private static final float VESSEL_STEP = 2.8f;

    /** Margen alrededor del logo de Mojang: ningun vaso ni celula lo roza. (u_u) */
    private static final int LOGO_MARGIN = 18;

    /** Tabla del electrocardiograma: P, QRS y T. Se recorre en bucle de 96 px. (^_^) */
    private static final float[] ECG = buildEcg();

    // --- Estado (una instancia por overlay; el mixin la crea) (^-^)

    private final List<Cell> cells = new ArrayList<>();
    private int cellsW = -1;
    private int cellsH = -1;

    private int[] vesselX = new int[0];
    private int[] vesselY = new int[0];
    private float[] vesselT = new float[0];
    private int vesselW = -1;
    private int vesselH = -1;

    private long lastNow = -1L;

    // La caja que ocupa el logo de Mojang en ESTE frame (con margen). Se calcula con la MISMA formula
    // que vanilla (LoadingOverlay.render), porque si no, los vasos lo cruzan. (o_O)
    private int logoL;
    private int logoT;
    private int logoR;
    private int logoB;

    /** Una celula: ya esta en pantalla desde el primer frame, solo flota. (..) */
    private static final class Cell {
        float x;
        float y;
        float vx;
        float vy;
        float phase;
        float alpha;
        int radius;
        int tint;
    }

    // ------------------------------------------------------------------ escena

    /**
     * Dibuja la escena ENCIMA de lo que ya pinto vanilla (logo de Mojang y barra ya hechos).
     *
     * @param progress el progreso SUAVIZADO del overlay (0..1)
     * @param alpha    factor de aparicion/desaparicion (ver LoadingOverlayM)
     * @param now      millis
     */
    public void render(GuiGraphics g, int w, int h, float progress, float alpha, long now) {
        if (!ENABLED || alpha <= 0.01f) {
            return;
        }

        float dt = 0.0f;
        if (lastNow > 0L) {
            dt = Mth.clamp((now - lastNow) / 1000.0f, 0.0f, 0.1f);
        }
        lastNow = now;

        ensureCells(w, h);
        updateLogoBox(w, h);

        float p = Mth.clamp(progress, 0.0f, 1.0f);

        // El aliento: 0 = espirado, 1 = inspirado. Periodo 4,2 s. (u_u)
        float breath = 0.5f + 0.5f * Mth.sin((now % 4200L) / 4200.0f * TWO_PI);

        drawMembrane(g, w, h, alpha, breath);
        drawVessels(g, w, h, p, alpha);
        drawCells(g, w, h, alpha, now, dt);
        drawBreath(g, w, h, alpha, breath);
    }

    /** La membrana: vineteado que oscila (la cavidad se cierra y se abre). (o_o) */
    private void drawMembrane(GuiGraphics g, int w, int h, float alpha, float breath) {        float vig = (0.62f + 0.18f * breath) * alpha;
        int topH = Math.round(h * 0.38f);

        g.fillGradient(0, 0, w, topH, argb(vig, INK_RGB), argb(0.0f, INK_RGB));
        g.fillGradient(0, h - topH, w, h, argb(0.0f, INK_RGB), argb(vig, INK_RGB));
    }

    /** El resplandor del centro: lo que ilumina el logo desde dentro. Muy bajo a proposito. (⌒‿⌒) */
    private void drawBreath(GuiGraphics g, int w, int h, float alpha, float breath) {
        int cx = w / 2;
        int cy = h / 2;
        int r = Math.round(Math.min(w, h) * 0.42f);
        float a = (0.04f + 0.05f * breath) * alpha;

        g.fillGradient(cx - r, cy - r, cx + r, cy + r, argb(a, GLOW_RGB), argb(0.0f, GLOW_RGB));
    }

    /**
     * La caja del logo de Mojang, con la MISMA formula que vanilla:
     * {@code d1 = min(w * 0.75, h) * 0.25}, dos mitades de ancho {@code 2 * d1} pegadas al centro y alto
     * {@code d1}. Se le suma un margen para que ningun vaso roce el dibujo. (o_o)
     */
    private void updateLogoBox(int w, int h) {
        double d1 = Math.min((double) w * 0.75, (double) h) * 0.25;
        int cx = w / 2;
        int cy = h / 2;
        int halfW = (int) Math.round(d1 * 2.0) + LOGO_MARGIN;
        int halfH = (int) Math.round(d1 * 0.5) + LOGO_MARGIN;
        this.logoL = cx - halfW;
        this.logoR = cx + halfW;
        this.logoT = cy - halfH;
        this.logoB = cy + halfH;
    }

    /** Si un punto cae dentro de la caja del logo: ahi no se pinta nada nuestro. (._.) */
    private boolean insideLogo(float x, float y) {
        return x >= logoL && x <= logoR && y >= logoT && y <= logoB;
    }

    /** Los vasos: red capilar que invade los bordes a medida que avanza el progreso. (o_O) */
    private void drawVessels(GuiGraphics g, int w, int h, float p, float alpha) {
        ensureVessels(w, h);
        if (p <= 0.0f) {
            return;
        }

        int n = vesselT.length;
        for (int i = 0; i < n; i++) {
            float t = vesselT[i];
            if (t > p) {
                break; // ordenado por t: lo que sigue tampoco ha crecido (^-^)
            }

            // La punta de crecimiento se enciende: se ve POR DONDE va, no solo cuanto falta. (^o^)
            boolean front = t > p - 0.04f;
            float a = (0.18f + 0.45f * t) * alpha;
            int rgb = front ? VESSEL_HOT_RGB : VESSEL_RGB;
            int x = vesselX[i];
            int y = vesselY[i];

            g.fill(x, y, x + 2, y + 2, argb(a, rgb));
        }
    }

    /** Las celulas: ya repartidas por la pantalla, derivan despacio. (μ_μ) */
    private void drawCells(GuiGraphics g, int w, int h, float alpha, long now, float dt) {
        for (Cell c : cells) {
            // Deriva viscosa: la velocidad propia mas una oscilacion lenta por celula. (￣ε￣＠)
            c.x += (c.vx + Mth.sin(c.phase + now * 0.00035f) * 6.0f) * dt;
            c.y += (c.vy + Mth.cos(c.phase * 1.7f + now * 0.00027f) * 5.0f) * dt;

            // Se envuelven en los bordes: la pantalla nunca se queda vacia. (^_~)
            if (c.x < -10.0f) {
                c.x = w + 10.0f;
            } else if (c.x > w + 10.0f) {
                c.x = -10.0f;
            }
            if (c.y < -10.0f) {
                c.y = h + 10.0f;
            } else if (c.y > h + 10.0f) {
                c.y = -10.0f;
            }

            // Rebote en la caja del logo: la celula lo RODEA en vez de cruzarlo. (⌒‿⌒)
            if (c.x > logoL - c.radius && c.x < logoR + c.radius
                    && c.y > logoT - c.radius && c.y < logoB + c.radius) {
                float dl = c.x - logoL;
                float dr = logoR - c.x;
                float dtp = c.y - logoT;
                float db = logoB - c.y;
                float m = Math.min(Math.min(dl, dr), Math.min(dtp, db));
                if (m == dl) {
                    c.x = logoL - c.radius;
                    c.vx = -Math.abs(c.vx);
                } else if (m == dr) {
                    c.x = logoR + c.radius;
                    c.vx = Math.abs(c.vx);
                } else if (m == dtp) {
                    c.y = logoT - c.radius;
                    c.vy = -Math.abs(c.vy);
                } else {
                    c.y = logoB + c.radius;
                    c.vy = Math.abs(c.vy);
                }
            }

            // Parpadeo lento: parece que respiran. (o_o)
            float flick = 0.82f + 0.18f * Mth.sin(c.phase * 3.1f + now * 0.0011f);
            int body = argb(c.alpha * alpha * flick, CELL_RGB[c.tint]);
            int x = Math.round(c.x);
            int y = Math.round(c.y);
            int r = c.radius;

            if (r <= 1) {
                g.fill(x, y, x + 2, y + 2, body);
            } else {
                g.fill(x - r, y, x + r, y + 1, body);
                g.fill(x - r + 1, y - 1, x + r - 1, y, body);
                g.fill(x - r + 1, y + 1, x + r - 1, y + 2, body);
                g.fill(x - 1, y, x + 1, y + 1, argb(c.alpha * alpha, NUCLEUS_RGB));
            }
        }
    }

    // ------------------------------------------------------------------ barra

    /**
     * La barra de progreso como electrocardiograma: lo que ya cargo es un trazo vivo, lo que falta es
     * una linea muerta. La ALTURA no es la de vanilla (10 px) sino 14, para que el pico quepa. (o_O)
     */
    public void renderBar(GuiGraphics g, int minX, int minY, int maxX, int maxY, float progress,
                          float alpha, long now) {
        if (!ENABLED || alpha <= 0.01f) {
            return;
        }

        int mid = (minY + maxY) / 2;
        int half = 7;
        int top = mid - half;
        int bot = mid + half;

        // El surco: una vena abierta, oscura arriba y negra abajo. (u_u)
        g.fillGradient(minX, top, maxX, bot, argb(0.85f * alpha, GROOVE_TOP_RGB),
                argb(0.92f * alpha, GROOVE_BOT_RGB));

        // El borde: la pared del vaso. (⌒‿⌒)
        int rim = argb(0.5f * alpha, RIM_RGB);
        g.fill(minX, top, maxX, top + 1, rim);
        g.fill(minX, bot - 1, maxX, bot, rim);
        g.fill(minX, top, minX + 1, bot, rim);
        g.fill(maxX - 1, top, maxX, bot, rim);

        int width = maxX - minX - 4;
        int done = Mth.clamp(Math.round(width * Mth.clamp(progress, 0.0f, 1.0f)), 0, width);
        int scroll = (int) ((now / 18L) % ECG.length);
        int amp = half - 2;

        for (int x = 0; x < width; x += 2) {
            int px = minX + 2 + x;

            if (x <= done) {
                int idx = (x + scroll) % ECG.length;
                int y = mid - Math.round(ECG[idx] * amp);

                // La cabeza del trazo es lo unico casi blanco: marca DONDE va la carga. (^_^)
                boolean head = x >= done - 4;
                int rgb = head ? TRACE_HEAD_RGB : TRACE_RGB;
                float a = (head ? 0.95f : 0.8f) * alpha;

                g.fill(px, y - 1, px + 2, y + 1, argb(a, rgb));
            } else {
                // Linea muerta: lo que aun no se irrigo. (..)
                g.fill(px, mid, px + 2, mid + 1, argb(0.32f * alpha, FLAT_RGB));
            }
        }
    }

    // ------------------------------------------------------------------ generacion

    /** Coloca las celulas una sola vez por tamano de pantalla: no nacen, ya estan. (^_~) */
    private void ensureCells(int w, int h) {
        if (w == cellsW && h == cellsH && !cells.isEmpty()) {
            return;
        }
        cellsW = w;
        cellsH = h;
        cells.clear();

        Random rnd = new Random(0x5EA51CL);
        int n = Mth.clamp((w * h) / 26000, 18, 64);

        for (int i = 0; i < n; i++) {
            Cell c = new Cell();
            c.x = rnd.nextFloat() * w;
            c.y = rnd.nextFloat() * h;
            c.radius = 1 + rnd.nextInt(3);
            c.vx = (rnd.nextFloat() - 0.5f) * 9.0f;
            c.vy = (rnd.nextFloat() - 0.5f) * 7.0f - 1.5f;
            c.phase = rnd.nextFloat() * TWO_PI;
            c.alpha = 0.3f + rnd.nextFloat() * 0.45f;
            c.tint = rnd.nextInt(CELL_RGB.length);
            cells.add(c);
        }
    }

    /**
     * Genera la red capilar una sola vez por tamano de pantalla. Se siembra con semilla FIJA para que
     * el dibujo sea el mismo en cada arranque (no queremos que el arte cambie por azar).
     *
     * LAS RAICES VAN POR LOS CUATRO BORDES (izquierda, derecha, arriba y abajo) y crecen hacia dentro:
     * asi la pantalla queda enmarcada por la red en vez de tener vasos solo en las esquinas de abajo.
     * El presupuesto se reparte a partes iguales entre las raices para que ninguna se coma a las demas.
     * (o_O)
     */
    private void ensureVessels(int w, int h) {
        if (w == vesselW && h == vesselH && vesselT.length > 0) {
            return;
        }
        vesselW = w;
        vesselH = h;

        List<float[]> pts = new ArrayList<>();
        Random rnd = new Random(0x0B10D5EEDL);

        int roots = VESSEL_ROOTS_PER_SIDE * 4;
        int budgetPerRoot = MAX_VESSEL_POINTS / roots;

        for (int side = 0; side < 4; side++) {
            for (int r = 0; r < VESSEL_ROOTS_PER_SIDE; r++) {
                // Posicion a lo largo del borde, con jitter para que no parezca una reja. (^-^)
                float u = (r + 0.5f) / VESSEL_ROOTS_PER_SIDE
                        + (rnd.nextFloat() - 0.5f) * 0.10f;
                u = Mth.clamp(u, 0.02f, 0.98f);

                float x;
                float y;
                float ang;

                switch (side) {
                    case 0 -> { // borde IZQUIERDO: entra hacia la derecha, con inclinacion. (^_^)
                        x = -4.0f;
                        y = u * h;
                        ang = (rnd.nextFloat() - 0.5f) * 0.9f;
                    }
                    case 1 -> { // borde DERECHO. (^_^)
                        x = w + 4.0f;
                        y = u * h;
                        ang = Mth.PI + (rnd.nextFloat() - 0.5f) * 0.9f;
                    }
                    case 2 -> { // borde SUPERIOR: baja hacia dentro. (^_^)
                        x = u * w;
                        y = -4.0f;
                        ang = Mth.HALF_PI + (rnd.nextFloat() - 0.5f) * 0.9f;
                    }
                    default -> { // borde INFERIOR. (^_^)
                        x = u * w;
                        y = h + 4.0f;
                        ang = -Mth.HALF_PI + (rnd.nextFloat() - 0.5f) * 0.9f;
                    }
                }

                float len = 120.0f + rnd.nextFloat() * 90.0f;
                grow(pts, x, y, x, y, ang, len, 0, rnd, new int[]{budgetPerRoot});
            }
        }

        // Orden por "cuanto ha crecido": asi el dibujo puede cortar en cuanto pasa el progreso. (^o^)
        pts.sort((a, b) -> Float.compare(a[2], b[2]));

        int n = pts.size();
        vesselX = new int[n];
        vesselY = new int[n];
        vesselT = new float[n];

        for (int i = 0; i < n; i++) {
            float[] p = pts.get(i);
            vesselX[i] = Math.round(p[0]);
            vesselY[i] = Math.round(p[1]);
            vesselT[i] = p[2];
        }
    }

    /**
     * Crece un vaso con curvatura organica y bifurcaciones. Recursivo, pero corre UNA vez.
     *
     * `budget` es un contador de UN elemento compartido por la raiz y sus hijas: cuando se agota, el
     * vaso deja de crecer (asi 20 raices caben en el presupuesto sin que la primera se lo coma). (u_u)
     */
    private void grow(List<float[]> out, float x, float y, float ox, float oy, float ang, float len,
                      int depth, Random rnd, int[] budget) {
        int steps = Math.max(4, Math.round(len / VESSEL_STEP));
        float px = x;
        float py = y;
        float a = ang;

        for (int i = 0; i < steps; i++) {
            if (budget[0] <= 0 || out.size() >= MAX_VESSEL_POINTS) {
                return;
            }

            // Curvatura: cada paso gira un poco. Es lo que lo hace parecer un capilar. (^-^)
            a += (rnd.nextFloat() - 0.5f) * 0.16f;
            px += Mth.cos(a) * VESSEL_STEP;
            py += Mth.sin(a) * VESSEL_STEP;

            // El logo de Mojang manda: el vaso se corta antes de entrar en su caja. (o_o)
            if (insideLogo(px, py)) {
                return;
            }

            float dx = px - ox;
            float dy = py - oy;
            float t = Mth.clamp((float) Math.sqrt(dx * dx + dy * dy) / 300.0f, 0.0f, 1.0f);

            out.add(new float[]{px, py, t});
            budget[0]--;

            // Bifurcacion a mitad de camino: dos hijas mas cortas y mas finas. (o_O)
            if (depth < 2 && i == steps / 2) {
                grow(out, px, py, ox, oy, a - 0.5f - rnd.nextFloat() * 0.25f, len * 0.55f, depth + 1,
                        rnd, budget);
                grow(out, px, py, ox, oy, a + 0.5f + rnd.nextFloat() * 0.25f, len * 0.55f, depth + 1,
                        rnd, budget);
            }
        }
    }

    // ------------------------------------------------------------------ utilidades

    private static int argb(float alpha, int rgb) {
        int a = Math.round(Mth.clamp(alpha, 0.0f, 1.0f) * 255.0f);
        return (a << 24) | rgb;
    }

    private static float[] buildEcg() {
        float[] t = new float[96];

        bump(t, 8, 16, 0.22f);   // P
        t[26] = -0.22f;
        t[27] = -0.42f;          // Q
        t[29] = 0.55f;
        t[30] = 1.0f;            // R
        t[31] = 0.5f;
        t[33] = -0.55f;          // S
        t[34] = -0.18f;
        bump(t, 44, 62, 0.42f);  // T

        return t;
    }

    private static void bump(float[] a, int from, int to, float amp) {
        for (int i = from; i < to; i++) {
            float u = (i - from) / (float) (to - from);
            a[i] = (float) Math.sin(u * Math.PI) * amp;
        }
    }
}
