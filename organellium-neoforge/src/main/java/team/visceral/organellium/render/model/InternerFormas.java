// [DELTA] MEMORIA (2026-12-12) - Module: neoforge
//
// UNA FORMA POR CONTENIDO, NO POR CONSTRUCCION.
//
// QUE PASA HOY: cada `BlockState` construye su `Cache` con un `VoxelShape[]` de oclusion (6 caras),
// una forma de colision y un `boolean[54]` de caras solidas. Las formas se fabrican de nuevo por
// estado aunque su CONTENIDO se repita: medido en el cliente dev, 98.851 `SliceShape` + 98.851
// `SubShape` (9 MB) y 26.505 caches. En un modpack se multiplica por el numero de estados.
//
// LA IGUALDAD ES POR CAJAS EXACTAS: dos formas son la misma si recorren EXACTAMENTE las mismas cajas
// (mismos doubles), en el mismo orden. Nada de tolerancia: compartir dos formas que difieren en
// 1e-9 cambiaria el resultado del que las usa. Asi solo se comparte lo que es identico.
//
// LOS SINGLETONS SE RESPETAN: vacia -> `Shapes.empty()`, cubo lleno -> `Shapes.block()`. Es lo que
// hace vanilla con `==` (p. ej. `Shapes.getFaceShape` empieza con `if (shape == block())`), asi que
// la forma canonica de esos dos casos es SIEMPRE el singleton, nunca una copia equivalente.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.model;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import it.unimi.dsi.fastutil.Hash.Strategy;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenCustomHashMap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

public final class InternerFormas {

    /** Kill-switch: -Dorganellium.memoria.internar.formas=false deja las formas de vanilla. (o_-) */
    private static final boolean ACTIVO =
            Boolean.parseBoolean(System.getProperty("organellium.memoria.internar.formas", "true"));

    private static final AABB CAJA_LLENA = new AABB(0.0, 0.0, 0.0, 1.0, 1.0, 1.0);
    private static final AtomicLong CONSULTADAS = new AtomicLong();
    private static final AtomicLong SERVIDAS = new AtomicLong();

    /** El contenido de una forma = la secuencia EXACTA de sus cajas. (o_-) */
    static final Strategy<VoxelShape> FORMA = new Strategy<>() {
        @Override
        public int hashCode(VoxelShape forma) {
            if (forma == null) {
                return 0;
            }
            int[] h = {1};
            forma.forAllBoxes((x0, y0, z0, x1, y1, z1) -> {
                int c = Double.hashCode(x0);
                c = 31 * c + Double.hashCode(y0);
                c = 31 * c + Double.hashCode(z0);
                c = 31 * c + Double.hashCode(x1);
                c = 31 * c + Double.hashCode(y1);
                c = 31 * c + Double.hashCode(z1);
                h[0] = 31 * h[0] + c;
            });
            return h[0];
        }

        @Override
        public boolean equals(VoxelShape a, VoxelShape b) {
            if (a == b) {
                return true;
            }
            if (a == null || b == null || a.isEmpty() != b.isEmpty()) {
                return false;
            }
            List<AABB> ca = a.toAabbs();
            List<AABB> cb = b.toAabbs();
            return ca.equals(cb);
        }
    };

    /** El contenido de un array de formas = las formas, una a una. (o_-) */
    static final Strategy<VoxelShape[]> ARRAY = new Strategy<>() {
        @Override
        public int hashCode(VoxelShape[] formas) {
            if (formas == null) {
                return 0;
            }
            int h = 1;
            for (VoxelShape f : formas) {
                h = 31 * h + FORMA.hashCode(f);
            }
            return h;
        }

        @Override
        public boolean equals(VoxelShape[] a, VoxelShape[] b) {
            if (a == b) {
                return true;
            }
            if (a == null || b == null || a.length != b.length) {
                return false;
            }
            for (int i = 0; i < a.length; i++) {
                if (!FORMA.equals(a[i], b[i])) {
                    return false;
                }
            }
            return true;
        }
    };

