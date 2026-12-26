"""Loader and normalizer for public real-human Chinese Spelling Check (CSC) datasets
(CSCD-NS, ECSpell, SIGHAN 13/14/15, Wang271K) under `ml/data_cache_prep/public_csc/`.

v6.2 Fixes:
- Accepts strictly split-disjoint `(train_novel_items, val_novel_items)` keeping real `book_idx`,
  `genre`, and `book_cast` — ZERO verbatim `train` -> `val_hcsc` leakage!
- Never stitches sentences from unrelated novels into one window.
- Fixes split detection regex (`(?:^|[/._-])(test|dev|val|valid)(?:[/._-]|$)`) so `sighan15_test.json`
  and `odw.test` route strictly to `val`.
- Supports alphanumeric 3-col TSV (`id\\tsrc\\ttgt`), space-sep, ShareGPT/messages JSONL, and SGML,
  with CJK whitespace collapse and clean terminal punctuation filtering.
- Samples human lexical rules uniformly across each sentence instead of breaking on the first hit.
- Computes `para_roles` via `classify_window_special_blocks`.
"""

from __future__ import annotations

import hashlib
import json
from pathlib import Path
import random
import re
import unicodedata
from typing import Any, Dict, List, Optional, Sequence, Tuple

from ml.data.v10_clean_seven_gates import (
    BROAD_EROTICA_TERM_RE,
    EXPLICIT_R18_TERM_RE,
)
from ml.prep.confusion_and_typo_engine import (
    COMMON_WORD_TYPO_PAIRS,
    TRAD_SIMP_AMBIGUOUS_PAIRS,
    are_all_brackets_well_nested,
    classify_window_special_blocks,
    compute_entity_lock_spans,
    replay_ops_to_clean,
)

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_PUBLIC_CSC_DIR = REPO_ROOT / "ml/data_cache_prep/public_csc"

SPLIT_VAL_TOKEN_RE = re.compile(r"(?:^|[/._-])(test|dev|val|valid|validation)(?:[/._-]|$)", re.IGNORECASE)
CJK_INTER_SPACE_RE = re.compile(r"(?<=[\u4e00-\u9fff])[ \t\u3000]+(?=[\u4e00-\u9fff，。！？；：、”’」』）])")
CJK_PUNCT_LEAD_SPACE_RE = re.compile(r"(?<=[，。！？；：、“‘「『（])[ \t\u3000]+(?=[\u4e00-\u9fff])")
SGML_PASSAGE_RE = re.compile(r"<PASSAGE[^>]*>(.*?)</PASSAGE>", re.IGNORECASE | re.DOTALL)
SGML_MISTAKE_RE = re.compile(
    r'<MISTAKE[^>]*location="(\d+)"[^>]*>\s*<WRONG>(.*?)</WRONG>\s*<CORRECTION>(.*?)</CORRECTION>\s*</MISTAKE>',
    re.IGNORECASE | re.DOTALL,
)
VALID_END_PUNCT = frozenset("。！？…”」』）)】")

