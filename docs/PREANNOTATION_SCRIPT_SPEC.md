# MultiTTS 听书助手 · 外部 AI 预标注剧本规范（Schema v2）

适用版本：`MultiTTS 听书助手 v8.0.4+`（同时 100% 向下兼容旧版 `schemaVersion = 1` JSON）。

本规范专门针对**外部大模型 + Python 脚本**批量预标注有声小说而设计，核心目标：
1. **极高命中率与零串角**：通过「段落指纹 `p` + 台词指纹 `u`」双锚定，即使全书出现数百次单字台词（`"嗯"`、`"好"`、`"走吧"`），也能 100% 精准归属且不依赖章号严格一致。
2. **极小文件体积**：使用说话人字典表 + 按章分组 + 省略默认值 + 原生支持 GZIP（`.json.gz`），5 万条稀疏疑难句明文仅约 **1.4 MB**，`.json.gz` 仅约 **400 KB**（相比旧版 v1 缩小 **10~30 倍**）。
3. **稀疏精标即可，大模型标注最快**：App 导出的「疑难对话定位文件」已用真实 `TextSegmenter` + `DialogueStateMachine` 切好句子并算好 `p`/`u` 指纹。外部 AI **无需抄写长台词、无需重复标注 L1 显式“某某道”句子**，只需给每个 `[#ID|p...|u...]` 输出对应说话人！

---

## 一、推荐工作流（最快、最准、零摩擦）

1. 在 App「书库 -> 阅读书架」或「角色管理 -> 预标注剧本」点击 **「导出资源 / 预标注素材包」**，勾选导出 `.zip` 素材包，内含：
   - `正文.txt`（和/或 `正文.epub`）：与「阅读」实际听书 100% 同源的净化正文；
   - `hard_dialogues_compact.txt`（精简上下文块）和/或 `hard_dialogues_fulltext.txt`（全文原位标记）：由 App 内置真实切句器与状态机初筛出的疑难对话与心理独白，每条均带预计算指纹 `[#章.序:D|p...|u...]`；
   - `roles.yaml`：本书当前已识别的标准角色名与别名映射；
   - `PROMPT_AND_SPEC.md`：本规范与可直接发给大模型的提示词。
2. 将素材包提供给任意大模型（Gemini / Claude / GPT / DeepSeek 等），让模型只针对标记条目判定说话人，并用 Python 合并生成 `v2` 紧凑 `.json` 或 `.json.gz`。
3. 在 App「书籍角色管理 -> 预标注剧本 -> 导入剧本」直接选择该 `.json` 或 `.json.gz` 文件：
   - App 自动识别格式与是否 GZIP 压缩并入库；
   - 若脚本中出现角色表尚未收录的新角色（如新配角、`网友1`、`羊皮纸` 等），App 会自动弹窗列出名单并支持一键补录入库与自动配音。

---

## 二、Schema v2 紧凑 JSON 格式规范

### 顶层字段

```json
{
  "v": 2,
  "b": "神秘复苏",
  "m": "GEMINI_DIRECT",
  "t": 1766478000000,
  "d": "AI_SCRIPT",
  "s": ["杨间", "江艳", "青年男", "__NARRATOR__"],
  "e": {
    "1": [
      ["p8f3a1c20b4e", "u7d219e4a10f", 0],
      ["p3c11a8b90de", "u4b02f11a9e3", 1, 1]
    ],
    "2": [
      ["如果没用定位文件，也可直接写台词原文", 2],
      ["带段落指纹的原文条目", 0, 0, "p9a1b2c3d4e5"]
    ]
  },
  "c": {
    "p1a2b3c4d5e6": "S",
    "p2b3c4d5e6f7": "K",
    "p3c4d5e6f7a8": ["D", "请记住本书首发域名：www.rulianshi.cc。"],
    "p4d5e6f7a8b9": ["R", "杨间推开了门。"]
  }
}
```

| 字段 | 必填 | 说明 |
| :--- | :---: | :--- |
| `v` | 是 | 固定整数 `2` |
| `b` | 是 | 书名（与 App 书库书名一致，会自动去书名号） |
| `m` | 否 | 标注模型/工具标识，如 `"GEMINI_PRO"` / `"CLAUDE"` |
| `t` | 否 | 更新时间戳（毫秒） |
| `d` | 否 | 全文默认 `source` 标签（省略默认 `"EXTERNAL_V2"`，**禁止填 `"SM_FALLBACK"`**） |
| `s` | 建议 | 说话人标准名字符串字典数组，条目中用 0-based 整数下标引用 |
| `e` | 选填 | 按章号（字符串键，如 `"1"`, `"127"`）分组的条目二维数组（与 `c` 至少填其一） |
| `c` | 否 | 灰色可疑广告/非正文段落清洗表（以原始段落指纹 `p...` 为键，支持 `"K"` 保留白名单、`"S"` 整段跳过、`["D", "待删子串", ...]` 局部删减、`["R", "删减后正文"]` 替换） |

### 条目数组 `e[chapterIndex]` 的三种合法形态（可混用）

1. **双指纹 / 三指纹模式（强烈推荐，体积最小、零串角）**
   - 格式：`[pHash, uHash, speakerIdx]`、`[pHash, uHash, speakerIdx, segType]`，或尾部追加可选前一段指纹 `qHash`：`[pHash, uHash, speakerIdx, "q..."]` / `[pHash, uHash, speakerIdx, segType, "q..."]`
   - `pHash`：12 字符段落指纹 `p` + 11 位 hex（直接抄定位文件 `[#...|p...|u...]` 中的 `p...`）
   - `uHash`：12 字符台词指纹 `u` + 11 位 hex（直接抄定位文件 `[#...|p...|u...]` 中的 `u...`）
   - `qHash`（可选，v8.0.9+ 向下兼容扩展）：12 字符前一段指纹 `q` + 11 位 hex（算法与 `p` 完全一致），用于独立成段短句（如“嗯。”“啊？”）在同章/跨章出现多次时的 L0 上下文精确锚定；内置 `pack_v2_script.py` 会从 `hard_index.json` 自动写入，旧版未含 `qHash` 的剧本完全兼容。
   - `speakerIdx`：`s` 字典中的整数下标（也兼容直接写说话人字符串）
   - `segType`（可选）：`0` 或省略 = `"DIALOGUE"`（对白）；`1` = `"THOUGHT"`（心理独白）

