package com.napuruhusu.viewrecorder.client;

import com.napuruhusu.viewrecorder.ViewRecorderMod;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;

/**
 * 録画中、ループバックから取り出した実際のゲーム音をWAVファイルに書き出す。
 *
 * <p>各区間は「ミックスを開始した時刻」に基づいて録画のタイムライン上に置く。通常は区間が隙間なく
 * 連続しているのでそのまま書き、時計のずれなどで 100ms を超えて食い違った場合だけ無音の挿入/切り詰めで
 * 映像との同期を保つ。
 */
final class AudioCapture implements AudioLoopback.Tap {
    private static final int RATE = AudioLoopback.RATE;
    private static final long TOLERANCE_FRAMES = RATE / 10;
    private static final int HEADER_BYTES = 44;

    private final long startNanos;
    private final RandomAccessFile file;
    private final byte[] scratch = new byte[RATE / 5 * 4];
    private long writtenFrames;
    private boolean first = true;
    private boolean closed;

    AudioCapture(long startNanos, Path path) throws IOException {
        this.startNanos = startNanos;
        this.file = new RandomAccessFile(path.toFile(), "rw");
        this.file.setLength(0);
        this.file.write(new byte[HEADER_BYTES]); // 後でサイズを書き戻す
    }

    @Override
    public synchronized void accept(ByteBuffer pcm, int frames, long renderNanos) {
        if (closed) {
            return;
        }
        try {
            long startPosition = (renderNanos - startNanos) * RATE / 1_000_000_000L;
            long difference = startPosition - writtenFrames;
            long tolerance = first ? 0 : TOLERANCE_FRAMES;
            int skip = 0;
            if (difference > tolerance) {
                writeSilence(difference);
            } else if (difference < -tolerance) {
                skip = (int) Math.min(frames, -difference);
            }
            first = false;

            int remaining = (frames - skip) * 4;
            int offset = skip * 4;
            while (remaining > 0) {
                int n = Math.min(remaining, scratch.length);
                pcm.get(offset, scratch, 0, n);
                file.write(scratch, 0, n);
                offset += n;
                remaining -= n;
            }
            writtenFrames += frames - skip;
        } catch (IOException e) {
            ViewRecorderMod.LOGGER.error("[ViewRecorder] failed to write audio", e);
            closed = true;
        }
    }

    private void writeSilence(long frames) throws IOException {
        java.util.Arrays.fill(scratch, (byte) 0);
        long bytes = frames * 4;
        while (bytes > 0) {
            int n = (int) Math.min(bytes, scratch.length);
            file.write(scratch, 0, n);
            bytes -= n;
        }
        writtenFrames += frames;
    }

    /**
     * 録音を終えてWAVとして仕上げる。
     *
     * @param durationNanos 録画の長さ。音がこれより短ければ無音で埋める。
     * @return 音声ファイルが使えるならtrue
     */
    synchronized boolean finish(long durationNanos) {
        try {
            if (!closed) {
                long target = durationNanos * RATE / 1_000_000_000L;
                if (writtenFrames < target) {
                    writeSilence(target - writtenFrames);
                }
            }
            long dataBytes = writtenFrames * 4;
            ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
            header.put(new byte[]{'R', 'I', 'F', 'F'});
            header.putInt((int) (36 + dataBytes));
            header.put(new byte[]{'W', 'A', 'V', 'E', 'f', 'm', 't', ' '});
            header.putInt(16);
            header.putShort((short) 1);         // PCM
            header.putShort((short) 2);         // ステレオ
            header.putInt(RATE);
            header.putInt(RATE * 4);
            header.putShort((short) 4);
            header.putShort((short) 16);
            header.put(new byte[]{'d', 'a', 't', 'a'});
            header.putInt((int) dataBytes);
            file.seek(0);
            file.write(header.array());
            return writtenFrames > 0;
        } catch (IOException e) {
            ViewRecorderMod.LOGGER.error("[ViewRecorder] failed to finish audio", e);
            return false;
        } finally {
            closed = true;
            try {
                file.close();
            } catch (IOException ignored) {
                // 無視
            }
        }
    }
}
