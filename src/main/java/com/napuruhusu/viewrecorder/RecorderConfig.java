package com.napuruhusu.viewrecorder;

import net.minecraftforge.common.ForgeConfigSpec;

/** クライアント設定 (config/viewrecorder-client.toml)。 */
public final class RecorderConfig {
    public static final ForgeConfigSpec SPEC;

    public static final ForgeConfigSpec.IntValue FPS;
    public static final ForgeConfigSpec.IntValue JPEG_QUALITY;
    public static final ForgeConfigSpec.IntValue CAPTURE_THREADS;
    public static final ForgeConfigSpec.BooleanValue RECORD_AUDIO;
    public static final ForgeConfigSpec.BooleanValue SHOW_HUD_INDICATOR;
    public static final ForgeConfigSpec.BooleanValue KEEP_FRAMES;
    public static final ForgeConfigSpec.ConfigValue<String> OUTPUT_DIR;

    static {
        ForgeConfigSpec.Builder b = new ForgeConfigSpec.Builder();

        b.push("video");
        FPS = b.comment("録画のフレームレート(fps)。解像度はゲーム画面と同じです。")
                .defineInRange("fps", 60, 1, 120);
        JPEG_QUALITY = b.comment("録画中の一時フレーム(JPEG)の画質 1-100。高いほど綺麗ですがディスク使用量・負荷が増えます。")
                .defineInRange("jpegQuality", 90, 50, 100);
        CAPTURE_THREADS = b.comment("録画中に画像を圧縮するスレッド数。0で自動(CPUコア数の半分、最大4)。")
                .defineInRange("captureThreads", 0, 0, 16);
        b.pop();

        b.push("audio");
        RECORD_AUDIO = b.comment("ゲーム音を録音する(.wavとして保存)。再生された効果音/BGMを元に再構成するため、実際の音と完全には一致しません。")
                .define("recordAudio", true);
        b.pop();

        b.push("general");
        OUTPUT_DIR = b.comment("保存先フォルダ。空欄ならゲームフォルダ内の recordings フォルダ。")
                .define("outputDir", "");
        SHOW_HUD_INDICATOR = b.comment("画面左上に「REC」を表示する（動画にも映り込みます）。ウィンドウタイトルには常に表示されます。")
                .define("showHudIndicator", false);
        KEEP_FRAMES = b.comment("書き出し後も一時フレーム画像を削除しない（デバッグ用）。")
                .define("keepFrames", false);
        b.pop();

        SPEC = b.build();
    }

    private RecorderConfig() {
    }
}