# Authentic real-world human native-speaker sentence-level error pairs
REAL_HUMAN_CSC_SEED_SENTENCES: Tuple[Tuple[str, str, str], ...] = (
    ("这件事已经过去很长时间了，大家早就不再提起了。", "这件事已经过去很长时间了，大家早就不再提起了。", "human_clean"),
    ("他己经连续加班三个晚上，整个人看起来疲惫不堪。", "他已经连续加班三个晚上，整个人看起来疲惫不堪。", "human_ime_shape"),
    ("面对突如其来的变故，所有人都显得有些措手不急。", "面对突如其来的变故，所有人都显得有些措手不及。", "human_idiom"),
    ("只要我们再接再励，今年一定能够顺利完成全部目标。", "只要我们再接再厉，今年一定能够顺利完成全部目标。", "human_idiom"),
    ("听到这个消息之后，她迫不急待地推开门跑了出去。", "听到这个消息之后，她迫不及待地推开门跑了出去。", "human_idiom"),
    ("经过长达半年的调查，事情的真相终于水落石出，让人莫明其妙的传言也随之消散。", "经过长达半年的调查，事情的真相终于水落石出，让人莫名其妙的传言也随之消散。", "human_idiom"),
    ("那位老教授一如继往地提前十分钟来到教室准备讲义。", "那位老教授一如既往地提前十分钟来到教室准备讲义。", "human_idiom"),
    ("山谷深处有一座隐蔽的小村落，远远望去宛如世外桃园一般宁静。", "山谷深处有一座隐蔽的小村落，远远望去宛如世外桃源一般宁静。", "human_idiom"),
    ("几个多年未见的老朋友围坐在火炉旁谈笑风声，气氛十分融洽。", "几个多年未见的老朋友围坐在火炉旁谈笑风生，气氛十分融洽。", "human_idiom"),
    ("如果继续默守成规而不思进取，迟早会被时代彻底淘汰。", "如果继续墨守成规而不思进取，迟早会被时代彻底淘汰。", "human_idiom"),
    ("他非但没有收敛，反而变本加利地向周围的同伴索要好处。", "他非但没有收敛，反而变本加厉地向周围的同伴索要好处。", "human_idiom"),
    ("那场精彩的演出让我至今记忆犹新，现场的掌声更是震憾人心。", "那场精彩的演出让我至今记忆犹新，现场的掌声更是震撼人心。", "human_ime"),
    ("请你先把这份报销单据拿到财务室核对一下帐号信息。", "请你先把这份报销单据拿到财务室核对一下账号信息。", "human_ime"),
    ("没想到短短三天时间，整条街道竞然发生了焕然一新的变化。", "没想到短短三天时间，整条街道竟然发生了焕然一新的变化。", "human_shape"),
    ("每个人都应该对自已做出的决定负责，不能总是推卸责任。", "每个人都应该对自己做出的决定负责，不能总是推卸责任。", "human_shape"),
    ("因位昨晚下了一整夜暴雨，山路变得格外泥泞难行。", "因为昨晚下了一整夜暴雨，山路变得格外泥泞难行。", "human_ime"),
    ("他仔细检查了两遍行囊，确认没有遗漏任何重要物品后才动身出发。", "他仔细检查了两遍行囊，确认没有遗漏任何重要物品后才动身出发。", "human_clean"),
    ("在那种走头无路的绝境之下，他依然保持着难得的令静。", "在那种走投无路的绝境之下，他依然保持着难得的冷静。", "human_compound"),
    ("大门外川流不息的人群把狭窄的巷子堵得水泻不通。", "大门外川流不息的人群把狭窄的巷子堵得水泄不通。", "human_ime"),
    ("双方代表经过三轮谈判，最终在关键条款上达成了妥胁。", "双方代表经过三轮谈判，最终在关键条款上达成了妥协。", "human_ime"),
    ("面对对手步步紧逼的威协，他丝毫没有退缩的意思。", "面对对手步步紧逼的威胁，他丝毫没有退缩的意思。", "human_ime"),
    ("真是不好意思，刚才是我疏忽大意算错了数额，实在非常报歉。", "真是不好意思，刚才是我疏忽大意算错了数额，实在非常抱歉。", "human_ime"),
    ("经过一番寒喧之后，宾主双方纷纷落座，开始商议正事。", "经过一番寒暄之后，宾主双方纷纷落座，开始商议正事。", "human_ime"),
    ("大夫伸出三根手指搭在病人的手腕上，仔细感受着微弱的脉膊。", "大夫伸出三根手指搭在病人的手腕上，仔细感受着微弱的脉搏。", "human_shape"),
    ("长期缺乏锻炼会导致肌肉逐渐松驰，体能也会明显下降。", "长期缺乏锻炼会导致肌肉逐渐松弛，体能也会明显下降。", "human_shape"),
    ("这里条件有限，今晚大家就先在这间客栈里凑和着住一宿吧。", "这里条件有限，今晚大家就先在这间客栈里凑合着住一宿吧。", "human_ime"),
    ("你说话总是直接了当，从来不喜欢拐弯抹角。", "你说话总是直截了当，从来不喜欢拐弯抹角。", "human_idiom"),
    ("所有新入职的学徒都必须按步就班地完成基础训练。", "所有新入职的学徒都必须按部就班地完成基础训练。", "human_idiom"),
    ("那个惊人的消息不径而走，不到半天就传遍了整座城池。", "那个惊人的消息不胫而走，不到半天就传遍了整座城池。", "human_idiom"),
    ("这两套阵法相辅相承，一旦同时开启便能发挥出惊人的威力。", "这两套阵法相辅相成，一旦同时开启便能发挥出惊人的威力。", "human_idiom"),
    ("趁着夜色掩护，骑兵队伍出奇不意地绕到了敌军后方。", "趁着夜色掩护，骑兵队伍出其不意地绕到了敌军后方。", "human_idiom"),
    ("念在你初犯且态度诚恳，这次便既住不咎，下不为例。", "念在你初犯且态度诚恳，这次便既往不咎，下不为例。", "human_shape"),
    ("那两个黑衣人鬼鬼崇崇地在院墙外徘徊了许久。", "那两个黑衣人鬼鬼祟祟地在院墙外徘徊了许久。", "human_shape"),
    ("城南的建设工程正在如火如茶地推进当中。", "城南的建设工程正在如火如荼地推进当中。", "human_shape"),
    ("他缓缓拨出腰间的长剑，剑锋在月光下泛着森冷的寒芒。", "他缓缓拔出腰间的长剑，剑锋在月光下泛着森冷的寒芒。", "human_shape"),
    ("当时情况紧急，根本容不得我们做过多得犹豫和迟疑。", "当时情况紧急，根本容不得我们做过多的犹豫和迟疑。", "human_de"),
    ("他高兴地跳了起来，跑得比谁都快，脸上满是灿烂的笑容。", "他高兴地跳了起来，跑得比谁都快，脸上满是灿烂的笑容。", "human_clean"),
    ("夜深人静得时候，窗外淅淅沥沥地下起了蒙蒙细雨。", "夜深人静的时候，窗外淅淅沥沥地下起了蒙蒙细雨。", "human_de"),
    ("少年紧紧握住拳头，慢慢得走向擂台中央。", "少年紧紧握住拳头，慢慢地走向擂台中央。", "human_de"),
    ("他的剑法快地让人根本看不清出招的轨迹。", "他的剑法快得让人根本看不清出招的轨迹。", "human_de"),
    ("我昨天在藏书阁里借的那本古籍，今天还得再仔细翻看一遍。", "我昨天在藏书阁里借的那本古籍，今天还得再仔细翻看一遍。", "human_clean"),
    ("如果明天天晴，我们再一起去城外的山顶看日出，现在先留再客栈休息吧。", "如果明天天晴，我们再一起去城外的山顶看日出，现在先留在客栈休息吧。", "human_zaizai"),
    ("同样的错误绝不能在犯第二次，你一定要牢记这次的教训。", "同样的错误绝不能再犯第二次，你一定要牢记这次的教训。", "human_zaizai"),
    ("到底哪一条路才是通往山顶的捷径，向导看着地图一时也拿不定主意。", "到底哪一条路才是通往山顶的捷径，向导看着地图一时也拿不定主意。", "human_clean"),
    ("你去那儿找他？那座废弃的院子早就没有人居住了。", "你去哪儿找他？那座废弃的院子早就没有人居住了。", "human_nana"),
    ("战场上到处都是一片狼借，残破的旌旗在寒风中猎猎作响。", "战场上到处都是一片狼藉，残破的旌旗在寒风中猎猎作响。", "human_trad_ambig"),
    ("听完师父温和的劝导，他心中总算得到了一丝慰借。", "听完师父温和的劝导，他心中总算得到了一丝慰藉。", "human_trad_ambig"),
    ("这不过是他为了推脱罪责而临时编造出来的藉口罢了。", "这不过是他为了推脱罪责而临时编造出来的借口罢了。", "human_trad_ambig"),
    ("站在高耸的哨塔顶端向下望去，整座军营的布局一目瞭然。", "站在高耸的哨塔顶端向下望去，整座军营的布局一目了然。", "human_trad_ambig"),
    ("短短数年之间，这片荒原发生了翻天复地的巨大变化。", "短短数年之间，这片荒原发生了翻天覆地的巨大变化。", "human_trad_ambig"),
    ("厚厚的积雪复盖了整片松林，天地间白茫茫一片。", "厚厚的积雪覆盖了整片松林，天地间白茫茫一片。", "human_trad_ambig"),
    ("前车之鉴就在眼前，我们绝不能重蹈复辙。", "前车之鉴就在眼前，我们绝不能重蹈覆辙。", "human_trad_ambig"),
    ("经过三天三夜的调养，他的体力终于慢慢恢覆了过来。", "经过三天三夜的调养，他的体力终于慢慢恢复了过来。", "human_trad_ambig"),
    ("掌柜拨弄着算盘，仔细核对着这个月的每一笔进出算帐。", "掌柜拨弄着算盘，仔细核对着这个月的每一笔进出算账。", "human_trad_ambig"),
    ("夜幕降临之后，士兵们在河滩边的空地上搭起了十几顶账篷。", "夜幕降临之后，士兵们在河滩边的空地上搭起了十几顶帐篷。", "human_trad_ambig"),
    ("这座古老的道观座落在云雾缭绕的青城山半山腰。", "这座古老的道观坐落在云雾缭绕的青城山半山腰。", "human_trad_ambig"),
    ("墙角挂着一副山水画，笔触苍劲有力，意境深远。", "墙角挂着一幅山水画，笔触苍劲有力，意境深远。", "human_trad_ambig"),
    ("他从抽屉里取出一幅干净的白手套戴在手上。", "他从抽屉里取出一副干净的白手套戴在手上。", "human_trad_ambig"),
    ("面对众人连番的质问，他显得一愁莫展，半天说不出一句完整的话。", "面对众人连番的质问，他显得一筹莫展，半天说不出一句完整的话。", "human_idiom"),
    ("到底谁能在这场比试中笑到最后，且让我们试目以待。", "到底谁能在这场比试中笑到最后，且让我们拭目以待。", "human_idiom"),
    ("他为人处世十分圆滑事故，在城中各方势力之间游刃有余。", "他为人处世十分圆滑世故，在城中各方势力之间游刃有余。", "human_ime"),
    ("受了这么大的委曲，她却咬着嘴唇一声不吭。", "受了这么大的委屈，她却咬着嘴唇一声不吭。", "human_ime"),
    ("一旦失去了伪装，那个伪君子很快就会原型毕露。", "一旦失去了伪装，那个伪君子很快就会原形毕露。", "human_idiom"),
)


def _stable_hash(s: str) -> int:
    return int.from_bytes(hashlib.sha256(s.encode("utf-8")).digest()[:8], "big")


from ml.prep.char_normalizer import (  # noqa: E402
    CLEAN_V67_SAFETY_RE,
    OOV_TRAD_TO_SIMP_MAP as _OOV_TRAD_MAP,
    PRESERVED_CJK_FULLWIDTH_PUNCT as _PRESERVED_FW_PUNCT,
    normalize_with_offsets,
)

def _clean_csc_text(s: str) -> str:
    txt = str(s or "").strip().replace("\ufeff", "").replace("\u3000", " ").replace("\xa0", " ").replace("―", "—").replace("•", "·")
    out_chars: List[str] = []
    for c in txt:
        cp = ord(c)
        if 0xFF01 <= cp <= 0xFF5E and c not in _PRESERVED_FW_PUNCT:
            out_chars.append(chr(cp - 0xFEE0))
        else:
            out_chars.append(c)
    txt = "".join(out_chars)
    txt = CJK_INTER_SPACE_RE.sub("", txt)
    txt = CJK_PUNCT_LEAD_SPACE_RE.sub("", txt)
    return txt


