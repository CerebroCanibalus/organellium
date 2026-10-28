// [DELTA] Campana "Lenin hoy" (2026-10-28) - Module: neoforge
//
// REGISTRO DE ESTRUCTURAS DE UN NIVEL: el bloque de parametros que el kernel necesita,
// extraido UNA vez por nivel de los objetos vivos de vanilla (nada hardcodeado).
//
// Que reproduce: `ChunkGenerator.createStructures` ->
//   placement.isStructureChunk(state, cx, cz)
//     = isPlacementChunk (RandomSpread: potencial == chunk)
//    && applyAdditionalChunkRestrictions (frequency)
//    && applyInteractionsWithOtherStructures (exclusion_zone)
//
// Que NO reproduce (declarado, contado en el log, cae a CPU por conjunto):
//   - conjuntos con MAS de una estructura (seleccion ponderada con otro LCG)
//   - placement que no sea RANDOM_SPREAD (concentric_rings necesita biomas)
//   - `exclusion_zone` (depende de OTRO conjunto: se resuelve en CPU)
//   - frequency < 1 con un reductor legacy (TYPE_1..3)
// Nada de esto se esconde: `motivos` viaja con cada conjunto y el log da el censo. (mu_mu)
package team.visceral.organellium.worldgen.estructuras;

import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadType;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

public final class EstructurasRegistro {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Estructuras");

    /** Tipo de placement tal como lo entiende el kernel. */
    public static final int TIPO_NO_SOPORTADO = 0;
    public static final int TIPO_RANDOM_SPREAD_LINEAL = 1;
    public static final int TIPO_RANDOM_SPREAD_TRIANGULAR = 2;

    /** Motivos de no soporte (bitset). */
    public static final int MOTIVO_TIPO = 1;
    public static final int MOTIVO_MULTI = 1 << 1;
    public static final int MOTIVO_EXCLUSION = 1 << 2;
    public static final int MOTIVO_FRECUENCIA = 1 << 3;

    /** Ints por conjunto en el buffer del kernel. */
    public static final int PASO = 8;
    public static final int P_TIPO = 0;
    public static final int P_SPACING = 1;
    public static final int P_SEPARATION = 2;
    public static final int P_SPREAD = 3;
    public static final int P_SALT = 4;
    public static final int P_ESTRUCTURA = 5;
    public static final int P_FREQ_BITS = 6;

    /** Indice ORIGINAL del conjunto en `possibleStructureSets()`: lo que el consumidor necesita. */
    public static final int P_ORIGEN = 7;

    private final long semilla;
    /** Parametros SOLO de los conjuntos soportados, en orden de aparicion. */
    private final int[] params;
    private final int nSoportados;
    /** Por conjunto de vanilla (indice = orden de possibleStructureSets). */
    private final int[] motivos;
    private final int nConjuntos;
    private final int nEstructurasBase;

    private EstructurasRegistro(long semilla, int[] params, int nSoportados, int[] motivos,
                                int nConjuntos, int nEstructurasBase) {
        this.semilla = semilla;
        this.params = params;
        this.nSoportados = nSoportados;
        this.motivos = motivos;
        this.nConjuntos = nConjuntos;
        this.nEstructurasBase = nEstructurasBase;
    }

    public long semilla() {
        return this.semilla;
    }

    public int[] params() {
        return this.params;
    }

    public int nSoportados() {
        return this.nSoportados;
    }

    public int nConjuntos() {
        return this.nConjuntos;
    }

    public int motivos(int conjunto) {
        return this.motivos[conjunto];
    }

    /** Conjunto de vanilla soportado por el camino GPU. (o_-) */
    public boolean soportado(int conjunto) {
        return this.motivos[conjunto] == 0;
    }

    /**
     * Registro construido a mano con los MISMOS parametros que extraeria `de(nivel)`.
     * Existe para el gate de paridad y los tests JUnit: permite ejercitar el kernel
     * contra las clases de vanilla sin arrancar un mundo. (^o^)
     */
    public static EstructurasRegistro manual(long semilla, int[] params, int[] motivos) {
        return new EstructurasRegistro(semilla, params, params.length / PASO, motivos,
                motivos.length, 0);
    }

