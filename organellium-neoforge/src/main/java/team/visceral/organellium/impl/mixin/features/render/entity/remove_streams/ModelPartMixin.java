// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.mixin.features.render.entity.remove_streams;

import com.google.common.collect.ImmutableList;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import net.minecraft.client.model.geom.ModelPart;
import team.visceral.organellium.impl.render.entity.ModelPartExtended;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

@Mixin(ModelPart.class)
public class ModelPartMixin implements ModelPartExtended {
    @Shadow
    @Final
    private Map<String, ModelPart> children;
    private List<ModelPart> organellium$allParts;

    private Optional<ModelPart> organellium$optional;
    private Map<String, ModelPart> organellium$descendantsByName;

    @Override
    public Optional<ModelPart> organellium$asOptional() {
        if(organellium$optional == null) {
            organellium$optional = Optional.of((ModelPart)(Object)this);
        }
        return organellium$optional;
    }

    public Map<String, ModelPart> organellium$getDescendantsByName() {
        if(organellium$descendantsByName == null) {
            Object2ObjectOpenHashMap<String, ModelPart> map = new Object2ObjectOpenHashMap<>();
            for(ModelPart part : organellium$getPartsList()) {
                for(var entry : ((ModelPartMixin)(Object)part).children.entrySet()) {
                    map.putIfAbsent(entry.getKey(), entry.getValue());
                }
            }
            organellium$descendantsByName = Map.copyOf(map);
        }
        return organellium$descendantsByName;
    }

    @Override
    public List<ModelPart> organellium$getPartsList() {
        if(organellium$allParts == null) {
            ImmutableList.Builder<ModelPart> listBuilder = ImmutableList.builder();
            listBuilder.add((ModelPart)(Object)this);
            for(ModelPart part : this.children.values()) {
                listBuilder.addAll(part.getAllParts().toList());
            }
            organellium$allParts = listBuilder.build();
        }
        return organellium$allParts;
    }

    /**
     * @author embeddedt
     * @reason heavily reduce stream allocations
     */
    @Overwrite
    public Stream<ModelPart> getAllParts() {
        return organellium$getPartsList().stream();
    }
}