    private static final Object2ObjectOpenCustomHashMap<VoxelShape, VoxelShape> UNICAS =
            new Object2ObjectOpenCustomHashMap<>(FORMA);
    private static final Object2ObjectOpenCustomHashMap<VoxelShape[], VoxelShape[]> UNICOS_ARRAYS =
            new Object2ObjectOpenCustomHashMap<>(ARRAY);
    private static final Object2ObjectOpenCustomHashMap<boolean[], boolean[]> UNICOS_BOOLEANOS =
            new Object2ObjectOpenCustomHashMap<>(new Strategy<>() {
                @Override
                public int hashCode(boolean[] a) {
                    return Arrays.hashCode(a);
                }

                @Override
                public boolean equals(boolean[] a, boolean[] b) {
                    return a == b || (a != null && b != null && Arrays.equals(a, b));
                }
            });

    private InternerFormas() {
    }

    /** La forma canonica con el mismo contenido (o esta si es la primera). (o_-) */
    public static VoxelShape de(VoxelShape forma) {
        if (!ACTIVO || forma == null) {
            return forma;
        }
        VoxelShape normalizada = normalizar(forma);
        if (normalizada != forma) {
            return normalizada;
        }
        CONSULTADAS.incrementAndGet();
        synchronized (UNICAS) {
            VoxelShape canonica = UNICAS.putIfAbsent(forma, forma);
            if (canonica != null && canonica != forma) {
                SERVIDAS.incrementAndGet();
                return canonica;
            }
            return forma;
        }
    }

    /** El array canonico con el mismo contenido (o este si es el primero). (o_-) */
    public static VoxelShape[] de(VoxelShape[] formas) {
        if (!ACTIVO || formas == null || formas.length == 0) {
            return formas;
        }
        for (int i = 0; i < formas.length; i++) {
            formas[i] = de(formas[i]);      // las formas de dentro primero: el array es su suma (o_-)
        }
        synchronized (UNICOS_ARRAYS) {
            VoxelShape[] canonico = UNICOS_ARRAYS.putIfAbsent(formas, formas);
            return canonico != null ? canonico : formas;
        }
    }

    /** El array de booleanos canonico con el mismo contenido. (o_-) */
    public static boolean[] de(boolean[] valores) {
        if (!ACTIVO || valores == null || valores.length == 0) {
            return valores;
        }
        synchronized (UNICOS_BOOLEANOS) {
            boolean[] canonico = UNICOS_BOOLEANOS.putIfAbsent(valores, valores);
            return canonico != null ? canonico : valores;
        }
    }

    /** Vacia -> singleton vacio; caja llena -> singleton bloque. (o_-) */
    private static VoxelShape normalizar(VoxelShape forma) {
        if (forma.isEmpty()) {
            return Shapes.empty();
        }
        if (forma == Shapes.block()) {
            return forma;
        }
        List<AABB> cajas = forma.toAabbs();
        if (cajas.size() == 1 && CAJA_LLENA.equals(cajas.get(0))) {
            return Shapes.block();
        }
        return forma;
    }

    /** Una linea de telemetria por recarga de recursos. (o_-) */
    public static String resumen() {
        synchronized (UNICAS) {
            synchronized (UNICOS_ARRAYS) {
                synchronized (UNICOS_BOOLEANOS) {
                    return String.format(java.util.Locale.ROOT,
                            "formas[consultadas=%d unicas=%d servidas=%d arrays=%d booleanos=%d]",
                            CONSULTADAS.get(), UNICAS.size(), SERVIDAS.get(),
                            UNICOS_ARRAYS.size(), UNICOS_BOOLEANOS.size());
                }
            }
        }
    }

    /** Solo tests: vuelve al estado de arranque. (o_-) */
    static void reiniciar() {
        synchronized (UNICAS) {
            synchronized (UNICOS_ARRAYS) {
                synchronized (UNICOS_BOOLEANOS) {
                    UNICAS.clear();
                    UNICOS_ARRAYS.clear();
                    UNICOS_BOOLEANOS.clear();
                    CONSULTADAS.set(0);
                    SERVIDAS.set(0);
                }
            }
        }
    }

    /** Solo tests: formas unicas vivas. (o_-) */
    static int unicas() {
        synchronized (UNICAS) {
            return UNICAS.size();
        }
    }
}
