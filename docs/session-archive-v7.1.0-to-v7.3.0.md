# MultiTTS 听书助手（MultiTTSRoleAssigner）v7.1.0 → v7.3.0 开发与对话归档

- **归档日期**：2026-12-19
- **项目路径**：`D:\Tools\Multitts\MultiTTSRoleAssigner`
- **版本演进**：`v6.2.0` → `v7.1.0` → `v7.2.0` → `v7.3.0` (`versionCode = 12`)

---

## 一、本轮对话需求与决策记录

### 1. v7.1.0：MultiTTS 目录自动同步、NEW 审核栏与试听一致化
- **用户核心需求**：
  1. 进入应用时自动读取一次已授权的 MultiTTS 目录，同时支持手动刷新音色目录。
  2. 就近角色范围设为前后 **5000 字**，并提供完整可搜索的音色选择器。
  3. 通过音色 ID / 文件名差集自动识别新入库音色，归入独立 `NEW` 审核栏（保存独立配置，确认前不参与自动配音）；支持在排除时可选同步删除 MultiTTS 目录中的对应源文件。
  4. 修复本应用试听音色与 MultiTTS 实际朗读音色不一致的问题。
  5. 底部导航栏音色库 Tab 显示 `NEW` 待审核数量角标。
- **关键实现**：
  - 新增 `MultiTtsDirectorySync.kt`（基于 SAF 持久读写权限自动同步 MultiTTS 目录、差集识别新音色、安全删除源文件）。
  - 数据库与实体升级支持 `isPendingReview`、`sourceFileUri` 等字段；`MainViewModel` 启动自动静默同步。
  - 修复试听链路与音色映射一致性，补充 `MultiTtsDirectoryAndWorkflowTest.kt` 单元测试。

### 2. v7.2.0：逆向排查并根治 MultiTTS「合成对话」试听冲突
- **问题现象**：开启 MultiTTS 的「合成对话」功能后，本软件内试听声音全部变成旁白；关闭该设置则试听正常，但实际听书又只剩旁白。
- **逆向与根因分析**：
  - 通过分析 MultiTTS 行为与本机下游转发链路，定位到冲突源：旧默认下游模式走的是 `MULTITTS_MARKUP_FORWARDER` 转发路径，且在开启 MultiTTS「合成对话」时，转发器或标记注入路径会被 MultiTTS 内部对话合并逻辑吞掉或回落默认旁白。
- **解决方案**：
  - 将默认下游模式切换为 `DIRECT_ANDROID_TTS` 并默认开启 `useDownstreamForwarder = true`（通过 `directModeMigratedV72` 自动无感迁移老用户配置）。
  - 下游响应校验同时接受 `CATALOG_MATCH` 与 `SYNTHETIC_VOICE_OK`，彻底解决“试听”与“实际听书合成对话”无法兼得的矛盾。
  - 引入动态 `UserSoundEffectItem` 本地音效条目模型，支持直接导入任意音频文件并自定义触发关键词。

### 3. v7.3.0：去除固定坑位、细则级规则编辑、书库合并与后台低占用扫描
- **用户核心需求**：
  1. **去除所有固定坑位及冗余提示**：移除旧「配置导入中心」的 6 项固定占位卡片，同时删去标题中“无固定坑位”等元描述字样，优化按钮文案避免折行。
  2. **将「朗读修正与多音词规则」和「音效库」统一放入 `[更多]` 二级菜单，并支持查看与修改内部细则**：
     - 参考用户提供的 3 份示例包（`新多音词替换（导入TTS里面）.zip`、`纠正时间、日期、金额等的朗读规则（导入TTS里面）.zip`、`replacement.zip`，均为 MultiTTS 标准 `replaces.yaml` 格式）。
     - 不止展示外层包数量，支持按分类/分组筛选、关键词搜索，并逐条查看原文/替换词、开关、编辑、删除与新增自定义规则。
  3. **合并 `[阅读]` 与 `[书库]`**：底部导航栏精简为 4 栏（`听书 / 书库 / 音色库 / 更多`）；在书库内通过分段栏切换 `我的书库` 与 `阅读书架`，并在书籍标题后以 **`在线`** / **`离线`** 小标签区分来源。
  4. **后台低占用全书扫描 + 通知栏 + 线程数可调**：
     - 支持点击 **「后台运行」** 最小化扫描弹窗，切出使用其他软件不卡顿；通知栏实时显示扫描阶段、进度条、已发现候选人物数，并支持一键「停止扫描」。
     - 在 `[更多]` 中提供 **全书后台扫描线程数（1 / 2 / 4 线程）** 选项，默认 1 线程极低占用；扫描线程自动降权至 `THREAD_PRIORITY_BACKGROUND`、按线程数自适应批大小与批次间休眠、限制长书非对话段内存缓存，并在扫描完成后立即调用 `releaseOnnxNerNow()` 释放 ONNX 原生内存。