def _build_equal_len_char_ops(src: str, tgt: str) -> Optional[List[Dict[str, Any]]]:
    """Build verified character-level `ops` for equal-length human CSC `(src, tgt)` pairs."""
    if len(src) != len(tgt):
        return None
    if src == tgt:
        return []
    lines_src = src.split("\n")
    lines_tgt = tgt.split("\n")
    if len(lines_src) != len(lines_tgt) or any(len(a) != len(b) for a, b in zip(lines_src, lines_tgt)):
        return None

    ops: List[Dict[str, Any]] = []
    g_offset = 0
    for p_idx, (la, lb) in enumerate(zip(lines_src, lines_tgt)):
        c_i = 0
        n_l = len(la)
        while c_i < n_l:
            if la[c_i] != lb[c_i]:
                end_i = c_i + 1
                while end_i < n_l and la[end_i] != lb[end_i] and (end_i - c_i) < 4:
                    end_i += 1
                orig_sub = la[c_i:end_i]
                tgt_sub = lb[c_i:end_i]
                ops.append(
                    {
                        "op": "CHAR_TYPO" if (end_i - c_i) == 1 else "WORD_DISAMBIG",
                        "para_idx": p_idx,
                        "pos": c_i,
                        "noisy_start": g_offset + c_i,
                        "noisy_end": g_offset + end_i,
                        "orig": orig_sub,
                        "target": tgt_sub,
                        "replacement": tgt_sub,
                    }
                )
                c_i = end_i
            else:
                c_i += 1
        g_offset += n_l + 1

    if replay_ops_to_clean(src, ops) != tgt:
        return None
    return ops


def _extract_pair_from_dict(item: Dict[str, Any]) -> Optional[Tuple[str, str]]:
    s = item.get("original_text") or item.get("source") or item.get("src") or item.get("wrong") or ""
    t = item.get("correct_text") or item.get("target") or item.get("tgt") or item.get("right") or ""
    if not s and not t:
        # Handle ShareGPT / chat `messages` / `conversations` formats
        msgs = item.get("messages") or item.get("conversations")
        if isinstance(msgs, list) and len(msgs) >= 2:
            u_txt = str(msgs[-2].get("content") or msgs[-2].get("value") or "")
            a_txt = str(msgs[-1].get("content") or msgs[-1].get("value") or "")
            if u_txt and a_txt:
                s, t = u_txt.split("\n")[-1], a_txt.split("\n")[-1]
    sc = _clean_csc_text(str(s))
    tc = _clean_csc_text(str(t))
    if len(sc) >= 8 and len(sc) == len(tc) and sum(1 for c in tc if "\u4e00" <= c <= "\u9fff") >= 6:
        return (sc, tc)
    return None


def _parse_external_csc_file(path: Path) -> List[Tuple[str, str, str]]:
    """Parse SIGHAN / ECSpell / CSCD-NS JSON, JSONL, TSV, space-sep, ShareGPT, or SGML files."""
    pairs: List[Tuple[str, str, str]] = []
    tag = f"public_csc::{path.parent.name}/{path.name}"
    raw_txt = path.read_text(encoding="utf-8", errors="ignore").strip()
    if not raw_txt:
        return pairs

    # 1. SGML SIGHAN format
    if "<ESSAY" in raw_txt or "<PASSAGE" in raw_txt:
        for block in raw_txt.split("</ESSAY>"):
            m_p = SGML_PASSAGE_RE.search(block)
            if not m_p:
                continue
            src = _clean_csc_text(m_p.group(1))
            if len(src) < 8:
                continue
            tgt_chars = list(src)
            ok = True
            for m_err in SGML_MISTAKE_RE.finditer(block):
                loc = int(m_err.group(1)) - 1
                wrong = m_err.group(2).strip()
                corr = m_err.group(3).strip()
                if len(wrong) != len(corr) or loc < 0 or loc + len(wrong) > len(tgt_chars):
                    ok = False
                    break
                if "".join(tgt_chars[loc : loc + len(wrong)]) == wrong:
                    tgt_chars[loc : loc + len(corr)] = list(corr)
            if ok:
                tgt = "".join(tgt_chars)
                if len(src) == len(tgt) and sum(1 for c in tgt if "\u4e00" <= c <= "\u9fff") >= 6:
                    pairs.append((src, tgt, tag))
        return pairs

    # 2. JSON Array
    if raw_txt[0] == "[":
        try:
            arr = json.loads(raw_txt)
            for item in arr:
                if isinstance(item, dict):
                    pair = _extract_pair_from_dict(item)
                    if pair is not None:
                        pairs.append((pair[0], pair[1], tag))
            return pairs
        except Exception:
            pass

    # 3. JSONL / TSV / space-separated lines
    for line in raw_txt.splitlines():
        ln = line.strip()
        if not ln:
            continue
        if ln.startswith("{"):
            try:
                item = json.loads(ln)
                if isinstance(item, dict):
                    pair = _extract_pair_from_dict(item)
                    if pair is not None:
                        pairs.append((pair[0], pair[1], tag))
                continue
            except Exception:
                pass
        parts = ln.split("\t")
        if len(parts) < 2:
            # Space-separated 2-col fallback
            sp_parts = re.split(r"\s{2,}", ln)
            if len(sp_parts) >= 2:
                parts = sp_parts
        if len(parts) >= 2:
            # Handle `(id_or_label, src, tgt)` alphanumeric 3-col TSV (`odw.train`, CSCD-NS, ECSpell)
            if len(parts) >= 3:
                s1 = _clean_csc_text(parts[1])
                t1 = _clean_csc_text(parts[2])
                if len(s1) >= 8 and len(s1) == len(t1) and sum(1 for c in t1 if "\u4e00" <= c <= "\u9fff") >= 6:
                    pairs.append((s1, t1, tag))
                    continue
            s0 = _clean_csc_text(parts[0])
            t0 = _clean_csc_text(parts[1])
            if len(s0) >= 8 and len(s0) == len(t0) and sum(1 for c in t0 if "\u4e00" <= c <= "\u9fff") >= 6:
                pairs.append((s0, t0, tag))
    return pairs


_CSC_CTRL_BOM_RE = re.compile(r"[\ufeff\x00-\x08\x0b\x0c\x0e-\x1f\x7f\u200b-\u200f\u2060]")
_CSC_HW_PUNCT_RE = re.compile(r"(?:[\u4e00-\u9fff][,.;:?!'\"()]|[,.;:?!'\"()][\u4e00-\u9fff”’」』])")
_CSC_OCR_SPACE_RE = re.compile(r"[\u4e00-\u9fff][ \t\u3000]+[\u4e00-\u9fff]")
_CSC_SEP_RE = re.compile(r"[\u4e00-\u9fff][\\/|｜×\-=＝－][\u4e00-\u9fff]")
_CSC_INLINE_ASCII_RE = re.compile(
    r"(?:(?<=[\u4e00-\u9fff])[A-Za-z]{1,14}|[A-Za-z]{1,14}(?=[\u4e00-\u9fff])|(?<=[”’」』】）》])[a-z]{2,8}(?=[，。！？；：、\s]|$))"
)
_CSC_MOJI_RE = re.compile(r"(?:(?<!嫪)毐|铱誮|銥嬅|\ufffd|锟斤拷|烫烫烫)")

