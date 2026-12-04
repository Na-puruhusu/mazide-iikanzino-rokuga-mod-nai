package com.napuruhusu.viewrecorder.ffmpeg;

import java.util.ArrayList;
import java.util.List;

/**
 * ffmpegに渡すエンコーダ設定。Minecraftには依存しない。
 *
 * @param id         "nvenc" / "amf" / "qsv" / "x264"
 * @param label      表示名
 * @param chroma444  4:4:4(色情報を間引かない)ならtrue、4:2:0ならfalse
 * @param filterArgs 色変換のフィルタ指定の引数
 * @param codecArgs  映像コーデック指定の引数
 */
public record EncoderProfile(String id, String label, boolean chroma444, List<String> filterArgs,
                             List<String> codecArgs) {

    /** 自動選択時に試す順番（GPUエンコードを優先し、最後にCPUのx264）。 */
    public static final List<String> AUTO_ORDER = List.of("nvenc", "amf", "qsv", "x264");

    public static final List<String> COLOR_TAGS = List.of(
            "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709", "-color_range", "tv");

    /** H.264で4:4:4に対応しているエンコーダ（AMF・QSVのH.264は4:2:0のみ）。 */
    public static boolean supports444(String id) {
        return "nvenc".equals(id) || "x264".equals(id);
    }

    /** 指定のクロマ方式で使えるエンコーダを、試す順に並べる。choice="auto"以外ならそれを先頭に。 */
    public static List<String> candidates(String choice, boolean chroma444) {
        List<String> order = new ArrayList<>();
        if (!"auto".equals(choice) && (!chroma444 || supports444(choice))) {
            order.add(choice);
        }
        for (String id : AUTO_ORDER) {
            if (!order.contains(id) && (!chroma444 || supports444(id))) {
                order.add(id);
            }
        }
        return order;
    }

    /** 変換後のピクセル形式名。 */
    public String pixelFormat() {
        return chroma444 ? "yuv444p" : "yuv420p";
    }

    /**
     * @param quality    画質(小さいほど高画質)。おおむね 14(ほぼ無劣化) ～ 28(軽量)
     * @param x264Preset x264のプリセット(CPUエンコード時のみ)
     * @param fps        フレームレート(キーフレーム間隔の計算用)
     * @param chroma444  4:4:4で録画するか（supports444でないエンコーダでは4:2:0になる）
     */
    public static EncoderProfile of(String id, int quality, String x264Preset, int fps, boolean chroma444) {
        boolean c444 = chroma444 && supports444(id);
        List<String> a = new ArrayList<>();
        String label;
        int gop = Math.max(1, fps * 2);
        switch (id) {
            case "nvenc" -> {
                label = "NVIDIA NVENC";
                a.addAll(List.of("-c:v", "h264_nvenc", "-preset", "p5", "-tune", "hq", "-rc", "vbr",
                        "-cq", String.valueOf(quality), "-b:v", "0", "-profile:v", c444 ? "high444p" : "high"));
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
                        "-crf", String.valueOf(quality), "-profile:v", c444 ? "high444" : "high"));
            }
        }
        a.addAll(List.of("-g", String.valueOf(gop)));
        a.addAll(COLOR_TAGS);

        // RGB→YUV変換はBT.709で、変換精度を上げる指定つき。4:2:0では色の輪郭がにじむため、可能なら4:4:4にする。
        String pix = c444 ? "yuv444p" : "yuv420p";
        List<String> filter = List.of("-vf",
                "scale=out_color_matrix=bt709:out_range=tv:flags=lanczos+accurate_rnd+full_chroma_int,format=" + pix);
        return new EncoderProfile(id, label, c444, filter, List.copyOf(a));
    }
}
