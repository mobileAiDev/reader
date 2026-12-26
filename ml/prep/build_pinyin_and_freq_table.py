#!/usr/bin/env python3
"""Generate cross-platform `ml/prep/vocab_pinyin_freq.json` for all CJK tokens in `vocab.txt`
using macOS CoreFoundation ICU `Han-Latin` transliteration + mother-corpus character frequencies.

Eliminates 100% of cross-syllable alphabetical dictionary stitching in `confusion_tables.json`
and works completely offline on both macOS and Linux/Colab once `vocab_pinyin_freq.json` is saved.
"""

from __future__ import annotations

from collections import Counter
import ctypes
import ctypes.util
import json
import os
from pathlib import Path
import sys
from typing import Dict, List, Tuple

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from ml.model.tokenizer import DEFAULT_VOCAB_PATH, _is_chinese_char  # noqa: E402
from ml.prep.char_normalizer import ALL_MANDARIN_SYLLABLES, TONE_VOWEL_MAP  # noqa: E402
from ml.prep.zstd_stream import iter_jsonl_zst, write_json_atomic  # noqa: E402

OUT_JSON = REPO_ROOT / "ml/prep/vocab_pinyin_freq.json"
CLEAN_MOTHER_ZST = Path(
    os.environ.get(
        "CLEAN_MOTHER_ZST",
        str(REPO_ROOT / "ml/data_cache_corpora/corpora/clean_complete_v10/clean_complete_1200.jsonl.zst"),
    )
)

