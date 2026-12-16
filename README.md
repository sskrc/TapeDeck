# TapeDeck — カセットデッキ風プレーヤー（Walkman / Android 4.1 向け）

対象: Sony Walkman（Android 4.1.1 / API 16 / armeabi-v7a / 480×854）。外部ライブラリなし・Gradle なし。

## スクリーンショット

| NORMAL (Type I) | HIGH (Type II) | METAL (Type IV) |
|:---:|:---:|:---:|
| <img src="docs/screenshots/deck-normal.png" width="250"> | <img src="docs/screenshots/deck-high.png" width="250"> | <img src="docs/screenshots/deck-metal.png" width="250"> |

| テープなし | ラック（YouTube 検索） |
|:---:|:---:|
| <img src="docs/screenshots/deck-empty.png" width="250"> | <img src="docs/screenshots/rack-youtube.png" width="250"> |

※ Android 10 以降向けビルド（Nubia Z80 Ultra / Android 16）で撮影。

## ビルドとインストール

```powershell
.\build.ps1            # TapeDeck.apk を作成
.\build.ps1 -Install   # 作成して adb install -r
```

`aapt2 → javac (--release 8) → API16 チェック (tools/apicheck.py) → d8 → zipalign → apksigner` の順に実行します。
API チェックは、Android 4.1 にない API が混ざるとビルドを止めます。

## 機能

- **カセットデッキ画面**: 画面全体を Canvas で描画。リールが回り、テープの巻き量は再生位置に応じて変わります。ほかに LCD、ドラム式カウンター、VU メーター（L/R）、ピアノキー（⏏ ◀◀ ▶ ❚❚ ■ ▶▶）。
  - ◀◀ / ▶▶ を長押しすると巻き戻し / 早送り、短く押すと前 / 次の曲へ移ります。
- **テープポジション切替（NORMAL / HIGH / METAL）**: カセットの見た目とエフェクトの特性が同時に切り替わります。
  - Type I: ベージュのシェル、橙と赤の帯
  - Type II: 黒いシェル、銀のラベル、CrO₂ の帯
  - Type IV: 透明なシェル、黒と金のラベル
  - 検出孔の数もポジションごとに変わります。
- **テープエフェクト**: EffeTune（MIT）の Cassette Artifacts を Java に移植しました。
  - 信号の流れ: 録音レベル → Dolby B/C エンコード → 3180µs ブースト → プリエンファシス → 磁気飽和 → バイアス / コーティング損失 → ドロップアウト → ワウ・フラッター + アジマス → ヘッドバンプ → ポストエンファシス → ヒス・変調ノイズ → Dolby デコード
  - つまみ: REC LEVEL / BIAS / WOW/FLUT / HISS / DROPOUT / AZIMUTH。ダブルタップで初期値に戻ります。
  - スイッチ: NR（OFF / B / C）と DECK（携帯機 / 据え置き / Hi-Fi）。
  - 再生開始時と停止時は、モーターの立ち上がりと減速を再現します（ピッチが変わる）。
- **入力**: MediaExtractor + MediaCodec で、MP3 / AAC・M4A / OGG / FLAC / WAV / AMR / 3GP を再生します。
  - 動画（MP4 / 3GP / WebM など）は音声トラックだけを再生します。
  - 本体が音声ファイル・動画ファイルとして扱うものは「開く」から受け取れます。
- **YouTube**: vivi-music（GPL-3.0）の再生部分を Java に移植しました。
  - 検索: YouTube Music の InnerTube API（WEB_REMIX）を使い、結果はカセットラックに並びます。
  - ストリームの取得: ANDROID_VR → IOS → VISIONOS … の順に試し、最後に成功したものを次回は最初に使います。
  - Android 4.1 には Opus のデコーダーがないため、AAC（itag 140/139/18）だけを選びます。
  - 再生: fragmented MP4 を自前で読み、ダウンロードしながら再生します。キャッシュは最大 12 曲分です。
  - 通信: TLS 1.2 を有効にし、Google のルート証明書（assets/roots.pem）を同梱しています。

## 制限

- **WMA / WMV の音声**: 本体の WMA デコーダーは MediaCodec から使えません（configure が -1010 を返す）。
  - そのため MediaPlayer で再生し、テープエフェクトはかかりません。LCD 右上には「DIRECT」と表示されます。
- YouTube のクライアント偽装は、YouTube 側の変更で使えなくなることがあります（vivi-music 本家も同じです）。

## ライセンス

YouTube 部分は vivi-music（GPL-3.0）からの移植なので、このアプリ全体も GPL-3.0 として扱ってください。
テープエフェクトのアルゴリズムは EffeTune（MIT, © Yoshiyuki Kobayashi）を参考にしています。

## ビルドの種類

| ビルド | 対象 | コマンド | 出力 |
|---|---|---|---|
| 旧版 | Android 4.1〜 (minSdk 16 / targetSdk 16) | `.\build.ps1` | `TapeDeck.apk` |
| 新版 | Android 10〜 (minSdk 29 / targetSdk 35) | `.\build.ps1 -Modern` | `TapeDeck-modern.apk` |

`-Install -Device <シリアル>` を付けると adb でインストールします。
機種ごとの違いは `src-legacy/` と `src-modern/` の `Compat.java` にまとめています
(実行時の権限、通知チャンネル、mediaPlayback 型のフォアグラウンドサービス、画面端の余白、標準の TLS)。
旧版を Android 14 以降に入れる場合は `adb install --bypass-low-target-sdk-block` が必要です。
