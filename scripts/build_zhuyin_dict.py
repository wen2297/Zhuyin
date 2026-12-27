#!/usr/bin/env python3
"""Build app/src/main/assets/zhuyin_dict.tsv from open-source Traditional Chinese Zhuyin dictionaries.

Sources:
    1. Base lexicon:
       - Primary: https://raw.githubusercontent.com/chewing/libchewing/master/data/tsi.src & phone.cin
       - Fallback: https://github.com/chewing/libchewing-data.git (dict/chewing/tsi.csv + word.csv)
    2. Frequency reinforcement (optional, skipped gracefully if offline):
       - Primary: https://raw.githubusercontent.com/rime/rime-essay/master/essay.txt
       - Fallback: https://github.com/rime/rime-essay.git (essay.txt)
    3. Built-in 220+ Taiwan everyday colloquial & LINE chat phrases with high frequency weights.

Output format (UTF-8 TSV, no header):
    <phrase>\t<zhuyin_no_spaces>\t<frequency>
"""

from __future__ import annotations

import argparse
import csv
import gzip
import math
import subprocess
import sys
import tempfile
import urllib.error
import urllib.request
from collections import defaultdict
from pathlib import Path

RAW_TSI_SRC_URL = "https://raw.githubusercontent.com/chewing/libchewing/master/data/tsi.src"
RAW_PHONE_CIN_URL = "https://raw.githubusercontent.com/chewing/libchewing/master/data/phone.cin"
FALLBACK_CHEWING_REPO_URL = "https://github.com/chewing/libchewing-data.git"

RAW_RIME_ESSAY_URL = "https://raw.githubusercontent.com/rime/rime-essay/master/essay.txt"
FALLBACK_RIME_ESSAY_REPO_URL = "https://github.com/rime/rime-essay.git"

ZHUYIN_SYMBOLS = set("ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄧㄨㄩㄦ")
TONE_MARKS = set("ˊˇˋ˙")
VALID_BOPOMOFO_CHARS = ZHUYIN_SYMBOLS | TONE_MARKS

