package com.napuruhusu.viewrecorder.client;

import org.jcodec.api.SequenceEncoder;
import org.jcodec.common.io.NIOUtils;
import org.jcodec.common.io.SeekableByteChannel;
import org.jcodec.common.model.ColorSpace;
import org.jcodec.common.model.Picture;
import org.jcodec.common.model.Rational;
import org.lwjgl.stb.STBImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.IntConsumer;

/**
 * 保存したJPEGフレームを、撮影時刻に従って一定fpsに並べ直し、JCodec(純Java)でMP4に書き出す。
 */
final class VideoWriter {

    static void write(RecordingSession session, IntConsumer progress) throws IOException {
        final int width = session.width();
        final int height = session.height();
        final int fps = session.fps();
        final List<Long> times = session.frameTimes();

        long durationNanos = Math.max(session.durationNanos(), times.get(times.size() - 1));
        final int totalFrames = (int) Math.max(1L, durationNanos * (long) fps / 1_000_000_000L);

        // JCodecのRGB入力: 1枚の平面に R,G,B を並べ、各値から128を引いた(符号付き)バイト列
        final byte[] rgb = new byte[width * height * 3];
        final Picture picture = Picture.createPicture(width, height, new byte[][]{rgb}, ColorSpace.RGB);

        SeekableByteChannel channel = NIOUtils.writableChannel(session.videoPath().toFile());
        try {
            SequenceEncoder encoder = SequenceEncoder.createWithFps(channel, Rational.R(fps, 1));

            int cursor = 0;
            int loaded = -1;
            int lastReported = 0;
            for (int frame = 0; frame < totalFrames; frame++) {
                long timeNanos = frame * 1_000_000_000L / fps;
                while (cursor + 1 < times.size() && times.get(cursor + 1) <= timeNanos) {
                    cursor++;
                }
                if (cursor != loaded) {
                    // 読み込みに失敗した場合は直前のフレームをそのまま使う
                    loadFrame(session.frameFile(cursor), width, height, rgb);
                    loaded = cursor;
                }
                encoder.encodeNativeFrame(picture);

                int percent = (int) ((frame + 1L) * 100L / totalFrames);
                if (percent >= lastReported + 10 && percent < 100) {
                    lastReported = percent;
                    progress.accept(percent);
                }
            }
            encoder.finish();
        } finally {
            try {
                channel.close();
            } catch (IOException ignored) {
                // 閉じるのに失敗しても致命的ではない
            }
        }
    }

    /** JPEGを読み込み、JCodec用のRGB(符号付きオフセット)配列へ変換する。 */
    private static boolean loadFrame(Path file, int width, int height, byte[] rgb) throws IOException {
        if (!Files.exists(file)) {
            return false;
        }
        byte[] jpeg = Files.readAllBytes(file);
        ByteBuffer input = MemoryUtil.memAlloc(jpeg.length);
        try {
            input.put(jpeg).flip();
            try (MemoryStack stack = MemoryStack.stackPush()) {
                IntBuffer w = stack.mallocInt(1);
                IntBuffer h = stack.mallocInt(1);
                IntBuffer channels = stack.mallocInt(1);
                ByteBuffer image = STBImage.stbi_load_from_memory(input, w, h, channels, 3);
                if (image == null) {
                    return false;
                }
                try {
                    if (w.get(0) != width || h.get(0) != height) {
                        return false;
                    }
                    image.get(0, rgb, 0, rgb.length);
                } finally {
                    STBImage.stbi_image_free(image);
                }
            }
        } finally {
            MemoryUtil.memFree(input);
        }
        for (int i = 0; i < rgb.length; i++) {
            rgb[i] ^= (byte) 0x80; // 0..255 -> -128..127
        }
        return true;
    }

    private VideoWriter() {
    }
}
