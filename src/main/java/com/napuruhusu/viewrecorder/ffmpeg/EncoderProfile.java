package com.napuruhusu.viewrecorder.ffmpeg;

import java.util.ArrayList;
import java.util.List;

/**
 * ffmpegに渡すエンコーダ設定。Minecraftには依存しない。
 *
 * @param id        "nvenc" / "amf" / "qsv" / "x264"
 * @param label     表示名
 * @param codecArgs 映像コーデック指定の引数
 */
public record EncoderProfile(String id, String label, List<String> codecArgs) {

    /** 自動選択時に試す順番（GPUエンコードを優先し、最後にCPUのx264）。 */
    public static final List<String> AUTO_ORDER = List.of("nvenc", "amf", "qsv", "x264");

    /** RGB→YUV変換をBT.709で行い、再生側が色を取り違えないようにタグも付ける。 */
    public static final List<String> COLOR_FILTER = List.of(
            "-vf", "scale=out_color_matrix=bt709:out_range=tv,format=yuv420p");
    public static final List<String> COLOR_TAGS = List.of(
            "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709", "-color_range", "tv");

    /**
     * @param quality    画質(小さいほど高画質)。おおむね 14(ほぼ無劣化) ～ 28(軽量)
     * @param x264Preset x264のプリセット(CPUエンコード時のみ)
     * @param fps        フレームレート(キーフレーム間隔の計算用)
     */
    public static EncoderProfile of(String id, int quality, String x264Preset, int fps) {
        List<String> a = new ArrayList<>();
        String label;
        int gop = Math.max(1, fps * 2);
        switch (id) {
            case "nvenc" -> {
                label = "NVIDIA NVENC";
                a.addAll(List.of("-c:v", "h264_nvenc", "-preset", "p5", "-tune", "hq", "-rc", "vbr",
                        "-cq", String.valueOf(quality), "-b:v", "0", "-profile:v", "high"));
            }
            case "amf" -> {
                label = "AMD AMF";
                a.addAll(List.of("-c:v", "h264_amf", "-usage", "transcoding", "-quality", "quality", "-rc", "cqp",
                        "-qp_i", String.valueOf(quality), "-qp_p", String.valueOf(quality + 2), "-profile:v", "high"));
            }
            case "qsv" -> {
                label = "Intel Quick Sync";
                a.addAll(List.of("-c:v", "h264_qsv", "-preset", "medium",
                        "-global_quality", String.valueOf(quality), "-profile:v", "high"));
            }
            default -> {
                id = "x264";
                label = "x264 (CPU)";
                a.addAll(List.of("-c:v", "libx264", "-preset", x264Preset,
                        "-crf", String.valueOf(quality), "-profile:v", "high"));
            }
        }
        a.addAll(List.of("-g", String.valueOf(gop)));
        a.addAll(COLOR_TAGS);
        return new EncoderProfile(id, label, List.copyOf(a));
    }
}
