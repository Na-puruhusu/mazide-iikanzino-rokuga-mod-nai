package com.napuruhusu.viewrecorder.ffmpeg;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * ffmpegの探索・自動ダウンロード・使えるエンコーダの判定。Minecraftには依存しない。
 */
public final class FfmpegManager {
    /** 準備が済んだ結果。 */
    public record Prepared(Path ffmpeg, String encoderId, String encoderLabel, boolean chroma444) {
    }

    private static final String BTBN = "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/";

    private FfmpegManager() {
    }

    // ---------------------------------------------------------------- 準備(探索→取得→エンコーダ判定)

    /**
     * ffmpegを用意し、使えるエンコーダを決める（時間がかかるのでバックグラウンドで呼ぶこと）。
     *
     * @param configuredPath 設定で指定されたffmpegのパス(空なら自動)
     * @param cacheDir       自動ダウンロードの保存先
     * @param allowDownload  見つからない場合に自動ダウンロードするか
     * @param encoderChoice  "auto" / "nvenc" / "amf" / "qsv" / "x264"
     * @param chroma444      4:4:4(色のにじみなし)で録画するか。falseなら4:2:0(互換性重視)
     * @param quality        画質
     * @param x264Preset     x264のプリセット
     * @param fps            フレームレート
     * @param downloadPercent ダウンロード進捗(0-100)の通知先
     * @param log            ログ出力先
     */
    public static Prepared prepare(String configuredPath, Path cacheDir, boolean allowDownload, String encoderChoice,
                                   boolean chroma444, int quality, String x264Preset, int fps,
                                   IntConsumer downloadPercent, Consumer<String> log) throws IOException, InterruptedException {
        Path ffmpeg = locate(configuredPath, cacheDir, log);
        if (ffmpeg == null) {
            if (!allowDownload) {
                throw new IOException("ffmpeg が見つかりません。設定で ffmpegPath を指定するか、autoDownloadFfmpeg を有効にしてください。");
            }
            ffmpeg = download(cacheDir, downloadPercent, log);
        }

        for (String id : EncoderProfile.candidates(encoderChoice, chroma444)) {
            EncoderProfile profile = EncoderProfile.of(id, quality, x264Preset, fps, chroma444);
            boolean ok = probe(ffmpeg, profile);
            log.accept("encoder probe: " + profile.id() + (profile.chroma444() ? " (4:4:4)" : " (4:2:0)")
                    + " -> " + (ok ? "OK" : "unavailable"));
            if (ok) {
                String label = profile.label() + (profile.chroma444() ? " 4:4:4" : " 4:2:0");
                return new Prepared(ffmpeg, profile.id(), label, profile.chroma444());
            }
        }
        throw new IOException("使用できるH.264エンコーダがありません（ffmpegの構成を確認してください）。");
    }

