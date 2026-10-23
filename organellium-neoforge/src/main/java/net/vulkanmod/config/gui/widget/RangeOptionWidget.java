// [DELTA] Organellium (2026-10-22): el deslizador es un MEDIDOR (cavidad + sangre + pulgar de hueso),
// no una barra blanca. (^_^)
package net.vulkanmod.config.gui.widget;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.vulkanmod.config.gui.render.GuiRenderer;
import net.vulkanmod.config.option.RangeOption;
import net.vulkanmod.vulkan.util.ColorUtil;
import org.lwjgl.glfw.GLFW;
import team.visceral.organellium.render.gui.DefaultColors;

public class RangeOptionWidget extends OptionWidget<RangeOption> {
    private boolean focused;

    public RangeOptionWidget(RangeOption option, Component name) {
        super(option, name);
        this.setValue(option.getScaledValue());
    }

    @Override
    protected void renderControls(double mouseX, double mouseY) {
        float scaledValue = this.option.getScaledNewValue();
        int valueX = this.controlX + (int) (scaledValue * (this.controlWidth));

        if (this.controlHovered && this.active) {
            int halfWidth = 2;
            int halfHeight = 4;

            int y0 = (int) (this.y + this.height * 0.5f - 1.0f);
            int y1 = (int) (y0 + 2.0f);
            // [DELTA] Organellium (2026-10-22): la pista vacia es cavidad; lo recorrido es sangre. (^-^)
            GuiRenderer.fill(this.controlX, y0, this.controlX + this.controlWidth, y1, DefaultColors.TRACK_EMPTY);
            GuiRenderer.fill(this.controlX, y0, valueX - halfWidth, y1, DefaultColors.ELEMENT_ACTIVATED);

            GuiRenderer.fill(valueX - halfWidth, y0 - halfHeight, valueX + halfWidth, y1 + halfHeight, DefaultColors.BONE);
            GuiRenderer.renderBorder(valueX - halfWidth, y0 - halfHeight, valueX + halfWidth, y1 + halfHeight, 1, DefaultColors.BORDER);

        } else {
            int y0 = (int) (this.y + this.height - 5.0f);
            int y1 = (int) (y0 + 1.5f);
            GuiRenderer.fill(this.controlX, y0, this.controlX + this.controlWidth, y1, DefaultColors.TRACK_EMPTY);

            int filled = this.active ? DefaultColors.ELEMENT_ACTIVATED
                    : ColorUtil.ARGB.multiplyAlpha(DefaultColors.ELEMENT_ACTIVATED, 0.35f);
            GuiRenderer.fill(this.controlX, y0, valueX, y1, filled);
        }

        int color = this.active ? DefaultColors.BONE : DefaultColors.TEXT_DIM;
        Font font = Minecraft.getInstance().font;
        var text = this.getDisplayedValue();
        int width = font.width(text);
        int x = this.controlX + this.controlWidth / 2 - width / 2;
        int y = this.y + (this.height - 9) / 2;
        GuiRenderer.drawString(font, text.getVisualOrderText(), x, y, color);
    }

    @Override
    public void onClick(double mouseX, double mouseY) {
        this.setValueFromMouse(mouseX);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        boolean isLeft = keyCode == GLFW.GLFW_KEY_LEFT;
        boolean isRight = keyCode == GLFW.GLFW_KEY_RIGHT;

        if (isLeft || isRight) {
            float direction = isLeft ? -1.0f : 1.0f;
            double currentValue = this.option.getScaledValue();
            this.setValue(currentValue + (double) (direction / (float) (this.width - 8)));
        }

        return false;
    }

    @Override
    public void setFocused(boolean bl) {
        this.focused = bl;
    }

    @Override
    public boolean isFocused() {
        return this.focused;
    }

    private void setValueFromMouse(double mouseX) {
        this.setValue((mouseX - (double) (this.controlX + 4)) / (double) ((this.controlWidth) - 8));
    }

    private void setValue(double value) {
        double currentValue = this.option.getScaledValue();
        value = Mth.clamp(value, 0.0, 1.0);
        if (currentValue != value) {
            this.applyNewValue((float) value);
        }
        this.updateDisplayedValue();
    }

    @Override
    protected void onDrag(double mouseX, double mouseY, double deltaX, double deltaY) {
        this.setValueFromMouse(mouseX);
    }

    private void applyNewValue(float value) {
        option.setNewValueFromScaledFloat(value);
    }

    @Override
    public void playDownSound(SoundManager soundManager) {
    }

    @Override
    public void onRelease(double mouseX, double mouseY) {
        if (this.controlHovered) {
            super.playDownSound(Minecraft.getInstance().getSoundManager());
        }
    }
}
