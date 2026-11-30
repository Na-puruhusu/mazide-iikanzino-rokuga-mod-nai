package com.napuruhusu.viewrecorder.client;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.napuruhusu.viewrecorder.RecorderConfig;
import com.napuruhusu.viewrecorder.ViewRecorderMod;
import net.minecraft.client.Minecraft;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.stb.STBIWriteCallback;
import org.lwjgl.stb.STBImageWrite;
import org.lwjgl.system.MemoryUtil;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 1回の録画。
 *
 * <p>録画中はレンダースレッドでフレームを読み取り(glReadPixels)、ワーカースレッドでJPEGにして一時フォルダへ保存する。
 * 各フレームの撮影時刻を記録しておき、停止後に一定fpsへ並べ直しながらMP4へ書き出す
 * （処理が間に合わずフレームが落ちても、動画の長さ・速度は実時間どおりになる）。
 */
public final class RecordingSession {
    private static final int BUFFER_COUNT = 6;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final Path videoPath;
    private final Path audioPath;
    private final Path framesDir;
    private final int srcWidth;
    private final int srcHeight;
    private final int width;
    private final int height;
    private final int fps;
    private final int jpegQuality;
    private final boolean recordAudio;
    private final boolean keepFrames;
    private final long startNanos;
    private final long intervalNanos;

    private final ArrayBlockingQueue<ByteBuffer> freeBuffers = new ArrayBlockingQueue<>(BUFFER_COUNT);
    private final List<ByteBuffer> readBuffers = new ArrayList<>();
    private final ConcurrentLinkedQueue<ByteBuffer> workerBuffers = new ConcurrentLinkedQueue<>();
    private final ThreadLocal<ByteBuffer> workerBuffer = ThreadLocal.withInitial(this::allocWorkerBuffer);
    private final ExecutorService pool;

    /** 受理したフレームの撮影時刻(録画開始からのns)。レンダースレッドだけが追加する。 */
    private final List<Long> frameTimes = new ArrayList<>();
    private final List<SoundRecord> sounds = Collections.synchronizedList(new ArrayList<>());

    private long lastCaptureNanos;
    private long stopNanos;
    private boolean stopped;
    private boolean sizeWarned;
    private int droppedFrames;

    public static RecordingSession create(Minecraft mc, Path root) throws IOException {
        Files.createDirectories(root);
        return new RecordingSession(mc, root, LocalDateTime.now().format(STAMP));
    }

