#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
最终闭环验证：bert-mini 量化版 + 融合后处理，跑用户最早期"班长"测试文本
"""
import sys
sys.path.insert(0, '.')
from eval_fusion import NER, fuse_persons

def main():
    bertmini = NER("bertmini/model_quantized.onnx", "bertmini/vocab.txt", None)

    print("=" * 90)
    print("① 班长测试文本（用户早期提供）")
    print("=" * 90)
    text = ("班长有些不悦地皱起眉头：“我们又没换过班，你总不可能连我是谁都记不住吧？”\n"
            "“……班长你有事的话，请说。”\n"
            "“这学期全班的书本费就差你一个人了，什么时候交？”\n"
            "“明天。”\n"
            "“明天周六！不上课！”\n"
            "班长翻了个白眼，没好气道：“你要是交不起的话，我帮你交！但是你得教我补习！”\n"
            "此话一出，全班瞬间安静下来。")
    print(text)
    print()
    names = fuse_persons(text, bertmini)
    print(f"融合人名池: {sorted(names)}")
    print()

    print("=" * 90)
    print("② 林玖/澈澈/苍宫月等小说多角色文本")
    print("=" * 90)
    text2 = ("林玖皱起眉头：“别想太多。”\n"
             "澈澈翻了个白眼：“你这是在逗我？”\n"
             "苍宫月淡淡道：“此事莫要再提。”\n"
             "林玖面无表情地看着她，轻声问：“你们到底怎么了？”\n"
             "澈澈和苍宫月都愣住了。")
    print(text2)
    print()
    names2 = fuse_persons(text2, bertmini)
    print(f"融合人名池: {sorted(names2)}")
    print()

    print("=" * 90)
    print("③ 综合段落（多形态引导）")
    print("=" * 90)
    text3 = ("莉可捧着书，轻声问：“这句话什么意思？”\n"
             "林晚说：“澈澈，你过来一下。”\n"
             "班长翻了个白眼，没好气道：“你们别闹了！”\n"
             "周掌柜笑了笑：“客官里边请。”")
    print(text3)
    print()
    names3 = fuse_persons(text3, bertmini)
    print(f"融合人名池: {sorted(names3)}")


if __name__ == "__main__":
    main()