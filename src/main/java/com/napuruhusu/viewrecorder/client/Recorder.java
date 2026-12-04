package com.napuruhusu.viewrecorder.client;

import com.napuruhusu.viewrecorder.RecorderConfig;
import com.napuruhusu.viewrecorder.ViewRecorderMod;
import com.napuruhusu.viewrecorder.ffmpeg.FfmpegManager;
import com.napuruhusu.viewrecorder.ffmpeg.VideoEncoder;
import net.minecraft.SharedConstants;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.resources.sounds.Sound;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.atomic.AtomicBoolean;

/** 録画全体の制御（準備・開始・停止・フレーム取得・音の記録）。クライアント専用。 */
public final class Recorder {
    private static final Recorder INSTANCE = new Recorder();

    public static Recorder get() {
        return INSTANCE;
    }

    private volatile RecordingSession session;
    private volatile ListenerState listener = new ListenerState(0, 0, 0, 0);
    private volatile FfmpegManager.Prepared prepared;
    /** prepared を作ったときの設定（encoder/chroma）。変わっていたら作り直す。 */
    private volatile String preparedKey = "";
    private final AtomicBoolean preparing = new AtomicBoolean();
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

    // ---------------------------------------------------------------- 準備（ffmpeg）

    private static String currentKey() {
        return RecorderConfig.ENCODER.get() + "/" + RecorderConfig.CHROMA.get();
    }

    /** ffmpegの用意とエンコーダの判定をバックグラウンドで行う（初回と、エンコーダ/色方式の設定を変えたとき）。 */
    private void beginPrepare(Minecraft mc) {
        if (!preparing.compareAndSet(false, true)) {
            message(Component.translatable("message.viewrecorder.preparing"));
            return;
        }
        message(Component.translatable("message.viewrecorder.preparing"));

        final String configuredPath = RecorderConfig.FFMPEG_PATH.get();
        final boolean autoDownload = RecorderConfig.AUTO_DOWNLOAD.get();
        final String encoder = RecorderConfig.ENCODER.get();
        final boolean chroma444 = "444".equals(RecorderConfig.CHROMA.get());
        final String key = currentKey();
        final int quality = RecorderConfig.QUALITY.get();
        final String preset = RecorderConfig.X264_PRESET.get();
        final int fps = RecorderConfig.FPS.get();
        final Path cacheDir = mc.gameDirectory.toPath().resolve("viewrecorder").resolve("ffmpeg");

        Thread thread = new Thread(() -> {
            try {
                FfmpegManager.Prepared result = FfmpegManager.prepare(configuredPath, cacheDir, autoDownload, encoder,
                        chroma444, quality, preset, fps,
                        percent -> message(Component.translatable("message.viewrecorder.downloading", percent)),
                        text -> ViewRecorderMod.LOGGER.info("[ViewRecorder] {}", text));
                prepared = result;
                preparedKey = key;
                message(Component.translatable("message.viewrecorder.ready", result.encoderLabel(),
                        ModKeyMappings.TOGGLE_RECORD.getTranslatedKeyMessage()));
            } catch (Throwable t) {
                ViewRecorderMod.LOGGER.error("[ViewRecorder] ffmpeg preparation failed", t);
                message(Component.translatable("message.viewrecorder.prepare_failed", String.valueOf(t.getMessage())));
            } finally {
                preparing.set(false);
            }
        }, "ViewRecorder-Prepare");
        thread.setDaemon(true);
        thread.start();
    }

    // ---------------------------------------------------------------- 開始 / 停止