    public static EstructurasRegistro de(ServerLevel nivel) {
        ChunkGeneratorStructureState estado = nivel.getChunkSource().getGeneratorState();
        List<Holder<StructureSet>> conjuntos = estado.possibleStructureSets();
        var registroEstructuras = nivel.registryAccess().registryOrThrow(Registries.STRUCTURE);

        List<int[]> acumulado = new ArrayList<>();
        int[] motivos = new int[conjuntos.size()];
        int soportados = 0;

        int mTipo = 0;
        int mMulti = 0;
        int mExclusion = 0;
        int mFrecuencia = 0;

        for (int i = 0; i < conjuntos.size(); i++) {
            StructureSet conjunto = conjuntos.get(i).value();
            StructurePlacement placement = conjunto.placement();
            int motivo = 0;

            int tipo = TIPO_NO_SOPORTADO;
            if (placement instanceof RandomSpreadStructurePlacement spread) {
                tipo = spread.spreadType() == RandomSpreadType.LINEAR
                        ? TIPO_RANDOM_SPREAD_LINEAL
                        : TIPO_RANDOM_SPREAD_TRIANGULAR;
            } else {
                motivo |= MOTIVO_TIPO;
            }

            // Multiples estructuras por conjunto: seleccion ponderada con OTRO LCG.
            if (conjunto.structures().size() != 1) {
                motivo |= MOTIVO_MULTI;
            }

            IEstructurasPlacement acceso = IEstructurasPlacement.de(placement);
            if (acceso.organellium$tieneZonaDeExclusion()) {
                motivo |= MOTIVO_EXCLUSION;
            }
            float frecuencia = acceso.organellium$frequency();
            if (frecuencia < 1.0F && acceso.organellium$frequencyReductionMethodOrdinal() != 0) {
                motivo |= MOTIVO_FRECUENCIA;
            }

            motivos[i] = motivo;
            if (motivo != 0) {
                if ((motivo & MOTIVO_TIPO) != 0) {
                    mTipo++;
                }
                if ((motivo & MOTIVO_MULTI) != 0) {
                    mMulti++;
                }
                if ((motivo & MOTIVO_EXCLUSION) != 0) {
                    mExclusion++;
                }
                if ((motivo & MOTIVO_FRECUENCIA) != 0) {
                    mFrecuencia++;
                }
                continue;
            }

            if (tipo == TIPO_NO_SOPORTADO) {
                continue;
            }
            RandomSpreadStructurePlacement spread = (RandomSpreadStructurePlacement) placement;
            Structure estructura = conjunto.structures().get(0).structure().value();

            int[] fila = new int[PASO];
            fila[P_TIPO] = tipo;
            fila[P_SPACING] = spread.spacing();
            fila[P_SEPARATION] = spread.separation();
            fila[P_SPREAD] = tipo == TIPO_RANDOM_SPREAD_LINEAL ? 1 : 0;
            fila[P_SALT] = acceso.organellium$salt();
            fila[P_ESTRUCTURA] = registroEstructuras.getId(estructura);
            fila[P_FREQ_BITS] = Float.floatToRawIntBits(frecuencia);
            fila[P_ORIGEN] = i;
            acumulado.add(fila);
            soportados++;
        }

        int[] params = new int[soportados * PASO];
        for (int i = 0; i < acumulado.size(); i++) {
            System.arraycopy(acumulado.get(i), 0, params, i * PASO, PASO);
        }

        int nEstructuras = registroEstructuras.size();
        EstructurasRegistro r = new EstructurasRegistro(estado.getLevelSeed(), params, soportados,
                motivos, conjuntos.size(), nEstructuras);
        LOGGER.info("[estructuras] registro conjuntos={} soportados={} (noTipo={} multi={} exclusion={}"
                        + " frecuencia={}) seed={} estadosRegistro={}",
                conjuntos.size(), soportados, mTipo, mMulti, mExclusion, mFrecuencia,
                estado.getLevelSeed(), nEstructuras);
        return r;
    }

    public String describe() {
        return "conjuntos=" + this.nConjuntos + " soportados=" + this.nSoportados
                + " estructuras=" + this.nEstructurasBase;
    }
}