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

### McBopomofo（小麥注音）詞庫

- 來源：<https://github.com/openvanilla/McBopomofo> 的
  `Source/Data/BPMFMappings.txt` 與 `Source/Data/phrase.occ`
- 著作權：Copyright (c) 2011 and onwards OpenVanilla Project / McBopomofo contributors
- 授權：**MIT License**（<https://opensource.org/licenses/MIT>）
- 本專案的使用方式：透過 `scripts/merge_mcbopomofo.py` 以「小麥優先補缺＋
  台灣詞頻校準」模式併入 `app/src/main/assets/zhuyin_dict.db`，補齊原詞庫缺漏的
  台灣繁體詞彙並校準低估詞頻，同時保留既有詞庫條目與權重尺度。

### 語料 bigram（assets/bigrams.tsv）

兩部分合併（取較高分，`scripts/build_bigram.py` 可重現建置流程）：

1. **libchewing-data chewing_v4 真語料 bigram**：來源
   `dict/chewing_v4/bigram_p50.arpa`，經 0c-ime-data 專案整理為
   `bigram/chewing-v4.tsv`（release `bigram-20261019`，SHA-256
   `67fc25d67d002bb45421ba725d9f815df829adf521e1274f5248fa52916eecec`，
   已核對）。授權：**Creative Commons Attribution 4.0 (CC BY 4.0)**，
   署名 libchewing-data（新酷音詞庫）dict/chewing_v4，libchewing
   Core Team。本專案的使用方式：只保留兩詞都在內建詞庫內的詞對，
   以 P(詞|前詞) 換算 capped PMI 分數（0–4），每前詞上限 40 對、
   總量上限 30 萬對。CC BY 4.0 全文：
   <https://creativecommons.org/licenses/by/4.0/>
2. 內建詞庫本身衍生的搭配（多字詞條拆分，PMI 加權），授權隨
   詞庫來源（LGPL）辦理。

### 補充詞庫（assets/supplementary_lexicon.tsv）

成語、台灣口頭禪／網路用語、地名、食物、農事詞彙與專有名詞，
由本專案作者自編詞表與頻率（讀音依內建詞庫單字讀音組合、多音字
人工校正），隨本專案以 LGPL-3.0-or-later 授權。裝置端只新增內建
詞庫缺少的詞條，不覆寫既有詞頻。

### 本機神經模型（assets/model_vocab.tsv、model_emb_*.b64）

小型詞向量語言模型（context/candidate embedding 點積，dim 48，
int8 量化約 1.5 MB），由 `scripts/train_neural_model.py` 離線訓練，
推論完全在裝置本機（純 Kotlin，無雲端、無網路）。訓練資料：

- Tatoeba 中文句子（cmn）：**CC BY 2.0 FR**，署名 Tatoeba
  contributors（<https://tatoeba.org>）。以內建詞庫斷詞後取相鄰
  詞對訓練。
- libchewing-data chewing_v4 語料 bigram 統計：**CC BY 4.0**，
  署名同上節。

模型權重為上述資料的衍生統計，散布時保留本署名。個人學習資料
不參與模型訓練。

### 個人學習資料

使用者習慣詞、個人雙詞搭配與自訂短語儲存在裝置本機
（`user_lexicon.json`），並納入 Android Auto Backup：備份規則包含
該檔案與輸入法偏好設定（每台裝置專屬的拇指落點校正除外），會依
系統備份設定，經 Google Play 服務備份至使用者登入的 Google 帳號
雲端，也會在裝置轉移時一併移轉。輸入法本身不具 INTERNET 權限，
備份由 Android 系統執行，不經本專案伺服器；密碼欄位與要求無痕
學習（IME_FLAG_NO_PERSONALIZED_LEARNING）的編輯器不記錄。

### 本專案自加資料

台灣口語／LINE 常用短語等自加詞條（見建置腳本）由本專案作者加入，
隨本專案以 LGPL-3.0-or-later 授權。

## 其他第三方元件

- AndroidX、Material Components、Kotlin Coroutines：Apache License 2.0
- Google ML Kit Translate：Google ML Kit 服務條款
  （<https://developers.google.com/ml-kit/terms>）；輸入法本身不具 `INTERNET` 權限，不將打字內容傳送至伺服器（個人學習資料的 Android Auto Backup 見上節）。

## 簽章說明

Release 簽章金鑰與密碼絕不存放在本倉庫。CI 透過環境變數／GitHub Secrets
`SIGNING_KEYSTORE_BASE64`、`SIGNING_STORE_PASSWORD`、`SIGNING_KEY_ALIAS`、
`SIGNING_KEY_PASSWORD` 還原正式金鑰簽署 R8 最佳化 Release APK；本機亦可透過
`ZHUYIN_KEYSTORE_PATH` / `ZHUYIN_KEYSTORE_PASS` / `ZHUYIN_KEY_ALIAS` /
`ZHUYIN_KEY_PASS` 或 git-ignored 的 `local.properties` 提供。若環境未設定上述
正式簽章變數，Release 建置將優雅降級以 debug signingConfig 簽章並保留完整 R8 最佳化。