2. **单指纹模式（无段落指纹时）**
   - 格式：`[uHash, speakerIdx]` 或 `[uHash, speakerIdx, segType]`

3. **原文模式（未用定位文件、直接基于 TXT 生成时）**
   - 格式：`[utteranceText, speakerIdx]` 或 `[utteranceText, speakerIdx, segType, optionalPHash]`

### 文件封装建议
- 写入 JSON 时使用无缩进紧凑输出：`json.dumps(doc, ensure_ascii=False, separators=(',', ':'))`；
- 推荐进一步用标准 GZIP 压缩保存为 `书名_script.json.gz`（App 导入按钮直接支持 `.json` 和 `.gz`，自动识别解压）。

### 极简行式文本直导（网页聊天框零脚本方案）
如果不使用 Python 脚本打包 JSON，也可直接输出纯文本 `.txt` / `.tsv` 并导入 App（自动跳过空行和 `#` 注释行）：
```text
# book: 神秘复苏
# model: GEMINI_WEB
1	p8f3a1c20b4e	u7d219e4a10f	杨间
1	p3c11a8b90de	u4b02f11a9e3	江艳	T
p1a2b3c4d5e6	SKIP
p2b3c4d5e6f7	KEEP
p3c4d5e6f7a8	DEL:请记住本书首发域名：www.rulianshi.cc。
```
也支持直接运行素材包内置的 `pack_v2_script.py`，读取 `hard_index.json` 与极简 `章.序<TAB>说话人` / `N章.序<TAB>KEEP|SKIP|DEL:...` 清单做零漏标校验并一键生成 `.json.gz`。

---

## 三、跨语言一致的指纹算法（Python 参考实现，与 App 字节级一致）

当使用 App 导出的定位文件时，**无需自行计算指纹**，直接复用标记里的 `p...` 和 `u...` 即可。
若外部脚本需要独立基于纯净正文计算指纹，请严格使用以下 12 行算法：

```python
import hashlib, json, gzip, time

def canonical_for_fp(text: str) -> str:
    out = []
    for ch in text:
        code = ord(ch)
        if ('a' <= ch <= 'z') or ('0' <= ch <= '9') or ('\u4e00' <= ch <= '\u9fff'):
            out.append(ch)
        elif 'A' <= ch <= 'Z':
            out.append(chr(code + 32))
        elif 0xFF10 <= code <= 0xFF19:
            out.append(chr(ord('0') + (code - 0xFF10)))
        elif 0xFF21 <= code <= 0xFF3A:
            out.append(chr(ord('a') + (code - 0xFF21)))
        elif 0xFF41 <= code <= 0xFF5A:
            out.append(chr(ord('a') + (code - 0xFF41)))
    return "".join(out)

def make_fp(prefix: str, text: str) -> str:
    base = canonical_for_fp(text) or text.strip().strip('“”"\'「」『』').strip()
    return prefix + hashlib.sha256(base.encode("utf-8")).hexdigest()[:11]

def paragraph_fp(paragraph: str) -> str:
    return make_fp("p", paragraph)

def prev_paragraph_fp(prev_paragraph: str) -> str:
    return make_fp("q", prev_paragraph)

def utterance_fp(utterance: str) -> str:
    return make_fp("u", utterance)
```

---

## 四、给外部大模型的标准提示词模板

```text
请基于我提供的「疑难对话定位文件」（hard_dialogues_compact.txt 或 hard_dialogues_fulltext.txt）与角色表（roles.yaml），为所有带 `[#章.序:D|p...|u...]` 或 `[#章.序:T|p...|u...]` 标记的句段判定说话人，并按 MultiTTS 听书助手 Schema v2 格式输出紧凑预标注脚本（建议 gzip 压缩为 .json.gz 或无缩进 .json）。

规则要求：
1. 具名角色优先：必须严格使用 roles.yaml 中的标准原名（name），把别名/称呼/职务归并到标准原名。
2. 未具名龙套：按年龄性别归入通用池（青年男/中年男/老年男/男童/青年女/中年女/老年女/女童），禁止臆造路人名字。
3. 论坛/群聊匿名多路发言：按 网友1、网友2... 编号，同一发言人保持编号一致。
4. 纯拟声词/无语义声音（如“砰”“哐当”“……”）：归为 __NARRATOR__。
5. 书面非人声文本（信件/日记/公告/短信等）：使用简洁自定义角色名（如 公告、短信），不要用 __SYSTEM__。
6. 心理独白（标记为 :T）：归思考者本人，在 v2 条目第 4 位填 1；普通对白（:D）省略第 4 位。
7. 灰色可疑广告/非正文（标记为 `[#N章.序|p...]`）：仅针对难分清是否属正文的片段给出三态裁决——正常剧情输出 `KEEP`（对应 `c` 中 `"K"`），整段广告/感言输出 `SKIP`（`"S"`），正文中夹杂局部广告输出 `DEL:待删连续子串`（多处用 `||` 分隔，对应 `["D", "..."]`）。
8. 必须零漏标、零重复：每个标记条目直接复用其 `p...` 和 `u...` 指纹输出，绝不抄错或修改指纹。
```
