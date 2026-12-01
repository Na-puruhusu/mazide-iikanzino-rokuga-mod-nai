package com.napuruhusu.viewrecorder.client;

import com.napuruhusu.viewrecorder.RecorderConfig;
import com.napuruhusu.viewrecorder.ViewRecorderMod;
import org.lwjgl.openal.AL;
import org.lwjgl.openal.AL10;
import org.lwjgl.openal.ALC;
import org.lwjgl.openal.ALC10;
import org.lwjgl.openal.ALCCapabilities;
import org.lwjgl.openal.EXTThreadLocalContext;
import org.lwjgl.openal.SOFTHRTF;
import org.lwjgl.openal.SOFTLoopback;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.concurrent.locks.LockSupport;

/**
 * マイクラが実際に鳴らしている音を、そのまま録音するための仕組み（OpenAL Softのループバック）。
 *
 * <p>通常、マイクラのサウンドは実際の出力デバイスへ直接ミックスされ、その結果を横取りする方法がない。
 * そこで、サウンドエンジンの初期化({@code Library.init})の直後にマイクラのOpenALコンテキストを
 * 「ループバックデバイス」へ付け替える。ループバックデバイスは自分でミックス結果を取り出す方式で、
 * 取り出した音を (1) 本来の出力デバイスへ再生しつつ (2) 録画中はファイルへ書き出す。
 *
 * <p>安全のため、準備のどこかで失敗した場合は何も変更せず(バニラのまま)戻る。
 * サウンドエンジンの終了({@code Library.cleanup})の直前には中継スレッドを必ず止める。
 */
public final class AudioLoopback {
    static final int RATE = 48_000;
    private static final int BUFFER_COUNT = 3;
    /** ALC_EXT_disconnect の ALC_CONNECTED */
    private static final int ALC_CONNECTED = 0x313;
    /** AL_EXT_source_distance_model の AL_SOURCE_DISTANCE_MODEL */
    private static final int AL_SOURCE_DISTANCE_MODEL = 0x200;

    /** 取り出した音の受け取り口。 */
    public interface Tap {
        /**
         * @param pcm         16bit・ステレオ・インターリーブのPCM(先頭からframes個)。呼び出し中のみ有効。
         * @param frames      サンプルフレーム数
         * @param renderNanos この音のミックスを開始した時刻(System.nanoTime)
         */
        void accept(ByteBuffer pcm, int frames, long renderNanos);
    }

    private static volatile Relay relay;
    private static volatile Tap tap;

    private AudioLoopback() {
    }

    /** ループバックで動作中ならtrue。 */
    public static boolean isActive() {
        Relay r = relay;
        return r != null && r.running;
    }

    public static void setTap(Tap newTap) {
        tap = newTap;
    }

    // ---------------------------------------------------------------- 取り付け / 取り外し

