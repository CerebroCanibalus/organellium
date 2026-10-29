// [DELTA] (2026-10-29) - Module: neoforge
//
// MONSTER ROOM: ARREGLO DE LA ANTICORRELACION (ver docs/analysis/monster-room-anticorrelacion.md).
//
// EL BUG. `MonsterRoomFeature.place` exige, en el MISMO bucle:
//   (1) el SUELO solido en TODA la huella (incluida la base de las paredes),
//   (2) entre 1 y 5 ABERTURAS de 2 de alto en el perimetro a nivel de suelo.
// Las aberturas solo pueden venir de una cueva, y una cueva que pone aire en y=0 e y=1 tiene su suelo
// en y=0; si su suelo estuviera mas abajo, rompe (1). Resultado: **roca intacta implica j2=0**, y
// **cueva implica suelo roto**. Las dos condiciones se excluyen por construccion.
//
// MEDIDO (censo de features, 1.089 chunks): 17.150 llamadas, **0 exitos**, `io=143` lecturas de media
// (el escaneo completo son 294-486) => ~1/3 pasa suelo+techo y muere con j2=0. 0 de 15.246 intentos.
//
// EL ARREGLO. La intencion original es una sala de roca con una cueva de entrada. La validacion
// correcta es: **suelo solido SALVO bajo la abertura**, techo solido, y 1-5 aberturas. Un cambio de
// una condicion.
//
// LA OPTIMIZACION (gratis). Vanilla lee el volumen entero (294-486 `getBlockState`) pero solo usa
// dos planos y el perimetro a y=0: el interior (y=1..3) lo lee para NADA. Aqui se leen
// 2*(2j+3)^2 + 2*perimetro = 154 (7x7) .. 226 (9x9). La mitad, sin tocar el resultado.
//
// LO QUE NO CAMBIA: spawner, cofres (`simple_dungeon`), `mossy_cobblestone` al 3/4, el mob aleatorio
// de `{SKELETON, ZOMBIE, ZOMBIE, SPIDER}` y **el orden de consumo del RNG**. La fase de construccion
// es copia literal de vanilla.
//
// DIVERGENCIA DECLARADA: apareceran salas donde vanilla no las pondria. Es el punto del arreglo.
//
// Bandera: -Dorganellium.features.monsterroom.anticorrelacion=true (default OFF).
package team.visceral.organellium.worldgen.mixin.server;

import java.util.function.Predicate;
import net.minecraft.Util;
import team.visceral.organellium.worldgen.MonsterRoomSonda;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.SpawnerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.MonsterRoomFeature;
import net.minecraft.world.level.levelgen.feature.configurations.NoneFeatureConfiguration;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.RandomizableContainer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(MonsterRoomFeature.class)
public abstract class MonsterRoomAnticorrelacionMixin {

    @Unique
    private static final Logger organellium$LOG = LoggerFactory.getLogger("Organellium/MonsterRoom");

    /** Se lee UNA vez; con la bandera apagada el JIT pliega y el coste es cero. (o_-) */
    @Unique
    private static final boolean organellium$ON =
            Boolean.getBoolean("organellium.features.monsterroom.anticorrelacion");

    /** `cave_air`, igual que vanilla. (o_-) */
    @Unique
    private static final BlockState organellium$AIR = Blocks.CAVE_AIR.defaultBlockState();

    // La sonda vive en MonsterRoomSonda: un static no privado DENTRO de un mixin es
    // InvalidMixinException al boot (landmine 18). (x_x)

    @Unique
    private static final EntityType<?>[] organellium$MOBS = new EntityType[]{
            EntityType.SKELETON, EntityType.ZOMBIE, EntityType.ZOMBIE, EntityType.SPIDER};

    @Inject(method = "place", at = @At("HEAD"), cancellable = true)
    private void organellium$placeArreglado(FeaturePlaceContext<NoneFeatureConfiguration> ctx,
                                            CallbackInfoReturnable<Boolean> cir) {
        if (!organellium$ON) {
            return; // camino vanilla exacto
        }
        WorldGenLevel nivel = ctx.level();
        RandomSource azar = ctx.random();
        BlockPos origen = ctx.origin();
        MonsterRoomSonda.LLAMADAS.incrementAndGet();

        // MISMO orden de consumo que vanilla: dos `nextInt(2)` y despues todo lo de la construccion.
        int j = azar.nextInt(2) + 2;
        int k1 = azar.nextInt(2) + 2;
        int k = -j - 1;
        int l = j + 1;
        int l1 = -k1 - 1;
        int i2 = k1 + 1;

        // ---- PASO A: las ABERTURAS primero (perimetro, aire en y=0 e y=1) ----
        int ancho = l - k + 1;
        int fondo = i2 - l1 + 1;
        boolean[] abertura = new boolean[ancho * fondo];
        int j2 = 0;
        for (int k2 = k; k2 <= l; k2++) {
            for (int i3 = l1; i3 <= i2; i3++) {
                if (k2 != k && k2 != l && i3 != l1 && i3 != i2) {
                    continue; // solo el perimetro
                }
                BlockPos p = origen.offset(k2, 0, i3);
                if (nivel.isEmptyBlock(p)) {
                    MonsterRoomSonda.CELDAS_CUEVA.incrementAndGet();
                    MonsterRoomSonda.CON_CUEVA.incrementAndGet();
                    if (nivel.isEmptyBlock(p.above())) {
                        abertura[(k2 - k) * fondo + (i3 - l1)] = true;
                        j2++;
                    }
                }
            }
        }
        if (j2 < 1 || j2 > 5) {
            MonsterRoomSonda.SIN_ABERTURA.incrementAndGet();
            cir.setReturnValue(Boolean.FALSE); // sin aberturas: no hay sala, igual que vanilla
            return;
        }

        // ---- PASO B: suelo y techo, con el suelo perdonando la abertura ----
        for (int k2 = k; k2 <= l; k2++) {
            for (int i3 = l1; i3 <= i2; i3++) {
                boolean abre = abertura[(k2 - k) * fondo + (i3 - l1)];
                if (!abre && !nivel.getBlockState(origen.offset(k2, -1, i3)).isSolid()) {
                    MonsterRoomSonda.SIN_SUELO.incrementAndGet();
                    cir.setReturnValue(Boolean.FALSE); // suelo roto donde NO entra la cueva
                    return;
                }
                if (!nivel.getBlockState(origen.offset(k2, 4, i3)).isSolid()) {
                    MonsterRoomSonda.SIN_TECHO.incrementAndGet();
                    cir.setReturnValue(Boolean.FALSE); // techo roto
                    return;
                }
            }
        }

        MonsterRoomSonda.EXITOS.incrementAndGet();
        cir.setReturnValue(Boolean.valueOf(organellium$construir(nivel, azar, origen, j, k1, k, l, l1, i2)));
    }

