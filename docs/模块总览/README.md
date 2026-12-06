# 模块总览索引

> 老板从这里进：每个模块一份「讲人话」总览。改代码前先读对应模块的文件；改完代码要回头更新它。

- **[M0 工程骨架](M0-工程骨架.md)**：项目脚手架、`StudyApp`（含 Robolectric 测试沙盒隔离与 `onTerminate` 释放）、主题（暖纸/暖墨「书房」色槽 + `StudyShapes` + 系统栏图标亮暗联动，`docs/DESIGN.md`）、导航壳（`AppNav` 单一 insets 消费、淡入淡出转场、阅读连续切章防栈堆积、搜索/详情直达）、共用组件（`SectionCard`/`SegmentedTabs`/`EmptyState`）、书架（封面网格/未裁切待复习角标/动态书名行高/继续读/导出笔记）
- **[M1 数据层](M1-数据层.md)**：Room 数据库（**v14**）、实体/DAO（含按 `source` 隔离删除作答、`activeChapterItem` 保活 FSRS 记录、按 `paraId` 查原文）、`NotesExporter`、`BackupManager`（v1 JSON，含 `QuizAttempt.source`）
- **[M2 导入与解析](M2-导入与解析.md)**：TXT/PDF/**KIT 图包 zip** 导入、`ImportScreen`/`TocConfirmScreen` 安全区适配、识别管线（OPT-E 布局感知+视觉兜底）、扫描书本地 OCR（P6b/P6c）、目录探针与校准（P3b/P8）、示意图保留（P4）
- **[M3 AI客户端与设置](M3-AI客户端与设置.md)**：OpenAI 兼容端点（OkHttp 连接池 + RPM 限流 + `ThinkSuppressor` + `AiLogBus` 运行日志）、Key 加密存储、模型档案四角色指派（含 `VISION2` 副文案修正、档案抽屉 `×` 与键盘/导航栏避让）、设置页（`SettingsScreen` 滑块同步/步进按钮/错误色恢复弹窗）
- **[M4a 阅读页与粗读流水线](M4a-阅读页与粗读流水线.md)**：阅读页交互、五套固定纸色主题（局部 `MaterialTheme` 覆盖弹层/系统栏 + `PAPER` 暖白）、B 形态翻页（含 `NoteCard` 高度估算）、指读/音量键翻页、目录抽屉（搜索/详情快捷入口）、划词浮条与随手问/记存疑、插图自适应暗化与全屏预览缩放、`RoughReadPlanner` 容差显式写 `SKIP`
- **[M4b 讲解生成与讲解卡](M4b-讲解生成与讲解卡.md)**：段落讲解并发流水线（修 `GROUP` 组后文上下文 `maxOf + 1`）、缓存三条件、引用溯源胶囊、`NoteCard` 12dp 圆角边距对齐、`QuickQaSheet`/`ReNoteSheet`（补 `×` 与 Markdown 渲染）
- **[M5 章末总结包](M5-章末总结包.md)**：章末总结生成（重生成保留 `NOTE` 作答/`TERM` 术语卡及 active FSRS 历史）、五 Tab 胶囊切换（`SegmentedTabs` + 合书复述/AI 判卷/自问选中态）、`MdText`（含序号列表/引用/斜体）、`MindMapPanel`+`index.html` 书房暖色导图（只读隐藏编辑钮 + PNG 导出 Toast）
- **[M6 全书总览与复习中心](M6-全书总览与复习中心.md)**：全书总览（`SegmentedTabs` + 正文边距 + 导图折叠与 Toast）、复习中心单 `LazyColumn` 整合（统计环/自适应可点按热力图/今日复习/错题本按 `bookId+source` 重测/跨章去重术语卡盒 + FSRS-6）
- **[M7 应用自更新](M7-应用自更新.md)**：GitHub Releases 检查更新、并行分块镜像源池下载安装、CI 自动发布
- **[语音朗读模块](语音朗读模块总览.md)**：TTS 三模式（Edge 在线默认 + 手机自带 + 离线 sherpa-onnx）、`TtsPlayer.pause()` 断点句重放、`MemoryPane` 语速/音色同步、阅读页 TTS 悬浮条图标防重叠
- **[M9 书籍识别台 bookocr-kit](M9-书籍识别台bookocr-kit.md)**：电脑侧扫描书识别工具（ZCode 子代理看图转写 → txt + 插图版 PDF + **Kit图包 zip（章表+正文+真图，手机导入首选）** → App 现有导入链路；figure-desc 补图语义；skill `scan-book` 触发；**proofread 智能校对+qa/reocr+视觉对照精校闭环（2026-10-27 笔记本轮 101 处修复，2026-11-01 并回；2026-11-02 `--vision` 精校收官+切章修复，11-15 并回）；GitHub 双仓——monorepo 为权威源，bookocr-kit.git 为同步镜像**）
- **[P6 OCR PoC](P6-OCR-PoC模块总览.md)**：PP-OCRv5 mobile 安卓端可行性验证（OcrPocActivity 历史记录；**其 PoC 判据数据不可外推到生产引擎**——置信度口径错位是 P6b 判据④不过的根因，见 M2 决策 33）
- **[最终QA报告](最终QA报告.md)**：各里程碑质检记录
