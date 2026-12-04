package com.napuruhusu.viewrecorder.client;

import com.napuruhusu.viewrecorder.RecorderConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * ゲーム内の録画設定画面（出力解像度）。変更はすぐに設定ファイルへ保存され、次の録画から反映される。
 */
public final class SettingsScreen extends Screen {
    /** 0 = ゲーム画面と同じ解像度。 */
    private static final List<Integer> PRESETS = List.of(0, 2160, 1440, 1080, 720, 480);

    private final Screen parent;
    private int selectedHeight;

    public SettingsScreen(Screen parent) {
        super(Component.translatable("screen.viewrecorder.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        selectedHeight = RecorderConfig.OUTPUT_HEIGHT.get();

        List<Integer> values = new ArrayList<>(PRESETS);
        if (!values.contains(selectedHeight)) {
            values.add(selectedHeight); // 設定ファイルで指定した独自の値も選べるようにする
        }
        values.sort((a, b) -> a == 0 ? -1 : (b == 0 ? 1 : Integer.compare(b, a)));

        int centerX = this.width / 2;
        int centerY = this.height / 2;

        addRenderableWidget(CycleButton.<String>builder(SettingsScreen::chromaLabel)
                .withValues(List.of("444", "420"))
                .withInitialValue(RecorderConfig.CHROMA.get())
                .create(centerX - 110, centerY - 28, 220, 20,
                        Component.translatable("screen.viewrecorder.chroma"),
                        (button, value) -> {
                            RecorderConfig.CHROMA.set(value);
                            RecorderConfig.CHROMA.save();
                        }));

        addRenderableWidget(CycleButton.<Integer>builder(SettingsScreen::heightLabel)
                .withValues(values)
                .withInitialValue(selectedHeight)
                .create(centerX - 110, centerY - 52, 220, 20,
                        Component.translatable("screen.viewrecorder.output_height"),
                        (button, value) -> {
                            selectedHeight = value;
                            RecorderConfig.OUTPUT_HEIGHT.set(value);
                            RecorderConfig.OUTPUT_HEIGHT.save();
                        }));

        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, button -> onClose())
                .bounds(centerX - 100, centerY + 72, 200, 20)
                .build());
    }

    private static Component chromaLabel(String value) {
        return Component.translatable("444".equals(value)
                ? "screen.viewrecorder.chroma_444" : "screen.viewrecorder.chroma_420");
    }

    private static Component heightLabel(int height) {
        return height == 0
                ? Component.translatable("screen.viewrecorder.height_native")
                : Component.translatable("screen.viewrecorder.height_value", height);
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        renderBackground(graphics);
        graphics.drawCenteredString(this.font, this.title, this.width / 2, this.height / 2 - 76, 0xFFFFFF);
        super.render(graphics, mouseX, mouseY, partialTick);

        int centerX = this.width / 2;
        int centerY = this.height / 2;

        // 今のウィンドウサイズから、実際に出力されるサイズを計算して見せる
        Minecraft mc = Minecraft.getInstance();
        int sourceWidth = mc.getWindow().getWidth();
        int sourceHeight = mc.getWindow().getHeight();
        double scale = (selectedHeight > 0 && selectedHeight < sourceHeight) ? (double) selectedHeight / sourceHeight : 1.0;
        int outputWidth = Math.max(16, ((int) Math.round(sourceWidth * scale)) & ~1);
        int outputHeight = Math.max(16, ((int) Math.round(sourceHeight * scale)) & ~1);
        graphics.drawCenteredString(this.font,
                Component.translatable("screen.viewrecorder.preview", sourceWidth, sourceHeight, outputWidth, outputHeight),
                centerX, centerY + 0, 0xA0A0A0);

        graphics.drawCenteredString(this.font, Component.translatable("screen.viewrecorder.note"),
                centerX, centerY + 14, 0x808080);
        graphics.drawCenteredString(this.font, Component.translatable("screen.viewrecorder.chroma_note"),
                centerX, centerY + 28, 0x808080);
        if (Recorder.get().isRecording()) {
            graphics.drawCenteredString(this.font, Component.translatable("screen.viewrecorder.recording_note"),
                    centerX, centerY + 46, 0xFFAA00);
        }
    }

    @Override
    public void onClose() {
        this.minecraft.setScreen(parent);
    }
}
