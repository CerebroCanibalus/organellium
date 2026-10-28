// [DELTA] Campana "Lenin hoy" (2026-10-28) - Module: neoforge
//
// E1 - PLANTILLAS EN VRAM. Prerequisito DURO de E4 (pieces/jigsaw en kernel) y de E6
// (stamp): la GPU no puede leer NBT. Se sube UNA vez, al arrancar el mundo:
//
//   - paleta de `BlockState` -> id denso GLOBAL (tabla de estados; `estados=` en el log)
//   - por plantilla: tamano, numero de bloques y la tabla de 8 variantes
//     (4 rotaciones x 2 espejos) de `EstructurasVariantes`
//
// OJO: se REGISTRAN TODAS las paletas de cada plantilla, no solo la primera. Vanilla
// elige una al azar por colocacion (`palettes.get(random)`), asi que quedarse con la
// cero daria una tabla incompleta sin que nada fallara. (x_x)
//
// Bandera: `organellium.estructuras.plantillas.vram`, default FALSE. Sin ella este
// fichero no se ejecuta y no hay ningun costo. (^o^)
package team.visceral.organellium.worldgen.estructuras;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

public final class PlantillasVRAM {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Estructuras");

    /**
     * Una plantilla subida. `variantes` son `EstructurasVariantes.VARIANTES * PASO` ints.
     * `bloques` cuenta los `StructureBlockInfo` de TODAS las paletas (carga de trabajo
     * del kernel de stamp). (mu_mu)
     */
    public record Plantilla(int id, ResourceLocation nombre, int sx, int sy, int sz,
                            int bloques, int paletas, int[] variantes) {
    }

    private static volatile PlantillasVRAM instancia;

    private final List<Plantilla> plantillas;
    private final List<BlockState> estados;
    private final Object2IntOpenHashMap<BlockState> idPorEstado;

    private PlantillasVRAM(List<Plantilla> plantillas, List<BlockState> estados,
                           Object2IntOpenHashMap<BlockState> idPorEstado) {
        this.plantillas = plantillas;
        this.estados = estados;
        this.idPorEstado = idPorEstado;
    }

    public static PlantillasVRAM instancia() {
        return instancia;
    }

    public List<Plantilla> plantillas() {
        return this.plantillas;
    }

    public int nEstados() {
        return this.estados.size();
    }

    public BlockState estado(int id) {
        return this.estados.get(id);
    }

    public int idDe(BlockState estado) {
        return this.idPorEstado.getOrDefault(estado, -1);
    }

    /**
     * Sube el registro completo. Idempotente: si ya esta, no hace nada.
     * @return true si hay registro disponible. (o_-)
     */
    public static synchronized boolean subir(MinecraftServer servidor) {
        if (!EstructurasFlags.plantillasVram()) {
            return false;
        }
        if (instancia != null) {
            return true;
        }
        long t0 = System.nanoTime();
        StructureTemplateManager gestor = servidor.getStructureManager();
        List<ResourceLocation> nombres = gestor.listTemplates().toList();

        List<Plantilla> subidas = new ArrayList<>(nombres.size());
        List<BlockState> estados = new ArrayList<>();
        Object2IntOpenHashMap<BlockState> idPorEstado = new Object2IntOpenHashMap<>();
        idPorEstado.defaultReturnValue(-1);

        int bloquesTotales = 0;
        int paletasTotales = 0;
        for (ResourceLocation nombre : nombres) {
            StructureTemplate plantilla;
            try {
                plantilla = gestor.getOrCreate(nombre);
            } catch (Throwable t) {
                LOGGER.warn("[plantillas] {} no se pudo cargar: {}", nombre, t.toString());
                continue;
            }
            List<StructureTemplate.Palette> paletas = IEstructurasPlantilla.de(plantilla).organellium$paletas();
            int bloques = 0;
            for (StructureTemplate.Palette paleta : paletas) {
                for (StructureTemplate.StructureBlockInfo info : paleta.blocks()) {
                    bloques++;
                    BlockState estado = info.state();
                    if (!idPorEstado.containsKey(estado)) {
                        idPorEstado.put(estado, estados.size());
                        estados.add(estado);
                    }
                }
            }
            paletasTotales += paletas.size();
            bloquesTotales += bloques;
            subidas.add(new Plantilla(subidas.size(), nombre, plantilla.getSize().getX(),
                    plantilla.getSize().getY(), plantilla.getSize().getZ(), bloques,
                    paletas.size(), EstructurasVariantes.tabla(plantilla.getSize())));
        }

        instancia = new PlantillasVRAM(subidas, estados, idPorEstado);
        LOGGER.info("[plantillas] n={} estados={} bloques={} paletas={} variantes={} ms={}",
                subidas.size(), estados.size(), bloquesTotales, paletasTotales,
                subidas.size() * EstructurasVariantes.VARIANTES,
                (System.nanoTime() - t0) / 1_000_000L);
        return true;
    }

    public static synchronized void soltar() {
        instancia = null;
    }
}