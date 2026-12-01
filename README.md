# View Recorder (マイクラ視点録画mod)

Minecraft **1.20.1 / Forge 47.4.28** 用のクライアント専用mod。プレイヤー視点を **キー1つで、ゲーム画面そのままの画質・音で録画** します。

## 使い方

1. GitHub の **Actions → 最新の実行 → Artifacts** から `viewrecorder-jar` をダウンロードして解凍する。
2. Forge 1.20.1 を導入した上で、`viewrecorder-1.0.0.jar` を `mods` フォルダに入れる（サーバー側には不要）。
3. ゲーム内で **F9** を押す。
   - **初回だけ**「録画の準備」が走ります（ffmpegの自動ダウンロード＋使えるエンコーダの確認。ダウンロードは約100〜200MB）。チャットに「準備完了」と出たら、もう一度 F9 で録画開始。
   - 以降は F9 で開始/停止。キーは「オプション → 操作設定 → View Recorder」で変更可能。
   - **F8** でゲーム内の録画設定画面（出力解像度）を開けます（Modsメニューの設定ボタンからも開けます）。変更はすぐ保存され、次の録画から反映されます。
4. 停止すると数秒で仕上がり、チャットに保存先が表示されます。

保存先（初期値）: `<ゲームフォルダ>/recordings/viewrecorder-YYYYMMDD-HHMMSS.mp4`（映像＋音声が1つのMP4）

録画中はウィンドウタイトルに `● REC mm:ss` が表示されます（動画には映りません）。

## 画質・負荷の仕組み

- **GPUエンコード**: NVIDIA(NVENC) / AMD(AMF) / Intel(QSV) を実際に試して使えるものを自動選択。どれも使えなければCPUのx264。録画中にリアルタイムでMP4へ書き出すので、**停止後の待ち時間はほぼありません**。
- **ゲームを重くしない画面取得**: GPU側で縮小・上下反転し、非同期転送(PBO)で読み出します。
- **一定fps(既定60)・実時間どおりの長さ**: 処理が間に合わないフレームは直前の絵で補い、映像と音声のずれを防ぎます。
- **色**: BT.709で変換してタグ付けするので、再生ソフトで色がずれません。
- **画質**: 既定は高画質(`quality=18`)。ほぼ無劣化にしたい場合は 14 に。

## 音声（実音の直接録音）

マイクラの音を、**実際に鳴っている音そのまま**（残響・距離減衰・HRTF・ループ音を含む）録音します。仕組み: ゲーム起動時にサウンドの出力先をOpenAL Softの「ループバックデバイス」へ付け替え、ミックスされた音を (1) 本来の出力デバイスへ再生しつつ (2) 録画中はファイルへ保存します。

- 再生側の遅延が少し増えます（既定で約60ms）。`relayBufferMs` で調整できます。
- 付け替えに失敗した場合は自動でバニラの動作に戻り、録音は「再生記録からの再構成方式」になります（開始メッセージの「音声:」で分かります）。
- **音が出ない／途切れる場合**は、設定の `captureRealAudio = false` にしてゲームを再起動してください。

## 設定

初回起動後に `config/viewrecorder-client.toml` が作られます。

| 項目 | 意味 |
|---|---|
| `video.fps` | フレームレート（既定60） |
| `video.outputHeight` | 出力の高さ。0=ゲーム画面と同じ。4Kで重いときは 1440/1080 に（**F8のゲーム内画面でも変更可**） |
| `video.encoder` | auto / nvenc / amf / qsv / x264 |
| `video.quality` | 小さいほど高画質（14〜23 が目安） |
| `ffmpeg.ffmpegPath` / `autoDownloadFfmpeg` | 自前のffmpegを使う / 自動ダウンロードの有無 |
| `audio.recordAudio` | 音声の録音 |
| `audio.captureRealAudio` | 実音の直接録音（変更は再起動後に反映） |
| `general.outputDir` | 保存先 |
| `general.showHudIndicator` | 画面左上に「REC」を表示（動画にも映ります） |

ffmpegは `<ゲームフォルダ>/viewrecorder/ffmpeg/` に保存されます。Windows/Linuxは自動取得に対応。macOSは `brew install ffmpeg` の上、PATHに置くか `ffmpegPath` を指定してください。

## 注意

- 録画中にウィンドウサイズを変えても動画のサイズは一定です（縦横比を保って黒帯が入ります）。
- 4K/60fpsは負荷が大きいので、足りない場合は `outputHeight` を下げてください。
- ffmpegはGPL/LGPLのビルドをダウンロードして別プロセスで使用します（modには同梱していません）。

## 開発

- Java 17 / Forge MDK 1.20.1-47.4.28 / Gradle 8.1.1（`./gradlew` を使用）/ Mixin 0.8.5
- push すると GitHub Actions が `./gradlew build` を実行し、`build/libs/*.jar`（reobf済み）をartifactに保存します。
- リリース: `mod_version`（`gradle.properties`）を上げて `v1.0.0` のようなタグをpushすると、jarが添付されたReleaseが作られます。

## ライセンス

MIT
