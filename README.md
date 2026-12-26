# 九宮格注音輸入法 (Zhuyin9GridIME)

台灣標準九宮格排列 Android 繁體中文注音輸入法（IME），支援單擊 T9 模糊連打、長按彈出精準選符、頂部雙候選列（讀音篩選列＋候選字詞列）、聲調篩選、使用者選字詞頻記憶、淺／深色模式自適應與觸覺震動回饋。

## 技術規格
- **套件名稱**：`com.zhuyin9grid.ime`
- **語言與建置**：Kotlin 2.0.21、AGP 8.7.3、Gradle 8.11.1 (Kotlin DSL)
- **SDK**：`minSdk = 26`、`compileSdk = 35`、`targetSdk = 35`
- **UI**：Material 3 DayNight (`Theme.Material3.DayNight.NoActionBar`)

## 台灣標準九宮格鍵位
- `1`: `ㄅㄆㄇㄈ`、`2`: `ㄉㄊㄋㄌ`、`3`: `ㄍㄎㄏ`
- `4`: `ㄐㄑㄒ`、`5`: `ㄓㄔㄕㄖ`、`6`: `ㄗㄘㄙ`
- `7`: `ㄚㄛㄜㄝ`、`8`: `ㄞㄟㄠㄡ`、`9`: `ㄢㄣㄤㄥ`
- `0`: `ㄧㄨㄩㄦ`

## 建置與測試
```bash
./gradlew testDebugUnitTest lintDebug assembleDebug --stacktrace
```
Debug APK 輸出路徑：`app/build/outputs/apk/debug/app-debug.apk`。

## 詞庫來源與授權
`app/src/main/assets/zhuyin_dict.tsv` 透過 `scripts/build_zhuyin_dict.py` 由開源 [chewing/libchewing-data](https://github.com/chewing/libchewing-data)（`LGPL-2.1-or-later`）轉換產生，包含 18,728 個不重複繁體單字與 45,000 筆常用詞彙（總計 71,060 筆）。