# 280+ Taiwan high-frequency everyday colloquial, tech, brand & LINE chat phrases
TAIWAN_COLLOQUIAL_PHRASES: list[tuple[str, str, int]] = [
    # Tech, Brand & IME Staples
    ("觸寶", "ㄔㄨˋㄅㄠˇ", 260000),
    ("觸控", "ㄔㄨˋㄎㄨㄥˋ", 240000),
    ("觸發", "ㄔㄨˋㄈㄚ", 210000),
    ("觸碰", "ㄔㄨˋㄆㄥˋ", 190000),
    ("觸及", "ㄔㄨˋㄐㄧˊ", 160000),
    ("小米", "ㄒㄧㄠˇㄇㄧˇ", 260000),
    ("澎湃", "ㄆㄥˊㄆㄞˋ", 210000),
    ("反重力", "ㄈㄢˇㄓㄨㄥˋㄌㄧˋ", 200000),
    ("習慣", "ㄒㄧˊㄍㄨㄢˋ", 280000),
    ("習慣了", "ㄒㄧˊㄍㄨㄢˋㄌㄜ˙", 240000),
    ("習慣用", "ㄒㄧˊㄍㄨㄢˋㄩㄥˋ", 200000),
    ("習慣性", "ㄒㄧˊㄍㄨㄢˋㄒㄧㄥˋ", 190000),
    ("還是", "ㄏㄞˊㄕˋ", 310000),
    ("比較", "ㄅㄧˇㄐㄧㄠˋ", 300000),
    ("我覺得", "ㄨㄛˇㄐㄩㄝˊㄉㄜ˙", 290000),
    ("觸", "ㄔㄨˋ", 160000),
    ("處", "ㄔㄨˋ", 180000),
    ("處", "ㄔㄨˇ", 140000),
    # Greetings & Politeness
    ("你好", "ㄋㄧˇㄏㄠˇ", 350000),
    ("哈囉", "ㄏㄚㄌㄨㄛˊ", 160000),
    ("早安", "ㄗㄠˇㄢ", 260000),
    ("午安", "ㄨˇㄢ", 140000),
    ("晚安", "ㄨㄢˇㄢ", 260000),
    ("謝謝", "ㄒㄧㄝˋㄒㄧㄝ˙", 360000),
    ("謝謝你", "ㄒㄧㄝˋㄒㄧㄝ˙ㄋㄧˇ", 240000),
    ("感謝", "ㄍㄢˇㄒㄧㄝˋ", 220000),
    ("不客氣", "ㄅㄨˊㄎㄜˋㄑㄧˋ", 180000),
    ("沒關係", "ㄇㄟˊㄍㄨㄢㄒㄧ", 300000),
    ("不好意思", "ㄅㄨˋㄏㄠˇㄧˋㄙ˙", 320000),
    ("對不起", "ㄉㄨㄟˋㄅㄨˋㄑㄧˇ", 260000),
    ("抱歉", "ㄅㄠˋㄑㄧㄢˋ", 220000),
    ("拜託", "ㄅㄞˋㄊㄨㄛ", 240000),
    ("麻煩你", "ㄇㄚˊㄈㄢˊㄋㄧˇ", 190000),
    ("辛苦了", "ㄒㄧㄣㄎㄨˇㄌㄜ˙", 250000),
    ("保重", "ㄅㄠˇㄓㄨㄥˋ", 120000),
    ("加油", "ㄐㄧㄚㄧㄡˊ", 260000),
    ("恭喜", "ㄍㄨㄥㄒㄧˇ", 180000),
    ("生日快樂", "ㄕㄥㄖˋㄎㄨㄞˋㄌㄜˋ", 200000),
    ("新年快樂", "ㄒㄧㄣㄋㄧㄢˊㄎㄨㄞˋㄌㄜˋ", 200000),
    ("一路順風", "ㄧˊㄌㄨˋㄕㄨㄣˋㄈㄥ", 130000),
    ("小心點", "ㄒㄧㄠˇㄒㄧㄣㄉㄧㄢˇ", 130000),
    ("注意安全", "ㄓㄨˋㄧˋㄢㄑㄩㄢˊ", 160000),

    # Affirmative / Negative / Reactions
    ("好的", "ㄏㄠˇㄉㄜ˙", 340000),
    ("好喔", "ㄏㄠˇㄛ˙", 280000),
    ("好啊", "ㄏㄠˇㄚ˙", 250000),
    ("好吧", "ㄏㄠˇㄅㄚ˙", 220000),
    ("沒問題", "ㄇㄟˊㄨㄣˋㄊㄧˊ", 300000),
    ("可以", "ㄎㄜˇㄧˇ", 350000),
    ("可以喔", "ㄎㄜˇㄧˇㄛ˙", 260000),
    ("可以啊", "ㄎㄜˇㄧˇㄚ˙", 240000),
    ("不行", "ㄅㄨˋㄒㄧㄥˊ", 240000),
    ("不要", "ㄅㄨˊㄧㄠˋ", 280000),
    ("不用", "ㄅㄨˊㄩㄥˋ", 260000),
    ("不用了", "ㄅㄨˊㄩㄥˋㄌㄜ˙", 200000),
    ("沒錯", "ㄇㄟˊㄘㄨㄛˋ", 250000),
    ("對啊", "ㄉㄨㄟˋㄚ˙", 280000),
    ("對呀", "ㄉㄨㄟˋㄧㄚ˙", 200000),
    ("對喔", "ㄉㄨㄟˋㄛ˙", 220000),
    ("是喔", "ㄕˋㄛ˙", 230000),
    ("是啊", "ㄕˋㄚ˙", 220000),
    ("真的", "ㄓㄣㄉㄜ˙", 300000),
    ("真的嗎", "ㄓㄣㄉㄜ˙ㄇㄚ˙", 250000),
    ("真的假的", "ㄓㄣㄉㄜ˙ㄐㄧㄚˇㄉㄜ˙", 290000),
    ("哈哈", "ㄏㄚㄏㄚ", 310000),
    ("哈哈哈", "ㄏㄚㄏㄚㄏㄚ", 270000),
    ("笑死", "ㄒㄧㄠˋㄙˇ", 230000),
    ("超讚", "ㄔㄠㄗㄢˋ", 250000),
    ("超棒", "ㄔㄠㄅㄤˋ", 200000),
    ("超好吃", "ㄔㄠㄏㄠˇㄔ", 210000),
    ("超可愛", "ㄔㄠㄎㄜˇㄞˋ", 190000),
    ("太誇張", "ㄊㄞˋㄎㄨㄚㄓㄤ", 240000),
    ("太扯了", "ㄊㄞˋㄔㄜˇㄌㄜ˙", 200000),
    ("太棒了", "ㄊㄞˋㄅㄤˋㄌㄜ˙", 220000),
    ("太好了", "ㄊㄞˋㄏㄠˇㄌㄜ˙", 230000),
    ("好厲害", "ㄏㄠˇㄌㄧˋㄏㄞˋ", 200000),
    ("好酷", "ㄏㄠˇㄎㄨˋ", 160000),
    ("好累", "ㄏㄠˇㄌㄟˋ", 220000),
    ("好餓", "ㄏㄠˇㄜˋ", 200000),
    ("好冷", "ㄏㄠˇㄌㄥˇ", 180000),
    ("好熱", "ㄏㄠˇㄖㄜˋ", 180000),
    ("好無聊", "ㄏㄠˇㄨˊㄌㄧㄠˊ", 180000),
    ("好開心", "ㄏㄠˇㄎㄞㄒㄧㄣ", 190000),
    ("好難過", "ㄏㄠˇㄋㄢˊㄍㄨㄛˋ", 170000),
    ("好煩", "ㄏㄠˇㄈㄢˊ", 180000),
    ("好扯", "ㄏㄠˇㄔㄜˇ", 170000),
    ("傻眼", "ㄕㄚˇㄧㄢˇ", 210000),
    ("無言", "ㄨˊㄧㄢˊ", 180000),
    ("誇張", "ㄎㄨㄚㄓㄤ", 190000),
    ("扯爆", "ㄔㄜˇㄅㄠˋ", 140000),
    ("厲害", "ㄌㄧˋㄏㄞˋ", 220000),
    ("棒棒", "ㄅㄤˋㄅㄤˋ", 150000),
    ("讚讚", "ㄗㄢˋㄗㄢˋ", 160000),
    ("確定", "ㄑㄩㄝˋㄉㄧㄥˋ", 240000),
    ("一定", "ㄧˊㄉㄧㄥˋ", 280000),
    ("當然", "ㄉㄤㄖㄢˊ", 260000),
    ("當然可以", "ㄉㄤㄖㄢˊㄎㄜˇㄧˇ", 200000),
    ("沒辦法", "ㄇㄟˊㄅㄢˋㄈㄚˇ", 250000),
    ("沒事", "ㄇㄟˊㄕˋ", 260000),
    ("沒事啦", "ㄇㄟˊㄕˋㄌㄚ˙", 210000),
    ("隨便", "ㄙㄨㄟˊㄅㄧㄢˋ", 210000),
    ("都可以", "ㄉㄡㄎㄜˇㄧˇ", 240000),
    ("還好", "ㄏㄞˊㄏㄠˇ", 250000),
    ("還不錯", "ㄏㄞˊㄅㄨˊㄘㄨㄛˋ", 210000),
    ("差不多", "ㄔㄚˋㄅㄨˋㄉㄨㄛ", 270000),
    ("應該", "ㄧㄥㄍㄞ", 300000),
    ("應該可以", "ㄧㄥㄍㄞㄎㄜˇㄧˇ", 240000),
    ("應該吧", "ㄧㄥㄍㄞㄅㄚ˙", 200000),
    ("可能", "ㄎㄜˇㄋㄥˊ", 300000),
    ("可能吧", "ㄎㄜˇㄋㄥˊㄅㄚ˙", 180000),
    ("好像", "ㄏㄠˇㄒㄧㄤˋ", 280000),
    ("感覺", "ㄍㄢˇㄐㄩㄝˊ", 280000),
    ("覺得", "ㄐㄩㄝˊㄉㄜ˙", 320000),
    ("其實", "ㄑㄧˊㄕˊ", 280000),
    ("原來", "ㄩㄢˊㄌㄞˊ", 240000),
    ("原來如此", "ㄩㄢˊㄌㄞˊㄖㄨˊㄘˇ", 190000),
    ("難怪", "ㄋㄢˊㄍㄨㄞˋ", 190000),
    ("果然", "ㄍㄨㄛˇㄖㄢˊ", 200000),
    ("順便", "ㄕㄨㄣˋㄅㄧㄢˋ", 210000),
    ("剛好", "ㄍㄤㄏㄠˇ", 230000),
    ("乾脆", "ㄍㄢㄘㄨㄟˋ", 170000),

    # Questions & Uncertainty
    ("什麼", "ㄕㄣˊㄇㄜ˙", 360000),
    ("什麼時候", "ㄕㄣˊㄇㄜ˙ㄕˊㄏㄡˋ", 260000),
    ("為什麼", "ㄨㄟˋㄕㄣˊㄇㄜ˙", 310000),
    ("怎麼", "ㄗㄣˇㄇㄜ˙", 320000),
    ("怎麼了", "ㄗㄣˇㄇㄜ˙ㄌㄜ˙", 260000),
    ("怎麼辦", "ㄗㄣˇㄇㄜ˙ㄅㄢˋ", 280000),
    ("怎麼樣", "ㄗㄣˇㄇㄜ˙ㄧㄤˋ", 240000),
    ("怎樣", "ㄗㄣˇㄧㄤˋ", 220000),
    ("哪裡", "ㄋㄚˇㄌㄧˇ", 260000),
    ("哪個", "ㄋㄚˇㄍㄜ˙", 230000),
    ("誰啊", "ㄕㄟˊㄚ˙", 170000),
    ("多少", "ㄉㄨㄛㄕㄠˇ", 260000),
    ("多少錢", "ㄉㄨㄛㄕㄠˇㄑㄧㄢˊ", 240000),
    ("幾點", "ㄐㄧˇㄉㄧㄢˇ", 250000),
    ("知道", "ㄓㄉㄠˋ", 320000),
    ("不知道", "ㄅㄨˋㄓㄉㄠˋ", 310000),
    ("不清楚", "ㄅㄨˋㄑㄧㄥㄔㄨˇ", 200000),
    ("忘記了", "ㄨㄤˋㄐㄧˋㄌㄜ˙", 220000),
    ("想一下", "ㄒㄧㄤˇㄧˊㄒㄧㄚˋ", 200000),
    ("看一下", "ㄎㄢˋㄧˊㄒㄧㄚˋ", 230000),
    ("問一下", "ㄨㄣˋㄧˊㄒㄧㄚˋ", 220000),
    ("說一下", "ㄕㄨㄛㄧˊㄒㄧㄚˋ", 180000),
    ("確定嗎", "ㄑㄩㄝˋㄉㄧㄥˋㄇㄚ˙", 200000),
    ("可以嗎", "ㄎㄜˇㄧˇㄇㄚ˙", 250000),
    ("好不好", "ㄏㄠˇㄅㄨˋㄏㄠˇ", 230000),
    ("對不對", "ㄉㄨㄟˋㄅㄨˊㄉㄨㄟˋ", 210000),
    ("是不是", "ㄕˋㄅㄨˊㄕˋ", 260000),
    ("有沒有", "ㄧㄡˇㄇㄟˊㄧㄡˇ", 270000),
    ("要不要", "ㄧㄠˋㄅㄨˊㄧㄠˋ", 260000),
    ("會不會", "ㄏㄨㄟˋㄅㄨˊㄏㄨㄟˋ", 240000),

    # Time & Status Updates (LINE chat staples)
    ("等等", "ㄉㄥˇㄉㄥˇ", 290000),
    ("等一下", "ㄉㄥˇㄧˊㄒㄧㄚˋ", 280000),
    ("稍等", "ㄕㄠㄉㄥˇ", 210000),
    ("稍等一下", "ㄕㄠㄉㄥˇㄧˊㄒㄧㄚˋ", 250000),
    ("晚點", "ㄨㄢˇㄉㄧㄢˇ", 270000),
    ("晚一點", "ㄨㄢˇㄧˋㄉㄧㄢˇ", 230000),
    ("馬上", "ㄇㄚˇㄕㄤˋ", 280000),
    ("立刻", "ㄌㄧˋㄎㄜˋ", 200000),
    ("現在", "ㄒㄧㄢˋㄗㄞˋ", 340000),
    ("剛才", "ㄍㄤㄘㄞˊ", 220000),
    ("剛剛", "ㄍㄤㄍㄤ", 260000),
    ("待會", "ㄉㄞㄏㄨㄟˇ", 220000),
    ("等會", "ㄉㄥˇㄏㄨㄟˇ", 180000),
    ("今天", "ㄐㄧㄣㄊㄧㄢ", 340000),
    ("明天", "ㄇㄧㄥˊㄊㄧㄢ", 320000),
    ("昨天", "ㄗㄨㄛˊㄊㄧㄢ", 280000),
    ("後天", "ㄏㄡˋㄊㄧㄢ", 200000),
    ("週末", "ㄓㄡㄇㄛˋ", 230000),
    ("禮拜天", "ㄌㄧˇㄅㄞˋㄊㄧㄢ", 190000),
    ("下禮拜", "ㄒㄧㄚˋㄌㄧˇㄅㄞˋ", 210000),
    ("這禮拜", "ㄓㄜˋㄌㄧˇㄅㄞˋ", 210000),
    ("上禮拜", "ㄕㄤˋㄌㄧˇㄅㄞˋ", 200000),
    ("早上", "ㄗㄠˇㄕㄤˋ", 260000),
    ("中午", "ㄓㄨㄥㄨˇ", 250000),
    ("下午", "ㄒㄧㄚˋㄨˇ", 260000),
    ("晚上", "ㄨㄢˇㄕㄤˋ", 280000),
    ("半夜", "ㄅㄢˋㄧㄝˋ", 180000),
    ("在忙", "ㄗㄞˋㄇㄤˊ", 260000),
    ("忙完了", "ㄇㄤˊㄨㄢˊㄌㄜ˙", 210000),
    ("出門了", "ㄔㄨㄇㄣˊㄌㄜ˙", 230000),
    ("快到了", "ㄎㄨㄞˋㄉㄠˋㄌㄜ˙", 250000),
    ("到了", "ㄉㄠˋㄌㄜ˙", 260000),
    ("回家了", "ㄏㄨㄟˊㄐㄧㄚㄌㄜ˙", 260000),
    ("到家了", "ㄉㄠˋㄐㄧㄚㄌㄜ˙", 250000),
    ("下班了", "ㄒㄧㄚˋㄅㄢㄌㄜ˙", 250000),
    ("上班", "ㄕㄤˋㄅㄢ", 260000),
    ("下班", "ㄒㄧㄚˋㄅㄢ", 260000),
    ("加班", "ㄐㄧㄚㄅㄢ", 220000),
    ("請假", "ㄑㄧㄥˇㄐㄧㄚˋ", 200000),
    ("放假", "ㄈㄤˋㄐㄧㄚˋ", 220000),
    ("開會", "ㄎㄞㄏㄨㄟˋ", 240000),
    ("開會中", "ㄎㄞㄏㄨㄟˋㄓㄨㄥ", 200000),
    ("休息", "ㄒㄧㄡㄒㄧˊ", 250000),
    ("睡覺", "ㄕㄨㄟˋㄐㄧㄠˋ", 240000),
    ("起床", "ㄑㄧˇㄔㄨㄤˊ", 220000),
    ("洗澡", "ㄒㄧˇㄗㄠˇ", 210000),
    ("塞車", "ㄙㄞㄔㄜ", 200000),
    ("遲到", "ㄔˊㄉㄠˋ", 200000),
    ("下雨了", "ㄒㄧㄚˋㄩˇㄌㄜ˙", 220000),

    # Food, Shopping & Taiwan Daily Life
    ("吃飯", "ㄔㄈㄢˋ", 260000),
    ("吃飽了", "ㄔㄅㄠˇㄌㄜ˙", 260000),
    ("吃什麼", "ㄔㄕㄣˊㄇㄜ˙", 230000),
    ("早餐", "ㄗㄠˇㄘㄢ", 230000),
    ("午餐", "ㄨˇㄘㄢ", 230000),
    ("晚餐", "ㄨㄢˇㄘㄢ", 240000),
    ("宵夜", "ㄒㄧㄠㄧㄝˋ", 210000),
    ("便當", "ㄅㄧㄢˋㄉㄤ", 220000),
    ("飲料", "ㄧㄣˇㄌㄧㄠˋ", 230000),
    ("珍奶", "ㄓㄣㄋㄞˇ", 190000),
    ("奶茶", "ㄋㄞˇㄔㄚˊ", 210000),
    ("咖啡", "ㄎㄚㄈㄟ", 240000),
    ("火鍋", "ㄏㄨㄛˇㄍㄨㄛ", 220000),
    ("夜市", "ㄧㄝˋㄕˋ", 210000),
    ("外送", "ㄨㄞˋㄙㄨㄥˋ", 220000),
    ("買東西", "ㄇㄞˇㄉㄨㄥㄒㄧ", 210000),
    ("超商", "ㄔㄠㄕㄤ", 200000),
    ("捷運", "ㄐㄧㄝˊㄩㄣˋ", 230000),
    ("高鐵", "ㄍㄠㄊㄧㄝˇ", 220000),
    ("公車", "ㄍㄨㄥㄔㄜ", 210000),
    ("機車", "ㄐㄧㄔㄜ", 210000),
    ("開車", "ㄎㄞㄔㄜ", 220000),
    ("停車", "ㄊㄧㄥˊㄔㄜ", 200000),
    ("加油站", "ㄐㄧㄚㄧㄡˊㄓㄢˋ", 170000),
    ("台灣", "ㄊㄞˊㄨㄢ", 320000),
    ("臺灣", "ㄊㄞˊㄨㄢ", 220000),
    ("台北", "ㄊㄞˊㄅㄟˇ", 260000),
    ("新北", "ㄒㄧㄣㄅㄟˇ", 210000),
    ("桃園", "ㄊㄠˊㄩㄢˊ", 200000),
    ("新竹", "ㄒㄧㄣㄓㄨˊ", 200000),
    ("台中", "ㄊㄞˊㄓㄨㄥ", 240000),
    ("台南", "ㄊㄞˊㄋㄢˊ", 230000),
    ("高雄", "ㄍㄠㄒㄩㄥˊ", 240000),

    # Tech, Phone, Work & Messaging
    ("手機", "ㄕㄡˇㄐㄧ", 280000),
    ("電腦", "ㄉㄧㄢˋㄋㄠˇ", 260000),
    ("鍵盤", "ㄐㄧㄢˋㄆㄢˊ", 240000),
    ("注音", "ㄓㄨˋㄧㄣ", 260000),
    ("輸入法", "ㄕㄨㄖㄨˋㄈㄚˇ", 260000),
    ("九宮格", "ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ", 240000),
    ("九宮格注音", "ㄐㄧㄡˇㄍㄨㄥㄍㄜˊㄓㄨˋㄧㄣ", 180000),
    ("訊息", "ㄒㄩㄣˋㄒㄧˊ", 240000),
    ("電話", "ㄉㄧㄢˋㄏㄨㄚˋ", 260000),
    ("打電話", "ㄉㄚˇㄉㄧㄢˋㄏㄨㄚˋ", 230000),
    ("傳給我", "ㄔㄨㄢˊㄍㄟˇㄨㄛˇ", 220000),
    ("傳給你", "ㄔㄨㄢˊㄍㄟˇㄋㄧˇ", 210000),
    ("發給你", "ㄈㄚㄍㄟˇㄋㄧˇ", 190000),
    ("已讀", "ㄧˇㄉㄨˊ", 200000),
    ("回覆", "ㄏㄨㄟˊㄈㄨˋ", 230000),
    ("拍照", "ㄆㄞㄓㄠˋ", 220000),
    ("照片", "ㄓㄠˋㄆㄧㄢˋ", 240000),
    ("影片", "ㄧㄥˇㄆㄧㄢˋ", 240000),
    ("截圖", "ㄐㄧㄝˊㄊㄨˊ", 210000),
    ("連結", "ㄌㄧㄢˊㄐㄧㄝˊ", 220000),
    ("帳號", "ㄓㄤˋㄏㄠˋ", 230000),
    ("密碼", "ㄇㄧˋㄇㄚˇ", 230000),
    ("更新", "ㄍㄥㄒㄧㄣ", 240000),
    ("下載", "ㄒㄧㄚˋㄗㄞˇ", 240000),
    ("安裝", "ㄢㄓㄨㄤ", 220000),
    ("網路", "ㄨㄤˇㄌㄨˋ", 260000),
    ("沒電了", "ㄇㄟˊㄉㄧㄢˋㄌㄜ˙", 210000),
    ("充電", "ㄔㄨㄥㄉㄧㄢˋ", 220000),
    ("轉帳", "ㄓㄨㄢˇㄓㄤˋ", 210000),
    ("匯款", "ㄏㄨㄟˋㄎㄨㄢˇ", 190000),
    ("發票", "ㄈㄚㄆㄧㄠˋ", 200000),
    ("載具", "ㄗㄞˋㄐㄩˋ", 190000),
    ("包裹", "ㄅㄠㄍㄨㄛˇ", 200000),
    ("取貨", "ㄑㄩˇㄏㄨㄛˋ", 200000),
    ("預約", "ㄩˋㄩㄝ", 220000),
    ("訂位", "ㄉㄧㄥˋㄨㄟˋ", 210000),
    ("確認一下", "ㄑㄩㄝˋㄖㄣˋㄧˊㄒㄧㄚˋ", 230000),
    ("處理一下", "ㄔㄨˇㄌㄧˇㄧˊㄒㄧㄚˋ", 200000),
    ("沒收到", "ㄇㄟˊㄕㄡㄉㄠˋ", 200000),
    ("收到了", "ㄕㄡㄉㄠˋㄌㄜ˙", 240000),
    ("看到了", "ㄎㄢˋㄉㄠˋㄌㄜ˙", 230000),
    ("聽起來", "ㄊㄧㄥㄑㄧˇㄌㄞˊ", 210000),
    ("看起來", "ㄎㄢˋㄑㄧˇㄌㄞˊ", 220000),
    ("記得以後", "ㄐㄧˋㄉㄜ˙ㄧˇㄏㄡˋ", 120000),
    ("記得帶", "ㄐㄧˋㄉㄜ˙ㄉㄞˋ", 180000),
    ("不要忘記", "ㄅㄨˊㄧㄠˋㄨㄤˋㄐㄧˋ", 200000),
    ("小心感冒", "ㄒㄧㄠˇㄒㄧㄣㄍㄢˇㄇㄠˋ", 160000),
    ("多喝水", "ㄉㄨㄛㄏㄜㄕㄨㄟˇ", 190000),
    ("早點睡", "ㄗㄠˇㄉㄧㄢˇㄕㄨㄟˋ", 210000),
    ("我喜歡", "ㄨㄛˇㄒㄧˇㄏㄨㄢ", 230000),
    ("我愛你", "ㄨㄛˇㄞˋㄋㄧˇ", 240000),
    ("想你了", "ㄒㄧㄤˇㄋㄧˇㄌㄜ˙", 210000),
    ("見面", "ㄐㄧㄢˋㄇㄧㄢˋ", 230000),
    ("約一下", "ㄩㄝㄧˊㄒㄧㄚˋ", 200000),
    ("下次見", "ㄒㄧㄚˋㄘˋㄐㄧㄢˋ", 210000),
    ("掰掰", "ㄅㄞㄅㄞ", 240000),
    ("慢走", "ㄇㄢˋㄗㄡˇ", 180000),
]


