package com.napuruhusu.viewrecorder;

import net.minecraftforge.common.ForgeConfigSpec;

import java.util.List;

/** クライアント設定 (config/viewrecorder-client.toml)。 */
public final class RecorderConfig {
    public static final ForgeConfigSpec SPEC;

    public static final ForgeConfigSpec.IntValue FPS;
    public static final ForgeConfigSpec.IntValue OUTPUT_HEIGHT;
    public static final ForgeConfigSpec.ConfigValue<String> ENCODER;
    public static final ForgeConfigSpec.IntValue QUALITY;
    public static final ForgeConfigSpec.ConfigValue<String> X264_PRESET;
    public static final ForgeConfigSpec.ConfigValue<String> FFMPEG_PATH;
    public static final ForgeConfigSpec.BooleanValue AUTO_DOWNLOAD;
    public static final ForgeConfigSpec.BooleanValue RECORD_AUDIO;
    public static final ForgeConfigSpec.BooleanValue SHOW_HUD_INDICATOR;
    public static final ForgeConfigSpec.ConfigValue<String> OUTPUT_DIR;

    static {
        ForgeConfigSpec.Builder b = new ForgeConfigSpec.Builder();

        b.push("video");
        FPS = b.comment("録画のフレームレート(fps)。")
                .defineInRange("fps", 60, 1, 120);
        OUTPUT_HEIGHT = b.comment("出力動画の高さ(px)。0=ゲーム画面と同じ解像度。4Kなど高解像度で重い場合は 1440 や 1080 に下げてください。")
                .defineInRange("outputHeight", 0, 0, 4320);
        ENCODER = b.comment("エンコーダ。auto=使えるGPUエンコーダを自動選択(NVENC→AMF→QSV→x264)。nvenc/amf/qsv/x264で固定も可。")
                .defineInList("encoder", "auto", List.of("auto", "nvenc", "amf", "qsv", "x264"));
        QUALITY = b.comment("画質(小さいほど高画質・大容量)。14=ほぼ劣化なし / 18=高画質(標準) / 23=軽量。")
                .defineInRange("quality", 18, 10, 35);
        X264_PRESET = b.comment("x264(CPUエンコード)使用時のプリセット。遅いほど高圧縮ですがCPU負荷が上がります。")
                .defineInList("x264Preset", "veryfast",
                        List.of("ultrafast", "superfast", "veryfast", "faster", "fast", "medium"));
        b.pop();

        b.push("ffmpeg");
        FFMPEG_PATH = b.comment("ffmpegの実行ファイルのパス。空欄なら 自動(ゲームフォルダ内 → PATH → 自動ダウンロード)。")
                .define("ffmpegPath", "");
        AUTO_DOWNLOAD = b.comment("ffmpegが見つからないとき、初回の録画前に自動でダウンロードする。")
                .define("autoDownloadFfmpeg", true);
        b.pop();

        b.push("audio");
        RECORD_AUDIO = b.comment("ゲーム音を録音して、動画に含める。")
                .define("recordAudio", true);
        b.pop();

        b.push("general");
        OUTPUT_DIR = b.comment("保存先フォルダ。空欄ならゲームフォルダ内の recordings フォルダ。")
                .define("outputDir", "");
        SHOW_HUD_INDICATOR = b.comment("画面左上に「REC」を表示する（動画にも映り込みます）。ウィンドウタイトルには常に表示されます。")
                .define("showHudIndicator", false);
        b.pop();

        SPEC = b.build();
    }

    private RecorderConfig() {
    }
}
