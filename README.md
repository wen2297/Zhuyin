# 九宮格注音輸入法 (Zhuyin9GridIME)

台灣標準九宮格排列 Android 繁體中文注音輸入法（IME），內建 **DAG + Viterbi Beam Search** 防撞音連續輸入引擎、**416 合法國語音節表 + 10 路 Trie 索引**、**聲調硬錨點**、**四向滑動（Flick）與長按選符**、**逐步選字**、**Unigram / Bigram 個人學習**、**按需 AI 工具列**（`整句校正` / `語氣潤飾` / `中翻英` / `英翻中`）、Android 15 全面屏手勢列防遮擋與輸入框情境自動適配。

## 技術規格
- **套件名稱**：`com.zhuyin9grid.ime`
- **語言與建置**：Kotlin 2.0.21、AGP 8.7.3、Gradle 8.11.1 (Kotlin DSL)
- **SDK**：`minSdk = 26`、`compileSdk = 35`、`targetSdk = 35`
- **依賴**：`androidx.core:core-ktx`、`androidx.appcompat:appcompat`、`com.google.android.material:material`、`org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0`、`com.squareup.okhttp3:okhttp:4.12.0`
- **UI**：Material 3 DayNight (`Theme.Material3.DayNight.NoActionBar`)

## 台灣標準九宮格鍵位與防撞音手勢
- `1`: `ㄅㄆㄇㄈ`、`2`: `ㄉㄊㄋㄌ`、`3`: `ㄍㄎㄏ`
- `4`: `ㄐㄑㄒ`、`5`: `ㄓㄔㄕㄖ`、`6`: `ㄗㄘㄙ`
- `7`: `ㄚㄛㄜㄝ`、`8`: `ㄞㄟㄠㄡ`、`9`: `ㄢㄣㄤㄥ`
- `0`: `ㄧㄨㄩㄦ`
- **單擊**：T9 模糊連打，透過 DAG + Viterbi 自動斷詞組句。
- **滑動（左／上／右／下 Flick）或長按**：直接鎖定該鍵單一注音符號防撞音。
- **聲調鍵（`ˊ ˇ ˋ ˙` 或空白鍵一聲）**：設為聲調硬錨點與音節邊界，可接著繼續連打下一字。

## 按需 AI 工具列
平常打字**零連網、零延遲**。僅於點擊鍵盤左上角「`✨ AI`」展開快捷列（`整句校正`、`語氣潤飾`、`中翻英`、`英翻中`）時，才透過 OkHttp + Coroutines 背景呼叫您在設定頁配置的 **Gemini REST API**（預設 `gemini-2.5-flash-lite`）或 **OpenAI 相容 Endpoint**，結果預覽顯示於候選列，點選即一鍵替換原文。API Key 僅儲存在本機私有 `SharedPreferences`。

## 建置、簽名與發佈
本機開發簽名檔為 `keystore/local-dev.jks`（已排除於 `.gitignore`），確保改版覆蓋安裝不遺失個人詞頻。推送至 `main` / `zhuyin-9grid-ime` 或 `v*` tag 時，GitHub Actions 會自動執行測試、Lint、編譯並將 `Zhuyin9GridIME-debug.apk` 發佈至 GitHub Releases。

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug --stacktrace
```

## 詞庫來源與授權
`app/src/main/assets/zhuyin_dict.tsv` 透過 `scripts/build_zhuyin_dict.py` 由開源 `libchewing` 繁體注音詞庫（`LGPL-2.1-or-later`）轉換產生，包含 18,728 個不重複繁體單字與 45,000 筆常用詞彙（總計 71,060 筆）。