def is_cjk_char(ch: str) -> bool:
    cp = ord(ch)
    return (
        0x4E00 <= cp <= 0x9FFF
        or 0x3400 <= cp <= 0x4DBF
        or 0xF900 <= cp <= 0xFAFF
        or 0x20000 <= cp <= 0x2FA1F
        or ch == "〇"
    )


def is_common_bmp_cjk(ch: str) -> bool:
    cp = ord(ch)
    return 0x4E00 <= cp <= 0x9FFF or ch == "〇"


def is_valid_phrase(phrase: str) -> bool:
    if not phrase or len(phrase) > 12:
        return False
    return all(is_cjk_char(ch) for ch in phrase)


def normalize_syllable(raw_syllable: str) -> str | None:
    s = raw_syllable.strip()
    if not s:
        return None
    if s.startswith("˙") and len(s) > 1:
        s = s[1:] + "˙"
    if not all(ch in VALID_BOPOMOFO_CHARS for ch in s):
        return None
    tone_count = sum(1 for ch in s if ch in TONE_MARKS)
    if tone_count > 1:
        return None
    if tone_count == 1 and s[-1] not in TONE_MARKS:
        return None
    phonetic = s[:-1] if tone_count == 1 else s
    if not phonetic or len(phonetic) > 3:
        return None
    if not all(ch in ZHUYIN_SYMBOLS for ch in phonetic):
        return None
    return s