    /**
     * Fase de construccion: COPIA LITERAL de vanilla (`MonsterRoomFeature:72-127`), para que el
     * resultado sea identico cuando la sala si procede. Sin cambios de comportamiento. (^o^)
     */
    @Unique
    private boolean organellium$construir(WorldGenLevel nivel, RandomSource azar, BlockPos origen,
                                          int j, int k1, int k, int l, int l1, int i2) {
        Predicate<BlockState> reemplazable = s -> !s.is(BlockTags.FEATURES_CANNOT_REPLACE);
        for (int k3 = k; k3 <= l; k3++) {
            for (int i4 = 3; i4 >= -1; i4--) {
                for (int k4 = l1; k4 <= i2; k4++) {
                    BlockPos p = origen.offset(k3, i4, k4);
                    BlockState estado = nivel.getBlockState(p);
                    if (k3 == k || i4 == -1 || k4 == l1 || k3 == l || i4 == 4 || k4 == i2) {
                        if (p.getY() >= nivel.getMinBuildHeight()
                                && !nivel.getBlockState(p.below()).isSolid()) {
                            nivel.setBlock(p, organellium$AIR, 2);
                        } else if (estado.isSolid() && !estado.is(Blocks.CHEST)) {
                            if (i4 == -1 && azar.nextInt(4) != 0) {
                                organellium$poner(nivel, p, Blocks.MOSSY_COBBLESTONE.defaultBlockState(),
                                        reemplazable);
                            } else {
                                organellium$poner(nivel, p, Blocks.COBBLESTONE.defaultBlockState(),
                                        reemplazable);
                            }
                        }
                    } else if (!estado.is(Blocks.CHEST) && !estado.is(Blocks.SPAWNER)) {
                        organellium$poner(nivel, p, organellium$AIR, reemplazable);
                    }
                }
            }
        }

        for (int l3 = 0; l3 < 2; l3++) {
            for (int j4 = 0; j4 < 3; j4++) {
                int l4 = origen.getX() + azar.nextInt(j * 2 + 1) - j;
                int i5 = origen.getY();
                int j5 = origen.getZ() + azar.nextInt(k1 * 2 + 1) - k1;
                BlockPos p = new BlockPos(l4, i5, j5);
                if (nivel.isEmptyBlock(p)) {
                    int vecinosSolidos = 0;
                    for (Direction d : Direction.Plane.HORIZONTAL) {
                        if (nivel.getBlockState(p.relative(d)).isSolid()) {
                            vecinosSolidos++;
                        }
                    }
                    if (vecinosSolidos == 1) {
                        organellium$poner(nivel, p,
                                StructurePiece.reorient(nivel, p, Blocks.CHEST.defaultBlockState()),
                                reemplazable);
                        RandomizableContainer.setBlockEntityLootTable(nivel, azar, p,
                                BuiltInLootTables.SIMPLE_DUNGEON);
                        break;
                    }
                }
            }
        }

        organellium$poner(nivel, origen, Blocks.SPAWNER.defaultBlockState(), reemplazable);
        if (nivel.getBlockEntity(origen) instanceof SpawnerBlockEntity spawner) {
            spawner.setEntityId(Util.getRandom(organellium$MOBS, azar), azar);
        } else {
            organellium$LOG.error("Failed to fetch mob spawner entity at ({}, {}, {})",
                    origen.getX(), origen.getY(), origen.getZ());
        }
        return true;
    }

    /** `Feature.safeSetBlock`, que es `protected` y no se puede llamar desde aqui. (mu_mu) */
    @Unique
    private static void organellium$poner(WorldGenLevel nivel, BlockPos p, BlockState estado,
                                          Predicate<BlockState> reemplazable) {
        if (reemplazable.test(nivel.getBlockState(p))) {
            nivel.setBlock(p, estado, 2);
        }
    }
}
