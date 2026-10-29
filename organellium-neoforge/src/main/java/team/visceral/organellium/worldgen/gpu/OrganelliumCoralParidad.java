// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import net.minecraft.world.level.block.Blocks;

import java.util.ArrayList;
import java.util.List;

/**
 * [DELTA] I6: EL VERIFICADOR DE PARIDAD (el mismo cuadro, calculado en la CPU).
 *
 * <p>PARA QUE: la GPU y la CPU tienen que dar el MISMO bloque. El criterio del proyecto es
 * <b>compatibilidad con mods</b> (no bit-exactitud) y el coral es <b>f32</b> (la firma medida es
 * 0,136% de la escala del campo), asi que la paridad NO va a ser 100% en el borde de la
 * superficie. Con este verificador se MIDE la firma en vez de suponerla: cuantos bloques difieren
 * y donde (las esquinas del borde, que es donde el f32 puede mover la decision).
 *
 * <p>EL ESPEJO: {@link #ensamblarEnCpu} es la MISMA cadena de {@code OrganelliumCoralCuadro} pero
 * con las referencias de CPU de cada pieza (corona, monda, riñon y reglas). Si el kernel y la
 * referencia se separan, esto lo dice bloque a bloque.
 *
 * <p>USO: es una PUERTA y un DIAGNOSTICO (se llama con la sonda, no en produccion: duplica el
 * trabajo de la celda en la CPU; la regla del proyecto es que los instrumentos van apagados).
 */
public final class OrganelliumCoralParidad {

    /** [DELTA] El resultado de comparar el cuadro de la GPU con el espejo de la CPU. */
    public record Informe(int bloques, int distintos, double firma,
                          List<int[]> primeros, String detalle) {

        public boolean perfecto() {
            return this.distintos == 0;
        }

        @Override
        public String toString() {
            return "paridad: " + this.bloques + " bloques, " + this.distintos + " distintos ("
                    + String.format(java.util.Locale.ROOT, "%.4f", this.firma * 100.0) + "%)"
                    + (this.detalle.isEmpty() ? "" : " " + this.detalle);
        }
    }

    private OrganelliumCoralParidad() {
    }

    /**
     * [DELTA] Compara el cuadro de la GPU con el espejo de la CPU.
     *
     * @param gpu el cuadro producido por el coral (la GPU)
     */
    public static Informe verificar(OrganelliumCoral.Cell celda, float[] medula, float[] barba,
                                    OrganelliumCoralCuadro.Ajustes a,
                                    OrganelliumCoralEscritura.Cuadro gpu) {
        byte[] cpu = ensamblarEnCpu(celda, medula, barba, a);
        if (cpu.length != gpu.ids().length) {
            throw new IllegalArgumentException("el espejo mide " + cpu.length + " y el cuadro "
                    + gpu.ids().length + " (o_O)");
        }
        int distintos = 0;
        List<int[]> primeros = new ArrayList<>();
        for (int z = 0; z < gpu.blocksZ(); z++) {
            for (int y = 0; y < gpu.blocksY(); y++) {
                for (int x = 0; x < gpu.blocksX(); x++) {
                    int i = gpu.indice(x, y, z);
                    if ((cpu[i] & 0xFF) != (gpu.ids()[i] & 0xFF)) {
                        distintos++;
                        if (primeros.size() < 8) {
                            primeros.add(new int[]{gpu.startX() + x, gpu.startY() + y,
                                    gpu.startZ() + z, gpu.ids()[i] & 0xFF, cpu[i] & 0xFF});
                        }
                    }
                }
            }
        }
        String detalle = distintos == 0 ? "" : "primeros=" + primeros;
        return new Informe(cpu.length, distintos, (double) distintos / cpu.length, primeros,
                detalle);
    }

    /**
     * [DELTA] EL ESPEJO: la misma cadena, en la CPU (corona -> monda -> riñon -> componer ->
     * reglas). Devuelve los ids por bloque en el MISMO orden que el cuadro.
     */
    public static byte[] ensamblarEnCpu(OrganelliumCoral.Cell celda, float[] medula, float[] barba,
                                        OrganelliumCoralCuadro.Ajustes a) {
        int bx = celda.blocksX();
        int by = celda.blocksY();
        int bz = celda.blocksZ();
        int bx0 = celda.startX();
        int by0 = celda.minYCell() * celda.cellH();
        int bz0 = celda.startZ();
        int n = bx * by * bz;

        // [DELTA] (2026-10-29) V2 OCEANOS: el ESPEJO aplica el MISMO desplazamiento de alturas
        // que el camino GPU (con o sin kernel): despues de la corona de la CPU y antes de la
        // monda/el rinon/las reglas, que consumen ESTE alturas con el lecho ya bajado. (o_O)
        int[] alturas = OrganelliumGpuCorona.calcularEnCpu(medula, barba, bx, by, bz,
                a.threshold());
        OrganelliumOceano.bajarEnAlturas(alturas, OrganelliumOceano.pesos(bx0, bz0, bx, bz, a));
        byte[] roca = OrganelliumGpuMonda.calcularEnCpu(medula, barba, alturas, bx, by, bz,
                a.banda(), a.threshold());
        var tablasRinon = OrganelliumCoralRinon.tablas(bx0, by0, bz0, bx, by, bz, a.router(),
                a.azar(), new OrganelliumCoralRinon.Parametros(a.global(), a.minY(), a.altura(),
                        a.cellHeight()), a.memoria(), OrganelliumCoralCuadro.topeDeLaCorona(alturas, by0));
        byte[] fluido = OrganelliumGpuRinon.calcularEnCpu(medula, tablasRinon, a.global(),
                bx0, by0, bz0, bx, by, bz, a.router().barrierNoise(), a.threshold());

        var paleta = a.paleta();
        int idAire = paleta.id(Blocks.AIR.defaultBlockState());
        int idRoca = paleta.id(Blocks.STONE.defaultBlockState());
        int idAgua = paleta.id(Blocks.WATER.defaultBlockState());
        int idLava = paleta.id(Blocks.LAVA.defaultBlockState());
        byte[] ids = OrganelliumCoralEscritura.componer(roca, fluido, idAire, idRoca, idAgua,
                idLava);

        var sinReglas = new OrganelliumCoralEscritura.Cuadro(bx0, by0, bz0, bx, by, bz, paleta, ids);
        var programa = OrganelliumCoralReglas.compilar(a.reglas(), paleta.idPorEstado(),
                a.minGenY(), a.genDepth());
        var tablasReglas = OrganelliumCoralCuadro.tablasDeReglas(sinReglas, alturas, a,
                programa.ruidosPorColumna());
        int[] topes = OrganelliumCoralCuadro.topesDelMundo(sinReglas, idAire);
        return OrganelliumCoralReglas.aplicarEnCpu(a.reglas(), paleta.idPorEstado(), tablasReglas,
                ids, topes, bx, by, bz, bx0, by0, bz0, idRoca, idAgua, idLava, idAire,
                nombre -> a.estado().getOrCreateRandomFactory(nombre), a.minGenY(), a.genDepth(),
                // [DELTA] (2026-10-29) V1-b: el espejo de CPU tiene que aplicar el MISMO dither.
                // Si se quedara con la sobrecarga sin el, la GPU mezclaria biomas y la CPU no, y
                // el mundo cambiaria segun por donde pasara el chunk. Van los dos o no va ninguno.
                // (x_x)
                tablasReglas.bitsVecino(), tablasReglas.peso());
    }
}