def parse_bopomofo_syllables(phrase: str, syllables: list[str]) -> str | None:
    if len(syllables) != len(phrase):
        return None
    normalized: list[str] = []
    for syl in syllables:
        norm = normalize_syllable(syl)
        if norm is None:
            return None
        normalized.append(norm)
    return "".join(normalized)


def load_tsi_src_lines(lines: list[str], entries: dict[tuple[str, str], int]) -> int:
    count = 0
    for raw_line in lines:
        line = raw_line.split("#", 1)[0].strip()
        if not line:
            continue
        tokens = line.split()
        if len(tokens) < 3:
            continue
        phrase = tokens[0].strip()
        if not is_valid_phrase(phrase):
            continue
        try:
            freq = max(1, int(tokens[1]))
        except ValueError:
            continue
        zhuyin = parse_bopomofo_syllables(phrase, tokens[2:])
        if zhuyin is None:
            continue
        key = (phrase, zhuyin)
        if key not in entries or freq > entries[key]:
            entries[key] = freq
        count += 1
    return count


def load_phone_cin_lines(lines: list[str], entries: dict[tuple[str, str], int]) -> int:
    keyname_map: dict[str, str] = {}
    in_keyname = False
    in_chardef = False
    reading_rank: dict[str, int] = defaultdict(int)
    count = 0

    for raw_line in lines:
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        if line == "%keyname begin":
            in_keyname = True
            continue
        if line == "%keyname end":
            in_keyname = False
            continue
        if line == "%chardef begin":
            in_chardef = True
            continue
        if line == "%chardef end":
            in_chardef = False
            continue

        parts = line.split()
        if len(parts) < 2:
            continue
        if in_keyname:
            keyname_map[parts[0]] = parts[1]
        elif in_chardef:
            key_seq, ch = parts[0], parts[1]
            if len(ch) != 1 or not is_valid_phrase(ch):
                continue
            mapped = [keyname_map.get(k) for k in key_seq]
            if any(m is None for m in mapped):
                continue
            zhuyin = normalize_syllable("".join(mapped))  # type: ignore[arg-type]
            if zhuyin is None:
                continue
            rank = reading_rank[zhuyin]
            reading_rank[zhuyin] = rank + 1
            freq = max(1, 50 - rank)
            key = (ch, zhuyin)
            if key not in entries or freq > entries[key]:
                entries[key] = freq
            count += 1
    return count


