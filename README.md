# MultiTTS 听书助手（MultiTTS Role Assigner & SmartProxy）

面向中文长篇有声小说与 **MultiTTS**、**Legado（阅读 MD3 / 原版）** 的一体化原生 Android 听书配音工具（当前版本 `v6.0.0`），基于 **Kotlin + Jetpack Compose + Room + ONNX Runtime** 构建。现已合并 **MultiTTS 配角助手** 与 **MultiTTS 智能代理（疑难对话裁判）**，统一支持晴朗 Bento 浅色与夜间深色模式。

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
   - 「增强档端侧大模型 (GGUF)」与「疑难判定中心」页面附带可长按选择与点击一键复制的推荐 GGUF 模型下载链接。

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

输出 Release APK 位于 `release\MultiTTS听书助手-v6.0.0.apk`（使用本地兼容性密钥签名，可直接覆盖升级旧版 `v5.0` 配角助手）。
