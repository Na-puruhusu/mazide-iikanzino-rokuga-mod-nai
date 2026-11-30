package com.napuruhusu.viewrecorder.client;

import com.napuruhusu.viewrecorder.ViewRecorderMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.sounds.OggAudioStream;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;

import javax.sound.sampled.AudioFormat;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 録画中に再生された音の記録(SoundRecord)から、ゲーム音を再構成して44.1kHz/16bit/ステレオのWAVに書き出す。
 *
 * <p>マイクラが出力している最終的な音をそのまま取り込むのではなく、再生された音声ファイルを同じタイミング・
 * 音量・ピッチ・距離減衰・左右の定位で重ねて作り直す。そのため実際の音と完全には一致しない
 * (ドップラー効果、残響、ループ音の停止、移動する音源の追従などは再現しない)。
 */
final class AudioMixer {
    private static final int SAMPLE_RATE = 44_100;
    private static final int CHUNK_FRAMES = SAMPLE_RATE * 5;

    /** デコード済みの音(16bit PCM、チャンネルがインターリーブされた配列)。 */
    private record Decoded(short[] pcm, int channels, int rate, int frames) {
    }

    /** @return 音声ファイルを書き出したらtrue */
    static boolean mix(RecordingSession session) throws IOException {
        List<SoundRecord> records = session.soundRecords();
        if (records.isEmpty()) {
            return false;
        }
        records.sort(Comparator.comparingLong(SoundRecord::timeNanos));

        long durationNanos = session.durationNanos();
        long totalFramesLong = durationNanos * SAMPLE_RATE / 1_000_000_000L;
        if (totalFramesLong <= 0 || totalFramesLong > Integer.MAX_VALUE / 4) {
            return false;
        }
        final int totalFrames = (int) totalFramesLong;

        Map<ResourceLocation, Decoded> cache = new HashMap<>();
        List<Placed> placed = new ArrayList<>();
        for (SoundRecord record : records) {
            // 失敗(null)も覚えておき、同じ音を何度もデコードし直さない
            if (!cache.containsKey(record.path())) {
                cache.put(record.path(), decode(record.path()));
            }
            Decoded decoded = cache.get(record.path());
            if (decoded == null || decoded.frames() == 0) {
                continue;
            }
            int start = (int) (record.timeNanos() * SAMPLE_RATE / 1_000_000_000L);
            double step = decoded.rate() * (double) record.pitch() / SAMPLE_RATE;
            int length = (int) Math.ceil(decoded.frames() / step);
            if (start >= totalFrames) {
                continue;
            }
            placed.add(new Placed(record, decoded, start, start + length, step));
        }
        if (placed.isEmpty()) {
            return false;
        }

        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(session.audioPath()), 1 << 16)) {
            writeWavHeader(out, totalFrames);

            float[] left = new float[CHUNK_FRAMES];
            float[] right = new float[CHUNK_FRAMES];
            byte[] bytes = new byte[CHUNK_FRAMES * 4];

            for (int chunkStart = 0; chunkStart < totalFrames; chunkStart += CHUNK_FRAMES) {
                int chunkEnd = Math.min(totalFrames, chunkStart + CHUNK_FRAMES);
                int chunkLength = chunkEnd - chunkStart;
                java.util.Arrays.fill(left, 0, chunkLength, 0.0F);
                java.util.Arrays.fill(right, 0, chunkLength, 0.0F);

                for (Placed p : placed) {
                    if (p.end <= chunkStart || p.start >= chunkEnd) {
                        continue;
                    }
                    mixInto(p, chunkStart, chunkEnd, left, right);
                }

                for (int i = 0; i < chunkLength; i++) {
                    short l = toShort(left[i]);
                    short r = toShort(right[i]);
                    bytes[i * 4] = (byte) l;
                    bytes[i * 4 + 1] = (byte) (l >> 8);
                    bytes[i * 4 + 2] = (byte) r;
                    bytes[i * 4 + 3] = (byte) (r >> 8);
                }
                out.write(bytes, 0, chunkLength * 4);
            }
        }
        return true;
    }

    private record Placed(SoundRecord record, Decoded decoded, int start, int end, double step) {
    }

    private static void mixInto(Placed p, int chunkStart, int chunkEnd, float[] left, float[] right) {
        SoundRecord record = p.record();
        Decoded decoded = p.decoded();

        float gain = record.volume();
        float panLeft;
        float panRight;
        if (record.positional()) {
            ListenerState l = record.listener();
            double dx = record.x() - l.x();
            double dy = record.y() - l.y();
            double dz = record.z() - l.z();
            double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
            float max = Math.max(record.maxDistance(), 0.001F);
            gain *= (float) Math.max(0.0, 1.0 - distance / max);

            // 水平方向の左右定位。マイクラは yaw=0 で +Z(南) を向き、そのときの右手は -X。
            double horizontal = Math.sqrt(dx * dx + dz * dz);
            double pan = 0.0; // -1(左) .. +1(右)
            if (horizontal > 1.0e-3) {
                double yaw = Math.toRadians(l.yawDegrees());
                double rightX = -Math.cos(yaw);
                double rightZ = -Math.sin(yaw);
                pan = (dx * rightX + dz * rightZ) / horizontal;
            }
            double angle = (pan + 1.0) * 0.25 * Math.PI; // 0 .. pi/2
            panLeft = (float) Math.cos(angle);
            panRight = (float) Math.sin(angle);
        } else {
            panLeft = (float) Math.cos(Math.PI / 4);
            panRight = (float) Math.sin(Math.PI / 4);
        }
        if (gain <= 0.0F) {
            return;
        }

        short[] pcm = decoded.pcm();
        int channels = decoded.channels();
        int lastFrame = decoded.frames() - 1;
        int from = Math.max(p.start(), chunkStart);
        int to = Math.min(p.end(), chunkEnd);

        for (int out = from; out < to; out++) {
            double position = (out - p.start()) * p.step();
            int i0 = (int) position;
            if (i0 > lastFrame) {
                break;
            }
            int i1 = Math.min(i0 + 1, lastFrame);
            float frac = (float) (position - i0);

            float sl;
            float sr;
            if (channels == 1) {
                float s = lerp(pcm[i0], pcm[i1], frac) / 32768.0F * gain;
                sl = s * panLeft;
                sr = s * panRight;
            } else {
                sl = lerp(pcm[i0 * channels], pcm[i1 * channels], frac) / 32768.0F * gain;
                sr = lerp(pcm[i0 * channels + 1], pcm[i1 * channels + 1], frac) / 32768.0F * gain;
            }
            left[out - chunkStart] += sl;
            right[out - chunkStart] += sr;
        }
    }

    private static float lerp(short a, short b, float t) {
        return a + (b - a) * t;
    }

    private static short toShort(float value) {
        if (value > 1.0F) {
            value = 1.0F;
        } else if (value < -1.0F) {
            value = -1.0F;
        }
        return (short) Math.round(value * 32767.0F);
    }

    /** ogg を読み込んで16bit PCMにする。失敗したらnull。 */
    private static Decoded decode(ResourceLocation location) {
        try {
            Resource resource = Minecraft.getInstance().getResourceManager().getResourceOrThrow(location);
            try (InputStream in = resource.open(); OggAudioStream ogg = new OggAudioStream(in)) {
                AudioFormat format = ogg.getFormat();
                ByteBuffer data = ogg.readAll();
                int channels = format.getChannels();
                if (channels < 1 || channels > 2) {
                    return null;
                }
                ShortBuffer shorts = data.duplicate().order(data.order()).asShortBuffer();
                short[] pcm = new short[shorts.remaining()];
                shorts.get(pcm);
                return new Decoded(pcm, channels, Math.round(format.getSampleRate()), pcm.length / channels);
            }
        } catch (Throwable t) {
            ViewRecorderMod.LOGGER.debug("[ViewRecorder] could not decode sound {}", location, t);
            return null;
        }
    }

    private static void writeWavHeader(OutputStream out, int frames) throws IOException {
        int dataBytes = frames * 4;
        ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        header.put(new byte[]{'R', 'I', 'F', 'F'});
        header.putInt(36 + dataBytes);
        header.put(new byte[]{'W', 'A', 'V', 'E'});
        header.put(new byte[]{'f', 'm', 't', ' '});
        header.putInt(16);
        header.putShort((short) 1);            // PCM
        header.putShort((short) 2);            // ステレオ
        header.putInt(SAMPLE_RATE);
        header.putInt(SAMPLE_RATE * 4);        // byte rate
        header.putShort((short) 4);            // block align
        header.putShort((short) 16);           // bits per sample
        header.put(new byte[]{'d', 'a', 't', 'a'});
        header.putInt(dataBytes);
        out.write(header.array());
    }

    private AudioMixer() {
    }
}