def load_chewing_csv(path: Path, entries: dict[tuple[str, str], int], use_order_fallback: bool) -> int:
    reading_rank: dict[str, int] = defaultdict(int)
    count = 0
    with path.open("r", encoding="utf-8") as f:
        reader = csv.reader(f)
        for row in reader:
            if not row or row[0].startswith("#") or len(row) < 3:
                continue
            phrase = row[0].strip()
            if not is_valid_phrase(phrase):
                continue
            try:
                freq = int(row[1].strip())
            except ValueError:
                continue
            zhuyin = parse_bopomofo_syllables(phrase, row[2].strip().split())
            if zhuyin is None:
                continue

            if freq <= 0:
                if use_order_fallback:
                    rank = reading_rank[zhuyin]
                    reading_rank[zhuyin] = rank + 1
                    freq = max(1, 50 - rank)
                else:
                    freq = 1

            key = (phrase, zhuyin)
            if key not in entries or freq > entries[key]:
                entries[key] = freq
            count += 1
    return count


def fetch_url_lines(url: str, timeout: int = 15) -> list[str] | None:
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "Zhuyin9GridIME-DictBuilder/2.0"})
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            if resp.status != 200:
                return None
            return resp.read().decode("utf-8").splitlines()
    except (urllib.error.URLError, TimeoutError, OSError, UnicodeDecodeError):
        return None


