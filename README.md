# MultiTTS 配角助手（MultiTTS Role Assigner）

面向有声小说阅读器 **MultiTTS** 的原生 Android 辅助配角配音工具（当前版本 `v4.1.0`），基于 **Kotlin + Jetpack Compose + Room + ONNX Runtime** 构建。支持本地离线导入 `.txt`（UTF-8 / UTF-16 / GB18030）与 `.epub` 小说，使用 12 层中文 NER 深度学习模型自动识别人物姓名、推测性别与年龄段、统计对话出场频次与活跃区间，并按自然度分池顺延分配 MultiTTS 音色，一键导出标准 `roles.yaml` `.zip` 配置包。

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

---

## 构建前准备

由于体积约 `97.7 MB` 的中文 BERT ONNX 量化权重未直接提交到源码树，克隆仓库后请先拉取模型文件：

```bash
python tools/download_bert_ner.py
```

脚本会自动下载模型至 `app/src/main/assets/ner/model.int8.onnx` 并校验文件大小（`102,458,627` 字节）。

### 编译与测试（JDK 17 + Android SDK API 34）

在工程根目录确保已配置 Android SDK（或存在含 `sdk.dir` 的 `local.properties`）后执行：

```bash
gradle testDebugUnitTest assembleDebug
```

输出 Debug APK 位于 `app/build/outputs/apk/debug/app-debug.apk`（本项目针对 `arm64-v8a` 架构打包；如需直接安装，可前往仓库 **Releases** 页面下载编译好的成品 APK）。

---

## 目录结构

- `app/`：Android 主工程源码（`data/` 模型与 Room 数据库、`engine/` NER 扫描与音色分配/导出引擎、`ui/` Bento 风格 Compose 界面与单测）
- `tools/`：离线预处理与模型构建脚本（音色库整理、双字词库生成、性别正则提取及 ONNX 模型下载脚本）
