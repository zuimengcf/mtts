#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
MiniRBT 同量级中文 NER 原型：
Hosstia/albert-tiny-chinese-ner-onnx (int8, 8.8MB)
- 输入: input_ids / attention_mask / token_type_ids (int64, [batch, seq])
- 输出: logits [batch, seq, 73]  (BIOES 标签, 含 PERSON)
- 用法: python3 ner_demo.py "待识别文本" [文本2 ...]
"""
import sys, argparse
import numpy as np
import onnxruntime as ort

LBL = None
TOK2ID = None

def load():
    global LBL, TOK2ID
    with open("labels.txt", encoding="utf-8") as f:
        LBL = [l.strip() for l in f if l.strip()]
    TOK2ID = {}
    with open("vocab.txt", encoding="utf-8") as f:
        for i, l in enumerate(f):
            TOK2ID[l.rstrip("\n")] = i

def is_chinese(ch: str) -> bool:
    return '\u4e00' <= ch <= '\u9fff'

def tokenize(text: str, max_len: int = 256):
    """中文按单字 + 英文/数字按 wordpiece；含 [CLS]/[SEP]"""
    ids, mask, seg = [], [], []
    ids.append(TOK2ID.get("[CLS]", 101)); mask.append(1); seg.append(0)
    for ch in text:
        if ch.isspace():
            continue
        if is_chinese(ch) or ch in "，。！？、；：""''（）《》…—":
            t = ch
        else:
            t = ch  # 英文/数字/符号按单 token 近似（原型阶段；wordpiece 细化后续做）
        idx = TOK2ID.get(t, TOK2ID.get("[UNK]", 100))
        ids.append(idx); mask.append(1); seg.append(0)
        if len(ids) >= max_len - 1:
            break
    ids.append(TOK2ID.get("[SEP]", 102)); mask.append(1); seg.append(0)
    # pad to max_len
    while len(ids) < max_len:
        ids.append(0); mask.append(0); seg.append(0)
    return (np.array([ids], dtype=np.int64),
            np.array([mask], dtype=np.int64),
            np.array([seg], dtype=np.int64))

def bioes_to_spans(tokens, labels):
    """BIOES 解码：返回 [(实体文本, 标签)]"""
    spans = []
    cur, cur_lbl = [], ""
    for tok, lbl in zip(tokens, labels):
        if lbl == "O":
            if cur:
                spans.append(("".join(cur), cur_lbl)); cur, cur_lbl = [], ""
            continue
        tag = lbl.split("-", 1)[-1] if "-" in lbl else lbl
        pre = lbl[0]
        if pre == "B" or pre == "S":
            if cur:
                spans.append(("".join(cur), cur_lbl))
            cur, cur_lbl = [tok], tag
        elif pre == "I" or pre == "E":
            if cur and cur_lbl == tag:
                cur.append(tok)
            else:
                if cur:
                    spans.append(("".join(cur), cur_lbl))
                cur, cur_lbl = [tok], tag
    if cur:
        spans.append(("".join(cur), cur_lbl))
    return spans

def run(text: str, sess, max_len=256):
    ids, mask, seg = tokenize(text, max_len)
    logits = sess.run(None, {"input_ids": ids, "attention_mask": mask, "token_type_ids": seg})[0]  # [1, seq, 73]
    preds = np.argmax(logits[0], axis=-1)  # [seq]
    tokens, labels = [], []
    for i, (tid, mid) in enumerate(zip(ids[0], mask[0])):
        if mid == 0 or i == 0:
            continue
        t = next((k for k, v in TOK2ID.items() if v == int(tid)), f"<{tid}>")
        if t in ("[SEP]", "[CLS]", "[PAD]"):
            continue
        tokens.append(t)
        labels.append(LBL[int(preds[i])])
    spans = bioes_to_spans(tokens, labels)
    return spans

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("texts", nargs="+", help="待识别文本")
    ap.add_argument("--max-len", type=int, default=256)
    args = ap.parse_args()
    load()
    sess = ort.InferenceSession("model_int8.onnx", providers=["CPUExecutionProvider"])
    for t in args.texts:
        spans = run(t, sess, args.max_len)
        persons = [s[0] for s in spans if s[1] == "PERSON"]
        print(f"\n文本: {t}")
        print(f"  全部实体: {spans}")
        print(f"  人名: {persons}")

if __name__ == "__main__":
    main()