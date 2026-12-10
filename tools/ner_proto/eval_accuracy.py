#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
准确率评估：albert-tiny(int8,BIOES) vs bert-mini(H288,BIO)
覆盖真实小说对话句式。统计 精确率/召回率/F1（人名抽取）。
"""
import numpy as np
import onnxruntime as ort


class NER:
    def __init__(self, model_path, vocab_path, labels_path=None):
        self.sess = ort.InferenceSession(model_path, providers=["CPUExecutionProvider"])
        self.tok2id = {}
        with open(vocab_path, encoding="utf-8") as f:
            for i, l in enumerate(f):
                self.tok2id[l.rstrip("\n")] = i
        if labels_path:
            with open(labels_path, encoding="utf-8") as f:
                self.labels = [l.strip() for l in f if l.strip()]
        else:
            self.labels = ["O", "B-PER", "I-PER", "B-ORG", "I-ORG",
                           "B-LOC", "I-LOC", "B-MISC", "I-MISC"]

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
        return (np.array([ids], np.int64), np.array([mask], np.int64),
                np.array([seg], np.int64))

    def persons(self, text, max_len=256):
        ids, mask, seg = self._tok(text, max_len)
        logits = self.sess.run(None, {"input_ids": ids, "attention_mask": mask,
                                      "token_type_ids": seg})[0]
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
        # 解码 PER/PERSON span
        spans = []
        cur, cur_lbl = [], ""
        for tok, lbl in zip(tokens, labels):
            if lbl == "O":
                if cur:
                    spans.append("".join(cur)); cur = []
                continue
            tag = lbl.split("-", 1)[-1] if "-" in lbl else lbl
            pre = lbl[0]
            if pre in ("B", "S"):
                if cur:
                    spans.append("".join(cur))
                cur = [tok]
            elif pre in ("I", "E"):
                if cur:
                    cur.append(tok)
                else:
                    cur = [tok]
        if cur:
            spans.append("".join(cur))
        return [s for s in spans if len(s) >= 1]


# ---------------- 测试集：期望人名集合 ----------------
CASES = [
    # 名+说/道+冒号
    ("林晚说：澈澈，你过来一下。", {"林晚"}),
    ("莉可忽然说：苍宫月，这件事你怎么看？", {"莉可", "苍宫月"}),
    ("老师走进教室，看着林玖说：你上来解这道题。", {"老师", "林玖"}),
    # 称谓+冒号
    ("班长有些不悦地皱起眉头：我们又没换过班。", {"班长"}),
    ("班长翻了个白眼，没好气道：你要是交不起的话，我帮你交！", {"班长"}),
    ("周掌柜笑了笑：客官里边请，酒菜马上就来。", {"周掌柜"}),
    # 动作描写引导（无说/道）
    ("林玖皱起眉头：别想太多。", {"林玖"}),
    ("澈澈翻了个白眼：你这是在逗我？", {"澈澈"}),
    ("苍宫月沉默片刻：此事，怕是没有那么简单。", {"苍宫月"}),
    # 动作+道
    ("林玖面无表情地看着她，淡淡道：此事莫要再提。", {"林玖"}),
    ("班主任深吸一口气，缓缓道：你们毕业了。", {"班主任"}),
    # 引号后置说话人
    ("“你说什么？”林玖冷冷地问。", {"林玖"}),
    ("“那是当然。”周掌柜满意地点头。", {"周掌柜"}),
    # 纯旁白中的并列人名（无引号）
    ("刘备、关羽和张飞在桃园结义。", {"刘备", "关羽", "张飞"}),
    ("小明昨天去了北京，见到了王老师。", {"小明"}),
    ("林玖和澈澈都愣住了。", {"林玖", "澈澈"}),
    # 小说人名
    ("苍宫月淡淡道：此事莫要再提。", {"苍宫月"}),
    ("莉可捧着书，轻声问：这句话什么意思？", {"莉可"}),
    # 对话中称呼他人
    ("旁边的澈澈忍不住插嘴：班长说得对。", {"澈澈", "班长"}),
    ("老师问：澈澈，这道题你会吗？", {"老师", "澈澈"}),
]


def evaluate(model, name, verbose=True):
    tp = fp = fn = 0
    rows = []
    for text, exp in CASES:
        preds = set(model.persons(text))
        tp_i = len(preds & exp)
        fp_i = len(preds - exp)
        fn_i = len(exp - preds)
        tp += tp_i; fp += fp_i; fn += fn_i
        rows.append((text, exp, preds, tp_i, fp_i, fn_i))
        if verbose:
            flag = "OK" if fp_i == 0 and fn_i == 0 else "  --"
            print(f"{flag} {text[:34]:<36} 期望{str(sorted(exp)):<22} 预测{str(sorted(preds)):<22}")
    prec = tp / (tp + fp) if tp + fp else 0
    rec = tp / (tp + fn) if tp + fn else 0
    f1 = 2 * prec * rec / (prec + rec) if prec + rec else 0
    print(f"\n{name}:  TP={tp} FP={fp} FN={fn}")
    print(f"  精确率={prec:.3f} 召回率={rec:.3f} F1={f1:.3f}")
    return {"p": prec, "r": rec, "f1": f1, "rows": rows}


def main():
    albert = NER("model_int8.onnx", "vocab.txt", "labels.txt")
    bertmini = NER("bertmini/model_quantized.onnx", "bertmini/vocab.txt", None)
    print("=" * 100)
    print("模型A: albert-tiny int8 (BIOES 73)")
    print("=" * 100)
    ra = evaluate(albert, "albert-tiny")
    print()
    print("=" * 100)
    print("模型B: bert-mini H288 q8 (BIO 9)")
    print("=" * 100)
    rb = evaluate(bertmini, "bert-mini")
    print()
    print("=" * 100)
    print(f"结论: albert-tiny F1={ra['f1']:.3f} | bert-mini F1={rb['f1']:.3f}")
    print("=" * 100)


if __name__ == "__main__":
    main()