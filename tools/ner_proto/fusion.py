#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
完整融合流水线演示：模型 NER(识别真名) ∪ 主语位统计锚定(识别称谓/动作引导人)
输出：对话所有人名池（供 DialogFeature 锚定发言）
"""
import numpy as np
import onnxruntime as ort
from bench import NER, TITLE_NOUNS, post_process

# ---- 主语位统计锚定（对应 DialogFeature.discoverSpeakersByStats 的 Python 版）----
SPEECH_CHARS = "说道问答喊嚷叹叫笑道回应"
SENTENCE_VERB_CHARS = "看听说到想问觉感转抬低摇点叹沉愣怔盯瞪翻咬抿皱坐站走笑哼望瞧瞥扬挑"


def discover_by_stats(text: str):
    import re
    anchor = list(re.finditer(r"[：:]\s*[\"“‘「『]", text))
    if not anchor:
        return []
    score, shown = {}, {}
    for m in anchor:
        ci = m.start()
        head = text[:ci]
        # 取最近标点前的片段
        cut = max(head.rfind(p) for p in "。.！!？?；;、，,\n\r…") if any(p in head for p in "。.！!？?；;、，,\n\r…") else -1
        frag = head[cut + 1:ci].strip()
        # 片段开头连续汉字
        hz = ""
        for ch in frag:
            if '\u4e00' <= ch <= '\u9fff':
                hz += ch
                if len(hz) >= 6:
                    break
            else:
                break
        if len(hz) < 2:
            continue
        for i in range(len(hz) - 1):
            for ln in range(2, min(4, len(hz) - i) + 1):
                cand = hz[i:i + ln]
                w = 4 if i == 0 else (3 if i == 1 else (2 if i == 2 else 1))
                score[cand] = score.get(cand, 0) + w
                shown[cand] = shown.get(cand, 0) + 1
    out = []
    for name, sc in sorted(score.items(), key=lambda kv: -kv[1]):
        if any(c in SPEECH_CHARS for c in name) or name[0] in SENTENCE_VERB_CHARS:
            continue
        if shown[name] < 2 and sc < 6:
            continue
        if name not in out and len(name) >= 2:
            out.append(name)
    return out


def speech_anchor_titles(text: str):
    """冒号前主语称谓 → 说话人（班长/老师/掌柜…）
    覆盖两种结构：
      - 主语在句首："班长有些不悦地皱起眉头：「…」" → startswith(班长)
      - 主语紧邻冒号："……，周掌柜：「…」"           → endswith(周掌柜)"""
    out = []
    ci = text.rfind("：")
    if ci < 0:
        ci = text.rfind(":")
    if ci >= 0:
        head = text[:ci].strip()
        for t in TITLE_NOUNS:
            # 主语在句首（动作/状语在称谓之后）——最高优先级
            if head.startswith(t):
                if t not in out:
                    out.append(t)
        for t in TITLE_NOUNS:
            # 主语紧邻冒号（有前置引导语/副词）
            if head.endswith(t) and not head.startswith(t) and t not in out:
                out.append(t)
    return out


def full_pipeline(text: str, ner: NER):
    """融合：模型真名 ∪ 统计发现 ∪ 称谓锚定"""
    names = []
    # 1) 模型 NER 识别真名
    for p in ner.persons(text):
        if p not in names:
            names.append(p)
    # 2) 主语位统计发现
    for p in discover_by_stats(text):
        if p not in names:
            names.append(p)
    # 3) 称谓锚定（冒号前紧邻）
    for p in speech_anchor_titles(text):
        if p not in names:
            names.append(p)
    return names


def main():
    albert = NER("model_int8.onnx", "vocab.txt", "labels.txt", is_bioes=True)
    text = ("班长有些不悦地皱起眉头：“我们又没换过班，你总不可能连我是谁都记不住吧？”\n"
            "“……班长你有事的话，请说。”\n"
            "“这学期全班的书本费就差你一个人了，什么时候交？”\n"
            "“明天。”\n"
            "“明天周六！不上课！”\n"
            "班长翻了个白眼，没好气道：“你要是交不起的话，我帮你交！但是你得教我补习！”\n"
            "此话一出，全班瞬间安静下来。")
    print("=== 用户测试文本（班长段）===")
    print(text)
    print()
    names = full_pipeline(text, albert)
    print("=== 融合人名池 ===")
    print(names)
    print()
    # 单独展示各环节贡献
    print("  模型 NER:", albert.persons(text))
    print("  统计发现:", discover_by_stats(text))
    print("  称谓锚定:", speech_anchor_titles(text))
    # 林玖场景
    print()
    t2 = "林玖皱起眉头：“别想太多。”\n林玖面无表情地看着她，淡淡道：“此事莫要再提。”"
    print("=== 林玖场景 ===")
    print(t2)
    print("融合人名池:", full_pipeline(t2, albert))


if __name__ == "__main__":
    main()