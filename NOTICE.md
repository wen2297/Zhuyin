# 授權與第三方資料來源聲明 (License & Third-Party Notices)

## 本專案授權

Zhuyin9GridIME 本專案程式碼以 **GNU Lesser General Public License v3.0 or
later (LGPL-3.0-or-later)** 授權，完整條款見 [LICENSE](LICENSE)
（LGPL-3.0 條款併入 GPL-3.0 條款，GPL 全文見
<https://www.gnu.org/licenses/gpl-3.0.txt>）。

## 詞庫資料來源（assets/zhuyin_dict.db）

內建詞庫由 `scripts/build_zhuyin_dict.py` 從下列開放資料建置、加權與
轉換為 SQLite 格式，屬於衍生資料，散布時依各來源授權辦理：

### libchewing（新酷音）詞庫

- 來源：<https://github.com/chewing/libchewing> 的 `data/tsi.src` 與
  `data/phone.cin`（備援：<https://github.com/chewing/libchewing-data>
  的 `dict/chewing/tsi.csv`、`word.csv`）
- 著作權：libchewing Core Team and contributors
- 授權：**GNU Lesser General Public License v2.1 or later
  (LGPL-2.1-or-later)**
- 本專案的使用方式：取詞條與注音讀音為詞庫基礎，重新排序、加權並
  轉換格式；未使用 libchewing 程式碼。對應原始資料可由上列連結取得，
  建置腳本即本倉庫的 `scripts/build_zhuyin_dict.py`。

### rime-essay（八股文）詞頻

- 來源：<https://github.com/rime/rime-essay> 的 `essay.txt`
- 著作權：Rime Developers（GONG Chen 等）
- 授權：**GNU Lesser General Public License v3.0 (LGPL-3.0)**
- 本專案的使用方式：僅取詞頻數字對既有詞條加權，未整包收錄
  essay.txt 原文。

### 語料 bigram（assets/bigrams.tsv）

由 `scripts/build_bigram.py` 從上列內建詞庫本身衍生（多字詞條拆分
為詞庫內詞彙的相鄰搭配，PMI 加權），未引入新的外部語料；授權
隨詞庫來源（LGPL）辦理。

### 本專案自加資料

台灣口語／LINE 常用短語等自加詞條（見建置腳本）由本專案作者加入，
隨本專案以 LGPL-3.0-or-later 授權。

## 其他第三方元件

- AndroidX、Material Components、Kotlin Coroutines：Apache License 2.0
- Google ML Kit Translate：Google ML Kit 服務條款
  （<https://developers.google.com/ml-kit/terms>）；翻譯模型於裝置端
  下載執行，輸入法本身不傳送打字內容至伺服器。

## 簽章說明

Release 簽章金鑰與密碼不存放在本倉庫。建置時由環境變數
`ZHUYIN_KEYSTORE_PATH` / `ZHUYIN_KEYSTORE_PASS` / `ZHUYIN_KEY_ALIAS` /
`ZHUYIN_KEY_PASS`，或 git-ignored 的 `local.properties`
（`keystore.path` / `keystore.password` / `keystore.alias` /
`keystore.keyPassword`）提供。未設定時 debug build 使用預設 debug
金鑰，release build 產出未簽章 APK 並在建置 log 警告。
