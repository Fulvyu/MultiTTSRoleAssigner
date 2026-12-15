#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
从开源 jieba 中文词典筛选约 4 万条高频非人名/非称谓现代汉语双字词，
生成 app/src/main/assets/ner/common_bigrams.txt，用于源头切词切断二字人名吞字。
"""

import json
import urllib.request
from pathlib import Path

JIEBA_URLS = [
    "https://raw.githubusercontent.com/fxsjy/jieba/master/jieba/dict.txt",
    "https://cdn.jsdelivr.net/gh/fxsjy/jieba@master/jieba/dict.txt",
]

# 屏蔽人名/专名类词性
BLOCKED_POS = {"nr", "nrfg", "nrt", "nz"}

# 偏高频功能/谓词类词性（较低词频门槛即可入选）
PREDICATE_POS_PREFIXES = ("v", "d", "a", "p", "c", "u", "r", "m", "q", "f")

# 明确补充网文人名后极易连写的动作/神态/情态双字词
CORE_NOVEL_BIGRAMS = [
    "正在", "正要", "正欲", "正想", "正准", "正色", "正是", "正好", "正巧",
    "扫视", "扫过", "扫了", "扫向", "扫一", "扫着", "扫去",
    "压低", "压着", "压住", "压根", "压制", "压下", "压在",
    "冷哼", "冷笑", "冷冷", "冷声", "冷着", "冷眼",
    "淡淡", "缓缓", "微微", "轻轻", "低声", "沉声", "沉吟", "皱眉", "挑眉",
    "眼神", "目光", "脸色", "神色", "表情", "面色", "嘴角", "眉头",
    "后退", "转身", "回头", "抬头", "低头", "伸手", "摆手", "点头", "摇头",
    "站起", "起身", "坐下", "走来", "走近", "走进", "走出", "走去", "离开",
    "开口", "盯着", "看着", "望着", "瞧着", "瞪着", "推了", "拉了", "摸了",
    "拄着", "提着", "咬着", "眯着", "眯起", "握紧", "攥紧", "抬起", "放下",
    "突然", "忽然", "连忙", "急忙", "立刻", "马上", "顿时", "缓缓", "悄然",
]


def ensure_jieba_dict(dst: Path) -> None:
    if dst.exists() and dst.stat().st_size > 1_000_000:
        print(f"使用已有 jieba 词典缓存: {dst} ({dst.stat().st_size} bytes)")
        return
    dst.parent.mkdir(parents=True, exist_ok=True)
    last_err = None
    for url in JIEBA_URLS:
        try:
            print(f"正在下载 jieba 词典: {url} ...")
            req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
            with urllib.request.urlopen(req, timeout=60) as resp:
                data = resp.read()
            if len(data) < 1_000_000:
                raise ValueError(f"下载内容异常偏小: {len(data)} bytes")
            dst.write_bytes(data)
            print(f"下载成功: {dst} ({len(data)} bytes)")
            return
        except Exception as exc:
            print(f"下载失败 ({url}): {exc}")
            last_err = exc
    raise RuntimeError(f"无法下载 jieba 词典: {last_err}")


def is_cjk_char(ch: str) -> bool:
    return "\u4e00" <= ch <= "\u9fff"


def main() -> None:
    root = Path(__file__).resolve().parent.parent
    dict_path = root / "tools" / "source_configs" / "jieba_dict.txt"
    ner_model_path = root / "app" / "src" / "main" / "assets" / "ner_model.json"
    out_path = root / "app" / "src" / "main" / "assets" / "ner" / "common_bigrams.txt"

    ensure_jieba_dict(dict_path)

    # 加载称谓词表与保护后缀，防止将称谓当成动作切词
    ner_data = json.loads(ner_model_path.read_text(encoding="utf-8"))
    blocked_words = set(ner_data.get("titles", {}).keys())
    blocked_words.update({"大爷", "叔叔", "大叔", "长老", "真君", "师傅", "师父", "小姐", "姑娘", "先生", "公子", "少爷", "奶奶", "婆婆", "姥姥", "大妈", "阿姨"})

    scored_words: dict[str, int] = {}
    for raw_line in dict_path.read_text(encoding="utf-8").splitlines():
        parts = raw_line.strip().split()
        if len(parts) < 2:
            continue
        word = parts[0]
        if len(word) != 2:
            continue
        if not (is_cjk_char(word[0]) and is_cjk_char(word[1])):
            continue
        if word in blocked_words:
            continue
        try:
            freq = int(parts[1])
        except ValueError:
            continue
        pos = parts[2].lower() if len(parts) >= 3 else ""
        if pos in BLOCKED_POS:
            continue

        is_pred_or_func = pos.startswith(PREDICATE_POS_PREFIXES)
        min_freq = 8 if is_pred_or_func else 25
        if freq < min_freq:
            continue

        # 对谓词/副词稍微提高排序优先级
        rank_score = freq * 2 if is_pred_or_func else freq
        if word not in scored_words or rank_score > scored_words[word]:
            scored_words[word] = rank_score

    # 按热度降序取前 45000 条
    top_words = [w for w, _ in sorted(scored_words.items(), key=lambda x: (-x[1], x[0]))[:45000]]
    final_set = set(top_words)

    for w in CORE_NOVEL_BIGRAMS:
        if len(w) == 2 and w not in blocked_words and w not in final_set:
            top_words.append(w)
            final_set.add(w)

    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text("\n".join(top_words) + "\n", encoding="utf-8")

    size_kb = out_path.stat().st_size / 1024.0
    for must in ("正在", "正要", "扫视", "扫了", "压低", "冷哼"):
        assert must in final_set, f"缺失关键校验词: {must}"
    print(f"成功生成 {out_path} ({size_kb:.1f} KB)，共 {len(top_words)} 条双字词")


if __name__ == "__main__":
    main()
