package com.napuruhusu.viewrecorder.mixin;

import com.mojang.blaze3d.audio.Library;
import com.napuruhusu.viewrecorder.ViewRecorderMod;
import com.napuruhusu.viewrecorder.client.AudioLoopback;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * サウンドエンジンの初期化直後に、実音録音用のループバックへ付け替える。
 * 付け替えに失敗した場合は何もしない（バニラのまま動く）。
 *
 * <p>Libraryのprivateフィールドは、名前の対応表(refmap)に依存しないよう {@code @Shadow} を使わず、
 * AudioLoopback側でリフレクションにより扱う。
 */
@Mixin(Library.class)
public abstract class LibraryMixin {

    @Inject(method = "init", at = @At("RETURN"), require = 0)
    private void viewrecorder$afterInit(String deviceName, boolean directionalAudio, CallbackInfo ci) {
        try {
            AudioLoopback.install((Object) this, directionalAudio);
        } catch (Throwable t) {
            ViewRecorderMod.LOGGER.error("[ViewRecorder] audio hook failed", t);
        }
    }

    @Inject(method = "cleanup", at = @At("HEAD"), require = 0)
    private void viewrecorder$beforeCleanup(CallbackInfo ci) {
        try {
            AudioLoopback.shutdown();
        } catch (Throwable t) {
            ViewRecorderMod.LOGGER.error("[ViewRecorder] audio hook shutdown failed", t);
        }
    }
}