    private void start() {
        Minecraft mc = Minecraft.getInstance();
        FfmpegManager.Prepared ready = prepared;
        if (ready == null || !currentKey().equals(preparedKey)) {
            beginPrepare(mc);
            return;
        }
        try {
            RecordingSession created = RecordingSession.create(mc, resolveOutputDir(mc), ready);

            Component audioLabel;
            if (!created.recordAudio()) {
                audioLabel = Component.translatable("label.viewrecorder.audio_off");
            } else if (AudioLoopback.isActive()) {
                try {
                    AudioCapture capture = new AudioCapture(created.startNanos(), created.audioPath());
                    created.attachAudioCapture(capture);
                    AudioLoopback.setTap(capture);
                    audioLabel = Component.translatable("label.viewrecorder.audio_real");
                } catch (IOException e) {
                    ViewRecorderMod.LOGGER.error("[ViewRecorder] could not open the audio file", e);
                    audioLabel = Component.translatable("label.viewrecorder.audio_reconstructed");
                }
            } else {
                audioLabel = Component.translatable("label.viewrecorder.audio_reconstructed");
            }

            session = created;
            titleTicks = 0;
            message(Component.translatable("message.viewrecorder.started",
                    created.width(), created.height(), created.fps(), created.encoderLabel(), audioLabel,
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
        AudioLoopback.setTap(null); // これ以降の音は動画に入れない
        stopping.stopCapture();
        Minecraft.getInstance().updateTitle();
        message(Component.translatable("message.viewrecorder.stopped"));

        Thread thread = new Thread(() -> finish(stopping), "ViewRecorder-Finalizer");
        thread.setDaemon(false);
        thread.start();
    }

    /** バックグラウンドで、エンコード完了待ち→音声ミックス→mux→後始末を行う。 */
    private void finish(RecordingSession s) {
        try {
            boolean encoded = s.awaitEncoder();
            if (!s.hasFrames()) {
                message(Component.translatable("message.viewrecorder.empty"));
                return;
            }
            if (!encoded) {
                ViewRecorderMod.LOGGER.error("[ViewRecorder] ffmpeg failed:\n{}", s.encoderLog());
                String reason = s.hasFailed() ? s.failureMessage() : s.encoderLog();
                message(Component.translatable("message.viewrecorder.failed", reason));
                return;
            }

            boolean hasAudio = false;
            if (s.recordAudio()) {
                try {
                    AudioCapture capture = s.audioCapture();
                    // 実音を録音していればそれを使い、そうでなければ再生記録から再構成する
                    hasAudio = capture != null ? capture.finish(s.durationNanos()) : AudioMixer.mix(s);
                } catch (Throwable t) {
                    ViewRecorderMod.LOGGER.error("[ViewRecorder] audio mixing failed", t);
                }
            }

            boolean muxed = false;
            if (hasAudio) {
                muxed = VideoEncoder.mux(s.ffmpegPath(), s.tempVideoPath(), s.audioPath(), s.videoPath(), 300);
                if (!muxed) {
                    ViewRecorderMod.LOGGER.error("[ViewRecorder] could not mux audio; saving video only");
                }
            }
            if (!muxed) {
                Files.move(s.tempVideoPath(), s.videoPath(), StandardCopyOption.REPLACE_EXISTING);
            }

            message(Component.translatable("message.viewrecorder.done", s.videoPath().toAbsolutePath().toString()));
            if (s.droppedFrames() > 0) {
                message(Component.translatable("message.viewrecorder.dropped", s.droppedFrames()));
            }
        } catch (Throwable t) {
            ViewRecorderMod.LOGGER.error("[ViewRecorder] failed to finish recording", t);
            message(Component.translatable("message.viewrecorder.failed", String.valueOf(t.getMessage())));
        } finally {
            deleteQuietly(s.tempVideoPath());
            deleteQuietly(s.audioPath());
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // 削除に失敗しても致命的ではない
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
        if (s.hasFailed()) {
            stop(); // ffmpegが落ちた等。ここまでの分を整理して終了する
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

    // ---------------------------------------------------------------- 音の記録（再構成方式）

    /** 効果音/BGMが再生されたときに呼ばれる（サウンドスレッドから）。 */
    public void onSoundPlayed(SoundInstance instance) {
        RecordingSession s = session;
        if (s == null || !s.recordAudio() || s.audioCapture() != null || instance == null) {
            return; // 実音を録音している間は、再生記録は不要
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
