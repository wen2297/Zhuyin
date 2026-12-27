# 九宮格注音輸入法 (Zhuyin9GridIME)

參考 **0c 鍵盤 / Microsoft SwiftKey** 低撞音聲韻混編設計的 Android 繁體中文九宮格注音輸入法，支援 **6 套九宮格分組即時切換**、**DAG + Viterbi Beam Search 連續輸入**、**五聲常駐橫列**、**左側直向讀音篩選欄**、**自動／手動切字模式**、**四向滑動（Flick）＋長按單符鎖定**、**按需 AI 工具列**，以及 Android 15 / 小米 HyperOS 系統欄防重疊適配。

## 內建 6 套九宮格分組（37 注音完整覆蓋，可即時切換）
0. **極致低撞音 11 組**：數學最佳化聲韻混編，單音節最大同碼撞音 ≤ 3
1. **HTC / 觸寶 11 組（同 SwiftKey，預設）**：`ㄅㄉㄚ | ㄍㄐㄞ | ㄓㄗㄢㄦ` / `ㄆㄊㄛ | ㄎㄑㄟ | ㄔㄘㄣㄧ` / `ㄇㄋㄜ | ㄏㄒㄠㄡ | ㄕㄙㄤㄨ` / `ㄈㄌㄝ | 空格 | ㄖㄥㄩ`
2. **11 組改良・輕度**：對調 `ㄟ` / `ㄠ` 降低常見韻母撞音
3. **11 組改良・中度**：進一步分散 `ㄆ` / `ㄨ` 平衡聲母與介音
4. **三星式改良（10 組）**：`ㄅㄉㄚ | ㄍㄐㄞㄛ | ㄓㄗㄢㄦ` / `ㄆㄊㄧ | ㄎㄑㄟㄨ | ㄔㄘㄣ` / `ㄇㄋㄜㄝ | ㄏㄒㄠㄩ | ㄕㄙㄤㄥ` / `ㄈㄌㄡㄖ | 空格 | ☺`
5. **傳統 10 組**：經典 `ㄅㄆㄇㄈ` 順序分組

## 介面與操作特色
- **頂部單條候選列（44dp）**：左側 `✨` 按需 AI 鍵、中間以細線 `|` 分隔的 18sp 無框線候選詞、右側 `☺` 表情快捷。
- **五聲常駐橫列（可開關）**：`ˉ一`、`ˊ二`、`ˇ三`、`ˋ四`、`˙輕`，一鍵鎖定聲調與音節邊界。
- **主鍵盤 5 欄 × 4 排**：
  - 左欄未組字為 `123 / #@& / 。， / 中/英`，組字中自動切換為**直向可捲動讀音篩選欄**。
  - 中間 3 × 4 純白圓角主鍵（8dp 圓角＋微弱底部陰影，移除多餘數字標記）。
  - 右欄為 `⌫`（長按連刪）、`重輸`（清空後可再點 `復原`）、`不限`（取消聲調篩選或手動斷音）、`↵`（動態動作鍵）。

## 建置與自動發佈
```bash
./gradlew testDebugUnitTest lintDebug assembleDebug --stacktrace
```
推送後由 GitHub Actions 自動執行測試、Lint、編譯並發佈 APK 至 GitHub
Releases。`versionCode` 預設為 `1000 + git commit 數`（可用環境變數
`ZHUYIN_VERSION_CODE` 覆寫），確保每次發佈可正常升級安裝。

### 簽章
簽章金鑰與密碼**不放在倉庫裡**。本機建置把 keystore 放在
`keystore/local-dev.jks`（已被 .gitignore 排除），密碼用環境變數
`ZHUYIN_KEYSTORE_PASS` / `ZHUYIN_KEY_ALIAS` / `ZHUYIN_KEY_PASS`，或寫在
git-ignored 的 `local.properties`（`keystore.password` / `keystore.alias` /
`keystore.keyPassword`）。CI 則用 GitHub Secrets 同名變數加
`ZHUYIN_KEYSTORE_BASE64`。未設定簽章時 debug build 用預設 debug 金鑰，
release build 產出未簽章 APK 並警告，Actions 會改發 debug APK 並在
Release 說明標示。

## 授權
本專案以 LGPL-3.0-or-later 授權（見 [LICENSE](LICENSE)）。內建詞庫衍生
自 libchewing（LGPL-2.1-or-later）與 rime-essay（LGPL-3.0）開放資料，
來源與使用方式見 [NOTICE.md](NOTICE.md)。