# High-frequency Mandarin polyphones (多音字): primary & secondary readings (base_syllable, tone 0..4)
COMMON_POLYPHONES: Dict[str, List[Tuple[str, int]]] = {
    "了": [("le", 0), ("liao", 3)],
    "为": [("wei", 4), ("wei", 2)],
    "着": [("zhe", 0), ("zhao", 2), ("zhuo", 2)],
    "得": [("de", 0), ("de", 2), ("dei", 3)],
    "地": [("di", 4), ("de", 0)],
    "的": [("de", 0), ("di", 4)],
    "长": [("chang", 2), ("zhang", 3)],
    "行": [("xing", 2), ("hang", 2)],
    "重": [("zhong", 4), ("chong", 2)],
    "还": [("hai", 2), ("huan", 2)],
    "发": [("fa", 1), ("fa", 4)],
    "干": [("gan", 1), ("gan", 4)],
    "只": [("zhi", 3), ("zhi", 1)],
    "看": [("kan", 4), ("kan", 1)],
    "觉": [("jue", 2), ("jiao", 4)],
    "传": [("chuan", 2), ("zhuan", 4)],
    "调": [("diao", 4), ("tiao", 2)],
    "度": [("du", 4), ("duo", 2)],
    "数": [("shu", 4), ("shu", 3)],
    "落": [("luo", 4), ("la", 4), ("lao", 4)],
    "差": [("cha", 4), ("cha", 1), ("chai", 1)],
    "强": [("qiang", 2), ("qiang", 3), ("jiang", 4)],
    "便": [("bian", 4), ("pian", 2)],
    "朝": [("chao", 2), ("zhao", 1)],
    "宿": [("su", 4), ("xiu", 3)],
    "没": [("mei", 2), ("mo", 4)],
    "种": [("zhong", 3), ("zhong", 4)],
    "少": [("shao", 3), ("shao", 4)],
    "都": [("dou", 1), ("du", 1)],
    "大": [("da", 4), ("dai", 4)],
    "好": [("hao", 3), ("hao", 4)],
    "会": [("hui", 4), ("kuai", 4)],
    "将": [("jiang", 1), ("jiang", 4)],
    "相": [("xiang", 1), ("xiang", 4)],
    "应": [("ying", 1), ("ying", 4)],
    "分": [("fen", 1), ("fen", 4)],
    "当": [("dang", 1), ("dang", 4)],
    "中": [("zhong", 1), ("zhong", 4)],
    "正": [("zheng", 4), ("zheng", 1)],
    "空": [("kong", 1), ("kong", 4)],
    "更": [("geng", 4), ("geng", 1)],
    "难": [("nan", 2), ("nan", 4)],
    "处": [("chu", 4), ("chu", 3)],
    "露": [("lu", 4), ("lou", 4)],
    "血": [("xue", 4), ("xie", 3)],
    "背": [("bei", 4), ("bei", 1)],
    "倒": [("dao", 3), ("dao", 4)],
    "弹": [("dan", 4), ("tan", 2)],
    "藏": [("cang", 2), ("zang", 4)],
    "盛": [("sheng", 4), ("cheng", 2)],
    "省": [("sheng", 3), ("xing", 3)],
    "参": [("can", 1), ("shen", 1), ("cen", 1)],
    "曾": [("ceng", 2), ("zeng", 1)],
    "薄": [("bao", 2), ("bo", 2)],
    "裳": [("shang", 0), ("chang", 2)],
    # Wave-2 audit additions (missing high-freq polyphones + neutral tones + `嗯`):
    "嗯": [("en", 0), ("en", 4)],
    "乐": [("le", 4), ("yue", 4)],
    "谁": [("shui", 2), ("shei", 2)],
    "给": [("gei", 3), ("ji", 3)],
    "量": [("liang", 4), ("liang", 2)],
    "和": [("he", 2), ("he", 4), ("huo", 2), ("huo", 4)],
    "折": [("zhe", 2), ("she", 2), ("zhe", 1)],
    "单": [("dan", 1), ("shan", 4), ("chan", 2)],
    "解": [("jie", 3), ("xie", 4), ("jie", 4)],
    "系": [("xi", 4), ("ji", 4)],
    "角": [("jiao", 3), ("jue", 2)],
    "降": [("jiang", 4), ("xiang", 2)],
    "称": [("cheng", 1), ("chen", 4)],
    "恶": [("e", 4), ("wu", 4), ("e", 3)],
    "劲": [("jin", 4), ("jing", 4)],
    "率": [("lv", 4), ("shuai", 4)],
    "模": [("mo", 2), ("mu", 2)],
    "校": [("xiao", 4), ("jiao", 4)],
    "削": [("xiao", 1), ("xue", 1)],
    "泊": [("bo", 2), ("po", 1)],
    "爪": [("zhua", 3), ("zhao", 3)],
    "说": [("shuo", 1), ("shui", 4)],
    "转": [("zhuan", 3), ("zhuan", 4)],
    "似": [("si", 4), ("shi", 4)],
    "奇": [("qi", 2), ("ji", 1)],
    "颤": [("chan", 4), ("zhan", 4)],
    "刹": [("sha", 1), ("cha", 4)],
    "卜": [("bu", 3), ("bo", 0)],
    "匙": [("shi", 0), ("chi", 2)],
    "吧": [("ba", 0), ("ba", 1)],
    "啊": [("a", 0), ("a", 1), ("a", 2), ("a", 4)],
    "吗": [("ma", 0), ("ma", 2), ("ma", 3)],
    "呢": [("ne", 0), ("ni", 2)],
    "呀": [("ya", 0), ("ya", 1)],
    "啦": [("la", 0), ("la", 1)],
    "哇": [("wa", 0), ("wa", 1)],
    "嘛": [("ma", 0), ("ma", 2)],
    "么": [("me", 0), ("ma", 0)],
    "们": [("men", 0)],
}


def _decode_icu_tone_pinyin(raw: str) -> Tuple[str, int]:
    base: List[str] = []
    tone = 0
    for ch in raw.strip():
        if ch in TONE_VOWEL_MAP:
            b, t = TONE_VOWEL_MAP[ch]
            base.append(b)
            if t > 0:
                tone = t
        elif ch.isalpha():
            base.append(ch.lower())
    b_str = "".join(base)
    # Normalize `nu`/`lu` when original had `ǚ`/`ǜ`/`ü` -> already mapped to `v` in TONE_VOWEL_MAP (`nv`, `lv`)
    return b_str, tone