def try_load_primary_raw_sources(entries: dict[tuple[str, str], int]) -> bool:
    tsi_lines = fetch_url_lines(RAW_TSI_SRC_URL)
    phone_lines = fetch_url_lines(RAW_PHONE_CIN_URL)
    if not tsi_lines or not phone_lines:
        return False
    tsi_count = load_tsi_src_lines(tsi_lines, entries)
    phone_count = load_phone_cin_lines(phone_lines, entries)
    print(f"Loaded primary libchewing raw sources: tsi.src={tsi_count}, phone.cin={phone_count}")
    return tsi_count > 0 and phone_count > 0


def load_fallback_chewing_data(source_dir: Path | None, entries: dict[tuple[str, str], int]) -> None:
    tmp_handle: tempfile.TemporaryDirectory[str] | None = None
    try:
        if source_dir is None:
            tmp_handle = tempfile.TemporaryDirectory(prefix="libchewing-data-")
            subprocess.run(
                ["git", "clone", "--depth", "1", FALLBACK_CHEWING_REPO_URL, tmp_handle.name],
                check=True,
            )
            resolved = Path(tmp_handle.name)
        else:
            resolved = source_dir

        tsi_src = resolved / "data" / "tsi.src"
        phone_cin = resolved / "data" / "phone.cin"
        if tsi_src.is_file() and phone_cin.is_file():
            load_tsi_src_lines(tsi_src.read_text(encoding="utf-8").splitlines(), entries)
            load_phone_cin_lines(phone_cin.read_text(encoding="utf-8").splitlines(), entries)
            return

        chewing_dir = resolved / "dict" / "chewing"
        tsi_csv = chewing_dir / "tsi.csv"
        word_csv = chewing_dir / "word.csv"
        if not tsi_csv.exists() or not word_csv.exists():
            raise FileNotFoundError(f"Expected tsi.csv and word.csv in {chewing_dir}")

        tsi_count = load_chewing_csv(tsi_csv, entries, use_order_fallback=False)
        word_count = load_chewing_csv(word_csv, entries, use_order_fallback=True)
        print(f"Loaded fallback libchewing-data CSVs: tsi.csv={tsi_count}, word.csv={word_count}")
    finally:
        if tmp_handle is not None:
            tmp_handle.cleanup()


def parse_rime_essay_lines(lines: list[str]) -> dict[str, int]:
    essay_freq: dict[str, int] = {}
    for raw_line in lines:
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split("\t")
        if len(parts) < 2:
            continue
        word = parts[0].strip()
        if not is_valid_phrase(word):
            continue
        try:
            freq = int(parts[1].strip())
        except ValueError:
            continue
        if freq > 0 and (word not in essay_freq or freq > essay_freq[word]):
            essay_freq[word] = freq
    return essay_freq


