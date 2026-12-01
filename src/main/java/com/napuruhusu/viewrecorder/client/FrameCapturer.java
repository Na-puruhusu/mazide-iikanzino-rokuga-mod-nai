package com.napuruhusu.viewrecorder.client;

import com.mojang.blaze3d.pipeline.RenderTarget;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;

/**
 * ゲーム画面をGPUで縮小・上下反転し、PBO(非同期転送)でCPU側へ読み出す。
 *
 * <p>glReadPixelsを同期で呼ぶとGPUの完了待ちでゲームが止まるため、3枚のPBOを順番に使い、
 * 2フレーム遅れで結果を回収する。縮小・反転・余白(レターボックス)はglBlitFramebufferで行うので、
 * ウィンドウサイズが録画中に変わっても出力サイズは一定に保たれる。
 * OpenGLコンテキストを持つ(レンダー)スレッドからだけ使うこと。
 */
final class FrameCapturer {
    interface FrameSink {
        /** @param pixels BGRA、上の行から並んだ画素データ。このメソッドの中だけで有効。 */
        void accept(long frameIndex, ByteBuffer pixels);
    }

    private static final int RING = 3;

    private final int dstWidth;
    private final int dstHeight;
    private final long frameBytes;
    private final int fbo;
    private final int rbo;
    private final int[] pbo = new int[RING];
    private final long[] pending = new long[RING];
    private int head;

    FrameCapturer(int dstWidth, int dstHeight) {
        this.dstWidth = dstWidth;
        this.dstHeight = dstHeight;
        this.frameBytes = (long) dstWidth * dstHeight * 4L;

        int prevRenderbuffer = GL11.glGetInteger(GL30.GL_RENDERBUFFER_BINDING);
        int prevDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevPack = GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING);
        try {
            rbo = GL30.glGenRenderbuffers();
            GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, rbo);
            GL30.glRenderbufferStorage(GL30.GL_RENDERBUFFER, GL11.GL_RGBA8, dstWidth, dstHeight);

            fbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, fbo);
            GL30.glFramebufferRenderbuffer(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                    GL30.GL_RENDERBUFFER, rbo);
            if (GL30.glCheckFramebufferStatus(GL30.GL_DRAW_FRAMEBUFFER) != GL30.GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException("録画用フレームバッファを作成できません");
            }
            // 余白は黒（クリア色の状態を変えない glClearBuffer を使う）
            GL30.glClearBufferfv(GL30.GL_COLOR, 0, new float[]{0.0F, 0.0F, 0.0F, 1.0F});

            for (int i = 0; i < RING; i++) {
                pbo[i] = GL15.glGenBuffers();
                GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pbo[i]);
                GL15.glBufferData(GL21.GL_PIXEL_PACK_BUFFER, frameBytes, GL15.GL_STREAM_READ);
                pending[i] = -1L;
            }
        } finally {
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, prevPack);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
            GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, prevRenderbuffer);
        }
    }

    long frameBytes() {
        return frameBytes;
    }

    /** 現在のゲーム画面の読み出しを開始する。古いフレームが読み出し終わっていれば sink に渡す。 */
    void issue(RenderTarget src, long frameIndex, FrameSink sink) {
        int prevRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int prevDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevPack = GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING);
        boolean scissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        try {
            if (scissor) {
                GL11.glDisable(GL11.GL_SCISSOR_TEST);
            }

            // 縦横比を保ったまま出力サイズに収める
            double scale = Math.min((double) dstWidth / src.width, (double) dstHeight / src.height);
            int w = Math.max(2, Math.min(dstWidth, (int) Math.round(src.width * scale)));
            int h = Math.max(2, Math.min(dstHeight, (int) Math.round(src.height * scale)));
            int x = (dstWidth - w) / 2;
            int y = (dstHeight - h) / 2;
            int filter = (w == src.width && h == src.height) ? GL11.GL_NEAREST : GL11.GL_LINEAR;

            // 上下を反転して書き込むと、下の行から読んだとき上の行から並ぶ
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, src.frameBufferId);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, fbo);
            GL30.glBlitFramebuffer(0, 0, src.width, src.height, x, y + h, x + w, y,
                    GL11.GL_COLOR_BUFFER_BIT, filter);

            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fbo);
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pbo[head]);
            GL11.glReadPixels(0, 0, dstWidth, dstHeight, GL12.GL_BGRA, GL11.GL_UNSIGNED_BYTE, 0L);
            pending[head] = frameIndex;
            head = (head + 1) % RING;

            // 次に使うスロット(=一番古い)が読み出し中なら、ここで回収する
            if (pending[head] >= 0) {
                consume(head, sink);
            }
        } finally {
            if (scissor) {
                GL11.glEnable(GL11.GL_SCISSOR_TEST);
            }
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, prevPack);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
        }
    }

    /** 読み出し中のフレームをすべて古い順に回収する（録画終了時）。 */
    void flush(FrameSink sink) {
        int prevPack = GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING);
        try {
            for (int i = 0; i < RING; i++) {
                int slot = (head + i) % RING;
                if (pending[slot] >= 0) {
                    consume(slot, sink);
                }
            }
        } finally {
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, prevPack);
        }
    }

    private void consume(int slot, FrameSink sink) {
        long index = pending[slot];
        pending[slot] = -1L;
        GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pbo[slot]);
        ByteBuffer mapped = GL30.glMapBufferRange(GL21.GL_PIXEL_PACK_BUFFER, 0L, frameBytes, GL30.GL_MAP_READ_BIT);
        if (mapped == null) {
            return;
        }
        try {
            sink.accept(index, mapped);
        } finally {
            GL15.glUnmapBuffer(GL21.GL_PIXEL_PACK_BUFFER);
        }
    }

    void release() {
        for (int i = 0; i < RING; i++) {
            GL15.glDeleteBuffers(pbo[i]);
        }
        GL30.glDeleteFramebuffers(fbo);
        GL30.glDeleteRenderbuffers(rbo);
    }
}