    /**
     * {@code Library.init} の直後に呼ぶ。成功したら、{@code Library} のデバイスとコンテキストをループバック側に
     * 付け替えてtrueを返す。失敗または無効設定のときはfalse（このとき何も変更されていない）。
     *
     * @param library 付け替え対象の {@code Library} インスタンス
     */
    public static boolean install(Object library, boolean hrtf) {
        shutdown();
        try {
            if (!RecorderConfig.CAPTURE_REAL_AUDIO.get() || !RecorderConfig.RECORD_AUDIO.get()) {
                return false;
            }
        } catch (Throwable t) {
            return false; // 設定がまだ読み込まれていない場合など
        }

        final LibraryAccess access;
        final long realDevice;
        final long realContext;
        try {
            access = LibraryAccess.of(library);
            realDevice = access.device();
            realContext = access.context();
        } catch (Throwable t) {
            ViewRecorderMod.LOGGER.warn("[ViewRecorder] could not access the sound Library; using the fallback audio recorder: {}", t.toString());
            return false;
        }

        long loopbackDevice = 0L;
        long loopbackContext = 0L;
        long playbackContext = 0L;
        boolean hrtfChanged = false;
        boolean fieldsChanged = false;
        boolean committed = false;
        try {
            if (!ALC10.alcIsExtensionPresent(0L, "ALC_SOFT_loopback")) {
                ViewRecorderMod.LOGGER.info("[ViewRecorder] ALC_SOFT_loopback is not supported; using the fallback audio recorder.");
                return false;
            }
            if (!ALC10.alcIsExtensionPresent(realDevice, "ALC_EXT_thread_local_context")) {
                ViewRecorderMod.LOGGER.info("[ViewRecorder] ALC_EXT_thread_local_context is not supported; using the fallback audio recorder.");
                return false;
            }

            loopbackDevice = SOFTLoopback.alcLoopbackOpenDeviceSOFT((ByteBuffer) null);
            if (loopbackDevice == 0L) {
                return false;
            }
            ALCCapabilities loopbackCaps = ALC.createCapabilities(loopbackDevice);
            if (!SOFTLoopback.alcIsRenderFormatSupportedSOFT(loopbackDevice, RATE,
                    SOFTLoopback.ALC_STEREO_SOFT, SOFTLoopback.ALC_SHORT_SOFT)) {
                ViewRecorderMod.LOGGER.info("[ViewRecorder] loopback render format is not supported; using the fallback audio recorder.");
                ALC10.alcCloseDevice(loopbackDevice);
                return false;
            }

            int[] attributes = {
                    SOFTLoopback.ALC_FORMAT_CHANNELS_SOFT, SOFTLoopback.ALC_STEREO_SOFT,
                    SOFTLoopback.ALC_FORMAT_TYPE_SOFT, SOFTLoopback.ALC_SHORT_SOFT,
                    ALC10.ALC_FREQUENCY, RATE,
                    SOFTHRTF.ALC_HRTF_SOFT, hrtf ? ALC10.ALC_TRUE : ALC10.ALC_FALSE,
                    0
            };
            loopbackContext = ALC10.alcCreateContext(loopbackDevice, attributes);
            if (loopbackContext == 0L) {
                ALC10.alcCloseDevice(loopbackDevice);
                return false;
            }

            // 再生側: 本来の出力デバイスに、中継専用のコンテキストを作る
            playbackContext = ALC10.alcCreateContext(realDevice, (IntBuffer) null);
            if (playbackContext == 0L) {
                ALC10.alcDestroyContext(loopbackContext);
                ALC10.alcCloseDevice(loopbackDevice);
                return false;
            }
            // 取り出す音はすでにHRTF処理済みなので、出力デバイス側のHRTFは切る（二重処理を避ける）
            if (ALC10.alcIsExtensionPresent(realDevice, "ALC_SOFT_HRTF")) {
                SOFTHRTF.alcResetDeviceSOFT(realDevice, new int[]{SOFTHRTF.ALC_HRTF_SOFT, ALC10.ALC_FALSE, 0});
                hrtfChanged = true;
            }

            Relay created = new Relay(realDevice, playbackContext, loopbackDevice);

            // ---- ここから付け替え。元のコンテキストを壊すのは最後（それまでは巻き戻せる）----
            ALC10.alcMakeContextCurrent(loopbackContext);
            AL.createCapabilities(loopbackCaps);
            AL10.alEnable(AL_SOURCE_DISTANCE_MODEL); // バニラが元のコンテキストに行っていた設定
            access.set(loopbackDevice, loopbackContext);
            fieldsChanged = true;
            ALC10.alcDestroyContext(realContext);
            committed = true;

            relay = created;
            created.start();
            ViewRecorderMod.LOGGER.info("[ViewRecorder] real game audio capture is active (OpenAL loopback, {} Hz).", RATE);
            return true;
        } catch (Throwable t) {
            ViewRecorderMod.LOGGER.error("[ViewRecorder] could not set up loopback audio; falling back to vanilla audio", t);
            if (!committed) {
                try {
                    if (fieldsChanged) {
                        access.set(realDevice, realContext);
                    }
                    if (hrtfChanged) {
                        SOFTHRTF.alcResetDeviceSOFT(realDevice,
                                new int[]{SOFTHRTF.ALC_HRTF_SOFT, hrtf ? ALC10.ALC_TRUE : ALC10.ALC_FALSE, 0});
                    }
                    ALC10.alcMakeContextCurrent(realContext);
                    AL.createCapabilities(ALC.createCapabilities(realDevice));
                    if (playbackContext != 0L) {
                        ALC10.alcDestroyContext(playbackContext);
                    }
                    if (loopbackContext != 0L) {
                        ALC10.alcDestroyContext(loopbackContext);
                    }
                    if (loopbackDevice != 0L) {
                        ALC10.alcCloseDevice(loopbackDevice);
                    }
                } catch (Throwable rollbackError) {
                    ViewRecorderMod.LOGGER.error("[ViewRecorder] rollback failed", rollbackError);
                }
            }
            return false;
        }
    }

