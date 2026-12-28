// [DELTA] LIGERO (2026-12-19) - Module: neoforge
//
// LA MEMO DE `FallbackResourceManager.getResource`: guarda QUE pack respondio cada
// `ResourceLocation` (o -1 si ninguno). En el acierto se pide el `IoSupplier` al pack ganador y
// se arma el `Resource` con los MISMOS metodos de vanilla (`createResource` y
// `createStackMetadataFinder`), asi el resultado es identico (misma pila de metadata, mismo
// objeto fuente); en el -1 se devuelve vacio sin recorrer packs. La pila de packs es fija durante
// la vida del manager => la memo no queda obsoleta; muere con la recarga. Concurrente porque los
// loaders reparten el trabajo en varios hilos. (o_-)
package team.visceral.organellium.render.mixin.ligero;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.FallbackResourceManager;
import net.minecraft.server.packs.resources.IoSupplier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceMetadata;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.render.ligero.Ligero;

import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Mixin(FallbackResourceManager.class)
public abstract class FallbackResourceManagerLigeroMixin {

    @Shadow @Final private PackType type;
    @Shadow @Final public List<?> fallbacks;

    @Unique
    private volatile Map<ResourceLocation, Integer> ligero$memo;

    @Invoker("createStackMetadataFinder")
    protected abstract IoSupplier<ResourceMetadata> ligero$metadata(ResourceLocation loc, int indice);

    @Invoker("createResource")
    private static Resource ligero$crear(PackResources pack, ResourceLocation loc,
                                         IoSupplier<InputStream> sup, IoSupplier<ResourceMetadata> meta) {
        throw new AssertionError();
    }

    @Unique
    private Map<ResourceLocation, Integer> ligero$memo() {
        Map<ResourceLocation, Integer> m = this.ligero$memo;
        if (m != null) {
            return m;
        }
        synchronized (this) {
            if (this.ligero$memo == null) {
                this.ligero$memo = new ConcurrentHashMap<>();
            }
            return this.ligero$memo;
        }
    }

    @Inject(method = "getResource", at = @At("HEAD"), cancellable = true)
    private void ligero$buscarEnMemo(ResourceLocation loc, CallbackInfoReturnable<Optional<Resource>> cir) {
        if (!Ligero.activo()) {
            return;
        }
        Ligero.consulta();
        Map<ResourceLocation, Integer> m = ligero$memo();
        Integer idx = m.get(loc);
        if (idx == null) {
            return;
        }
        if (idx.intValue() < 0) {
            Ligero.acierto();
            cir.setReturnValue(Optional.empty());
            return;
        }
        List<?> pila = this.fallbacks;
        if (idx >= pila.size()) {
            m.remove(loc);
            return;
        }
        FallbackResourceManagerPackEntryLigeroAccessor entrada =
                (FallbackResourceManagerPackEntryLigeroAccessor) pila.get(idx.intValue());
        PackResources pack = entrada.ligero$recursos();
        if (pack == null) {
            m.remove(loc);
            return;
        }
        IoSupplier<InputStream> sup = pack.getResource(this.type, loc);
        if (sup == null) {
            m.remove(loc);
            return;
        }
        Resource recurso = ligero$crear(pack, loc, sup, ligero$metadata(loc, idx.intValue()));
        Ligero.acierto();
        cir.setReturnValue(Optional.of(recurso));
    }

    @Inject(method = "getResource", at = @At("RETURN"))
    private void ligero$guardarEnMemo(ResourceLocation loc, CallbackInfoReturnable<Optional<Resource>> cir) {
        if (!Ligero.activo()) {
            return;
        }
        Optional<Resource> opt = cir.getReturnValue();
        Map<ResourceLocation, Integer> m = ligero$memo();
        if (opt == null || opt.isEmpty()) {
            m.put(loc, Integer.valueOf(-1));
            Ligero.fallo();
            return;
        }
        PackResources origen = opt.get().source();
        List<?> pila = this.fallbacks;
        for (int i = pila.size() - 1; i >= 0; i--) {
            FallbackResourceManagerPackEntryLigeroAccessor entrada =
                    (FallbackResourceManagerPackEntryLigeroAccessor) pila.get(i);
            if (entrada.ligero$recursos() == origen) {
                m.put(loc, Integer.valueOf(i));
                return;
            }
        }
    }
}
