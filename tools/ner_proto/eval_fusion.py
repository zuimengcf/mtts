#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
融合评估：bert-mini(NER真名) ∪ 称谓锚定 ∪ 主语位统计发现
同一测试集，对比 纯模型 vs 融合 的精确率/召回率/F1
"""
import sys, re
import numpy as np
import onnxruntime as ort
from eval_accuracy import NER, CASES

# ---- 称谓表（与 DialogFeature.TITLE_NOUNS 对齐）----
TITLE_NOUNS = ["班长", "副班长", "学习委员", "体育委员", "劳动委员", "课代表", "组长", "舍长", "寝室长", "队长",
               "团长", "连长", "排长", "军长", "司令", "将军", "元帅", "总督", "知府", "知县", "县令", "太守",
               "掌柜", "老板", "老板娘", "经理", "主管", "主任", "校长", "院长", "所长", "局长", "处长", "科长",
               "镇长", "乡长", "村长", "书记", "主席", "老师", "班主任", "教授", "医生", "大夫", "护士", "律师",
               "法官", "警察", "警官", "保安", "司机", "师傅", "厨师", "服务员", "编辑", "记者", "主编",
               "同学", "同桌", "校友", "室友", "舍友", "学长", "学姐", "学弟", "学妹", "师兄", "师姐", "师弟", "师妹",
               "教练", "裁判", "队员", "选手", "球员", "学霸", "学神", "大佬", "大神", "前辈", "后辈",
               "大哥", "大姐", "小哥", "大叔", "大妈", "阿姨", "叔叔", "伯伯", "爷爷", "奶奶", "姥姥", "姥爷",
               "哥哥", "姐姐", "弟弟", "妹妹", "爸爸", "妈妈", "父亲", "母亲", "陛下", "王爷", "太子", "公主",
               "皇子", "丞相", "尚书", "侍郎", "大学士", "钦差", "巡抚", "大人", "官人", "娘子", "夫人", "老爷",
               "少爷", "公子", "小姐", "姑娘", "楼主", "群主", "管理员"]


def speech_anchor_titles(text: str):
    """冒号前主语称谓 → 说话人。
    对【每个冒号】取其所在句子片段（上一个句末标点/换行 → 冒号），在片段上做
    startswith（主语句首）/ endswith（紧邻冒号）/ 中间（单字姓+称谓）匹配。
    修复：多行文本时不能取"整段最后的冒号"（head 会变成整个段落）。"""
    out = []
    for m in re.finditer(r"[\uFF1A:]", text):
        ci = m.start()
        # 句子级片段：从上一个句末标点/换行后到冒号
        prev = max([text.rfind(p, 0, ci) for p in "。.!！?？;；\n" if text.rfind(p, 0, ci) >= 0] or [-1])
        sent = text[prev + 1:ci].strip()
        if not sent:
            continue
        for t in TITLE_NOUNS:
            # 主语在句首（动作/状语在称谓之后）
            if sent.startswith(t) and len(sent) < len(t) + 18 and t not in out:
                out.append(t)
        for t in TITLE_NOUNS:
            # 主语紧邻冒号（有前置引导语/副词）
            if sent.endswith(t) and not sent.startswith(t) and t not in out:
                out.append(t)
        # 中间匹配：X掌柜/Y老师 这类（单字姓 + 称谓），"周掌柜笑了笑" → "周掌柜"
        for t in TITLE_NOUNS:
            idx = sent.find(t)
            if 1 <= idx <= 3:
                prefix = sent[idx - 1:idx]
                if re.fullmatch(r"[\u4e00-\u9fff]", prefix) and (prefix + t) not in out:
                    out.append(prefix + t)
    return out


def post_tail_clean(name: str) -> str:
    """裁剪名字尾巴（动作/语气词）：苍宫月淡淡道→苍宫月；林玖冷冷地问→林玖"""
    tails = ["淡淡道", "冷冷地问", "轻声问", "低声问", "笑着说", "笑道", "叹道", "说道", "问道",
             "愤怒地说", "平静地说", "缓缓道", "沉声道", "轻声道", "冷冷道", "笑着说"]
    for t in tails:
        if name.endswith(t) and len(name) > len(t) + 1:
            return name[: -len(t)]
    # 单字动作尾
    for ch in "说问道喊叹叫嚷应":
        if name.endswith(ch) and len(name) > 2:
            return name[:-1]
    return name


def discover_by_stats(text):
    """主语位统计：锚点=任意冒号。取【句级片段】（上一句末标点/换行 → 冒号，而非最近逗号），
    因为角色名可能在 "莉可捧着书，轻声问：" 里被逗号切断（莉可在逗号前）。"""
    anchors = list(re.finditer(r"[\uFF1A:]", text))
    if not anchors:
        return []
    score, shown, first_pos = {}, {}, {}
    for m in anchors:
        ci = m.start()
        # 句子级片段：从上一个句末标点/换行后到冒号（逗号/顿号不切断——"莉可捧着书，轻声问："要保留"莉可"）
        prev = max([text.rfind(p, 0, ci) for p in "。.!！?？;；\n" if text.rfind(p, 0, ci) >= 0] or [-1])
        frag = text[prev + 1:ci].strip()
        hz = ""
        for ch in frag:
            if '\u4e00' <= ch <= '\u9fff':
                hz += ch
                if len(hz) >= 6:
                    break
            else:
                break
        if len(hz) < 1:
            continue
        for t in TITLE_NOUNS:
            if hz.startswith(t):
                score[t] = score.get(t, 0) + 4
                shown[t] = shown.get(t, 0) + 1
                first_pos[t] = min(first_pos.get(t, 99), 0)
        for i in range(len(hz) - 1):
            for ln in range(2, min(4, len(hz) - i) + 1):
                cand = hz[i:i + ln]
                w = 4 if i == 0 else (3 if i == 1 else (2 if i == 2 else 1))
                score[cand] = score.get(cand, 0) + w
                shown[cand] = shown.get(cand, 0) + 1
                first_pos[cand] = min(first_pos.get(cand, 99), i)
    # ★ STOP 词过滤：常见动词/副词/语气碎片，绝无可能是人名
    STOP = {
        "看着", "看了看", "看了", "看了一眼", "没好", "没好气", "淡淡", "缓缓", "轻轻", "微微",
        "冷冷", "静静", "轻声", "低声", "沉声", "厉声", "旁边", "身后", "面前", "这时", "忽然",
        "突然", "慢慢", "依然", "依旧", "终于", "于是", "然后", "接着", "不过", "但是", "可是",
        "因为", "所以", "如果", "虽然", "然而", "便是", "就是", "还是", "也是", "只是", "觉得",
        "知道", "听到", "看到", "说道", "问道", "想了想", "叹了口气", "翻了个", "白了一眼",
        "皱起", "皱起眉", "沉默", "沉吟", "犹豫", "迟疑", "转过头", "转过身", "抬起头", "低下头",
        "点点头", "摇摇头", "笑了笑", "抱拳", "拱手", "摊手", "耸肩", "无奈", "苦笑", "冷笑",
        "深吸", "长长", "全班", "全班同", "教室", "同学", "众人", "大家", "全场", "其他", "其余",
        "整个", "顿时", "瞬间", "片刻",
    }
    # 单字+动词尾（说/道/问/看/笑/叹/叫……）也不是人名
    VERB_TAIL = "说问道喊叹叫嚷应看笑骂哭摇头指点"

    out = []
    for name, sc in sorted(score.items(), key=lambda kv: -kv[1]):
        if not re.fullmatch(r"[\u4e00-\u9fff]+", name):
            continue
        if name in STOP or name[-1] in VERB_TAIL:
            continue
        if shown[name] < 2:
            if not (first_pos.get(name, 99) == 0 and len(name) == 2 and sc >= 4):
                continue
        if name not in out:
            out.append(name)
    # ★ 子串合并：周掌 ⊆ 周掌柜 → 只留长者；苍宫 ⊆ 苍宫月 → 只留长者
    merged = []
    for n in out:
        if any(n != m and n in m for m in out):
            continue
        merged.append(n)
    return merged


def fuse_persons(text, ner):
    names = set()
    raw = ner.persons(text)
    for p in raw:
        p = post_tail_clean(p)
        if len(p) >= 2 or (len(p) == 1 and p in "王李张刘陈杨黄赵吴周徐孙马朱胡郭何高林罗郑梁谢宋唐许韩冯邓曹彭曾肖田董袁潘于蒋蔡余杜叶程苏魏吕丁任沈姚卢姜崔钟谭陆汪范金石廖贾夏韦傅方白邹孟熊秦邱江尹薛闫段雷侯龙史陶黎贺顾毛郝龚邵万钱严覃武戴莫孔向汤" ):
            names.add(p)
    for t in speech_anchor_titles(text):
        names.add(t)
    for s in discover_by_stats(text):
        s2 = post_tail_clean(s)
        if len(s2) >= 2:
            names.add(s2)
    # ★ 引号后置说话人："那是当然。"周掌柜满意地点头 → 周掌柜
    q = re.search(r"[”’」』][。！？，,.]?\s*([\u4e00-\u9fff]{2,6}?)(?:[满意地|缓缓地|淡淡地|冷冷地|轻轻地点了点头|点点头|满意地点头|抱拳|拱手|叹道|说道|笑道|笑着说|轻声道|沉吟道])", text)
    if q:
        who = q.group(1)
        # 引号后紧邻的人名/称谓优先
        ok = False
        for t in TITLE_NOUNS:
            if who.startswith(t) or who.endswith(t):
                names.add(who); ok = True; break
        if not ok and who in raw:
            names.add(who)
    # ★ 并列扩展：林玖和澈澈/林玖、澈澈 → 双字名并列都入池
    #   允许 b 后跟轻量汉字（都/了/也/便/就/等）再接非汉字："澈澈都愣住了"
    for m in re.finditer(r"([\u4e00-\u9fff]{2})[和与、]([\u4e00-\u9fff]{2})(?:[都了也便就等]?[^\u4e00-\u9fff]|$)", text):
        a, b = m.group(1), m.group(2)
        if a in ("我们", "你们", "他们", "大家", "自己", "不是", "于是") or b in ("我们", "你们", "他们", "大家", "自己", "不是", "于是"):
            continue
        if b in ("都愣", "都笑", "都看", "都点", "都摇", "都站", "都坐", "都走", "都来", "都去"):
            continue
        names.add(a); names.add(b)
    # ★ 全局子串合并（跨来源）：
    #   - "周掌"⊆"周掌柜" → 留长者"周掌柜"（长者不是动词尾）
    #   - "班长"⊆"班长翻" → 留短者"班长"（长者"翻"是动词尾=NER 把动作吸进名字，识别错误）
    ns = list(names)
    VERB_TAIL = "说问道喊叹叫嚷应看笑骂哭摇头指点翻阅白"
    final = set()
    for n in ns:
        dropped = False
        for m in ns:
            if n == m:
                continue
            if n in m:  # n 是 m 的子串
                # 若长者 m 以动词/动作字结尾 → 长者可疑，保留短者 n（drop n 的逻辑反之）
                if m[-1] in VERB_TAIL:
                    # 长者可疑：保留短者 n，丢弃长者 m（下面处理时 m 自己会被排除）
                    pass
                else:
                    dropped = True  # 长者健康，缩 n 丢弃
                    break
        if not dropped:
            final.add(n)
    # 二次清理：把"班长翻"这类已确认动词尾长者从结果剔除
    final2 = set()
    for n in final:
        if len(n) >= 3 and n[-1] in VERB_TAIL:
            # 检查是否有健康短者存在，没有则做尾部裁剪
            base = n[:-1]
            if any(base in f and base != f for f in final):
                continue  # 短者已在池中，剔除本长者
            final2.add(base)
        else:
            final2.add(n)
    return final2


def eval_fusion(ner):
    tp = fp = fn = 0
    print(f"{'文本':<46}{'期望':<24}{'纯模型':<22}{'融合':<22}")
    print("-" * 118)
    for text, exp in CASES:
        raw = set(ner.persons(text))
        fused = fuse_persons(text, ner)
        # 纯模型
        tp1 = len(raw & exp); fp1 = len(raw - exp); fn1 = len(exp - raw)
        # 融合
        tp2 = len(fused & exp); fp2 = len(fused - exp); fn2 = len(exp - fused)
        tp += tp2; fp += fp2; fn += fn2
        flag = "OK" if fp2 == 0 and fn2 == 0 else "  --"
        print(f"{flag} {text[:34]:<36} {str(sorted(exp)):<24} {str(sorted(raw)):<22} {str(sorted(fused)):<22}")
    prec = tp / (tp + fp) if tp + fp else 0
    rec = tp / (tp + fn) if tp + fn else 0
    f1 = 2 * prec * rec / (prec + rec) if prec + rec else 0
    print(f"\n融合(bert-mini+称谓+统计): TP={tp} FP={fp} FN={fn}")
    print(f"  精确率={prec:.3f} 召回率={rec:.3f} F1={f1:.3f}")


def main():
    bertmini = NER("bertmini/model_quantized.onnx", "bertmini/vocab.txt", None)
    print("=" * 100)
    print("融合评估：bert-mini(NER) + 称谓锚定 + 主语位统计")
    print("=" * 100)
    eval_fusion(bertmini)


if __name__ == "__main__":
    main()