def try_fetch_rime_essay() -> dict[str, int]:
    lines = fetch_url_lines(RAW_RIME_ESSAY_URL, timeout=15)
    if lines:
        essay = parse_rime_essay_lines(lines)
        print(f"Loaded rime-essay from raw URL: {len(essay)} word frequencies")
        return essay

    tmp_handle: tempfile.TemporaryDirectory[str] | None = None
    try:
        tmp_handle = tempfile.TemporaryDirectory(prefix="rime-essay-")
        res = subprocess.run(
            ["git", "clone", "--depth", "1", FALLBACK_RIME_ESSAY_REPO_URL, tmp_handle.name],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=45,
        )
        if res.returncode == 0:
            essay_path = Path(tmp_handle.name) / "essay.txt"
            if essay_path.is_file():
                essay = parse_rime_essay_lines(essay_path.read_text(encoding="utf-8").splitlines())
                print(f"Loaded rime-essay from git clone: {len(essay)} word frequencies")
                return essay
    except (subprocess.SubprocessError, OSError):
        pass
    finally:
        if tmp_handle is not None:
            tmp_handle.cleanup()

    print("rime-essay unavailable; continuing with libchewing + Taiwan colloquial weights.")
    return {}


def reinforce_with_rime_essay(
    entries: dict[tuple[str, str], int],
    essay_freq: dict[str, int],
) -> int:
    if not essay_freq:
        return 0

    # Group readings per word so frequency boosts respect primary reading dominance
    word_max_base: dict[str, int] = defaultdict(int)
    for (word, _zhuyin), freq in entries.items():
        if freq > word_max_base[word]:
            word_max_base[word] = freq

    boosted = 0
    for key, base_freq in list(entries.items()):
        word, _zhuyin = key
        ef = essay_freq.get(word)
        if ef is None:
            continue
        max_b = max(1, word_max_base[word])
        # Keep secondary/rare heteronym readings proportional to their libchewing share
        reading_ratio = base_freq / max_b
        if len(word) == 1:
            # Moderate boost for common single characters without letting them drown out phrases
            scaled_essay = int(ef * 0.12 * reading_ratio)
            new_freq = max(base_freq, min(base_freq + scaled_essay, 800000))
        else:
            # Stronger reinforcement for multi-character Traditional Chinese phrases present in essay.txt
            scaled_essay = int(ef * 0.45 * reading_ratio)
            new_freq = max(base_freq, min(base_freq + scaled_essay, 1200000))
        if new_freq > base_freq:
            entries[key] = new_freq
            boosted += 1

    print(f"Reinforced {boosted} entries using rime-essay frequencies.")
    return boosted


def apply_taiwan_colloquial_weights(entries: dict[tuple[str, str], int]) -> int:
    applied = 0
    for phrase, zhuyin, min_freq in TAIWAN_COLLOQUIAL_PHRASES:
        key = (phrase, zhuyin)
        if key not in entries or entries[key] < min_freq:
            entries[key] = min_freq
        applied += 1
    print(f"Applied {applied} Taiwan colloquial & LINE chat phrase weights.")
    return applied


def write_dictionary(
    entries: dict[tuple[str, str], int],
    essay_freq: dict[str, int],
    output_path: Path,
    max_phrases: int,
) -> None:
    reinforce_with_rime_essay(entries, essay_freq)
    apply_taiwan_colloquial_weights(entries)

    singles: list[tuple[str, str, int]] = []
    phrases: list[tuple[str, str, int]] = []
    filtered_obscure = 0

    for (phrase, zhuyin), freq in entries.items():
        if len(phrase) == 1:
            singles.append((phrase, zhuyin, freq))
        else:
            # Filter out obscure / non-BMP / ultra-low-quality long phrases
            if not all(is_common_bmp_cjk(ch) for ch in phrase):
                filtered_obscure += 1
                continue
            if len(phrase) >= 6 and freq < 30 and phrase not in essay_freq:
                filtered_obscure += 1
                continue
            phrases.append((phrase, zhuyin, freq))

    phrases.sort(key=lambda item: (-item[2], len(item[0]), item[0], item[1]))
    if max_phrases > 0 and len(phrases) > max_phrases:
        phrases = phrases[:max_phrases]

    all_rows = singles + phrases
    all_rows.sort(key=lambda item: (-item[2], len(item[0]), item[0], item[1]))

    output_path.parent.mkdir(parents=True, exist_ok=True)
    if output_path.suffix == ".db":
        write_sqlite_db(all_rows, output_path)
    elif output_path.suffix == ".gz":
        with gzip.open(output_path, "wt", encoding="utf-8", newline="\n", compresslevel=9) as out:
            for phrase, zhuyin, freq in all_rows:
                out.write(f"{phrase}\t{zhuyin}\t{freq}\n")
    else:
        with output_path.open("w", encoding="utf-8", newline="\n") as out:
            for phrase, zhuyin, freq in all_rows:
                out.write(f"{phrase}\t{zhuyin}\t{freq}\n")

    unique_single_chars = len({item[0] for item in singles})
    unique_phrases = len({item[0] for item in phrases})
    size_kb = output_path.stat().st_size / 1024.0
    print(
        f"Generated {output_path}: {len(all_rows)} total entries "
        f"({len(singles)} single-char readings covering {unique_single_chars} unique chars, "
        f"{len(phrases)} phrase entries covering {unique_phrases} unique phrases, "
        f"filtered {filtered_obscure} obscure phrases, {size_kb:.1f} KB)"
    )

    if unique_single_chars < 10000:
        raise RuntimeError(f"Too few single chars: {unique_single_chars} < 10000")
    if len(all_rows) < 100000:
        raise RuntimeError(f"Too few total entries: {len(all_rows)} < 100000")


HTC_11_CHAR_TO_KEY: dict[str, str] = {
    ch: key
    for key, chars in [
        ("0", "ㄅㄉㄚ"),
        ("1", "ㄍㄐㄞ"),
        ("2", "ㄓㄗㄢㄦ"),
        ("3", "ㄆㄊㄛ"),
        ("4", "ㄎㄑㄟ"),
        ("5", "ㄔㄘㄣㄧ"),
        ("6", "ㄇㄋㄜ"),
        ("7", "ㄏㄒㄠㄡ"),
        ("8", "ㄕㄙㄤㄨ"),
        ("9", "ㄈㄌㄝ"),
        ("A", "ㄖㄥㄩ"),
    ]
    for ch in chars
}
TONE_CHARS_SET = set("ˊˇˋ˙ˉ")


