#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
双模型对比评测：albert-tiny (int8, BIOES 73) vs bert-mini (H288, BIO 9)
后处理统一：只取 PERSON/PER 实体，裁剪尾巴，输出说话人名候池。
"""
import numpy as np
import onnxruntime as ort

TITLE_NOUNS = ["班长", "副班长", "学习委员", "课代表", "组长", "队长", "团长", "连长", "排长", "掌柜", "老板",
               "老板娘", "经理", "主管", "主任", "校长", "院长", "所长", "局长", "处长", "科长", "镇长", "乡长",
               "村长", "书记", "主席", "老师", "教授", "医生", "大夫", "护士", "律师", "法官", "警察", "警官",
               "保安", "司机", "师傅", "厨师", "服务员", "编辑", "记者", "主编", "同学", "同桌", "室友",
               "学长", "学姐", "学弟", "学妹", "师兄", "师姐", "教练", "队员", "大哥", "大姐", "小哥", "大叔",
               "阿姨", "叔叔", "伯伯", "爷爷", "奶奶", "哥哥", "姐姐", "弟弟", "妹妹", "爸爸", "妈妈", "父亲",
               "母亲", "陛下", "王爷", "太子", "公主", "丞相", "尚书", "大人", "官人", "娘子", "夫人", "老爷",
               "少爷", "公子", "小姐", "姑娘", "楼主", "群主", "管理员", "老李", "老张", "老王", "小王", "小李"]

SPEAK_VERBS = ["说道", "问道", "答道", "喊道", "叹道", "叫道", "笑道", "应道", "嘀咕道", "喃喃道", "说", "问",
               "答", "道", "喊", "回", "叹", "叫", "嚷", "应", "开口", "轻语", "低语", "喃喃"]

ACTION_TAILS = ["淡淡道", "解释道", "补充道", "附和道", "迟疑道", "低声道", "沉声道", "轻声道", "冷冷道",
                "无奈道", "苦笑道", "笑着道", "没好气", "淡然道", "平静道", "皱眉道", "正色道", "严肃道",
                "接着说", "继续说", "接着说", "开口道", "低语道", "叹了口气说", "顿了顿说"]


class NER:
    def __init__(self, model_path, vocab_path, labels_path=None, is_bioes=True):
        self.sess = ort.InferenceSession(model_path, providers=["CPUExecutionProvider"])
        self.tok2id = {}
        with open(vocab_path, encoding="utf-8") as f:
            for i, l in enumerate(f):
                self.tok2id[l.rstrip("\n")] = i
        self.is_bioes = is_bioes
        if labels_path:
            with open(labels_path, encoding="utf-8") as f:
                self.labels = [l.strip() for l in f if l.strip()]
        else:  # bertmini 从 config 推导（BIO 9）
            self.labels = ["O", "B-PER", "I-PER", "B-ORG", "I-ORG", "B-LOC", "I-LOC", "B-MISC", "I-MISC"]

    def _tok(self, text, max_len=256):
        ids, mask, seg = [self.tok2id.get("[CLS]", 101)], [1], [0]
        for ch in text:
            if ch.isspace():
                continue
            idx = self.tok2id.get(ch, self.tok2id.get("[UNK]", 100))
            ids.append(idx); mask.append(1); seg.append(0)
            if len(ids) >= max_len - 1:
                break
        ids.append(self.tok2id.get("[SEP]", 102)); mask.append(1); seg.append(0)
        while len(ids) < max_len:
            ids.append(0); mask.append(0); seg.append(0)
        return (np.array([ids], np.int64), np.array([mask], np.int64), np.array([seg], np.int64))

    def predict(self, text, max_len=256):
        ids, mask, seg = self._tok(text, max_len)
        logits = self.sess.run(None, {"input_ids": ids, "attention_mask": mask, "token_type_ids": seg})[0]
        preds = np.argmax(logits[0], axis=-1)
        inv = {v: k for k, v in self.tok2id.items()}
        tokens, labels = [], []
        for i, (tid, mid) in enumerate(zip(ids[0], mask[0])):
            if mid == 0 or i == 0:
                continue
            t = inv.get(int(tid), "")
            if t in ("[SEP]", "[CLS]", "[PAD]", ""):
                continue
            tokens.append(t)
            labels.append(self.labels[int(preds[i])])
        return tokens, labels

    def persons(self, text):
        tokens, labels = self.predict(text)
        spans = []
        cur, cur_lbl = [], ""
        for tok, lbl in zip(tokens, labels):
            if lbl == "O":
                if cur:
                    spans.append(("".join(cur), cur_lbl)); cur, cur_lbl = [], ""
                continue
            tag = lbl.split("-", 1)[-1] if "-" in lbl else lbl
            pre = lbl[0]
            if pre in ("B", "S"):
                if cur: spans.append(("".join(cur), cur_lbl))
                cur, cur_lbl = [tok], tag
            elif pre in ("I", "E"):
                if cur and cur_lbl == tag:
                    cur.append(tok)
                else:
                    if cur: spans.append(("".join(cur), cur_lbl))
                    cur, cur_lbl = [tok], tag
        if cur: spans.append(("".join(cur), cur_lbl))
        return [s[0] for s in spans if s[1] in ("PERSON", "PER")]


def post_process(persons, text):
    """后处理：单字补全 + 尾巴裁剪 + 称谓锚定兜底"""
    out = list(persons)
    # 1) 名字尾巴清洗（"苍宫月淡淡道"→"苍宫月"）
    cleaned = []
    for p in out:
        for a in ACTION_TAILS:
            if p.endswith(a):
                p = p[: -len(a)]
                break
        for v in SPEAK_VERBS:
            if p.endswith(v) and len(p) > len(v):
                p = p[: -len(v)]
                break
        if len(p) >= 2 and p not in cleaned:
            cleaned.append(p)
    out = cleaned
    # 2) 单字扩展：模型常把 "林晚" 识别成 "林"。若冒号前出现 "X晚/张/李" 等且已知称谓表能补全
    #    简化：单字 + 冒号前紧邻一个字 → 补全为 2 字
    final = list(out)
    ci = text.rfind("：")
    if ci >= 0:
        head = text[:ci]
        for t in TITLE_NOUNS:
            if head.endswith(t) and t not in final:
                final.append(t)
    return final


CASES = [
    ("林玖皱起眉头：别想太多。", ["林玖"]),
    ("班长翻了个白眼，没好气道：你要是交不起的话，我帮你交！", ["班长"]),
    ("班长有些不悦地皱起眉头：我们又没换过班。", ["班长"]),
    ("林晚说：澈澈点点头。", ["林晚", "澈澈"]),
    ("周掌柜笑了笑：客官里边请。", ["周掌柜"]),
    ("老师走进教室，看着林玖说：你上来解这道题。", ["老师", "林玖"]),
    ("旁边的澈澈忍不住插嘴：班长说得对。", ["澈澈", "班长"]),
    ("苍宫月淡淡道：此事莫要再提。", ["苍宫月"]),
    ("刘备、关羽和张飞在桃园结义。", ["刘备", "关羽", "张飞"]),
    ("小明昨天去了北京，见到了王老师。", ["小明"]),
    ("林玖面无表情地看着她，淡淡道：别想太多。", ["林玖"]),
    ("老师问：澈澈，这道题你会吗？", ["老师", "澈澈"]),
]


def main():
    albert = NER("model_int8.onnx", "vocab.txt", "labels.txt", is_bioes=True)
    bertmini = NER("bertmini/model_quantized.onnx", "bertmini/vocab.txt", None, is_bioes=False)
    print(f"{'文本':<40}{'期望':<18}{'albert-tiny':<22}{'bert-mini':<22}")
    print("-" * 110)
    for text, exp in CASES:
        a = albert.persons(text)
        b = bertmini.persons(text)
        ap = post_process(a, text)
        bp = post_process(b, text)
        print(f"{text[:38]:<40}{str(exp):<18}{str(ap):<22}{str(bp):<22}")


if __name__ == "__main__":
    main()