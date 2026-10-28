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
        // `place` no recibe el paso ni el indice de la feature. RANGOS (PolisomaVena): `paso` 5 bits
// (0..31) y `featureIdx` 10 bits (0..1023). Pasar 16 bits en ambos hacia que `claveDeOrden`
// devolviera negativo y el 83 % de las colocaciones declinaran por "clave" (medido: 105.251 de
// 127.268). El indice se deriva del ORIGEN para que dos venas no compartan clave. (x_x)
        int pasoVena = 0;
        int featureIdx = (origen.getX() * 31 + origen.getZ()) & 0x3FF;
        PolisomaP0.Mundo mundo = (x, y, z) -> nivel.getBlockState(new BlockPos(x, y, z));

        long t0 = System.nanoTime();
        List<PolisomaBuffer.SeccionResuelta> secciones = PolisomaP0.planificar(
                semilla, origen.getX(), origen.getY(), origen.getZ(), ctx.config(), mundo,
                pasoVena, featureIdx, nivel.getMinBuildHeight(), nivel.getHeight());

        PolisomaSonda.NS_PLAN.addAndGet(System.nanoTime() - t0); // [DELTA] coste del plan
        if (secciones == null || secciones.isEmpty()) {
            return false;
        }
        int escritos = 0;
        // [DELTA] (2026-10-28) TOPE DE VENA = `size`, como vanilla. Sin esto el plan escribia
        // ~54 celdas por vena donde vanilla pone ~9: 12.947 bloques de mena por chunk (6x mas),
        // que SE VE. El tope recorta celdas y tiempo a la vez. (x_x)
        int limite = Math.max(1, ctx.config().size);
        for (PolisomaBuffer.SeccionResuelta sec : secciones) {
            if (escritos >= limite) {
                break;
            }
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
        PolisomaSonda.NS_APLICAR.addAndGet(System.nanoTime() - t0); // [DELTA] plan+aplicar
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