    /** {@code Library.cleanup} の直前に呼ぶ。中継スレッドを止め、中継用のコンテキストとデバイスを片付ける。 */
    public static void shutdown() {
        Relay r = relay;
        relay = null;
        tap = null;
        if (r != null) {
            r.stop();
        }
    }

    // ---------------------------------------------------------------- 中継スレッド

    /** ループバックでミックスされた音を取り出し、実際の出力デバイスへ流し続ける。 */
    private static final class Relay implements Runnable {
        private final long loopbackDevice;
        private final int chunkFrames;
        private final ByteBuffer chunk;
        private final Thread thread;

        private long device;
        private long context;
        private int source;
        private final int[] buffers = new int[BUFFER_COUNT];
        private volatile boolean running = true;
        private boolean errorLogged;

        Relay(long device, long context, long loopbackDevice) {
            this.device = device;
            this.context = context;
            this.loopbackDevice = loopbackDevice;
            int ms = 20;
            try {
                ms = RecorderConfig.RELAY_BUFFER_MS.get();
            } catch (Throwable ignored) {
                // 既定値
            }
            this.chunkFrames = Math.max(256, RATE * ms / 1000);
            this.chunk = MemoryUtil.memAlloc(chunkFrames * 4);
            this.thread = new Thread(this, "ViewRecorder-AudioRelay");
            this.thread.setDaemon(true);
        }

        void start() {
            thread.start();
        }