_CSC_TRAD_CHARS = frozenset(_OOV_TRAD_MAP.keys()) | frozenset(
    "這來沒說個為會過時後發經進動開見點長門關問間現與於給還對樣從種實當義學國電機線頭體書寫買賣聽讓請認講論識話記試該調謝誰護變讀"
    "麗髪豊円弾薬藥抜庁揺偸毎鶏臓覺臉頰傳處靜總鬧鐘馬號團隊妳広髄"
    "納牆蘭淚慾遙徹樑捲丟傢係閒蟲葯賺兇捨闢輕鋒愛別裝併穫護盡"
    "弁浜乗蔵涙瀬斎隠畳桜黙醸晩穀仏冊"
)
_VALID_ZHU_WORDS_RE = re.compile(
    r"(?:著名|著作|著述|著称|著书|著者|著协|显著|执著|原著|专著|编著|名著|卓著|昭著|土著|遗著|巨著|论著|译著|合著|新著|拙著|大著|佳著|旧著|著录)"
)
_GENDER_ANCHOR_RE = re.compile(
    r"(?:男|女|先生|小姐|女士|姑娘|少女|少年|男孩|女孩|男生|女生|父亲|母亲|爸爸|妈妈|老公|老婆|丈夫|妻子|哥哥|姐姐|弟弟|妹妹|阿姨|叔叔|大叔|大妈|婆婆|公公|王妃|公主|皇后|夫人|太太|女友|男友|闺蜜|产妇|孕妇|哥|姐|妈|爸|娘|嫂|姑|姨|妹)"
)
_FEMALE_ANCHOR_RE = re.compile(
    r"(?:女|小姐|女士|姑娘|少女|女孩|女生|母亲|妈妈|老婆|妻子|姐姐|妹妹|阿姨|大妈|婆婆|王妃|公主|皇后|夫人|太太|女友|闺蜜|产妇|孕妇|姐|妈|娘|嫂|姑|姨|妹)"
)
_MALE_ANCHOR_RE = re.compile(
    r"(?:男|先生|少年|男孩|男生|父亲|爸爸|老公|丈夫|哥哥|弟弟|叔叔|大叔|公公|男友|哥|爸|兄|叔|伯|爷)"
)
_CSC_UNFIXED_TARGET_TYPO_RE = re.compile(
    r"(?:自已|因该|周未|烦燥|烦重|做为|装做|一昧|红这脸|吧食物|大快|小快|好象|(?<!想)象我|逼作|不公会|"
    r"由于是过人|哪高高|雨势雨来越大|有人有人|渐渐渐渐|下雨下雨|我的我的|论述正确的为。|尖锐湿疣的病发|"
    r"(?<![睡自感痛错发听嗅视触幻知直醒晕察觉])觉的|不象(?!话|样|形|牙|征)|大喊以声|变的不|变的很|变的更|变的有点|生存权力|慢慢得产生|"
    r"离开他的爸爸了.{0,12}儿子|特别很喜欢到巴哥|"
    r"印象(?:卵巢|发育|健康|生活|工作|学习|心情|情绪)|肿液|就象(?!棋|牙|征|形)|"
    r"(?<![想印现景迹表幻气万抽具形对])象(?:被|一[个只座条张幅颗粒根道片场]|我|你|他|她|它|这|那|从前|以前|原来|现在|这样|那样|一样)|"
    r"^象[\u4e00-\u9fff]{2,}|己经|松驰|应为(?!何|此|之|什么|这样|如此|正|公|私)|平复下开|草原没落|SOEEY|击穿几率|"
    r"索村|一摸一样|她做得菜|他门|已身|自以为事|心无旁物|急燥感|忆忆|真得乱七八糟|慢慢得|悄悄得|问她她|的的|得得|"
    r"按耐不住|按奈不住|震憾|防碍|露网之鱼|惹事生非|(?<!协)商确(?!定)|必竟|名符其实|蜂涌而至|既使|即然|直接了当|博斗)"
)
_CSC_TRIGGER_WORDS = ("自己", "时候", "已经", "因为", "所以", "虽然")
_TIME_WORDS_PREV_FOR_TIAN = frozenset("今明昨每整当白前后续半成全")
_TIME_WORDS_NEXT_FOR_TIAN = frozenset("下上气空早晚亮黑")


_CSC_GB2312_EXEMPT_CHARS = frozenset("啰瞭徵乾藉覆黏〇")


def _norm_csc_key(text: str) -> str:
    return re.sub(r"[^\u4e00-\u9fffA-Za-z0-9]", "", unicodedata.normalize("NFKC", text)).lower()


def _is_gb2312_simplified_text(text: str) -> bool:
    for ch in text:
        if "\u4e00" <= ch <= "\u9fff" and ch not in _CSC_GB2312_EXEMPT_CHARS:
            try:
                ch.encode("gb2312")
            except UnicodeEncodeError:
                return False
    return True


def _csc_shingles_16(text: str) -> set[str]:
    norm = _norm_csc_key(text)
    if len(norm) < 16:
        return set()
    return {norm[i : i + 16] for i in range(0, len(norm) - 15)}


def _load_sym_cmap_for_csc() -> Dict[str, set[str]]:
    from ml.model.proofread_tokenizer import symmetrize_char_confusion_map
    conf_p = REPO_ROOT / "ml/data_cache_prep/confusion_tables.json"
    if conf_p.is_file():
        raw_cm = json.loads(conf_p.read_text(encoding="utf-8")).get("char_confusion_map") or {}
    else:
        from ml.prep.confusion_and_typo_engine import build_confusion_table_dict
        raw_cm = build_confusion_table_dict(max_candidates_per_char=63)
    sym = symmetrize_char_confusion_map(raw_cm, max_candidates=63)
    return {k: set(v) for k, v in sym.items()}


