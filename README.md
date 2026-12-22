# MultiTTS 听书助手（MultiTTS Role Assigner & SmartProxy）

面向中文长篇有声小说与 **MultiTTS**、**Legado（阅读 MD3 / 原版）** 的一体化原生 Android 听书配音工具（当前版本 `v8.0.3`），基于 **Kotlin + Jetpack Compose + Room + ONNX Runtime** 构建。现已合并 **MultiTTS 配角助手** 与 **MultiTTS 智能代理（疑难对话裁判）**，统一支持晴朗 Bento 浅色与夜间深色模式。

---

## 核心特性

1. **离线 12 层深度学习 NER + 单份内存共享**
   - 内置 `uer/roberta-base-finetuned-cluener2020-chinese` INT8 量化 ONNX 模型，结合 4.3 万常见双字词前瞻切分与防吞字清理；
   - 配角全文扫描与实时听书代理共享同一套 `ModelLifecycleManager`，严控原生内存占并支持空闲自动释放。

2. **配角工程管理 + Legado（阅读 MD3）双通道联动**
   - 支持本地导入 `.txt` / `.epub`，也支持直接通过 Android `ReaderProvider` 免配置直连或 HTTP `WebService` 读取 `io.legato.kazusa`（阅读 MD3）书架、当前阅读进度与净化正文，支持 4 档章节范围提取与增量追更；
   - 8 大音色分池、动态 `S/A/B/C/D` 梯队、区间安全回收、`roles.zip` 一键导出/分享。

3. **六级疑难对话智能裁判代理 + 上下游双兼容**
   - **书库 ↔ 代理双向直通**：在书库/阅读中将任意书籍「设为当前听书」，代理在朗读时根据阅读 MD3 传来的书名智能匹配同名书籍（匹配不到或走系统 TTS 时自动兜底当前听书）；听书时动态发现的新角色、纠偏改音色与拉黑的非人名实时写回书库；
   - **6 级对话状态机**：隔离对话内嵌转述、分离第一人称“我”主角音色与 `【叮！…】` 系统提示、支持心理独白归属、无“xx道/xx说”纯动作/神态继承与双向 Lookahead；
   - **上下游双兼容**：内置本地 HTTP TTS 服务（一键 `legado://import/httpTTS` 导入阅读 MD3）及 Android 系统 `TextToSpeechService`，直连原版 MultiTTS 本地转发服务（`:8774` + 跨采样率 WAV 无缝拼接）并支持隐形锚点兼容包兜底。

4. **全应用统一音色库 & 端侧 GGUF 增强模型支持**
   - 统一音色池直接支持单条音色**真声试听**、一键设为「默认旁白 / 第一人称主角 / 系统提示」、从 MultiTTS `/voices` 同步实时音色以及轻量化语音包直读导入；
   - 「增强档端侧大模型 (GGUF)」支持 `Qwen3.5-2B` / `Qwen3-4B-Instruct-2507` / `Qwen3.5-4B` 等推荐模型，支持过滤 `<think>` 思考链与剧本预标注。

5. **轻量备份、两级音频预读与安全加固（v8.0）**
   - **导出/导入备份**：一键导出音色评级与书库全部角色分配为 JSON（自动剥离在线引擎敏感密钥）；导入后若某音色尚未导入 MultiTTS，会在音色名右侧显示灰色 `[未导入Multitts]` 标记，并支持书库定位与「查看原文章节」高亮阅读；
   - **防卡顿预读**：L1 内存 + L2 磁盘两级 WAV 音频缓存（`>=85%` 模糊命中）、8774 端口 60s 熔断器与前台实时抢占，显著降低听书卡顿；
   - **安全与并发加固**：`android:allowBackup="false"`、Shizuku Shell 参数严格转义与路径校验、`LegadoHttpTtsServer` 协程化与来源校验、`LlmRefiner` 拒绝公网明文 HTTP、导入与音频读取大小上限保护。

6. **Qwen3.5 无损兼容、模型状态检测与极致省电（v8.0.2）**
   - **Qwen3.5 融合张量零损自动适配**：自动检测并无损拆分新版 `llama.cpp` 导出的 `attn_qkv_gate` / `ssm_beta_alpha` 融合张量及孤立 MTP 层声明，透出真实加载异常并内置加载失败熔断；
   - **模型管理与状态检测 + 首页状态栏**：实时显示各模型驻留与 Native 内存占用、支持「暂停模型（锁定防重载）」「卸载内存（展示释放前后对比）」「移除模型文件」三动作及「一键实测推理」；
   - **按需保活与后台零唤醒**：前台生命周期驱动 UI 刷新（切后台/熄屏零轮询），关闭 ONNX 线程自旋，仅在真实听书期间动态续期防休眠锁，连续 5 分钟无请求自动停止预读、卸载模型并解绑下游 MultiTTS。

7. **后台运行稳定性优化（v8.0.3）**
   - 修复端侧本地模型在后台持续执行任务期间意外停止运行的问题，优化长任务生命周期管理与异常恢复表现，提升后台推理稳定性。

---

## 本地开发与构建

### 1. 环境准备（JDK 17 + Android SDK API 34）

- 若你是新克隆仓库且 `app/src/main/assets/ner/model.int8.onnx` 不存在，请先运行：

```bash
python tools/download_bert_ner.py
```

### 2. 命令行编译与测试

```powershell
.\build-apk.ps1                    # 本地离线运行全量单测并打包同签名 Release APK（默认）
.\build-apk.ps1 -BuildType Debug   # 运行单测并打包 Debug APK
.\build-apk.ps1 -SkipTests         # 跳过单元测试直接打包
.\build-apk.ps1 -Online            # 允许 Gradle 联网同步依赖
```

输出 Release APK 位于 `release\MultiTTS听书助手-v8.0.3.apk`（使用本地兼容性密钥签名，可直接覆盖升级旧版）。
