#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
下载 12 层中文 RoBERTa-base CLUENER2020 INT8 量化 ONNX 模型（约 97.7MB），
并从 tokenizer.json 提取按 ID 顺序排列的纯文本 WordPiece vocab.txt。
"""

import json
import urllib.request
from pathlib import Path

BASE_URL = "https://huggingface.co/DrDavidH/firm-redact-uer-cluener2020-int8/resolve/main"

TARGETS = [
    ("model.int8.onnx", "ner/model.int8.onnx", 102458627),
    ("config.json", "ner/config.json", 2067),
]


def download_file(url: str, dst: Path, expected_size: int | None = None) -> None:
    if dst.exists() and (expected_size is None or dst.stat().st_size == expected_size):
        print(f"已存在且校验一致，跳过下载: {dst.name} ({dst.stat().st_size} bytes)")
        return
    dst.parent.mkdir(parents=True, exist_ok=True)
    tmp = dst.with_suffix(dst.suffix + ".part")
    print(f"正在下载 {url} -> {dst} ...")
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(req, timeout=180) as resp, tmp.open("wb") as f:
        total = 0
        while True:
            chunk = resp.read(1024 * 256)
            if not chunk:
                break
            f.write(chunk)
            total += len(chunk)
    tmp.replace(dst)
    print(f"下载完成: {dst.name} ({total} bytes)")
    if expected_size is not None and total != expected_size:
        raise AssertionError(f"{dst.name} 文件大小异常：期望 {expected_size}，实际 {total}")


def extract_vocab_txt(tokenizer_json_path: Path, vocab_txt_path: Path) -> None:
    data = json.loads(tokenizer_json_path.read_text(encoding="utf-8"))
    vocab_dict = data.get("model", {}).get("vocab")
    if not isinstance(vocab_dict, dict) or not vocab_dict:
        raise ValueError("tokenizer.json 中未找到 model.vocab")

    max_id = max(vocab_dict.values())
    ordered = ["[UNK]"] * (max_id + 1)
    for token, idx in vocab_dict.items():
        ordered[idx] = token

    # 校验中文 BERT 标准特殊 token ID
    assert ordered[0] == "[PAD]", f"ID 0 应为 [PAD]，实际为 {ordered[0]}"
    assert ordered[100] == "[UNK]", f"ID 100 应为 [UNK]，实际为 {ordered[100]}"
    assert ordered[101] == "[CLS]", f"ID 101 应为 [CLS]，实际为 {ordered[101]}"
    assert ordered[102] == "[SEP]", f"ID 102 应为 [SEP]，实际为 {ordered[102]}"

    vocab_txt_path.parent.mkdir(parents=True, exist_ok=True)
    vocab_txt_path.write_text("\n".join(ordered) + "\n", encoding="utf-8")
    print(f"成功导出 {vocab_txt_path}，共 {len(ordered)} 个词表项 ([PAD]=0,[UNK]=100,[CLS]=101,[SEP]=102)")


def main() -> None:
    root = Path(__file__).resolve().parent.parent
    assets_dir = root / "app" / "src" / "main" / "assets"
    src_cfg_dir = root / "tools" / "source_configs"

    for remote_name, rel_dst, exp_size in TARGETS:
        download_file(f"{BASE_URL}/{remote_name}", assets_dir / rel_dst, exp_size)

    tok_json = src_cfg_dir / "tokenizer.json"
    download_file(f"{BASE_URL}/tokenizer.json", tok_json, 439118)
    extract_vocab_txt(tok_json, assets_dir / "ner" / "vocab.txt")


if __name__ == "__main__":
    main()
