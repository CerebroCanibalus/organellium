// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.render.chunk;

import team.visceral.organellium.api.util.ColorABGR;
import team.visceral.organellium.api.util.ColorMixer;
import team.visceral.organellium.impl.render.ShaderModBridge;

public interface ChunkColorWriter {
    int writeColor(int colorWithAlpha, float aoValue);

    ChunkColorWriter LEGACY = ColorABGR::withAlpha;
    ChunkColorWriter EMBEDDIUM = (color, ao) -> ColorMixer.mulSingleWithoutAlpha(color, (int)(ao * 255));

    static ChunkColorWriter get() {
        return ShaderModBridge.emulateLegacyColorBrightnessFormat() ? LEGACY : EMBEDDIUM;
    }
}
