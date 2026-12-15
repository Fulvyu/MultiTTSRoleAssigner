# MultiTTS 配角助手（MultiTTS Role Assigner）

面向有声小说阅读器 **MultiTTS** 的原生 Android 辅助配角配音工具（当前版本 `v5.0.0`），基于 **Kotlin + Jetpack Compose + Room + ONNX Runtime** 构建。支持本地导入 `.txt`（UTF-8 / UTF-16 / GB18030）与 `.epub` 小说，也支持直接联动 **Legado（阅读 MD3 / 原版）** 书架、正在阅读进度与净化正文；内置 12 层中文 NER 深度学习模型自动识别人物姓名、推测性别与年龄段、统计对话频次与活跃区间，并按自然度与区间回收策略分池顺延分配 MultiTTS 音色，一键导出标准 `roles.yaml` `.zip` 配置包。

---

## 核心特性

1. **离线 12 层深度学习 NER + 二字人名防吞字**
   - 内置 `uer/roberta-base-finetuned-cluener2020-chinese` INT8 量化 ONNX 模型，结合 4.3 万常见双字词前瞻切分与多分支吞字全局清理，避免将「杨间冷 / 杨间正 / 杨间扫」等动作词吞进二字角色名；
   - 支持「智能对话窗口 / 全书逐段深度扫描 / 快速抽样」三种模式与随时中断保留结果；
   - 结合姓名用字性别正则与称谓特征推测人物性别与年龄段（青年 / 中年 / 老年 / 少年儿童）。

2. **8 大音色分池、动态 S/A/B/C/D 等级与拖拽排序**
   - 内置微软、字节、搜狗、百度多引擎聚合等 302 组音色档案与自然度评分，自动过滤旁白专用音色；
   - 音色库支持「按住右侧 `=` 手柄即拖 + 长按卡片起拖」、1:1 视口跟手、被跨过条目弹簧让位动画及边缘热区自动翻页，也支持点击 `#名次` 或 `S/A/B/C/D` 徽章直改梯队与滑块调切线比例。

3. **角色出场区间追踪 + 跨篇幅高阶音色安全回收**
   - 扫描全文时记录角色首次/末次出场字符区间 `[firstPos, lastPos]`；
   - 核心前 N 名主角音色永久独占；非主角角色在退场超出滑块设定的安全间隔（`1万 ~ 50万字` 可调）后，优先回收复用闲置的 `S/A` 高拟真度音色，同一篇章活跃角色严格防撞声。

4. **轻量化语音包直读与标准导出**
   - 导入语音包 `.zip` / `config.yaml` 时基于 `FileChannel` 从 ZIP 中央目录直接定位配置段，**只读取发音人名称与 ID，跳过音频/模型大文件且不复制落盘**；支持删除已导入的自定义语音包；
   - 导出单书 `roles.yaml` 打包 `.zip`（`!!org.nobody.multitts.tts.role.RoleConfig`），并可选择附加常见路人甲兜底规则或连接用户自填的 OpenAI 兼容接口进行二次精修合并。

5. **Legado 阅读软件双通道联动（v5.0 新增）**
   - 新增独立底部 Tab「阅读」，默认免配置通过 Android `ReaderProvider` 自动探测 `io.legato.kazusa`（阅读 MD3）及原版 Legado 变体，亦可在右上角「连接」切至 HTTP `WebService`（默认 `http://127.0.0.1:1122`）；
   - 自动置顶高亮「正在阅读」书籍，提供 4 档章节范围选择（围绕当前进度前 20 ~ 后 50 章 / 已读全部 / 自定义起止章 / 全书）与自动记忆已扫章节一键增量追更，提取途中随时可点「停止并保留」立即完成当前部分配音。

---

## 本地开发与构建

### 1. 环境准备（JDK 17 + Android SDK API 34）

- 可直接用 **Android Studio** 打开本项目根目录进行开发与运行；
- 本项目在 `.gitignore` 中排除了约 `97.7 MB` 的中文 BERT ONNX 量化权重。若你是新克隆仓库（非完整本地迁移包）且 `app/src/main/assets/ner/model.int8.onnx` 不存在，请先执行：

```bash
python tools/download_bert_ner.py
```

### 2. 命令行编译与测试

- **方式 A：使用自带的一键构建脚本（推荐）**

```powershell
.\build-apk.ps1              # 本地离线运行全量单测并打包 Debug APK
.\build-apk.ps1 -SkipTests   # 跳过单元测试直接打包
.\build-apk.ps1 -Online      # 允许 Gradle 联网同步依赖
```

- **方式 B：使用标准 Gradle Wrapper**

```powershell
.\gradlew.bat testDebugUnitTest assembleDebug --offline
```

输出 Debug APK 位于 `app\build\outputs\apk\debug\app-debug.apk`（脚本会自动复制一份至 `release\MultiTTS配角助手-latest.apk`，仅含 `arm64-v8a` 架构）。

---

## 目录结构

- `app/`：Android 主工程源码（`data/` 模型与 Room 数据库、`engine/` NER 扫描、Legado 联动、音色分配与导出引擎、`ui/` Bento 风格 Compose 界面与单测）
- `gradle/` & `gradlew*`：Gradle Wrapper 配置与启动脚本
- `tools/`：离线预处理与模型构建脚本（音色库整理、双字词库生成、性别正则提取及 ONNX 模型下载脚本）
- `build-apk.ps1`：Windows 本地一键测试与打包脚本
