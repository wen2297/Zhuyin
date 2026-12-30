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
不參與模型訓練、不離開裝置。

### 個人學習資料

使用者習慣詞、個人雙詞搭配與自訂短語只儲存在裝置本機
（`user_lexicon.json`），備份規則明確排除雲端備份與裝置轉移；
密碼欄位與要求無痕學習（IME_FLAG_NO_PERSONALIZED_LEARNING）的
編輯器不記錄。INTERNET 權限僅供 ML Kit 翻譯模型下載，打字內容
不傳送至伺服器。

### 本專案自加資料

台灣口語／LINE 常用短語等自加詞條（見建置腳本）由本專案作者加入，
隨本專案以 LGPL-3.0-or-later 授權。

## 其他第三方元件

- **0c D512 選字模型 (`Funmula/0c-sequence-d512`, `q4/`)**：
  - 來源：<https://huggingface.co/Funmula/0c-sequence-d512>（4-bit 量化 `q4/` 目錄）
  - 著作權：Funmula Corp Limited
  - 授權：**MIT License**
  - 使用方式：建置時打包為離線資產，於裝置端 CPU 執行第二階段候選詞重排，不連網、不傳送任何輸入內容。
- **ONNX Runtime (`com.microsoft.onnxruntime:onnxruntime-android`)**：
  - 來源：<https://github.com/microsoft/onnxruntime>
  - 授權：**MIT License**
- AndroidX、Material Components、Kotlin Coroutines：Apache License 2.0
- Google ML Kit Translate：Google ML Kit 服務條款
  （<https://developers.google.com/ml-kit/terms>）；輸入法本身不具 `INTERNET` 權限，打字內容不傳送至伺服器。

## 簽章說明

Release 簽章金鑰與密碼不存放在本倉庫。建置時由環境變數
`ZHUYIN_KEYSTORE_PATH` / `ZHUYIN_KEYSTORE_PASS` / `ZHUYIN_KEY_ALIAS` /
`ZHUYIN_KEY_PASS`，或 git-ignored 的 `local.properties`
（`keystore.path` / `keystore.password` / `keystore.alias` /
`keystore.keyPassword`）提供。未設定時 debug build 使用預設 debug
金鑰，release build 產出未簽章 APK 並在建置 log 警告。