---

## 二、v7.3.0 核心代码变更清单

| 模块 | 文件 | 主要变更 |
| --- | --- | --- |
| 后台低占用扫描 | `SettingsStore.kt` | 新增 `scanThreadCount`（1~4，默认 1）持久化配置 |
| 后台低占用扫描 | `ModelLifecycleManager.kt` | `acquireOnnxNerOrNull` 支持 `preferredThreads` 动态切换；新增 `releaseOnnxNerNow()` 立即释放原生内存 |
| 后台低占用扫描 | `BookScanForegroundService.kt`、`AndroidManifest.xml` | 新增 `dataSync` 前台服务与低干扰通知栏（实时进度 + 停止扫描按钮） |
| 后台低占用扫描 | `DialogueScanner.kt` | 降低线程优先级（`THREAD_PRIORITY_BACKGROUND`）、按线程数调节 `batchSize` 与批次休眠、限制 `FULL_TEXT` 非对话段内存上限 |
| 后台低占用扫描 | `AppRepository.kt`、`MainViewModel.kt` | 本地与阅读联动扫描均接入线程数配置、通知栏节流更新、扫描后立即释放 ONNX 内存及 `minimizeScanToBackground()` |
| 细则级朗读规则 | `RuleModels.kt`、`SoundAndRuleRepository.kt`、`ProxyViewModel.kt` | 新增 `EditableReadingRule` / `ReadingRuleBucket`，支持对已导入的多音词/日期金额/自定义规则进行单条开关、编辑、删除并持久化 JSON 覆盖 |
| UI 重构 | `SoundEffectsAndRulesScreen.kt` | 移除 6 项固定坑位；提供「朗读修正与多音词规则」（分组+搜索+逐条编辑+预演）与「音效库」两个二级页 |
| UI 重构 | `VoicesScreen.kt` | 移除音色库中的音效库标签；标题改为 `本地音效库`（去掉“无固定坑位”），按钮改为单行 `导入音效` |
| UI 重构 | `BooksScreen.kt` | 合并 `我的书库 \| 阅读书架` 切换；书名后增加 `在线` / `离线` 标签；扫描弹窗增加「后台运行」及顶部最小化进度条 |
| UI 重构 | `MoreHubScreen.kt`、`MainActivity.kt` | 底部导航栏精简为 4 栏（`听书 / 书库 / 音色库 / 更多`）；`[更多]` 新增「朗读修正与多音词规则」、「音效库」入口及「全书后台扫描线程数」设置卡片 |
| 版本与打包 | `app/build.gradle.kts`、`build-apk.ps1` | 升级至 `versionCode = 12`、`versionName = "7.3.0"`，输出 `release/MultiTTS听书助手-v7.3.0.apk` |

---

## 三、构建与验证结果

- **构建命令**：`.\build-apk.ps1 -BuildType Release`（离线模式 `--offline`，含单元测试 `:app:testDebugUnitTest` + R8 混淆压缩 `:app:assembleRelease`）
- **结果**：`BUILD SUCCESSFUL`（全部单元测试通过）
- **产物路径**：
  - `D:\Tools\Multitts\MultiTTSRoleAssigner\release\MultiTTS听书助手-v7.3.0.apk`（117.43 MB）
  - `D:\Tools\Multitts\MultiTTSRoleAssigner\release\MultiTTS听书助手-latest.apk`
