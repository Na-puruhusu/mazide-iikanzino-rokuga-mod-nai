package com.napuruhusu.viewrecorder.client;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.napuruhusu.viewrecorder.RecorderConfig;
import com.napuruhusu.viewrecorder.ViewRecorderMod;
import com.napuruhusu.viewrecorder.ffmpeg.EncoderProfile;
import com.napuruhusu.viewrecorder.ffmpeg.FfmpegManager;
import com.napuruhusu.viewrecorder.ffmpeg.VideoEncoder;
import net.minecraft.client.Minecraft;
import org.lwjgl.system.MemoryUtil;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 1回の録画。
 *
 * <p>レンダースレッドが一定間隔でフレームをGPUから読み出し(FrameCapturer)、書き込みスレッドが
 * ffmpegへパイプで流し込む。フレームは「録画開始からの経過時間」に基づく番号を持ち、処理が間に合わず
 * 抜けたフレームは直前の絵で埋めるので、動画は常に一定fpsで、実時間どおりの長さ・速度になる。
 */
public final class RecordingSession {
    private static final int QUEUE_CAPACITY = 4;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private record FrameJob(long index, ByteBuffer buffer, boolean end) {
    }

    private final FfmpegManager.Prepared prepared;
    private final Path finalPath;
    private final Path tempVideoPath;
    private final Path audioPath;
    private final int width;
    private final int height;
    private final int fps;
    private final boolean recordAudio;
    private final long frameBytes;
    private final long startNanos;

    private final FrameCapturer capturer;
    private final VideoEncoder encoder;
    private final Thread writer;
    private final ArrayBlockingQueue<FrameJob> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final ArrayBlockingQueue<ByteBuffer> freeBuffers;
    private final List<ByteBuffer> allBuffers = new ArrayList<>();
    private final List<SoundRecord> sounds = Collections.synchronizedList(new ArrayList<>());

    private volatile AudioCapture audioCapture;
    private long lastIndex = -1L;
    private long stopNanos;
    private volatile boolean stopped;
    private volatile Throwable failure;
    private volatile int droppedFrames;

    public static RecordingSession create(Minecraft mc, Path root, FfmpegManager.Prepared prepared) throws IOException {
        Files.createDirectories(root);
        return new RecordingSession(mc, root, prepared, LocalDateTime.now().format(STAMP));
    }

    private RecordingSession(Minecraft mc, Path root, FfmpegManager.Prepared prepared, String stamp) throws IOException {
        RenderTarget target = mc.getMainRenderTarget();
        if (target.width < 16 || target.height < 16) {
            throw new IOException("ウィンドウが小さすぎます (" + target.width + "x" + target.height + ")");
        }
        this.prepared = prepared;
        this.fps = RecorderConfig.FPS.get();
        this.recordAudio = RecorderConfig.RECORD_AUDIO.get();

        // 出力サイズ（H.264は偶数が必要）。outputHeight が指定されていれば縮小する。
        int outputHeight = RecorderConfig.OUTPUT_HEIGHT.get();
        double scale = (outputHeight > 0 && outputHeight < target.height) ? (double) outputHeight / target.height : 1.0;
        this.width = Math.max(16, ((int) Math.round(target.width * scale)) & ~1);
        this.height = Math.max(16, ((int) Math.round(target.height * scale)) & ~1);
        this.frameBytes = VideoEncoder.frameBytes(width, height);
        if (frameBytes > Integer.MAX_VALUE / 2) {
            throw new IOException("解像度が大きすぎます。設定の outputHeight で縮小してください。");
        }

        this.finalPath = root.resolve("viewrecorder-" + stamp + ".mp4");
        this.tempVideoPath = root.resolve(".viewrecorder-" + stamp + ".video.mp4");
        this.audioPath = root.resolve(".viewrecorder-" + stamp + ".audio.wav");

        int bufferCount = QUEUE_CAPACITY + 3;
        this.freeBuffers = new ArrayBlockingQueue<>(bufferCount);
        for (int i = 0; i < bufferCount; i++) {
            ByteBuffer buffer = MemoryUtil.memAlloc((int) frameBytes);
            allBuffers.add(buffer);
            freeBuffers.add(buffer);
        }

        FrameCapturer createdCapturer = null;
        VideoEncoder createdEncoder = null;
        try {
            createdCapturer = new FrameCapturer(width, height);
            EncoderProfile profile = EncoderProfile.of(prepared.encoderId(),
                    RecorderConfig.QUALITY.get(), RecorderConfig.X264_PRESET.get(), fps, prepared.chroma444());
            createdEncoder = VideoEncoder.start(prepared.ffmpeg(), profile, width, height, fps, tempVideoPath);
        } catch (Throwable t) {
            if (createdCapturer != null) {
                createdCapturer.release();
            }
            if (createdEncoder != null) {
                createdEncoder.kill();
            }
            freeNativeMemory();
            throw t instanceof IOException io ? io : new IOException(String.valueOf(t.getMessage()), t);
        }
        this.capturer = createdCapturer;
        this.encoder = createdEncoder;

        this.writer = new Thread(this::writerLoop, "ViewRecorder-Writer");
        this.writer.setDaemon(true);
        this.startNanos = System.nanoTime();
        this.writer.start();
    }