def strip_tones(reading: str) -> str:
    return "".join(ch for ch in reading if ch not in TONE_CHARS_SET)


def encode_htc11(base_reading: str) -> str:
    return "".join(HTC_11_CHAR_TO_KEY.get(ch, "") for ch in base_reading)


def write_sqlite_db(rows: list[tuple[str, str, int]], output_path: Path) -> None:
    import sqlite3

    output_path.parent.mkdir(parents=True, exist_ok=True)
    if output_path.exists():
        output_path.unlink()

    conn = sqlite3.connect(str(output_path))
    try:
        cur = conn.cursor()
        cur.execute("PRAGMA journal_mode = OFF;")
        cur.execute("PRAGMA synchronous = OFF;")
        cur.execute("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);")
        cur.execute(
            """
            CREATE TABLE entries (
                id INTEGER PRIMARY KEY,
                word TEXT NOT NULL,
                reading TEXT NOT NULL,
                base_reading TEXT NOT NULL,
                grid_code TEXT NOT NULL,
                first_char TEXT NOT NULL,
                freq INTEGER NOT NULL
            );
            """
        )

        insert_rows = []
        for idx, (word, reading, freq) in enumerate(rows, start=1):
            base_reading = strip_tones(reading)
            grid_code = encode_htc11(base_reading)
            if not word or not reading or not base_reading or not grid_code:
                continue
            first_char = word[0]
            insert_rows.append((idx, word, reading, base_reading, grid_code, first_char, freq))

        cur.executemany(
            "INSERT INTO entries (id, word, reading, base_reading, grid_code, first_char, freq) VALUES (?, ?, ?, ?, ?, ?, ?)",
            insert_rows,
        )
        cur.execute("CREATE INDEX idx_grid_code ON entries(grid_code, freq DESC);")
        cur.execute("CREATE INDEX idx_base_reading ON entries(base_reading, freq DESC);")
        cur.execute("CREATE INDEX idx_first_char ON entries(first_char, freq DESC);")

        total_inserted = len(insert_rows)
        cur.executemany(
            "INSERT INTO meta (key, value) VALUES (?, ?)",
            [
                ("version", "1"),
                ("layout", "HTC_11"),
                ("count", str(total_inserted)),
            ],
        )
        conn.commit()
        cur.execute("VACUUM;")
        conn.commit()
    finally:
        conn.close()

    verify_sqlite_db(output_path)


def verify_sqlite_db(db_path: Path) -> None:
    import sqlite3

    conn = sqlite3.connect(str(db_path))
    try:
        cur = conn.cursor()
        count = cur.execute("SELECT COUNT(*) FROM entries").fetchone()[0]
        zenme = [r[0] for r in cur.execute("SELECT word FROM entries WHERE base_reading='ㄗㄣㄇㄜ' ORDER BY freq DESC LIMIT 20")]
        chu = [r[0] for r in cur.execute("SELECT word FROM entries WHERE reading='ㄔㄨˋ' ORDER BY freq DESC LIMIT 20")]
        chubao = [r[0] for r in cur.execute("SELECT word FROM entries WHERE reading='ㄔㄨˋㄅㄠˇ' ORDER BY freq DESC LIMIT 20")]
        meta = dict(cur.execute("SELECT key, value FROM meta").fetchall())
    finally:
        conn.close()

    size_mb = db_path.stat().st_size / (1024.0 * 1024.0)
    print(f"Verified SQLite DB {db_path} ({size_mb:.2f} MB): count={count}, meta={meta}")
    if count < 100000:
        raise RuntimeError(f"SQLite DB count too small: {count} < 100000")
    if "怎麼" not in zenme:
        raise RuntimeError(f"Verification failed: '怎麼' missing for base_reading='ㄗㄣㄇㄜ', got {zenme}")
    if "觸" not in chu:
        raise RuntimeError(f"Verification failed: '觸' missing for reading='ㄔㄨˋ', got {chu}")
    if "觸寶" not in chubao:
        raise RuntimeError(f"Verification failed: '觸寶' missing for reading='ㄔㄨˋㄅㄠˇ', got {chubao}")
    print("SQLite verification PASSED: 怎麼, 觸, 觸寶 all found with indexes!")


def load_rows_from_tsv(tsv_path: Path) -> list[tuple[str, str, int]]:
    rows: list[tuple[str, str, int]] = []
    with tsv_path.open("r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            parts = line.split("\t")
            if len(parts) != 3:
                continue
            word, reading, freq_s = parts[0].strip(), parts[1].strip(), parts[2].strip()
            if not word or not reading or not freq_s.isdigit():
                continue
            rows.append((word, reading, int(freq_s)))
    return rows


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Build indexed SQLite Zhuyin dictionary DB (zhuyin_dict.db) from libchewing + rime-essay + Taiwan colloquial phrases."
    )
    parser.add_argument(
        "--source-dir",
        type=Path,
        default=None,
        help="Optional local checkout directory for libchewing.",
    )
    parser.add_argument(
        "--from-tsv",
        type=Path,
        default=None,
        help="Build SQLite .db directly from an existing verified UTF-8 zhuyin_dict.tsv.",
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=Path("app/src/main/assets/zhuyin_dict.db"),
        help="Output .db (SQLite), .tsv, or .tsv.gz path.",
    )
    parser.add_argument(
        "--max-phrases",
        type=int,
        default=0,
        help="Maximum number of multi-character phrase entries to retain (0 = unlimited).",
    )
    args = parser.parse_args()

    if args.from_tsv is not None:
        rows = load_rows_from_tsv(args.from_tsv)
        write_sqlite_db(rows, args.output)
        return 0

    entries: dict[tuple[str, str], int] = {}
    if args.source_dir is not None:
        load_fallback_chewing_data(args.source_dir, entries)
    else:
        if not try_load_primary_raw_sources(entries):
            print("Primary raw tsi.src/phone.cin unavailable; falling back to chewing/libchewing-data...")
            load_fallback_chewing_data(None, entries)

    essay_freq = try_fetch_rime_essay()
    write_dictionary(entries, essay_freq, args.output, args.max_phrases)
    return 0


if __name__ == "__main__":
    sys.exit(main())
