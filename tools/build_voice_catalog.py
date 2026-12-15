#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
从 MultiTTS 离线语音包的 engines.yaml 与 config.yaml 解析全部发音人，
依据引擎代际、采样率、原生星标/真实标签以及同源去重规则进行拟人度评分与 8 大音色池分类，
输出内置资产 app/src/main/assets/voice_catalog.json。
"""

import json
import re
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple


# 8 个标准音色池常量
POOL_YOUNG_MALE = "YOUNG_MALE"
POOL_MATURE_MALE = "MATURE_MALE"
POOL_ELDER_MALE = "ELDER_MALE"
POOL_BOY_MALE = "BOY_MALE"
POOL_YOUNG_FEMALE = "YOUNG_FEMALE"
POOL_MATURE_FEMALE = "MATURE_FEMALE"
POOL_ELDER_FEMALE = "ELDER_FEMALE"
POOL_GIRL_FEMALE = "GIRL_FEMALE"

ALL_POOLS = [
    POOL_YOUNG_MALE,
    POOL_MATURE_MALE,
    POOL_ELDER_MALE,
    POOL_BOY_MALE,
    POOL_YOUNG_FEMALE,
    POOL_MATURE_FEMALE,
    POOL_ELDER_FEMALE,
    POOL_GIRL_FEMALE,
]

# 源数据已知性别偏差修正表
GENDER_CORRECTIONS = {
    "bdetts_baiyufan": "MALE",     # 👲🏻白宇帆（源标为0，实际男声）
    "bdetts_xiaonanhai": "MALE",   # ●👼🏻小男孩（源标为0，实际男童）
}

# 同源/16k 低质重复版本标记（沉底降权，避免主角撞车）
DUPLICATE_LOW_QUALITY_IDS = {
    "bytedance_BV701",
    "bytedance_BV700",
    "bytedance_BV104-md",
    "bdetts_yunxi",
    "bdetts_xiaoxiaosq",
    "bdetts_qirou",
    "bdetts_cancan",
    "bdetts_ganyu",
    "bdetts_xuanfeng111",
    "bdetts_qingyanmk2",
    "bdetts_zaoyou3_v",
}


def strip_yaml_quote(value: str) -> str:
    """去除 YAML 标量首尾成对引号并处理 null。"""
    v = value.strip()
    if len(v) >= 2 and ((v[0] == "'" and v[-1] == "'") or (v[0] == '"' and v[-1] == '"')):
        inner = v[1:-1]
        if v[0] == "'":
            inner = inner.replace("''", "'")
        return inner
    return v


def parse_engines_yaml(path: Path) -> Tuple[str, str]:
    """解析 engines.yaml，返回 (engine_code, engine_name)。"""
    text = path.read_text(encoding="utf-8")
    code = ""
    name = ""
    for line in text.splitlines():
        s = line.strip()
        if s.startswith("- code:") or s.startswith("code:"):
            code = strip_yaml_quote(s.split(":", 1)[1])
        elif s.startswith("name:") and not name:
            name = strip_yaml_quote(s.split(":", 1)[1])
    if not code:
        raise ValueError(f"未能从 {path} 解析出引擎 code")
    return code, (name or code)


def parse_speakers_config(path: Path) -> List[Dict[str, Any]]:
    """解析 config.yaml 中的全部 Speaker 对象块。"""
    text = path.read_text(encoding="utf-8")
    blocks = text.split("- !!org.nobody.multitts.tts.speaker.Speaker")
    speakers: List[Dict[str, Any]] = []
    for raw_block in blocks[1:]:
        fields: Dict[str, str] = {}
        for line in raw_block.splitlines():
            m = re.match(r"^\s+([a-zA-Z0-9_]+):\s*(.*)$", line)
            if m:
                key = m.group(1)
                val = strip_yaml_quote(m.group(2))
                fields[key] = "" if val == "null" else val
        if fields.get("code"):
            speakers.append(fields)
    return speakers


def classify_gender(voice_id: str, raw_gender: str) -> str:
    """规范化性别字段并应用已知修正。"""
    if voice_id in GENDER_CORRECTIONS:
        return GENDER_CORRECTIONS[voice_id]
    return "MALE" if raw_gender == "1" else "FEMALE"


def classify_pool(engine_code: str, speaker_code: str, display_name: str, desc: str, gender: str) -> str:
    """将发音人精确归入 8 大音色池。"""
    if engine_code == "microsoft":
        return POOL_YOUNG_MALE if gender == "MALE" else POOL_YOUNG_FEMALE

    if engine_code == "bytedance":
        if speaker_code in {"BV107_24k", "BV003", "BV701_24k", "BV701"}:
            return POOL_MATURE_MALE
        if speaker_code == "BV426_24k":
            return POOL_BOY_MALE
        if gender == "MALE":
            return POOL_YOUNG_MALE
        if speaker_code == "BV405_24k":
            return POOL_GIRL_FEMALE
        return POOL_YOUNG_FEMALE

    if engine_code == "sougou":
        if speaker_code in {"guishu", "amupro"}:
            return POOL_MATURE_MALE
        if speaker_code in {"lvxiaoran", "taotao", "timo"}:
            return POOL_BOY_MALE
        if gender == "MALE":
            return POOL_YOUNG_MALE
        if speaker_code == "shixiaoman":
            return POOL_MATURE_FEMALE
        if speaker_code == "lvxiaobing":
            return POOL_GIRL_FEMALE
        return POOL_YOUNG_FEMALE

    # bdetts 及其他聚合引擎按名称 Prefix Emoji 与描述归池
    if "👴" in display_name:
        return POOL_ELDER_MALE
    if "🧔" in display_name or (gender == "MALE" and ("中年" in desc or "丧叔" in desc)):
        return POOL_MATURE_MALE
    if "🤴" in display_name or "👨" in display_name:
        return POOL_YOUNG_MALE
    if "👲" in display_name or "👦" in display_name or ("👼" in display_name and gender == "MALE"):
        return POOL_BOY_MALE

    if "🧓" in display_name:
        return POOL_ELDER_FEMALE
    if "🧑" in display_name:
        return POOL_MATURE_FEMALE
    if "👸" in display_name or "👩🏻‍💼" in display_name or ("👩" in display_name and "🌾" not in display_name):
        return POOL_YOUNG_FEMALE
    if "👩🏻‍🌾" in display_name or "👧" in display_name or "女娃" in desc:
        return POOL_GIRL_FEMALE

    # 旁白或特殊无前缀音色兜底
    if gender == "MALE":
        return POOL_YOUNG_MALE
    return POOL_YOUNG_FEMALE


def score_naturalness(
    voice_id: str,
    engine_code: str,
    speaker_code: str,
    display_name: str,
    desc: str,
    sample_rate: int,
    is_narrator: bool,
    is_dup_low: bool,
    index_in_pack: int,
) -> Tuple[str, float]:
    """
    综合引擎代际、采样率、星标/真实标记计算拟人度分数与等级 (S/A/B/C/D)。
    引入微小的顺序递减项 (index * 0.001) 保证排序严格确定。
    """
    is_starred = ("★" in display_name) or ("※" in display_name)
    is_tomato = "🍅" in display_name
    is_real = "真实" in desc
    tiny_tiebreak = (300 - index_in_pack) * 0.001

    if engine_code == "microsoft":
        base = 99.0 + tiny_tiebreak
        return "S", round(base, 3)

    if engine_code == "bytedance":
        if sample_rate >= 24000:
            bytedance_s_priority = {
                "BV119_24k": 96.0,
                "BV123_24k": 95.6,
                "BV107_24k": 95.2,
                "BV701_24k": 94.8,
                "BV115_24k": 94.5,
                "BV009_24k": 94.2,
                "BV113_24k": 93.8,
                "BV001_24k": 93.5,
                "BV064_24k": 93.2,
            }
            if speaker_code in bytedance_s_priority:
                return "S", round(bytedance_s_priority[speaker_code], 3)
            # 其余 24k 字节音色为 A 级
            return "A", round(90.5 + tiny_tiebreak, 3)
        else:
            # 字节 16k
            score = 58.0 + tiny_tiebreak
            if is_dup_low:
                return "D", round(score - 35.0, 3)
            return "C", round(score, 3)

    if engine_code == "sougou":
        # 搜狗全员 16k，风格特色较强但偏早期合成感，归入 C 级
        score = 64.0 + tiny_tiebreak
        if "pro" in speaker_code.lower():
            score += 1.5
        return "C", round(score, 3)

    # bdetts 多引擎聚合 260
    if sample_rate >= 24000:
        if is_starred or is_tomato or is_real:
            base = 86.5
            if is_starred:
                base += 1.5
            if is_real:
                base += 1.8
            if is_tomato:
                base += 1.2
            tier = "A"
        else:
            base = 78.5
            # 聆系列或百度90013地图克隆微调
            if speaker_code.startswith("l") or "聆" in display_name:
                base += 1.5
            tier = "B"
    else:
        # 16k 百度音色
        if is_starred:
            base = 70.0
            tier = "C"
        else:
            base = 52.0
            tier = "D"

    score = base + tiny_tiebreak

    if is_narrator:
        score -= 15.0
        if tier in ("S", "A"):
            tier = "B"
        elif tier == "B":
            tier = "C"

    if is_dup_low:
        score -= 35.0
        tier = "D"

    return tier, round(score, 3)


def main() -> None:
    root = Path(__file__).resolve().parent.parent
    src_root = root / "tools" / "source_configs"
    out_path = root / "app" / "src" / "main" / "assets" / "voice_catalog.json"
    out_path.parent.mkdir(parents=True, exist_ok=True)

    # 固定按质量优先级顺序遍历目录
    pack_dirs = [
        "【微软离线】晓晓+云希",
        "【字节离线】20",
        "【百度离线】多引擎聚合260",
        "【搜狗离线】20",
    ]

    catalog: List[Dict[str, Any]] = []
    seen_ids = set()

    for dir_name in pack_dirs:
        pack_dir = src_root / dir_name
        if not pack_dir.exists():
            raise FileNotFoundError(f"找不到源配置目录: {pack_dir}")
        engine_code, engine_name = parse_engines_yaml(pack_dir / "engines.yaml")
        speakers = parse_speakers_config(pack_dir / "config.yaml")

        for idx, sp in enumerate(speakers):
            speaker_code = sp["code"]
            voice_id = f"{engine_code}_{speaker_code}"
            if voice_id in seen_ids:
                raise ValueError(f"发现重复 speakerId: {voice_id}")
            seen_ids.add(voice_id)

            display_name = sp.get("name", speaker_code)
            desc = sp.get("desc", "")
            raw_gender = sp.get("gender", "1")
            sample_rate = int(sp.get("sampleRate") or 16000)

            gender = classify_gender(voice_id, raw_gender)
            pool = classify_pool(engine_code, speaker_code, display_name, desc, gender)
            is_narrator = ("🎙" in display_name) or ("旁白" in desc)
            is_dup_low = voice_id in DUPLICATE_LOW_QUALITY_IDS

            tier, score = score_naturalness(
                voice_id=voice_id,
                engine_code=engine_code,
                speaker_code=speaker_code,
                display_name=display_name,
                desc=desc,
                sample_rate=sample_rate,
                is_narrator=is_narrator,
                is_dup_low=is_dup_low,
                index_in_pack=idx,
            )

            catalog.append({
                "id": voice_id,
                "engineCode": engine_code,
                "engineName": engine_name,
                "speakerCode": speaker_code,
                "displayName": display_name,
                "speakerName": f"{engine_name}•{display_name}",
                "desc": desc,
                "sampleRate": sample_rate,
                "gender": gender,
                "pool": pool,
                "isNarrator": is_narrator,
                "isDuplicateLowQuality": is_dup_low,
                "tier": tier,
                "naturalnessScore": score,
            })

    # 按拟人度降序输出
    catalog.sort(key=lambda x: (-x["naturalnessScore"], x["id"]))

    payload = {
        "version": 1,
        "totalCount": len(catalog),
        "voices": catalog,
    }
    out_path.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")

    print(f"成功生成 {out_path}，共 {len(catalog)} 个音色。")
    for pool in ALL_POOLS:
        pool_voices = [v for v in catalog if v["pool"] == pool]
        top5 = [f"{v['speakerName']}({v['tier']}/{v['naturalnessScore']})" for v in pool_voices[:5]]
        print(f"  [{pool}] 共 {len(pool_voices)} 个 | Top5: {', '.join(top5)}")
        if not pool_voices:
            raise AssertionError(f"音色池 {pool} 不能为空！")


if __name__ == "__main__":
    main()