    // ---------------------------------------------------------------- 録画中（レンダースレッド）

    /** 1フレーム描画が終わるたびに呼ぶ。一定fpsに間引きつつ読み出しを開始する。 */
    public void captureFrame(Minecraft mc) {
        if (stopped || failure != null) {
            return;
        }
        long index = (System.nanoTime() - startNanos) * fps / 1_000_000_000L;
        if (index <= lastIndex) {
            return; // まだ次のフレームの時間ではない
        }
        RenderTarget target = mc.getMainRenderTarget();
        if (target.width <= 0 || target.height <= 0) {
            return; // 最小化中など
        }
        lastIndex = index;
        capturer.issue(target, index, this::onFrameRead);
    }

    /** 読み出せたフレームを、空きバッファへコピーして書き込みスレッドへ渡す。 */
    private void onFrameRead(long index, ByteBuffer pixels) {
        ByteBuffer buffer = freeBuffers.poll();
        if (buffer == null) {
            droppedFrames++; // エンコードが追いついていない。この番号は直前の絵で埋められる。
            return;
        }
        MemoryUtil.memCopy(MemoryUtil.memAddress(pixels), MemoryUtil.memAddress(buffer), frameBytes);
        if (!queue.offer(new FrameJob(index, buffer, false))) {
            droppedFrames++;
            freeBuffers.offer(buffer);
        }
    }

    public void addSound(SoundRecord record) {
        sounds.add(record);
    }

    /** 実音録音(ループバック)を使う場合にセットする。 */
    void attachAudioCapture(AudioCapture capture) {
        this.audioCapture = capture;
    }

    AudioCapture audioCapture() {
        return audioCapture;
    }

    /** 録画の終了(レンダースレッドから)。読み出し中のフレームを回収して書き込みを締める。 */
    public void stopCapture() {
        if (stopped) {
            return;
        }
        stopped = true;
        stopNanos = System.nanoTime();
        try {
            capturer.flush(this::onFrameRead);
        } catch (Throwable t) {
            ViewRecorderMod.LOGGER.warn("[ViewRecorder] could not flush pending frames", t);
        }
        capturer.release();

        long totalFrames = Math.max(1L, (stopNanos - startNanos) * fps / 1_000_000_000L);
        try {
            if (!queue.offer(new FrameJob(totalFrames, null, true), 15, TimeUnit.SECONDS)) {
                encoder.kill();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            encoder.kill();
        }
    }

    // ---------------------------------------------------------------- 書き込みスレッド

    private void writerLoop() {
        ByteBuffer previous = null;
        long expected = 0L;
        try {
            while (true) {
                FrameJob job = queue.take();
                if (job.end()) {
                    // 録画の長さに満たない分は、最後の絵で埋める
                    while (previous != null && expected < job.index()) {
                        encoder.write(previous, (int) frameBytes);
                        expected++;
                    }
                    break;
                }
                // 抜けたフレーム番号は直前の絵(最初のフレームならこの絵)で埋める
                ByteBuffer fill = previous != null ? previous : job.buffer();
                while (expected < job.index()) {
                    encoder.write(fill, (int) frameBytes);
                    expected++;
                }
                encoder.write(job.buffer(), (int) frameBytes);
                expected = job.index() + 1;
                if (previous != null) {
                    freeBuffers.offer(previous);
                }
                previous = job.buffer();
            }
        } catch (Throwable t) {
            failure = t;
            ViewRecorderMod.LOGGER.error("[ViewRecorder] encoder write failed", t);
            encoder.kill();
            queue.clear();
        }
    }

    // ---------------------------------------------------------------- 録画後（別スレッドから）

    /** 書き込みの完了とffmpegの終了を待つ。@return エンコードが成功したらtrue */
    public boolean awaitEncoder() throws InterruptedException {
        writer.join();
        boolean ok = encoder.finish(300);
        freeNativeMemory();
        return ok && failure == null;
    }

    private void freeNativeMemory() {
        for (ByteBuffer buffer : allBuffers) {
            MemoryUtil.memFree(buffer);
        }
        allBuffers.clear();
        freeBuffers.clear();
    }

    public String encoderLog() {
        return encoder.tail();
    }

    public List<SoundRecord> soundRecords() {
        synchronized (sounds) {
            return new ArrayList<>(sounds);
        }
    }

    /** 1フレームでも取得できたか。 */
    public boolean hasFrames() {
        return lastIndex >= 0;
    }

    public boolean hasFailed() {
        return failure != null;
    }

    public String failureMessage() {
        Throwable t = failure;
        return t == null ? "" : String.valueOf(t.getMessage());
    }

    public long durationNanos() {
        return (stopped ? stopNanos : System.nanoTime()) - startNanos;
    }

    public int droppedFrames() {
        return droppedFrames;
    }

    public Path videoPath() {
        return finalPath;
    }

    public Path tempVideoPath() {
        return tempVideoPath;
    }

    public Path audioPath() {
        return audioPath;
    }

    public Path ffmpegPath() {
        return prepared.ffmpeg();
    }

    public String encoderLabel() {
        return prepared.encoderLabel();
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }

    public int fps() {
        return fps;
    }

    public boolean recordAudio() {
        return recordAudio;
    }

    public long startNanos() {
        return startNanos;
    }
}
