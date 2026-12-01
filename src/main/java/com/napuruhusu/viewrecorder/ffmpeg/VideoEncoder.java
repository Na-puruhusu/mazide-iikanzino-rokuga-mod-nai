package com.napuruhusu.viewrecorder.ffmpeg;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * ffmpegプロセスへ生のフレーム(BGRA/BGR0)をパイプで流し込み、H.264のMP4にする。Minecraftには依存しない。
 * write()は書き込み専用スレッドから呼ぶこと。
 */
public final class VideoEncoder {
    private static final int CHUNK = 1 << 20;

    private final Process process;
    private final OutputStream stdin;
    private final Deque<String> tail = new ArrayDeque<>();
    private final Thread drain;
    private final byte[] chunk = new byte[CHUNK];

    private VideoEncoder(Process process) {
        this.process = process;
        this.stdin = process.getOutputStream();
        this.drain = new Thread(this::drainOutput, "ViewRecorder-ffmpeg-log");
        this.drain.setDaemon(true);
        this.drain.start();
    }

    /** 1フレームのバイト数(BGRA)。 */
    public static long frameBytes(int width, int height) {
        return (long) width * height * 4L;
    }

    public static VideoEncoder start(Path ffmpeg, EncoderProfile profile, int width, int height, int fps, Path out)
            throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpeg.toString());
        cmd.addAll(List.of("-y", "-hide_banner", "-loglevel", "warning", "-nostats"));
        cmd.addAll(List.of("-f", "rawvideo", "-pix_fmt", "bgr0",
                "-video_size", width + "x" + height, "-framerate", String.valueOf(fps), "-i", "pipe:0"));
        cmd.addAll(EncoderProfile.COLOR_FILTER);
        cmd.addAll(profile.codecArgs());
        cmd.addAll(List.of("-movflags", "+faststart", out.toString()));

        ProcessBuilder builder = new ProcessBuilder(cmd);
        builder.redirectErrorStream(true);
        return new VideoEncoder(builder.start());
    }

    /** バッファの先頭からlengthバイトを書き込む（バッファの位置は変えない）。 */
    public void write(ByteBuffer buffer, int length) throws IOException {
        int offset = 0;
        while (offset < length) {
            int n = Math.min(CHUNK, length - offset);
            buffer.get(offset, chunk, 0, n);
            stdin.write(chunk, 0, n);
            offset += n;
        }
    }

    /** 入力を閉じてエンコードの完了を待つ。@return 正常終了ならtrue */
    public boolean finish(long timeoutSeconds) {
        try {
            stdin.close();
        } catch (IOException ignored) {
            // すでに閉じている(ffmpegが終了済み)場合
        }
        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            drain.join(2000);
            return process.exitValue() == 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            return false;
        }
    }

    public void kill() {
        process.destroyForcibly();
    }

    public boolean isAlive() {
        return process.isAlive();
    }

    /** ffmpegが出力した直近のメッセージ（失敗時の説明用）。 */
    public synchronized String tail() {
        return String.join("\n", tail);
    }

    private void drainOutput() {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                synchronized (this) {
                    tail.addLast(line);
                    while (tail.size() > 20) {
                        tail.removeFirst();
                    }
                }
            }
        } catch (IOException ignored) {
            // プロセス終了時
        }
    }

    // ------------------------------------------------------------------

    /**
     * 映像(再エンコードなし)と音声(AAC)を1つのMP4にまとめる。
     *
     * @param audio 音声ファイル(16bit/ステレオのWAV)
     */
    public static boolean mux(Path ffmpeg, Path video, Path audio, Path out, long timeoutSeconds)
            throws IOException, InterruptedException {
        List<String> cmd = List.of(ffmpeg.toString(), "-y", "-hide_banner", "-loglevel", "error", "-nostats",
                "-i", video.toString(), "-i", audio.toString(),
                "-map", "0:v:0", "-map", "1:a:0", "-c:v", "copy", "-c:a", "aac", "-b:a", "192k",
                "-movflags", "+faststart", out.toString());
        Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        process.getOutputStream().close();
        process.getInputStream().readAllBytes();
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            return false;
        }
        return process.exitValue() == 0;
    }
}