_CSC_BAD_ARTIFACT_RE = re.compile(
    r"(?:变观|关连性|光洲|广元从政成都出发家|远远看的|九干二百人|通讯员.{1,10}供图|"
    r"计画|显着|着名|着作|着称|原着|名着|土着|答覆|反覆|藉此|藉著|布希|蒲亭|网路|软体|硬体|萤幕|"
    r"日圆|巴塞隆纳|小罗纳度|罗纳丁荷|计程车|捷运|部落格|爱滋|讯息|"
    r"器机会|人生身体|一点跑者|二七岁|廿十五|消费著|是竟成|JalanBesar|ozakiyutaka|___|~{4,}|<[\u4e00-\u9fff]{1,3}>|"
    r"(?:指的是|包括|正确的是|如下|如下所示)[。？?]?$|"
    r"！。|？。|。。+|，。|，等(?:因素|原因)|(?:通过.{1,4}|有可能引起|或.{1,8}引起)。$|"
    r"企鹅门|朋友门|我们门|此次此次|饮食饮食|以及以及|注意注意|卷入卷入|成为成为|“”|‘’|《》|〉|"
    r"荡淫地看着.{0,60}给上了|(?<!不畏)强暴(?!富|雨)|强奸|轮奸|迷奸|奸污|性侵|性奴|"
    r"\+[\u4e00-\u9fff]|<<|>>|\[\[|\]\]|［|］|－－+〉|×{2,}|"
    r"(?:跌幅|涨幅|收在|点).{0,16}\d{4,}|\d{5,}，\d{3,}|"
    r"[\uff10-\uff19\uff21-\uff3a\uff41-\uff5a]|[A-Za-z]{14,}|"
    r"[\uFFFC\u3100-\u312F\uF900-\uFAFF\U0001F300-\U0001FAFF\uAC00-\uD7AF]|"
    r"[\u2460-\u24ff\u3220-\u3247♥♡¹²³⁴⁵⁶⁷⁸⁹⁰\ufe0f\ufe30\u2583\u3040-\u30ff\u0400-\u04ff]|"
    r"铱嬅|^\d+[A-Za-z0-9']{6,}|^·|实的比较单一|和平拆都非常|"
    r"[「」『』丨‖│○●¬]|"
    r"(?:捉|强|汉|轮|抓)、奸|屁、股|肉、体|性、爱|"
    r"^[，。；：、！？）》”」』]|，，+|：：|；；|、、+|！，|？，|，？|，！|；。|：。|，：|？。|？，|，；|：，|。？|；？|"
    r"姓名：(?:性别|姓别|年龄|地址)[:：]|学学院路|TWlns|Lang8|这这样|给给学生|"
    r"(?:带|随|看|听|笑|拿|抱|握|站|坐|走|跑|说|想|等|跟|向|对|朝|顺|沿|照|按|凭|借|靠|趁|冒|顶|迎|背|扛|提|端|捧|举|扶|拉|拖|推|抓|捏|揉|拍|打|敲|撞|踩|踏|跨|跳|飞|漂|浮|沉|流|散|透|露|闪|映|照|笼|罩|覆|盖|包|裹|缠|绕|围|守|护|伴|陪|留|藏|躲|隐|含|怀|满|充|夹|混|掺|染|沾|粘|附|贴|挂|垂|悬|飘|摇|晃|摆|抖|颤|趴|躺|卧|蹲|跪|弯|低|抬|仰|伸|张|展|开|闭|合|眯|睁|瞪|盯|望|瞅|瞧|瞄|扫|寻|找|探|摸|试|尝|闻|品|玩|弄|做|干|办|忙|赶|追|逃|避|防|抗|抵|挡|接|送|递|交|换|买|卖|租|欠|还|付|收|存|取|花|省|挣|赚|赔|亏|赢|输)著)"
)
_CSC_TW_LEXICON_RE = re.compile(
    r"(?:报导|飞弹|进帐|帐户|帐号|身分|品质|水准|资讯|录影|机率|数位|因应|透过|藉由|"
    r"北韩|南韩|义大利|纽西兰|柯林顿|布莱尔|海珊|宾拉登|雪梨|辛吉丝|莎莉丝|麦可|戈巴契夫|"
    r"中华民国|联准会|通膨|行政院|立法院|罹难|瓦斯|行动电话|仰赖|史丹福|国中|其它人|光碟|行销|企划|区公所|"
    r"其它|转帐|结帐|算帐|入帐|对帐|记帐|报帐|欠帐|坏帐|死帐|烂帐|假帐|黑帐|清帐|查帐|挂帐|赊帐|抵帐|赖帐|"
    r"部份|过份|愈来愈|耶诞|磁碟|记忆体|脚踏车|连结|收帐|份量|水份|一份子|讯号|(?<!啰)啰(?![嗦里]))"
)
_FEMALE_KIN_NOUNS_PAT = r"(?:母亲|妈妈|母|老婆|妻子|姐姐|妹妹|女儿|女友|女朋友|太太|夫人|阿姨|奶奶|外婆|姑姑|闺蜜|媳妇|婆婆|妹|姐|妈|妻|娘)"
_MALE_KIN_NOUNS_PAT = r"(?:父亲|爸爸|父|老公|丈夫|哥哥|弟弟|儿子|男友|男朋友|先生|爷爷|外公|叔叔|伯伯|哥|弟|爸|兄|叔|伯)"
_PRONOUN_SET = frozenset("他她它")
_PRONOUN_PAIR_SET = frozenset({
    ("他", "她"), ("她", "他"), ("他", "它"), ("它", "他"), ("她", "它"), ("它", "她"),
})
_OCR_DOMINANT_PAIRS = frozenset({("曰", "日"), ("干", "千"), ("末", "未")})


def _quotes_well_formed(s: str) -> bool:
    return are_all_brackets_well_nested(s)


def _is_clean_csc_target(tgt: str) -> bool:
    if not tgt or len(tgt) < 16 or len(tgt) > 360:
        return False
    if "*" in tgt or "＊" in tgt or "`" in tgt or "□" in tgt or "■" in tgt or "█" in tgt:
        return False
    if tgt[-1] not in VALID_END_PUNCT:
        return False
    if _CSC_CTRL_BOM_RE.search(tgt) or _CSC_MOJI_RE.search(tgt):
        return False
    if _CSC_HW_PUNCT_RE.search(tgt) or _CSC_OCR_SPACE_RE.search(tgt) or _CSC_SEP_RE.search(tgt):
        return False
    if _CSC_INLINE_ASCII_RE.search(tgt):
        return False
    if _CSC_BAD_ARTIFACT_RE.search(tgt) or _CSC_TW_LEXICON_RE.search(tgt) or _CSC_UNFIXED_TARGET_TYPO_RE.search(tgt):
        return False
    if EXPLICIT_R18_TERM_RE.search(tgt) or BROAD_EROTICA_TERM_RE.search(tgt) or CLEAN_V67_SAFETY_RE.search(tgt):
        return False
    if "著" in _VALID_ZHU_WORDS_RE.sub("", tgt):
        return False
    if any(ch in _CSC_TRAD_CHARS for ch in tgt) or not _is_gb2312_simplified_text(tgt):
        return False
    if not _quotes_well_formed(tgt):
        return False
    v_chk = normalize_with_offsets(tgt)
    if v_chk.normalized_text != tgt or v_chk.clue_spans:
        return False
    return True


def _apply_uniform_human_lexical_rule(
    s_clean: str,
    rules: Sequence[Tuple[str, str]],
    book_cast: Sequence[str],
    rng: random.Random,
) -> Optional[str]:
    """Find all eligible lexical rule hits in `s_clean` and pick uniformly (zero first-rule bias!)."""
    locks = compute_entity_lock_spans(s_clean, book_cast)
    hits: List[Tuple[int, str, str]] = []
    for clean_w, human_err_w in rules:
        if len(clean_w) != len(human_err_w):
            continue
        start = 0
        while True:
            idx = s_clean.find(clean_w, start)
            if idx < 0:
                break
            if not any(idx < le and (idx + len(clean_w)) > ls for ls, le in locks):
                hits.append((idx, clean_w, human_err_w))
                break
            start = idx + 1
    if not hits:
        return None
    idx, clean_w, human_err_w = rng.choice(hits)
    return s_clean[:idx] + human_err_w + s_clean[idx + len(clean_w) :]