    private RecordingSession(Minecraft mc, Path root, String stamp) throws IOException {
        RenderTarget target = mc.getMainRenderTarget();
        this.srcWidth = target.width;
        this.srcHeight = target.height;
        // H.264は偶数サイズが前提。奇数なら端の1ピクセルを切り落とす。
        this.width = srcWidth & ~1;
        this.height = srcHeight & ~1;
        if (width < 16 || height < 16) {
            throw new IOException("ウィンドウが小さすぎます (" + srcWidth + "x" + srcHeight + ")");
        }

        this.fps = RecorderConfig.FPS.get();
        this.jpegQuality = RecorderConfig.JPEG_QUALITY.get();
        this.recordAudio = RecorderConfig.RECORD_AUDIO.get();
        this.keepFrames = RecorderConfig.KEEP_FRAMES.get();
        this.intervalNanos = 1_000_000_000L / fps;

        String baseName = "viewrecorder-" + stamp;
        this.videoPath = root.resolve(baseName + ".mp4");
        this.audioPath = root.resolve(baseName + ".wav");
        this.framesDir = root.resolve(".frames-" + stamp);
        Files.createDirectories(framesDir);

        long readBytes = (long) srcWidth * srcHeight * 3L;
        for (int i = 0; i < BUFFER_COUNT; i++) {
            ByteBuffer buffer = MemoryUtil.memAlloc((int) readBytes);
            readBuffers.add(buffer);
            freeBuffers.add(buffer);
        }

        int configured = RecorderConfig.CAPTURE_THREADS.get();
        int threads = configured > 0
                ? configured
                : Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));
        this.pool = Executors.newFixedThreadPool(threads, runnable -> {
            Thread thread = new Thread(runnable, "ViewRecorder-FrameWriter");
            thread.setDaemon(true);
            return thread;
        });

        this.startNanos = System.nanoTime();
    }

    // ---------------------------------------------------------------- 録画中

    /** レンダースレッドから、1フレーム描画が終わるたびに呼ぶ。 */
    public void captureFrame(Minecraft mc) {
        if (stopped) {
            return;
        }
        long now = System.nanoTime();
        if (!frameTimes.isEmpty() && now - lastCaptureNanos < intervalNanos * 9 / 10) {
            return; // まだ次のフレームの時間ではない
        }

        RenderTarget target = mc.getMainRenderTarget();
        if (target.width != srcWidth || target.height != srcHeight) {
            if (!sizeWarned) {
                sizeWarned = true;
                ViewRecorderMod.LOGGER.warn("[ViewRecorder] window size changed during recording: {}x{} -> {}x{}",
                        srcWidth, srcHeight, target.width, target.height);
                Recorder.message(net.minecraft.network.chat.Component.translatable("message.viewrecorder.resized"));
            }
            return;
        }

        ByteBuffer buffer = freeBuffers.poll();
        if (buffer == null) {
            droppedFrames++; // 圧縮が追いついていない。このフレームは捨てる。
            return;
        }
        buffer.clear();

        int previousReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int previousAlignment = GL11.glGetInteger(GL11.GL_PACK_ALIGNMENT);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, target.frameBufferId);
        GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1);
        GL11.glReadPixels(0, 0, srcWidth, srcHeight, GL11.GL_RGB, GL11.GL_UNSIGNED_BYTE, buffer);
        GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, previousAlignment);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, previousReadFbo);

        lastCaptureNanos = now;
        frameTimes.add(now - startNanos);
        final int index = frameTimes.size() - 1;
        pool.execute(() -> writeFrame(index, buffer));
    }

    public void addSound(SoundRecord record) {
        sounds.add(record);
    }

    /** 録画の終了(レンダースレッドから)。以降フレームは受け付けない。 */
    public void stopCapture() {
        if (stopped) {
            return;
        }
        stopped = true;
        stopNanos = System.nanoTime();
        pool.shutdown();
    }

    // ---------------------------------------------------------------- ワーカースレッド

    private ByteBuffer allocWorkerBuffer() {
        ByteBuffer buffer = MemoryUtil.memAlloc(width * height * 3);
        workerBuffers.add(buffer);
        return buffer;
    }

    /** OpenGLの読み取り結果(下から上)を上下反転・端切り落ししてJPEGにする。 */
    private void writeFrame(int index, ByteBuffer source) {
        try {
            ByteBuffer out = workerBuffer.get();
            long srcAddress = MemoryUtil.memAddress(source);
            long dstAddress = MemoryUtil.memAddress(out);
            int srcStride = srcWidth * 3;
            int rowBytes = width * 3;
            for (int row = 0; row < height; row++) {
                int srcRow = srcHeight - 1 - row;
                MemoryUtil.memCopy(srcAddress + (long) srcRow * srcStride, dstAddress + (long) row * rowBytes, rowBytes);
            }
            out.clear();

            ByteArrayOutputStream bytes = new ByteArrayOutputStream(256 * 1024);
            STBIWriteCallback callback = STBIWriteCallback.create((context, data, size) -> {
                byte[] chunk = new byte[size];
                STBIWriteCallback.getData(data, size).get(chunk);
                bytes.write(chunk, 0, size);
            });
            try {
                if (STBImageWrite.stbi_write_jpg_to_func(callback, 0L, width, height, 3, out, jpegQuality) == 0) {
                    throw new IOException("JPEG encode failed");
                }
            } finally {
                callback.free();
            }
            Files.write(frameFile(index), bytes.toByteArray());
        } catch (Throwable t) {
            ViewRecorderMod.LOGGER.error("[ViewRecorder] failed to write frame {}", index, t);
        } finally {
            source.clear();
            freeBuffers.offer(source);
        }
    }

    // ---------------------------------------------------------------- 録画後

    /** 全フレームの保存が終わるのを待つ。 */
    public void awaitFrameWriters() throws InterruptedException {
        pool.awaitTermination(30, TimeUnit.MINUTES);
    }

    /** ネイティブメモリを解放する。awaitFrameWriters()の後に呼ぶこと。 */
    public void releaseNativeMemory() {
        for (ByteBuffer buffer : readBuffers) {
            MemoryUtil.memFree(buffer);
        }
        readBuffers.clear();
        ByteBuffer buffer;
        while ((buffer = workerBuffers.poll()) != null) {
            MemoryUtil.memFree(buffer);
        }
    }

    /** 一時フレームを削除する。 */
    public void cleanup() {
        if (droppedFrames > 0) {
            ViewRecorderMod.LOGGER.info("[ViewRecorder] {} frames were dropped during capture (compression was too slow).", droppedFrames);
        }
        if (keepFrames) {
            return;
        }
        try (Stream<Path> stream = Files.walk(framesDir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 削除に失敗しても致命的ではない
                }
            });
        } catch (IOException e) {
            ViewRecorderMod.LOGGER.warn("[ViewRecorder] could not delete temp frames: {}", framesDir, e);
        }
    }

    public Path frameFile(int index) {
        return framesDir.resolve(String.format("%06d.jpg", index));
    }

    public List<SoundRecord> soundRecords() {
        synchronized (sounds) {
            return new ArrayList<>(sounds);
        }
    }

    public List<Long> frameTimes() {
        return frameTimes;
    }

    public long durationNanos() {
        return (stopped ? stopNanos : System.nanoTime()) - startNanos;
    }

    public int droppedFrames() {
        return droppedFrames;
    }

    public Path videoPath() {
        return videoPath;
    }

    public Path audioPath() {
        return audioPath;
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