        void stop() {
            running = false;
            try {
                thread.join(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void run() {
            boolean ready = false;
            long lastCheck = System.nanoTime();
            try {
                EXTThreadLocalContext.alcSetThreadContext(context);
                ready = createSource();
                while (running) {
                    try {
                        if (!ready) {
                            LockSupport.parkNanos(500_000_000L);
                            ready = recover();
                            continue;
                        }
                        int processed = AL10.alGetSourcei(source, AL10.AL_BUFFERS_PROCESSED);
                        if (processed <= 0) {
                            ensurePlaying();
                            LockSupport.parkNanos(1_000_000L);
                        } else {
                            while (processed-- > 0) {
                                int buffer = AL10.alSourceUnqueueBuffers(source);
                                renderInto(buffer);
                                AL10.alSourceQueueBuffers(source, buffer);
                            }
                            ensurePlaying();
                        }

                        long now = System.nanoTime();
                        if (now - lastCheck > 500_000_000L) {
                            lastCheck = now;
                            if (ALC10.alcGetInteger(device, ALC_CONNECTED) == 0) {
                                ViewRecorderMod.LOGGER.warn("[ViewRecorder] the audio device was disconnected; reopening the default device");
                                destroySource();
                                ready = false;
                            }
                        }
                    } catch (Throwable t) {
                        if (!errorLogged) {
                            errorLogged = true;
                            ViewRecorderMod.LOGGER.error("[ViewRecorder] audio relay error", t);
                        }
                        ready = false;
                    }
                }
            } finally {
                destroySource();
                try {
                    EXTThreadLocalContext.alcSetThreadContext(0L);
                    ALC10.alcDestroyContext(context);
                    ALC10.alcCloseDevice(device);
                } catch (Throwable t) {
                    ViewRecorderMod.LOGGER.error("[ViewRecorder] audio relay cleanup failed", t);
                }
                MemoryUtil.memFree(chunk);
            }
        }

        /** 再生用のソースとバッファを作り、先にいくつか音を詰めて再生を始める。 */
        private boolean createSource() {
            source = AL10.alGenSources();
            AL10.alGenBuffers(buffers);
            AL10.alSourcei(source, AL10.AL_SOURCE_RELATIVE, AL10.AL_TRUE);
            AL10.alSource3f(source, AL10.AL_POSITION, 0.0F, 0.0F, 0.0F);
            AL10.alSourcef(source, AL10.AL_GAIN, 1.0F);
            for (int buffer : buffers) {
                renderInto(buffer);
                AL10.alSourceQueueBuffers(source, buffer);
            }
            AL10.alSourcePlay(source);
            return AL10.alGetError() == AL10.AL_NO_ERROR;
        }

        private void destroySource() {
            try {
                if (source != 0) {
                    AL10.alSourceStop(source);
                    AL10.alSourcei(source, AL10.AL_BUFFER, 0);
                    AL10.alDeleteSources(source);
                    AL10.alDeleteBuffers(buffers);
                }
            } catch (Throwable ignored) {
                // 片付け中の失敗は無視
            } finally {
                source = 0;
            }
        }

        /** 出力デバイスが失われた場合に、既定のデバイスを開き直す。 */
        private boolean recover() {
            try {
                destroySource();
                boolean connected = ALC10.alcGetInteger(device, ALC_CONNECTED) != 0;
                if (!connected) {
                    EXTThreadLocalContext.alcSetThreadContext(0L);
                    ALC10.alcDestroyContext(context);
                    ALC10.alcCloseDevice(device);
                    device = ALC10.alcOpenDevice((ByteBuffer) null);
                    if (device == 0L) {
                        return false;
                    }
                    ALC.createCapabilities(device);
                    if (ALC10.alcIsExtensionPresent(device, "ALC_SOFT_HRTF")) {
                        SOFTHRTF.alcResetDeviceSOFT(device, new int[]{SOFTHRTF.ALC_HRTF_SOFT, ALC10.ALC_FALSE, 0});
                    }
                    context = ALC10.alcCreateContext(device, (IntBuffer) null);
                    if (context == 0L) {
                        return false;
                    }
                    EXTThreadLocalContext.alcSetThreadContext(context);
                }
                errorLogged = false;
                return createSource();
            } catch (Throwable t) {
                return false;
            }
        }

        /** ループバックデバイスから次の1区間分をミックスして取り出し、録音と再生に回す。 */
        private void renderInto(int buffer) {
            long renderStart = System.nanoTime();
            chunk.clear();
            SOFTLoopback.alcRenderSamplesSOFT(loopbackDevice, chunk, chunkFrames);

            Tap currentTap = tap;
            if (currentTap != null) {
                try {
                    chunk.clear();
                    currentTap.accept(chunk, chunkFrames, renderStart);
                } catch (Throwable t) {
                    ViewRecorderMod.LOGGER.error("[ViewRecorder] audio tap failed", t);
                    tap = null;
                }
            }
            chunk.clear();
            AL10.alBufferData(buffer, AL10.AL_FORMAT_STEREO16, chunk, RATE);
        }

        private void ensurePlaying() {
            if (AL10.alGetSourcei(source, AL10.AL_SOURCE_STATE) != AL10.AL_PLAYING) {
                AL10.alSourcePlay(source);
            }
        }
    }
}
