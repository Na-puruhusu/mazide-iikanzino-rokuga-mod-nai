package com.napuruhusu.viewrecorder.client;

import com.napuruhusu.viewrecorder.RecorderConfig;
import com.napuruhusu.viewrecorder.ViewRecorderMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderGuiEvent;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.client.event.sound.PlaySoundSourceEvent;
import net.minecraftforge.client.event.sound.PlayStreamingSourceEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/** FORGEバスのクライアントイベント。 */
@Mod.EventBusSubscriber(modid = ViewRecorderMod.MOD_ID, value = Dist.CLIENT)
public final class ClientForgeEvents {

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        while (ModKeyMappings.TOGGLE_RECORD.consumeClick()) {
            Recorder.get().toggle();
        }
        while (ModKeyMappings.OPEN_SETTINGS.consumeClick()) {
            Minecraft mc = Minecraft.getInstance();
            if (mc.screen == null) {
                mc.setScreen(new SettingsScreen(null));
            }
        }
        Recorder.get().onClientTick();
    }

    /** 1フレームの描画が終わった直後にフレームを取得する。 */
    @SubscribeEvent
    public static void onRenderTick(TickEvent.RenderTickEvent event) {
        if (event.phase == TickEvent.Phase.END) {
            Recorder.get().onRenderEnd();
        }
    }

    /** メニューや持ち物画面を開いている間もキーで操作できるようにする。 */
    @SubscribeEvent
    public static void onScreenKeyPressed(ScreenEvent.KeyPressed.Pre event) {
        if (event.getScreen().getFocused() instanceof EditBox) {
            return; // 文字入力中は反応させない
        }
        if (ModKeyMappings.TOGGLE_RECORD.matches(event.getKeyCode(), event.getScanCode())) {
            Recorder.get().toggle();
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onRenderGui(RenderGuiEvent.Post event) {
        if (!RecorderConfig.SHOW_HUD_INDICATOR.get() || !Recorder.get().isRecording()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        GuiGraphics graphics = event.getGuiGraphics();
        graphics.drawString(mc.font, "● REC", 6, 6, 0xFFFF3030);
    }

    /** 効果音の再生（サウンドスレッドから呼ばれる）。 */
    @SubscribeEvent
    public static void onSoundSource(PlaySoundSourceEvent event) {
        Recorder.get().onSoundPlayed(event.getSound());
    }

    /** BGMなどストリーミング再生の音。 */
    @SubscribeEvent
    public static void onStreamingSource(PlayStreamingSourceEvent event) {
        Recorder.get().onSoundPlayed(event.getSound());
    }

    private ClientForgeEvents() {
    }
}