def extract_all_vocab_pinyins() -> Dict[str, List[Tuple[str, int]]]:
    lib_path = ctypes.util.find_library("CoreFoundation")
    if not lib_path:
        raise RuntimeError("CoreFoundation library not found on macOS")
    cf = ctypes.cdll.LoadLibrary(lib_path)
    enc_utf8 = 0x08000100

    cf.CFStringCreateMutableCopy.argtypes = [ctypes.c_void_p, ctypes.c_long, ctypes.c_void_p]
    cf.CFStringCreateMutableCopy.restype = ctypes.c_void_p
    cf.CFStringCreateWithCString.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_uint32]
    cf.CFStringCreateWithCString.restype = ctypes.c_void_p
    cf.CFStringTransform.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p, ctypes.c_bool]
    cf.CFStringTransform.restype = ctypes.c_bool
    cf.CFStringGetCString.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_long, ctypes.c_uint32]
    cf.CFStringGetCString.restype = ctypes.c_bool
    cf.CFRelease.argtypes = [ctypes.c_void_p]

    xform_tone = cf.CFStringCreateWithCString(None, b"Han-Latin", enc_utf8)
    buf = ctypes.create_string_buffer(128)

    vocab_lines = DEFAULT_VOCAB_PATH.read_text(encoding="utf-8").splitlines()
    char_readings: Dict[str, List[Tuple[str, int]]] = {}

    for tok in vocab_lines:
        if len(tok) != 1 or not _is_chinese_char(ord(tok)):
            continue
        readings: List[Tuple[str, int]] = []
        if tok in COMMON_POLYPHONES:
            for ps, pt in COMMON_POLYPHONES[tok]:
                if (ps, pt) not in readings:
                    readings.append((ps, pt))
        src = cf.CFStringCreateWithCString(None, tok.encode("utf-8"), enc_utf8)
        if src:
            mut = cf.CFStringCreateMutableCopy(None, 0, src)
            if mut:
                cf.CFStringTransform(mut, None, xform_tone, False)
                ok = cf.CFStringGetCString(mut, buf, 128, enc_utf8)
                cf.CFRelease(mut)
                if ok:
                    raw_py = buf.value.decode("utf-8", errors="ignore").strip()
                    b_syl, tone = _decode_icu_tone_pinyin(raw_py)
                    if b_syl in ALL_MANDARIN_SYLLABLES and (b_syl, tone) not in readings:
                        readings.append((b_syl, tone))
            cf.CFRelease(src)
        if readings:
            char_readings[tok] = readings

    if xform_tone:
        cf.CFRelease(xform_tone)
    return char_readings


def compute_corpus_char_frequencies(target_chars: set[str], max_chapters_per_book: int = 8) -> Counter[str]:
    freqs: Counter[str] = Counter()
    if not CLEAN_MOTHER_ZST.is_file():
        return freqs
    for book in iter_jsonl_zst(CLEAN_MOTHER_ZST):
        chs = book.get("chapters") or []
        n_ch = len(chs)
        if n_ch == 0:
            continue
        if n_ch <= max_chapters_per_book:
            idxs = range(n_ch)
        else:
            idxs = [(k * n_ch) // max_chapters_per_book for k in range(max_chapters_per_book)]
        for idx in idxs:
            txt = str(chs[idx].get("text") or "")
            for ch in txt:
                if ch in target_chars:
                    freqs[ch] += 1
    return freqs


def main() -> None:
    readings = extract_all_vocab_pinyins()
    freqs = compute_corpus_char_frequencies(set(readings.keys()))
    payload = {
        "total_cjk_chars": len(readings),
        "total_freq_chars_counted": sum(freqs.values()),
        "chars": {
            ch: {
                "readings": [[s, t] for s, t in rds],
                "freq": int(freqs.get(ch, 0)),
            }
            for ch, rds in sorted(readings.items())
        },
    }
    write_json_atomic(OUT_JSON, payload)
    print(
        f"[PINYIN-TABLE DONE] Saved {len(readings)} CJK readings + novel frequencies "
        f"(counted {sum(freqs.values()):,} chars) -> {OUT_JSON}",
        flush=True,
    )


if __name__ == "__main__":
    main()
