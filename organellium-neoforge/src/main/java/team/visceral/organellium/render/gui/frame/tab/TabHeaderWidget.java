// [DELTA] Organellium (2026-10-22) - Module: neoforge | cabecera de especimen: marca en fuente propia
// (pixel art CC0) + una linea de pulso que late. El texto lo dibuja esta clase, no FlatButtonWidget,
// porque necesita coordenadas propias para que la rejilla de 16 px entre en la fila. (o_o)
package team.visceral.organellium.render.gui.frame.tab;

import com.mojang.blaze3d.platform.NativeImage;
import team.visceral.organellium.Organellium;
import team.visceral.organellium.render.gui.DefaultColors;
import team.visceral.organellium.render.gui.OrganelliumFonts;
import team.visceral.organellium.render.gui.widgets.FlatButtonWidget;
import team.visceral.organellium.api.math.Dim2i;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.repository.Pack;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.resources.IoSupplier;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.resource.ResourcePackLoader;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

public class TabHeaderWidget extends FlatButtonWidget {
    private static final ResourceLocation FALLBACK_LOCATION = ResourceLocation.withDefaultNamespace("textures/misc/unknown_pack.png");

    /** La fila de la cabecera es mas alta que una pestana: 26 px = 22 de contenido + 4 del pulso. (u_u) */
    public static final int HEADER_HEIGHT = 26;

    /** El logo se dibuja a 14 px (el arte es de 32): vecino mas cercano, nunca interpolado. (^-^) */
    private static final int LOGO_SIZE = 14;
    private static final int LOGO_X = 5;
    private static final int TEXT_X = LOGO_X + LOGO_SIZE + 4;

    private static final Set<String> erroredLogos = new HashSet<>();
    private final ResourceLocation logoTexture;
    private final Component brand;

    public static MutableComponent getLabel(String modId) {
        MutableComponent base = switch (modId) {
            // TODO handle long mod names better, this is the only one we know of right now
            case "sspb" -> Component.literal("SSPB");
            default -> Tab.idComponent(modId);
        };
        // [DELTA] Organellium (2026-10-22): la marca va en nuestra fuente, no en la de vanilla. (^_^)
        return base.withStyle(style -> style.withFont(OrganelliumFonts.BRAND).withUnderlined(false));
    }

    public TabHeaderWidget(Dim2i dim, String modId) {
        // El texto NO se le pasa a FlatButtonWidget: lo dibuja render() para controlar su Y. (._.)
        super(dim, Component.empty(), () -> {});
        this.brand = getLabel(modId);
        Optional<String> logoFile = erroredLogos.contains(modId) ? Optional.empty() : ModList.get().getModContainerById(modId).flatMap(c -> c.getModInfo().getLogoFile());
        ResourceLocation texture = null;
        if (logoFile.isPresent()) {
            final Pack.ResourcesSupplier supplier = ResourcePackLoader.getPackFor(modId).orElse(ResourcePackLoader.getPackFor("neoforge").orElseThrow(() -> new RuntimeException("Can't find neoforge, WHAT!")));
            try (PackResources pack = supplier.openPrimary(new PackLocationInfo("mod:" + modId, Component.empty(), PackSource.BUILT_IN, Optional.empty()))) {
                IoSupplier<InputStream> logoResource = pack.getRootResource(logoFile.get());
                if (logoResource != null) {
                    NativeImage logo = NativeImage.read(logoResource.get());
                    if (logo.getWidth() != logo.getHeight()) {
                        logo.close();
                        throw new IOException("Logo " + logoFile.get() + " for " + modId + " is not square");
                    }
                    texture = ResourceLocation.fromNamespaceAndPath(Organellium.MODID, "logo/" + modId);
                    Minecraft.getInstance().getTextureManager().register(texture, new DynamicTexture(logo));
                }
            } catch (IOException e) {
                erroredLogos.add(modId);
                Organellium.logger().error("Exception reading logo for " + modId, e);
            }
        }
        this.logoTexture = texture;
    }

    @Override
    protected int getLeftAlignedTextOffset() {
        return TEXT_X;
    }

    @Override
    protected boolean isHovered(int mouseX, int mouseY) {
        return false;
    }

    @Override
    public void render(GuiGraphics drawContext, int mouseX, int mouseY, float delta) {
        // Fondo del boton (el de FlatButtonWidget); el texto va vacio, asi que no dibuja nada. (o.o)
        super.render(drawContext, mouseX, mouseY, delta);

        ResourceLocation icon = Objects.requireNonNullElse(this.logoTexture, FALLBACK_LOCATION);
        int imgY = this.dim.y() + 2;
        drawContext.blit(icon, this.dim.x() + LOGO_X, imgY, 0.0f, 0.0f, LOGO_SIZE, LOGO_SIZE, LOGO_SIZE, LOGO_SIZE);

        this.drawString(drawContext, this.brand, this.dim.x() + TEXT_X, this.dim.y() + 2, DefaultColors.BONE);

        this.renderPulse(drawContext);
    }

    /**
     * La linea del pulso: un latido que recorre la cabecera. Es lo que convierte cuatro palabras en
     * una etiqueta de especimen. Solo pinta ~8 pixels por frame. (^-^)
     */
    private void renderPulse(GuiGraphics drawContext) {
        int x0 = this.dim.x() + LOGO_X;
        int x1 = this.dim.getLimitX() - 5;
        int baseY = this.dim.getLimitY() - 3;
        if (x1 <= x0) {
            return;
        }

        // La vena en reposo: una linea tenue de sangre seca. (..)
        drawContext.fill(x0, baseY, x1, baseY + 1, 0x5A3A1416);

        int span = x1 - x0;
        double phase = (Util.getMillis() % 2000L) / 2000.0;
        int beatX = x0 + (int) (phase * span);

        // El QRS: pico de 3 px arriba, dos hombros de 1, y una bajada de 1 antes del pico. (u_u)
        int[] offsets = {-3, -2, -1, 0, 1, 2};
        int[] amps = {1, -1, 1, 3, 1, -1};
        for (int i = 0; i < offsets.length; i++) {
            int px = beatX + offsets[i];
            if (px < x0 || px >= x1) {
                continue;
            }
            int amp = amps[i];
            drawContext.fill(px, baseY - amp, px + 1, baseY - amp + 1, DefaultColors.ELEMENT_ACTIVATED);
        }
    }
}
