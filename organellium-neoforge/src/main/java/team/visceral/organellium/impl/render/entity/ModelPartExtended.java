// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.render.entity;

import net.minecraft.client.model.geom.ModelPart;

import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface ModelPartExtended {
    List<ModelPart> organellium$getPartsList();
    Optional<ModelPart> organellium$asOptional();
    Map<String, ModelPart> organellium$getDescendantsByName();

    static ModelPartExtended of(ModelPart part) {
        return (ModelPartExtended)(Object)part;
    }
}
