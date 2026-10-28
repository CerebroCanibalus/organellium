// [DELTA] (2026-10-28) POLISOMA - CONSUMIDOR: el eslabon que faltaba.
//
// Hasta hoy `PolisomaP0.planificar(...)` estaba validado por tests pero **nadie lo llamaba**: la
// bandera `organellium.polisoma` no tenia consumidor en juego (medirla habria sido medir humo).
// Este mixin la conecta a `OreFeature.place`.
//
// CONTRATO (ADR-0023 s1-bis): el plan devuelve secciones ya RESUELTAS con `ofrecerUltimo`
// (atomic_max = "el ultimo gana"). Aqui se escriben SOLO las celdas tocadas, en el orden que dicta
// la resolucion; no se instala la seccion entera porque una vena no la cubre (la siembra con el
// estado previo existe en `PolisomaBuffer.sembrar` para cuando haya buffer por chunk, ADR-0023
// s2-bis).
//
// DECLINAR NO ES UN ERROR: si la bandera esta apagada, si la config no es elegible, si el mundo no
// expone el nivel o si el plan devuelve null, NO se cancela y vanilla hace su trabajo exacto.
//
// OJO (riesgo declarado): Polisoma usa CBRNG, asi que con la bandera ON **el mundo cambia** respecto
// a vanilla (mismo criterio que el resto: determinismo y fronteras, no igualdad con Mojang). (x_x)
package team.visceral.organellium.polisoma.mixin;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import net.minecraft.world.level.levelgen.feature.configurations.OreConfiguration;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.polisoma.PolisomaBuffer;
import team.visceral.organellium.polisoma.PolisomaFlags;
import team.visceral.organellium.polisoma.PolisomaP0;
import team.visceral.organellium.polisoma.PolisomaSonda;

@Mixin(OreFeature.class)
public abstract class MixinPolisomaOre {

    @Inject(method = "place", at = @At("HEAD"), cancellable = true)
    private void polisoma$place(FeaturePlaceContext<OreConfiguration> ctx,
                                CallbackInfoReturnable<Boolean> cir) {
        if (!PolisomaFlags.plan()) {
            return; // cero efectos (kill switch)
        }
        try {
            if (this.polisoma$intentar(ctx)) {
                cir.setReturnValue(Boolean.TRUE);
            }
        } catch (Throwable t) {
            // declinar es gratis: vanilla hace su trabajo. (o_-)
            if (PolisomaFlags.sonda()) {
                PolisomaSonda.declinada();
            }
        }
    }

    /** true si Polisoma coloco la mena y hay que cancelar vanilla. (o_O) */
    private boolean polisoma$intentar(FeaturePlaceContext<OreConfiguration> ctx) {
        WorldGenLevel nivel = ctx.level();
        BlockPos origen = ctx.origin();
        long semilla = this.polisoma$semilla(nivel);
        if (semilla == 0L) {
            return false; // sin semilla no hay plan determinista
        }
        // `place` no recibe el paso ni el indice de la feature: se deriva del ORIGEN para que dos
        // venas distintas no compartan clave de orden (y siga siendo funcion pura de la posicion).
        int derivado = (origen.getX() * 31 + origen.getZ()) & 0xFFFF;
        PolisomaP0.Mundo mundo = (x, y, z) -> nivel.getBlockState(new BlockPos(x, y, z));

        List<PolisomaBuffer.SeccionResuelta> secciones = PolisomaP0.planificar(
                semilla, origen.getX(), origen.getY(), origen.getZ(), ctx.config(), mundo,
                derivado, derivado, nivel.getMinBuildHeight(), nivel.getHeight());

        if (secciones == null || secciones.isEmpty()) {
            return false;
        }
        int escritos = 0;
        for (PolisomaBuffer.SeccionResuelta sec : secciones) {
            int[] paleta = sec.paleta();
            short[] indices = sec.indices();
            int baseX = sec.seccionX() << 4;
            int baseY = sec.seccionY() << 4;
            int baseZ = sec.seccionZ() << 4;
            for (int celda = 0; celda < indices.length; celda++) {
                short idx = indices[celda];
                if (idx < 0) {
                    continue;
                }
                int x = baseX + (celda & 15);
                int z = baseZ + ((celda >> 4) & 15);
                int y = baseY + ((celda >> 8) & 15);
                BlockState estado = Block.stateById(paleta[idx]);
                nivel.setBlock(new BlockPos(x, y, z), estado, 2);
                escritos++;
            }
        }
        if (escritos == 0) {
            return false; // el plan existio pero no escribio nada: que decida vanilla
        }
        if (PolisomaFlags.sonda()) {
            PolisomaSonda.CELDAS.addAndGet(escritos); // contador existente: celdas escritas por el plan
        }
        return true;
    }

    /** La semilla del mundo, o 0 si no se puede leer (entonces se declina). (mu_mu) */
    private long polisoma$semilla(WorldGenLevel nivel) {
        if (nivel instanceof WorldGenRegion region) {
            ServerLevel server = region.getLevel();
            return server == null ? 0L : server.getSeed();
        }
        return 0L;
    }
}