def build_human_csc_proofread_windows(
    public_csc_dir: Path = DEFAULT_PUBLIC_CSC_DIR,
    extra_clean_novel_sentences: Sequence[str] = (),
    train_novel_items: Sequence[Dict[str, Any]] = (),
    val_novel_items: Sequence[Dict[str, Any]] = (),
    max_external_train_windows: int = 24_000,
    max_external_val_windows: int = 1_400,
    seed: int = 20261224,
) -> Tuple[List[Dict[str, Any]], List[Dict[str, Any]], Dict[str, Any]]:
    """Build strictly split-isolated `(train_windows, val_windows, stats)` from Mainland Simplified
    public CSC files (`weaxs` / `ECSpell` — skipping Taiwan `SIGHAN`), curated seed pairs, and
    1:1 clean/dirty balanced split-disjoint novel items.
    """
    rng = random.Random(seed)
    external_pairs: List[Tuple[str, str, str]] = list(REAL_HUMAN_CSC_SEED_SENTENCES)
    external_files_loaded: List[str] = []

    # v6.6: Load ALL normalized sentences & 16-grams from `sighan/{train,dev,test}.json` so hidden
    # SIGHAN/Wang271k clones re-shipped inside `weaxs/train.jsonl` & `weaxs/test.jsonl` are 100% purged!
    sighan_ref_norms: set[str] = set()
    sighan_ref_16g: set[str] = set()
    sighan_dir = public_csc_dir / "sighan"
    if sighan_dir.is_dir():
        for s_fp in sorted(sighan_dir.glob("*.json")):
            try:
                s_arr = json.loads(s_fp.read_text(encoding="utf-8", errors="ignore"))
                for it in s_arr:
                    if not isinstance(it, dict):
                        continue
                    for sk in ("original_text", "correct_text", "source", "target"):
                        sv = it.get(sk)
                        if not sv:
                            continue
                        snk = _norm_csc_key(str(sv))
                        if snk:
                            sighan_ref_norms.add(snk)
                            if len(snk) >= 16:
                                for si in range(0, len(snk) - 15):
                                    sighan_ref_16g.add(snk[si : si + 16])
            except Exception:
                continue

    if public_csc_dir.is_dir():
        for fp in sorted(public_csc_dir.rglob("*")):
            if fp.is_file() and fp.suffix.lower() in (
                ".json", ".jsonl", ".tsv", ".txt", ".train", ".test", ".dev", ".sgml",
            ):
                if "readme" in fp.name.lower():
                    continue
                rel_low = str(fp.relative_to(public_csc_dir)).lower()
                # Skip explicit Taiwan-origin SIGHAN files AND validation duplicate of test.jsonl!
                if "sighan" in rel_low:
                    continue
                if rel_low == "weaxs/validation.jsonl":
                    continue
                parsed = _parse_external_csc_file(fp)
                if parsed:
                    external_pairs.extend(parsed)
                    external_files_loaded.append(f"{fp.relative_to(public_csc_dir)} ({len(parsed)})")

    human_lexical_rules: List[Tuple[str, str]] = (
        list(COMMON_WORD_TYPO_PAIRS)
        + list(TRAD_SIMP_AMBIGUOUS_PAIRS)
        + [
            ("已经", "己经"), ("自己", "自已"), ("因为", "因位"), ("所以", "所已"),
            ("时候", "时侯"), ("竟然", "竞然"), ("震撼", "震憾"), ("抱歉", "报歉"),
            ("威胁", "威协"), ("妥协", "妥胁"), ("拔出", "拨出"),
            ("冷静", "令静"), ("账号", "帐号"), ("世故", "事故"), ("凑合", "凑和"),
            ("慢慢地", "慢慢得"), ("悄悄地", "悄悄得"), ("轻轻地", "轻轻得"), ("冷冷地", "冷冷得"),
            ("不由得", "不由地"), ("恨不得", "恨不地"), ("舍不得", "舍不地"), ("怪不得", "怪不地"),
            ("再也不", "在也不"), ("再一次", "在一次"), ("一再", "一在"),
        ]
    )

    seen_targets: set[str] = set()
    train_ext_pool: List[Tuple[str, str, str]] = []
    val_ext_pool: List[Tuple[str, str, str]] = []

    # Enforce true CSC-only spelling edits (0 GEC paraphrases, 0 punct swaps, 0 Trad!) + 16-gram train/val disjointness!
    sym_cmap = _load_sym_cmap_for_csc()

    def _is_valid_external_csc_pair(sc: str, tc: str, is_seed: bool = False) -> bool:
        if len(sc) != len(tc) or not _is_clean_csc_target(tc):
            return False
        if any(ch in _CSC_TRAD_CHARS for ch in sc) or not _is_gb2312_simplified_text(sc):
            return False
        if "著" in _VALID_ZHU_WORDS_RE.sub("", sc):
            return False
        if _CSC_BAD_ARTIFACT_RE.search(sc) or not _quotes_well_formed(sc):
            return False
        if EXPLICIT_R18_TERM_RE.search(sc) or BROAD_EROTICA_TERM_RE.search(sc) or CLEAN_V67_SAFETY_RE.search(sc):
            return False
        if "权力" in tc and "权利" in tc:
            return False
        if "得得" in tc or "的的" in tc:
            return False
        if _CSC_TW_LEXICON_RE.search(sc):
            if not (is_seed and "帐号" in sc and "账号" in tc and not _CSC_TW_LEXICON_RE.search(sc.replace("帐号", "账号"))):
                return False
        diff_idxs = [i for i, (a, b) in enumerate(zip(sc, tc)) if a != b]
        if len(diff_idxs) > 3:
            return False
        # v6.7: Strict directional gender/animacy anchor on `{他,她,它}` diffs!
        if any((sc[i], tc[i]) in _PRONOUN_PAIR_SET for i in diff_idxs):
            flipped_src = {sc[i] for i in diff_idxs if (sc[i], tc[i]) in _PRONOUN_PAIR_SET}
            for pr_ch in flipped_src:
                if sc.count(pr_ch) > sum(1 for i in diff_idxs if sc[i] == pr_ch):
                    return False
            for i in diff_idxs:
                pair_p = (sc[i], tc[i])
                if pair_p not in _PRONOUN_PAIR_SET:
                    continue
                if pair_p in (("他", "它"), ("她", "它"), ("它", "她")):
                    return False
                # v6.9: reject embedded-clause pronoun flips anchored only by matrix subject (`我妈觉得他->她`)
                if pair_p in (("他", "她"), ("她", "他")) and re.search(
                    r"(?:觉得|认为|希望|以为|相信|怀疑|听说|知道|说|问|告诉|建议|要求|劝|提醒)\s*$",
                    tc[:i],
                ):
                    emb_after = re.sub(r"[他她]的" + _FEMALE_KIN_NOUNS_PAT, "", tc[i + 1 :])
                    emb_after = re.sub(r"[他她]的" + _MALE_KIN_NOUNS_PAT, "", emb_after)
                    if pair_p == ("他", "她") and not _FEMALE_ANCHOR_RE.search(emb_after):
                        return False
                    if pair_p == ("她", "他") and not _MALE_ANCHOR_RE.search(emb_after):
                        return False
                tc_marked = tc[:i] + "\x00" + tc[i + 1 :]
                tc_no_flip = tc[:i] + tc[i + 1 :]
                # v6.10: mark flipped slot BEFORE stripping possessive kinship NPs so `他的母亲->她的母亲` strips `\x00的母亲`!
                tc_anchor_clean = re.sub(r"[他她\x00]的" + _FEMALE_KIN_NOUNS_PAT, "", tc_marked)
                tc_anchor_clean = re.sub(r"[他她\x00]的" + _MALE_KIN_NOUNS_PAT, "", tc_anchor_clean)
                tc_anchor_clean = tc_anchor_clean.replace("\x00", "")
                if pair_p == ("他", "她"):
                    if re.search(r"像.{0,12}(?:少女|妹妹|女士|女人|女孩|小姐|姑娘|妈妈|母亲|老婆|妻子|姐姐)", tc):
                        return False
                    if not _FEMALE_ANCHOR_RE.search(tc_anchor_clean):
                        return False
                    if "孩子" in tc and not re.search(r"(?:女|姑娘|小姐|妈妈|母亲|老婆|妻子|姐姐|妹妹|女儿)", tc_anchor_clean):
                        return False
                elif pair_p == ("她", "他"):
                    if not _MALE_ANCHOR_RE.search(tc_anchor_clean):
                        return False
                    if re.search(r"(?:姑娘|妈妈|小姐|女士|少女|女孩)", tc_anchor_clean):
                        return False
                elif pair_p == ("它", "他"):
                    if not _MALE_ANCHOR_RE.search(tc_no_flip):
                        return False
                    if re.search(r"(?:狗|猫|鸟|鱼|虫|树|花|车|书|桌|椅|鞋|包|球|机器|电脑|手机|玩具)", tc_no_flip):
                        return False
        if "土著" in sc and "图注" in tc:
            return False
        # v6.9: block known inverted labels in `weaxs/train.jsonl`
        if ("权利" in sc or "劝力" in sc) and "权力" in tc:
            return False
        if "不由得" in sc and "不由地" in tc:
            return False
        for i in diff_idxs:
            a, b = sc[i], tc[i]
            if not ("\u4e00" <= a <= "\u9fff" and "\u4e00" <= b <= "\u9fff"):
                return False
            # Reject Taiwan/variant target corruptions contradicting Simplified `覆`/`借`/`链`/`账`/`分` rules!
            if (a, b) in (("覆", "复"), ("借", "藉"), ("复", "覆"), ("他", "它"), ("账", "帐")):
                return False
            if (a, b) == ("链", "连") and "连结" in tc:
                return False
            if (a, b) == ("分", "份") and re.search(r"份量|水份|一份子|过份|部份", tc):
                return False
            if (a, b) in (("的", "得"), ("地", "得")):
                if re.search(r"(?:真|满满|时时刻刻|费劲|大声|悄悄|慢慢|发生|明星|努力|时间|相当|渐渐|不断|认真|仔细|非常|十分|特别|美美|相处)$", tc[max(0, i - 4) : i]):
                    return False
                if re.match(r"^(?:很|记得|进了|进步|那个|不好看|喊|去|吃|做|看|说|走|跑|写|学|干|困难|容易|简单|复杂|快乐)", tc[i + 1 : i + 4]):
                    return False
            if (a, b) == ("得", "的"):
                if (
                    i > 0
                    and sc[i - 1] in "多有好帅拿写爱说冷睡想玩儿吃做看跑走学讲唱长变显觉得懂听打开过来去受值舍恨怪容免记认晓美"
                    and re.match(r"^(?:是|吃|不得了|一塌糊涂|暗无天日|了|对不对|不好|不一样|很|太|真|好|快|慢|多|少|高|低|远|近|早|晚|清楚|明白|开心|高兴|舒服|睡|像|过|住|下|起|来|去|掉|动|出|进|着|走)", sc[i + 1 : i + 5])
                ):
                    return False
            if (a, b) == ("地", "的"):
                if re.search(r"(?:免费|主动|认真|认认真真|心平气和|慢慢|悄悄|轻轻|默默|静静|努力|仔细|不断|渐渐|逐渐|彻底|完全|严格|热烈|积极|顺利|成功|迅速|勇敢|坦然|自然|欣然|微笑|生活|学|说|走|跑|看|想|听)$", sc[max(0, i - 4) : i]):
                    return False
            if (a, b) == ("的", "地"):
                if re.match(r"^(?:社会|团体|组织|世界|国家|人群|生活|时间|地方|事情|东西|问题|方法|结果|原因|目的|意义|影响|作用|关系|机会|条件|环境|情况|状态|表现|特点|优势|缺点|方向|目标|计划|方案|制度|规定|政策|法律|文化|历史|传统|思想|观念|态度|行为|习惯|能力|水平|质量|效率|效果|价值|价格|成本|利润|收入|资源|能源|技术|科学|教育|经济|政治)", tc[i + 1 : i + 5]):
                    return False
            # Reject `今天->今夫` / time-word `天->夫` reverse corruptions!
            if (a, b) == ("天", "夫"):
                p_ch = sc[i - 1] if i > 0 else ""
                n_ch = sc[i + 1] if i + 1 < len(sc) else ""
                if p_ch in _TIME_WORDS_PREV_FOR_TIAN or n_ch in _TIME_WORDS_NEXT_FOR_TIAN:
                    return False
            if b not in sym_cmap.get(a, ()):
                return False
        if sc != tc:
            v_sc = normalize_with_offsets(sc)
            if v_sc.clue_spans:
                return False
        return True

    n_seeds = len(REAL_HUMAN_CSC_SEED_SENTENCES)
    sighan_clones_dropped = 0
    val_seen_norm: set[str] = set()
    val_shingles_16: set[str] = set()
    for p_idx, (src, tgt, tag) in enumerate(external_pairs):
        is_seed = p_idx < n_seeds
        sc = _clean_csc_text(src)
        tc = _clean_csc_text(tgt)
        if not _is_valid_external_csc_pair(sc, tc, is_seed=is_seed):
            continue
        if not is_seed and sighan_ref_norms:
            nk_t = _norm_csc_key(tc)
            nk_s = _norm_csc_key(sc)
            if nk_t in sighan_ref_norms or nk_s in sighan_ref_norms or ((_csc_shingles_16(tc) | _csc_shingles_16(sc)) & sighan_ref_16g):
                continue
        if bool(SPLIT_VAL_TOKEN_RE.search(tag)):
            val_seen_norm.add(_norm_csc_key(tc))
            val_seen_norm.add(_norm_csc_key(sc))
            val_shingles_16.update(_csc_shingles_16(tc))
            val_shingles_16.update(_csc_shingles_16(sc))

    for p_idx, (src, tgt, tag) in enumerate(external_pairs):
        is_seed = p_idx < n_seeds
        sc = _clean_csc_text(src)
        tc = _clean_csc_text(tgt)
        if not _is_valid_external_csc_pair(sc, tc, is_seed=is_seed):
            continue
        norm_tc = _norm_csc_key(tc)
        norm_sc = _norm_csc_key(sc)
        if not norm_tc or norm_tc in seen_targets:
            continue
        if not is_seed and sighan_ref_norms:
            if norm_tc in sighan_ref_norms or norm_sc in sighan_ref_norms or ((_csc_shingles_16(tc) | _csc_shingles_16(sc)) & sighan_ref_16g):
                sighan_clones_dropped += 1
                continue
        is_val = bool(SPLIT_VAL_TOKEN_RE.search(tag))
        if not is_val:
            if norm_tc in val_seen_norm or norm_sc in val_seen_norm:
                continue
            if (_csc_shingles_16(tc) | _csc_shingles_16(sc)) & val_shingles_16:
                continue
        seen_targets.add(norm_tc)
        if is_val:
            val_ext_pool.append((sc, tc, tag))
        else:
            train_ext_pool.append((sc, tc, tag))

    rng.shuffle(train_ext_pool)
    rng.shuffle(val_ext_pool)

    def _pack_external_windows(pool: Sequence[Tuple[str, str, str]], prefix: str) -> List[Dict[str, Any]]:
        """Emit clean SINGLE-SENTENCE windows (zero unrelated 3-sentence stitching!)."""
        windows: List[Dict[str, Any]] = []
        for src, tgt, tag in pool:
            if len(tgt) < 16 or len(src) != len(tgt):
                continue
            ops = _build_equal_len_char_ops(src, tgt)
            if ops is None:
                continue
            # v6.10: Public non-novel CSC lines are always single-sentence CLEAN copy/typo rows (fixes `train_hcsc::10457`).
            roles = ["CLEAN"]
            windows.append(
                {
                    "sample_id": f"{prefix}_hcsc::{len(windows)}",
                    "book_idx": -1,
                    "genre": "human_csc",
                    "csc_source": tag,
                    "mode": "zero_edit_clean" if not ops else "typo_and_censor",
                    "has_special_block": False,
                    "para_roles": roles,
                    "noisy_text": src,
                    "clean_target": tgt,
                    "entity_lock_spans": [],
                    "ops": ops,
                }
            )
        return windows

    def _build_single_novel_csc_windows(
        items: Sequence[Dict[str, Any]],
        prefix: str,
    ) -> List[Dict[str, Any]]:
        # v6.6: Split eligible novel items 50/50 BEFORE rule matching so clean/dirty stay strictly
        # balanced (~50.0%) per length bucket with ZERO lexical-rule selection bias or `[50,100)` spike!
        eligible: List[Dict[str, Any]] = []
        local_seen: set[str] = set()
        for item in items:
            s_clean = str(item.get("text") or "").strip()
            if len(s_clean) < 50 or len(s_clean) > 340 or not _is_clean_csc_target(s_clean):
                continue
            # v6.10: skip special-block novel lines (`SYS_PANEL`/`CHAT_FORUM`/`VERSE_KEEP`) so 0 non-FOLD ops hit non-CLEAN roles!
            if any(r != "CLEAN" for r in classify_window_special_blocks(s_clean.split("\n"))):
                continue
            nk = _norm_csc_key(s_clean)
            if not nk or nk in seen_targets or nk in local_seen:
                continue
            local_seen.add(nk)
            eligible.append(item)

        rng.shuffle(eligible)
        dirty_by_b: Dict[Tuple[int, int], List[Dict[str, Any]]] = {}
        clean_by_b: Dict[Tuple[int, int], List[Dict[str, Any]]] = {}
        for item in eligible:
            s_clean = str(item.get("text") or "").strip()
            b_cast = tuple(item.get("book_cast") or ())
            has_trig = 1 if any(tw in s_clean for tw in _CSC_TRIGGER_WORDS) else 0
            b_key = (len(s_clean) // 16, has_trig)
            # Reserve ~50% untouched as clean candidates first so sentences containing common words
            # (`已经`/`自己`/`时候`) appear equally in clean and dirty!
            if rng.random() < 0.50:
                clean_by_b.setdefault(b_key, []).append(item)
                continue
            s_wrong = _apply_uniform_human_lexical_rule(s_clean, human_lexical_rules, b_cast, rng)
            if s_wrong is None or s_wrong == s_clean:
                clean_by_b.setdefault(b_key, []).append(item)
                continue
            ops = _build_equal_len_char_ops(s_wrong, s_clean)
            if not ops:
                clean_by_b.setdefault(b_key, []).append(item)
                continue
            lines_w = s_wrong.split("\n")
            roles = classify_window_special_blocks(lines_w)
            raw_locks = compute_entity_lock_spans(s_wrong, b_cast, para_roles=roles)
            op_ranges = [(int(o["noisy_start"]), int(o["noisy_end"])) for o in ops]
            locks = [
                (ls, le)
                for ls, le in raw_locks
                if (le - ls) >= 2
                and not any(ls < oe and le > os_ for os_, oe in op_ranges if oe > os_)
                and not any(ls < os_ < le for os_, oe in op_ranges if oe == os_)
            ]
            dirty_by_b.setdefault(b_key, []).append(
                {
                    "sample_id": f"{prefix}_hcsc_novel::{item.get('book_idx', -1)}::{len(dirty_by_b.get(b_key, ()))}",
                    "book_idx": int(item.get("book_idx", -1)),
                    "genre": str(item.get("genre") or "human_csc_novel"),
                    "csc_source": "attested_human_lexical_in_novel",
                    "mode": "typo_and_censor",
                    "has_special_block": any(r != "CLEAN" for r in roles),
                    "para_roles": roles,
                    "noisy_text": s_wrong,
                    "clean_target": s_clean,
                    "entity_lock_spans": locks,
                    "ops": ops,
                }
            )

        dirty_wins: List[Dict[str, Any]] = []
        clean_wins: List[Dict[str, Any]] = []
        for b_key in sorted(set(dirty_by_b.keys()) | set(clean_by_b.keys())):
            db = dirty_by_b.get(b_key, [])
            cb = clean_by_b.get(b_key, [])
            rng.shuffle(db)
            rng.shuffle(cb)
            k = min(len(db), len(cb))
            for dw in db[:k]:
                nk = _norm_csc_key(dw["clean_target"])
                if nk in seen_targets:
                    continue
                seen_targets.add(nk)
                dw["sample_id"] = f"{prefix}_hcsc_novel::{dw['book_idx']}::{len(dirty_wins)}"
                dirty_wins.append(dw)
            for item in cb[:k]:
                s_clean = str(item.get("text") or "").strip()
                nk = _norm_csc_key(s_clean)
                if nk in seen_targets:
                    continue
                seen_targets.add(nk)
                b_cast = tuple(item.get("book_cast") or ())
                roles = classify_window_special_blocks(s_clean.split("\n"))
                locks = [(ls, le) for ls, le in compute_entity_lock_spans(s_clean, b_cast, para_roles=roles) if (le - ls) >= 2]
                clean_wins.append(
                    {
                        "sample_id": f"{prefix}_hcsc_novel_clean::{item.get('book_idx', -1)}::{len(clean_wins)}",
                        "book_idx": int(item.get("book_idx", -1)),
                        "genre": str(item.get("genre") or "human_csc_novel"),
                        "csc_source": "clean_single_line_novel_balance",
                        "mode": "zero_edit_clean",
                        "has_special_block": any(r != "CLEAN" for r in roles),
                        "para_roles": roles,
                        "noisy_text": s_clean,
                        "clean_target": s_clean,
                        "entity_lock_spans": locks,
                        "ops": [],
                    }
                )
        return dirty_wins + clean_wins

    tr_wins_all = _pack_external_windows(train_ext_pool, "train")
    va_wins_all = _pack_external_windows(val_ext_pool, "val")

    def _cap_balanced_windows(wins: List[Dict[str, Any]], cap: int) -> List[Dict[str, Any]]:
        """v6.7: 1:1 propensity-matched `(csc_source, len//8, cjk_bin, has_quote)` clean vs dirty
        selection (eliminates BOTH `cjk_ratio`/`quote` skew AND `csc_source` domain confounding!).
        """
        clean_by_b: Dict[Tuple[str, int, int, int], List[Dict[str, Any]]] = {}
        dirty_by_b: Dict[Tuple[str, int, int, int], List[Dict[str, Any]]] = {}
        ocr_dom_limit = max(12, int((cap if cap > 0 else len(wins)) * 0.015))
        ocr_dom_seen = 0
        for w in wins:
            ct = w["clean_target"]
            cjk_n = sum(1 for c in ct if "\u4e00" <= c <= "\u9fff")
            cjk_bin = min(10, int(round((cjk_n / max(1, len(ct))) * 10)))
            has_q = 1 if ("“" in ct or "”" in ct or "‘" in ct or "’" in ct) else 0
            src_k = str(w.get("csc_source") or "")
            b = (src_k, len(ct) // 8, cjk_bin, has_q)
            if w["mode"] == "zero_edit_clean":
                clean_by_b.setdefault(b, []).append(w)
            else:
                is_ocr_dom = any(
                    len(o.get("orig", "")) == 1 and (o["orig"], o["target"]) in _OCR_DOMINANT_PAIRS
                    for o in (w.get("ops") or ())
                )
                if is_ocr_dom:
                    if ocr_dom_seen >= ocr_dom_limit:
                        continue
                    ocr_dom_seen += 1
                dirty_by_b.setdefault(b, []).append(w)
        matched_c: List[Dict[str, Any]] = []
        matched_d: List[Dict[str, Any]] = []
        for b in sorted(set(clean_by_b.keys()) | set(dirty_by_b.keys())):
            cb = clean_by_b.get(b, [])
            db = dirty_by_b.get(b, [])
            rng.shuffle(cb)
            rng.shuffle(db)
            k = min(len(cb), len(db))
            if k > 0:
                matched_c.extend(cb[:k])
                matched_d.extend(db[:k])
        pairs_cd = list(zip(matched_c, matched_d))
        rng.shuffle(pairs_cd)
        if cap > 0:
            pairs_cd = pairs_cd[: cap // 2]
        picked: List[Dict[str, Any]] = []
        for cw, dw in pairs_cd:
            picked.append(cw)
            picked.append(dw)
        rng.shuffle(picked)
        return picked

    tr_wins = _cap_balanced_windows(tr_wins_all, max_external_train_windows)
    va_wins = _cap_balanced_windows(va_wins_all, max_external_val_windows)

    # Legacy compatibility: if only `extra_clean_novel_sentences` was supplied, treat as train-only!
    effective_train_novel = list(train_novel_items)
    if not effective_train_novel and extra_clean_novel_sentences:
        effective_train_novel = [
            {"text": s, "book_idx": -1, "book_cast": (), "genre": "human_csc_novel"}
            for s in extra_clean_novel_sentences
        ]

    tr_novel_wins = _build_single_novel_csc_windows(effective_train_novel, "train")
    va_novel_wins = _build_single_novel_csc_windows(val_novel_items, "val")
    tr_wins.extend(tr_novel_wins)
    va_wins.extend(va_novel_wins)

    # Assert ZERO exact target overlap across train and val windows!
    tr_targets = {w["clean_target"] for w in tr_wins}
    va_targets = {w["clean_target"] for w in va_wins}
    assert not (tr_targets & va_targets), "Human CSC clean_target leaked between train and val!"

    stats = {
        "external_files_loaded": external_files_loaded,
        "sighan_clones_dropped": sighan_clones_dropped,
        "external_train_sentences": len(train_ext_pool),
        "external_val_sentences": len(val_ext_pool),
        "novel_train_csc_windows": len(tr_novel_wins),
        "novel_val_csc_windows": len(va_novel_wins),
        "unique_human_csc_targets": len(seen_targets),
        "human_csc_train_windows": len(tr_wins),
        "human_csc_val_windows": len(va_wins),
    }
    return tr_wins, va_wins, stats
