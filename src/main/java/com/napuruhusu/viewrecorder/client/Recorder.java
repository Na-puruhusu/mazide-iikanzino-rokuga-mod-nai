package com.napuruhusu.viewrecorder.client;

import com.napuruhusu.viewrecorder.RecorderConfig;
import com.napuruhusu.viewrecorder.ViewRecorderMod;
import net.minecraft.SharedConstants;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.phys.Vec3;
import net.minecraft.client.resources.sounds.Sound;

import java.nio.file.Path;
import java.nio.file.Paths;

/** 録画全体の制御（開始・停止・フレーム取得・音の記録）。クライアント専用。 */
public final class Recorder {
    private static final Recorder INSTANCE = new Recorder();

    public static Recorder get() {
        return INSTANCE;
    }

    private volatile RecordingSession session;
    private volatile ListenerState listener = new ListenerState(0, 0, 0, 0);
    private int titleTicks;

    private Recorder() {
    }

    public boolean isRecording() {
        return session != null;
    }

    public void toggle() {
        if (session == null) {
            start();
        } else {
            stop();
        }
    }

    // ---------------------------------------------------------------- 開始 / 停止

    private void start() {
        Minecraft mc = Minecraft.getInstance();
        try {
            RecordingSession created = RecordingSession.create(mc, resolveOutputDir(mc));
            session = created;
            titleTicks = 0;
            message(Component.translatable("message.viewrecorder.started",
                    created.width(), created.height(), created.fps(),
                    ModKeyMappings.TOGGLE_RECORD.getTranslatedKeyMessage()));
        } catch (Exception e) {
            ViewRecorderMod.LOGGER.error("[ViewRecorder] could not start recording", e);
            message(Component.translatable("message.viewrecorder.failed", String.valueOf(e.getMessage())));
        }
    }

    private void stop() {
        RecordingSession stopping = session;
        session = null;
        if (stopping == null) {
            return;
        }
        stopping.stopCapture();
        Minecraft.getInstance().updateTitle();
        message(Component.translatable("message.viewrecorder.stopped"));

        Thread thread = new Thread(() -> finish(stopping), "ViewRecorder-Finalizer");
        thread.setDaemon(false);
        thread.start();
    }

    /** バックグラウンドで、保存の完了待ち→MP4書き出し→音声ミックス→後始末を行う。 */
    private void finish(RecordingSession s) {
        try {
            s.awaitFrameWriters();
            s.releaseNativeMemory();

            if (s.frameTimes().isEmpty()) {
                message(Component.translatable("message.viewrecorder.empty"));
                return;
            }

            VideoWriter.write(s, percent -> message(Component.translatable("message.viewrecorder.progress", percent)));
            message(Component.translatable("message.viewrecorder.done", s.videoPath().toAbsolutePath().toString()));

            if (s.recordAudio() && AudioMixer.mix(s)) {
                message(Component.translatable("message.viewrecorder.done_audio", s.audioPath().toAbsolutePath().toString()));
            }
        } catch (Throwable t) {
            ViewRecorderMod.LOGGER.error("[ViewRecorder] failed to finish recording", t);
            message(Component.translatable("message.viewrecorder.failed", String.valueOf(t.getMessage())));
        } finally {
            s.cleanup();
        }
    }

    private static Path resolveOutputDir(Minecraft mc) {
        String configured = RecorderConfig.OUTPUT_DIR.get();
        if (configured == null || configured.isBlank()) {
            return mc.gameDirectory.toPath().resolve("recordings");
        }
        return Paths.get(configured.trim());
    }

    // ---------------------------------------------------------------- 毎tick / 毎フレーム

    public void onClientTick() {
        RecordingSession s = session;
        if (s == null) {
            return;
        }
        // 録画中はウィンドウタイトルに経過時間を表示（動画には映らない）
        if (++titleTicks % 20 == 1) {
            long seconds = s.durationNanos() / 1_000_000_000L;
            Minecraft.getInstance().getWindow().setTitle(String.format("● REC %02d:%02d | Minecraft %s",
                    seconds / 60, seconds % 60, SharedConstants.getCurrentVersion().getName()));
        }
    }

    public void onRenderEnd() {
        RecordingSession s = session;
        if (s == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        Camera camera = mc.gameRenderer.getMainCamera();
        if (camera.isInitialized()) {
            Vec3 pos = camera.getPosition();
            listener = new ListenerState(pos.x, pos.y, pos.z, camera.getYRot());
        }
        s.captureFrame(mc);
    }

    // ---------------------------------------------------------------- 音の記録

    /** 効果音/BGMが再生されたときに呼ばれる（サウンドスレッドから）。 */
    public void onSoundPlayed(SoundInstance instance) {
        RecordingSession s = session;
        if (s == null || !s.recordAudio() || instance == null) {
            return;
        }
        try {
            Sound sound = instance.getSound();
            if (sound == null || sound == SoundManager.EMPTY_SOUND) {
                return;
            }
            Options options = Minecraft.getInstance().options;
            float master = options.getSoundSourceVolume(SoundSource.MASTER);
            float category = instance.getSource() == SoundSource.MASTER ? 1.0F : options.getSoundSourceVolume(instance.getSource());

            RandomSource random = RandomSource.create();
            float volume = Mth.clamp(instance.getVolume() * sound.getVolume().sample(random), 0.0F, 1.0F) * category * master;
            float pitch = Mth.clamp(instance.getPitch() * sound.getPitch().sample(random), 0.5F, 2.0F);
            if (volume <= 0.0F) {
                return;
            }

            boolean positional = !instance.isRelative() && instance.getAttenuation() != SoundInstance.Attenuation.NONE;
            float maxDistance = Math.max(instance.getVolume(), 1.0F) * sound.getAttenuationDistance();
            long time = System.nanoTime() - s.startNanos();

            s.addSound(new SoundRecord(time, sound.getPath(), volume, pitch, positional,
                    instance.getX(), instance.getY(), instance.getZ(), maxDistance, listener));
        } catch (Throwable t) {
            ViewRecorderMod.LOGGER.debug("[ViewRecorder] could not record a sound", t);
        }
    }

    // ---------------------------------------------------------------- メッセージ

    /** チャット欄にメッセージを表示する（どのスレッドからでも可）。 */
    public static void message(Component component) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player != null) {
                mc.player.displayClientMessage(component, false);
            } else {
                ViewRecorderMod.LOGGER.info("[ViewRecorder] {}", component.getString());
            }
        });
    }
}