    /** 実際に極小の映像をエンコードしてみて、そのエンコーダが使えるかを調べる。 */
    public static boolean probe(Path ffmpeg, EncoderProfile profile) throws InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpeg.toString());
        cmd.addAll(List.of("-hide_banner", "-loglevel", "error", "-f", "lavfi",
                "-i", "color=black:s=320x240:r=30:d=0.4", "-vf", "format=" + profile.pixelFormat()));
        cmd.addAll(profile.codecArgs());
        cmd.addAll(List.of("-frames:v", "8", "-f", "null", "-"));
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            p.getOutputStream().close();
            Thread drain = new Thread(() -> {
                try {
                    p.getInputStream().readAllBytes();
                } catch (IOException ignored) {
                    // 無視
                }
            });
            drain.setDaemon(true);
            drain.start();
            if (!p.waitFor(20, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (IOException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- 探索

    /** 設定のパス → 自動ダウンロード済み → PATH の順に探す。見つからなければnull。 */
    public static Path locate(String configuredPath, Path cacheDir, Consumer<String> log) throws InterruptedException {
        List<Path> candidates = new ArrayList<>();
        if (configuredPath != null && !configuredPath.isBlank()) {
            candidates.add(Paths.get(configuredPath.trim()));
        }
        candidates.add(cacheDir.resolve(binaryName()));
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null) {
            for (String dir : pathEnv.split(java.io.File.pathSeparator)) {
                if (!dir.isBlank()) {
                    try {
                        candidates.add(Paths.get(dir.trim()).resolve(binaryName()));
                    } catch (RuntimeException ignored) {
                        // 不正なPATH要素は無視
                    }
                }
            }
        }
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate) && runs(candidate)) {
                log.accept("using ffmpeg: " + candidate);
                return candidate;
            }
        }
        return null;
    }

    private static boolean runs(Path ffmpeg) throws InterruptedException {
        try {
            Process p = new ProcessBuilder(ffmpeg.toString(), "-version").redirectErrorStream(true).start();
            p.getOutputStream().close();
            p.getInputStream().readAllBytes();
            return p.waitFor(15, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException e) {
            return false;
        }
    }

    private static String binaryName() {
        return isWindows() ? "ffmpeg.exe" : "ffmpeg";
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    // ---------------------------------------------------------------- ダウンロード

    private static Path download(Path cacheDir, IntConsumer percent, Consumer<String> log)
            throws IOException, InterruptedException {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        boolean arm = arch.contains("aarch64") || arch.contains("arm64");

        List<String> urls;
        boolean zip;
        if (os.contains("win")) {
            if (arm) {
                urls = List.of(BTBN + "ffmpeg-master-latest-winarm64-gpl.zip");
            } else {
                urls = List.of("https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip",
                        BTBN + "ffmpeg-master-latest-win64-gpl.zip");
            }
            zip = true;
        } else if (os.contains("linux")) {
            urls = List.of(BTBN + (arm ? "ffmpeg-master-latest-linuxarm64-gpl.tar.xz" : "ffmpeg-master-latest-linux64-gpl.tar.xz"));
            zip = false;
        } else {
            throw new IOException("このOSではffmpegの自動取得に対応していません。ffmpegをインストールして"
                    + "（例: brew install ffmpeg）、設定の ffmpegPath を指定してください。");
        }

        Files.createDirectories(cacheDir);
        IOException last = null;
        for (String url : urls) {
            Path archive = cacheDir.resolve("download.tmp");
            try {
                log.accept("downloading ffmpeg: " + url);
                fetch(url, archive, percent);
                Path result = zip ? extractZip(archive, cacheDir) : extractTar(archive, cacheDir);
                if (!runs(result)) {
                    throw new IOException("ダウンロードしたffmpegを実行できませんでした。");
                }
                return result;
            } catch (IOException e) {
                log.accept("download failed (" + url + "): " + e);
                last = e;
            } finally {
                Files.deleteIfExists(archive);
            }
        }
        throw last != null ? last : new IOException("ffmpegをダウンロードできませんでした。");
    }

    private static void fetch(String url, Path target, IntConsumer percent) throws IOException, InterruptedException {
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.ALWAYS)
                .proxy(ProxySelector.getDefault())
                .connectTimeout(Duration.ofSeconds(20))
                .build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", "ViewRecorder-Minecraft-Mod")
                .timeout(Duration.ofMinutes(30))
                .GET().build();
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            response.body().close();
            throw new IOException("HTTP " + response.statusCode());
        }
        long total = response.headers().firstValueAsLong("content-length").orElse(-1L);
        try (InputStream in = response.body(); OutputStream out = Files.newOutputStream(target)) {
            byte[] buffer = new byte[1 << 16];
            long done = 0;
            int lastPercent = -1;
            int n;
            while ((n = in.read(buffer)) > 0) {
                out.write(buffer, 0, n);
                done += n;
                if (total > 0) {
                    int p = (int) (done * 100 / total);
                    if (p / 10 != lastPercent / 10) {
                        lastPercent = p;
                        percent.accept(p);
                    }
                }
            }
        }
    }

    private static Path extractZip(Path archive, Path dir) throws IOException {
        Path out = dir.resolve(binaryName());
        try (ZipInputStream zin = new ZipInputStream(Files.newInputStream(archive))) {
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                String name = entry.getName().replace('\\', '/').toLowerCase(Locale.ROOT);
                if (!entry.isDirectory() && (name.endsWith("/bin/ffmpeg.exe") || name.equals("ffmpeg.exe"))) {
                    Files.copy(zin, out, StandardCopyOption.REPLACE_EXISTING);
                    return out;
                }
            }
        }
        throw new IOException("ダウンロードしたファイルにffmpeg.exeが含まれていません。");
    }

    private static Path extractTar(Path archive, Path dir) throws IOException, InterruptedException {
        Process p = new ProcessBuilder("tar", "-xJf", archive.toString(), "-C", dir.toString(),
                "--wildcards", "*/bin/ffmpeg", "--strip-components=2").redirectErrorStream(true).start();
        p.getOutputStream().close();
        String output = new String(p.getInputStream().readAllBytes());
        if (!p.waitFor(300, TimeUnit.SECONDS) || p.exitValue() != 0) {
            throw new IOException("tarでの展開に失敗しました: " + output);
        }
        Path out = dir.resolve("ffmpeg");
        if (!Files.isRegularFile(out)) {
            throw new IOException("ダウンロードしたファイルにffmpegが含まれていません。");
        }
        out.toFile().setExecutable(true);
        return out;
    }
}
