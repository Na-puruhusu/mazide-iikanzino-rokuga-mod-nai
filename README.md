# View Recorder (マイクラ視点録画mod)

Minecraft **1.20.1 / Forge 47.4.28** 用のクライアント専用mod。プレイヤー視点を **キー1つで録画** できます。

## 使い方

1. GitHub の **Actions → 最新の実行 → Artifacts** から `viewrecorder-jar` をダウンロードして解凍する。
2. Forge 1.20.1 を導入した上で、`viewrecorder-1.0.0.jar` を `mods` フォルダに入れる（サーバー側には不要）。
3. ゲーム内で **F9** を押すと録画開始、もう一度押すと停止。キーは「オプション → 操作設定 → View Recorder」で変更可能。
4. 停止すると自動で書き出しが始まり、チャットに進捗・保存先が表示される。

保存先（初期値）: `<ゲームフォルダ>/recordings/`
- `viewrecorder-YYYYMMDD-HHMMSS.mp4` … 映像（ゲーム画面と同じ解像度）
- `viewrecorder-YYYYMMDD-HHMMSS.wav` … ゲーム音

録画中はウィンドウタイトルに `● REC mm:ss` が表示されます（動画には映りません）。

## 仕組みと注意点

- **映像**: 描画が終わるたびに画面を読み取り、一時フォルダへJPEG保存（既定60fps）。停止後に一定fpsへ並べ直して、純JavaのH.264エンコーダ(JCodec)でMP4に書き出します。ffmpegなどの外部ソフトは不要です。
  - 書き出しは実時間より **長くかかります**（高解像度・長時間ほど）。録画中の一時ファイルはゲームフォルダ内の `recordings/.frames-*` に置かれ、書き出し後に削除されます。
  - PCやゲームの負荷でフレームが間に合わない場合は一部のフレームを飛ばしますが、動画の長さ・速度は実時間どおりになります。
  - 録画中にウィンドウサイズを変えると（全画面切替含む）、サイズの違うフレームは記録されません。
- **音声**: マイクラが実際に出力した音を直接取り込むのではなく、再生された効果音/BGMの記録から **音を再構成してミックス** します。タイミング・音量・ピッチ・距離減衰・左右の定位は再現しますが、実際の音と完全には一致しません（残響・ドップラー・ループ音の停止などは未対応）。
  - 映像と音声は別ファイルです。動画編集ソフトで重ねるか、ffmpegなどで結合してください。
    `ffmpeg -i video.mp4 -i audio.wav -c:v copy -c:a aac out.mp4`

## 設定

初回起動後に `config/viewrecorder-client.toml` が作られます（fps、JPEG画質、保存先、音声のON/OFF、画面左上の「REC」表示など）。

## 開発

- Java 17 / Forge MDK 1.20.1-47.4.28 / Gradle 8.1.1（`./gradlew` を使用）
- ビルド: push すると GitHub Actions が `./gradlew build` を実行し、`build/libs/*.jar`（reobf済み）をartifactに保存します。
- リリース: `mod_version`（`gradle.properties`）を上げて `v1.0.0` のようなタグをpushすると、jarが添付されたReleaseが作られます。

## ライセンス

MIT。MP4書き出しに [JCodec](https://github.com/jcodec/jcodec)（BSD-2-Clause）を同梱しています。
