# M4a 阅读页与粗读流水线 · 模块总览

> 状态：✅ 完成（计划 v2 92 分通过 → 实现质检修复 → P5 章节树 UI → P4-D 示意图混排 → P7 阅读页美化+长按随手问 → **功能补齐轮（2026-10-25）：阅读位置记忆/全书搜索/字号行距无级调节/进度显示与继续读/正文听书/目录书签抽屉/沉浸模式/屏幕常亮**）
> 验证：功能补齐轮前全模块 **834+ 单测全绿**（1 skipped，含新增 DataV7Test 8 例 + TtsPlayerTest 2 例 + MigrationTest 6→7），assembleDebug 构建通过；模拟器手工验证与真机体验见 docs/当前进度.md

## 功能清单

| 功能 | 说明 |
| --- | --- |
| 章目录页 | 路由 `BOOK/{bookId}`；书架点书进入（**2026-11-15 起：有阅读记忆的书从书架点书直接进阅读页，章目录页改从书架长按菜单「查看章节目录」进入**）；**P5 章节树**：`byBookTreeFlow` 全行投影（章+节）→ `buildChapterTree` 按 parentOrder 挂接（防御：越界/null 挂前最近 level1、零 level1 扁平自成树）→ `flattenTree` 拍平渲染，章行尾「展开/收起小节」箭头（无节行不显示）；**校准徽标**「✓ 已按目录校准」（任一行 calibrated=true 即显示）；章行 = 序号/标题/一行摘要/在读·读完·未读徽标/本章包徽标，行尾操作按数据推导：未粗读→"粗读"、中断或断点数据（READING+gist 空）→"继续"、已完成→"重读"、进行中→"进度 x/y+停止"；**节行**（level=2）= 缩进小字次级样式，无粗读按钮，点击=目录锚跳父章+highlight 滚动定位；点行进阅读页；**顶栏搜索图标（v7）→ Routes.SEARCH 全书搜索页** |
| 翻页模式（2026-11-15 体验优化轮） | settings 键 `read_page_mode`（SettingsRepository readPageModeFlow/saveReadPageMode），**FontSizeSheet 底部 Switch 开关即开即存即生效**；关（默认）= 上下滚动、单击正文切沉浸（v7 原行为）；开=**点屏幕左 1/3 上一屏、右 1/3 下一屏、中间切沉浸** + **左右滑超 1/6 屏宽翻页**（滑向左=下一屏）；翻页=LazyColumn `animateScrollBy(±视口高×0.88, tween 340ms FastOutSlowIn)` 平滑滚动留 12% 重叠方便接读；滚停后位置记忆照常写库（翻页停留处即新的续读点）；实现：ReadScreen `turnPage/handleBodyTap` 局部函数 + LazyColumn `pointerInput(pageMode)` 两段手势（detectHorizontalDragGestures 累积消费水平拖动，竖滚不受影响）+ `onSizeChanged` 采正文宽；**ParaRow/SelectableText 的 onTap 升级为 `(Offset) -> Unit` 透传文本内点击坐标**（SelectableText detectTapGestures 消费 tap 的既有关必须从这里透传——划词泵坑的翻页版）；图行点击 2026-11-29 起同样进翻页分区（FigureRow onBodyTap 透传，详见 P4-D 行），翻页靠点按+滑动双路径 |
| 指读模式（2026-11-29 组合版） | settings 键 `read_finger_trace`（readFingerTraceFlow/saveReadFingerTrace，**默认关**——改变基础滚动习惯，与翻页模式默认开不同；**2026-11-29 起工具行第二行「指读」开关 chip 常驻直切**）；开=**单指划动一律拦截**（屏幕纹丝不动，手指沿行划线指读）+ **点按放行给翻页分区**（左 1/3 上一屏/右 1/3 下一屏/中间切沉浸，`handleBodyTap` 分区与翻页模式开关解耦——点一下翻页是指读的翻页主路径，**图行同口径进分区**，老板拍板「点图不该放大而是翻页」）+ **双指划动放行给 LazyColumn 滚动**；判定收口 `FingerTraceGate` 纯函数（FingerTraceGate.kt，8 例单测）：单指累计位移 > `touchSlop×3`（约 24dp）→ 锁定拦截（粘性，划到行尾停住抬起总位移早已超阈值判「划」不判「点」）；第二根手指锁定前落下 → 全程放行（双指滚动中途抬一根不卡顿）；锁定后补手指仍拦截；**拦截必须走 Initial pass 父先于子消费**（Main pass 外层抢不过 LazyColumn 内层 scrollable，划词把手事件泵同款先例）；拦截连 up 一起消费（内层 detectTapGestures 见消费过的 up 不判 tap，防划线停在行尾误翻页）；划词把手拖动中不拦（`selectionDraggingLatest` rememberUpdatedState 快照，不作 pointerInput key 防拖动中重启打断手势），让把手泵自己消费防滚；长按取词/听书/讲解卡零影响（按住不动位移 0 不拦截） |
| 阅读字体（2026-12-13 字体扩充） | 字号弹层（`FontSizeSheet`，顶栏或工具行「Aa」）里的「字体」一行（`ReadFontPicker`，横向胶囊）：内置三款——**系统默认** / **霞鹜文楷**（`res/font/lxgw_wenkai_lite_regular.ttf`）/ **思源宋体**（`res/font/source_han_serif_cn_regular.otf`，11.6MB，Adobe 与 Google 联合出品、OFL-1.1 许可，许可全文在 `assets/OFL-SourceHanSerif.txt`），后面接本机导入的，末尾是「导入字体」胶囊。**导入怎么走**：胶囊 → 系统文件选择器（`ActivityResultContracts.OpenDocument`，收 `.ttf` / `.otf`）→ `ReadFonts.import`：先把文件拷到 `files/fonts/.import-*.part` 临时文件并边拷边算 SHA-256 → `SfntNames.validate` 查文件头与表目录（「不是字体文件」「没下载完整」「目录损坏」各有一句人话）→ 读字体内部 `name` 表里的简体中文名当显示名（如「思源宋体 CN」）→ 按**内容哈希前 16 位**命名落位（同一个文件导两次只留一份；TrueType 轮廓存 `.ttf`、CFF 轮廓存 `.otf`，显示名另存 `<哈希>.name`）→ 上限 12 个 → 系统加载不了（`Typeface` 解析失败）就拒收并清掉临时文件；成功后自动切换过去。**存档与生效**：设置键 `read_font` 取值 `default` / `lxgw` / `source-han-serif` / `file:<哈希>`；`ReadViewModel.readFont` 把设置流与导入、删除后的 `fontRevision` 合成，到 IO 线程 `ReadFonts.all(app)` 列出可选项——存的字体文件已经不在了就回退系统默认；选中的字体通过 `LocalReadFontFamily` 用在**阅读页正文段落与章扉标题**上（卡片、总结页等其他界面不跟）。选择行里只有选中的那颗胶囊用它自己的字体写名字，其余用系统字——不然一开弹层就要把每个十几 MB 的字体都加载一遍。导入的字体只在本机 `filesDir/fonts/`，不进备份；「移除」只认 `file:` + 16 位十六进制的 id，删的正好是在用的就切回系统默认。 |
| 全书搜索（v7） | `SearchScreen.kt`：输入防抖 300ms → `paragraphDao.searchInBook(bookId, escapeLikePattern(q), limit=200)`（LIKE 含匹配 + %/_/\ 转义 ESCAPE '\'，join chapters 按章序段序排列）；结果行 = 章名 + 命中片段（首个命中位前后各 24 字，片段内全部命中词 primaryContainer 染色，snippet 内部函数）；点结果 → `Routes.read(chapterId, paraId=paraId)` 跳阅读页（scrollParaId 锚滚动，优先级最高）；入口在章目录页顶栏。宽屏下内容居中并限宽 `AdaptiveDimens.MaxContentWidth`（`720.dp`）。 |
| 阅读位置记忆（v7） | 进章即 `bookDao.markReading`（books.lastReadChapterId/lastReadAt——书架继续读+排序）；滚动停止（snapshotFlow isScrollInProgress filter !it）经 itemKey "p{id}" 反查可视首段的段 idx → `chapterDao.updateLastReadPara` 写库（appScope 退页不取消）；重进恢复优先级：搜索 paraId > 节锚 highlight > lastReadParaIdx（scrollToItem 静默失败可接受）；图行/要点卡不是位置锚自动跳过 |
| 阅读页（第 2 期重构 + 平板分栏） | 顶栏章标题+返回+目录按钮+上/下章+Aa 字号按钮；**`ReadViewModel.kt` 状态与业务编排下沉**：统一持有 Room 流（章/段/图/讲解/总结/批注/书签/总览目录）、阅读设置、AI Runner 启停、TTS 播放器生命周期、`ReadCompanionPane`（`None`/`Toc`/`QuickQa`/`ReNote`）；**宽屏 `Expanded（≥840dp）` 平板分栏对照**：正文区每行包裹 `ReadableWidthBox(700dp)` 居中阅读限宽（`turnPage` 估算折行宽取 `minOf(contentWidthPx, maxReadWidthPx)` 保持翻页落点准确），右侧弹出 `380.dp` 伴读分栏（`testTag="read_companion_pane"`）内嵌 `ReadTocSheetContent(isSidePanel=true)` / `QuickQaContent` / `ReNoteContent` 与正文同屏对照，支持标题栏直切目录或关闭；**窄屏 `<840dp`**：保持原有 `ModalBottomSheet` 抽屉与问答弹层交互不变。 |
| AI 一键分析全书（2026-11-21 → **2026-12-12 四阶段跨章合批 + 自动读书队列 + 优雅暂停**） | `BookAnalysisRunner`（`data/study`，全局单例走 `StudyApp.bookAnalysisRunner`，`AiGate` 互斥）：按 `BookAnalysisScope.plan` 挑正文章（忽略封面/序言/目录/参考文献/附录等）；支持单本 `start(bookId)` 与**多书自动读书队列 `startQueue(bookIds)` / 断点 `resumeLast()`**。每本书严格串行跑**四个阶段**：① **粗读合批**（`RoughReadBatchPlanner` 按 `ai_rough_batch` 1..6 默认 4、≤180 段、≤45K 字把单块待标章包成 `<章节 id="N">`，`RoughReadBatchParser` 兼容中间漏 `</章节>` 与严格 1-based 编号自适配，单章多块或含部分断点退回 `RoughReadPlanner`）→ ② **讲解跨章拼批**（`NotePlanner.runBook` 按 `note_batch_size` 1..10 默认 5 与 80K 字上限把同批跨章单元组合成 `{"chapters":[...]}`，部分成功即落库、缺单元退回单单元补跑）→ ③ **总结跨章合批**（`SummaryBatchPlanner` 按 `ai_summary_batch` 1..6 默认 4 与 120K 字上限连续汇总多章为 `<章节 id="N">` 并严格隔离各章导图/自测/段号，两轮无解析自动退回单章补跑）→ ④ **全书总览**（`OverviewPlanner` 经共享 `AiConcurrency` 收尾）。**任意阶段批大小调为 `1` 即完整退回逐章/逐单元模式**，四层既有缓存（`gist`/`NOTE_VERSION`/`SUMMARY_VERSION`/`OverviewCodec.VERSION`）全保留不作废，重跑即续跑零重烧；接入 `AiPauseController` 后点暂停立即停发新批、等在途流式收尾落库后再进 `Interrupted(paused = true)` 并支持一键恢复。`ChapterListScreen` 顶部 `BookAnalysisCard` 实时展示队列位置 `[qi/N]`、当前阶段 `1/4..4/4`、暂停/停止/继续按钮。 |
| **后台保活长任务（第 4 期）** | `AiTaskRunner`、`BookAnalysisRunner` 与 `ChapterAnalysisRunner` 通过构造注入的 `LongTaskCoordinator` 启动 `LongTaskForegroundService`（`dataSync` 前台服务 + `PARTIAL_WAKE_LOCK`），按任务标题、已完成章数与阶段实时刷新通知栏进度，支持点通知栏「停止」动作直接中断后台 AI 流水线，并在任务完成或触发 Android 14+ `dataSync` 系统 `onTimeout` 限制时释放电源锁与送达收口通知；`ChapterListScreen` 启动一键分析全书前引导请求 `POST_NOTIFICATIONS` 通知权限，且允许拒授后继续运行。 |
| 正文听书（第 4 期升级为应用级锁屏连播） | `ReadViewModel` 与 `ReadScreen` 将播放器生命周期上移至 `StudyApp.ttsController`（`TtsPlaybackController`），离开阅读页不再强制掐断朗读；工具行「朗读」与划词浮条「朗读」经 `startTtsFrom` 收集 `ROLE_BODY` 段调用 `app.ttsController.playChapterFrom(...)` 触发 `TtsPlaybackService`（`mediaPlayback` 前台服务 + `MediaSessionCompat`）；章尾播完由控制器通过 `RoomChapterSourceLoader` 载入下一章正文章节（过滤目录/脚注段）并经 `autoChapterSwitch` 通知阅读页调用 `onOpenChapter(nextCid, -1L)` 联动切换，若正在播放的章节非当前浏览页则在悬浮条顶部附加 `正在朗读：{章名} · ` 提示。 |
| 目录+书签抽屉（v7） | 顶栏目录按钮 → ReadTocSheet（ModalBottomSheet，window 级弹层挂 Column 内使书签操作函数同作用域）：上半=全书章列表（byBookFlow level=1，当前章高亮，点击跳章）；下半=书签区（「加书签」= 取当前可视首段（itemKey 反查）作锚落 bookmarks 表（preview 取段前 40 字）；书签列表 = 章名+段摘+删除（byBookWithChapterFlow 自动刷新）；点书签 → 查 byChapterAndIdx 拿 paraId，同章本地 scrollToItem、跨章 `Routes.read(chapterId, paraId)` 导航） |
| 沉浸模式（v7） | 单击正文切换顶栏/工具行 AnimatedVisibility 显隐；rememberSaveable 记忆状态；BackHandler 沉浸时返回键先退出沉浸。**单击事件必须经 ParaRow→SelectableText 的 onTap 参数透传**（SelectableText 的 detectTapGestures 挂上即消费 tap，外层 LazyColumn 再挂 detectTapGestures 收不到；图行 FigureRow clickable 消费点图预览不触发） |
| 随手问 QuickQa（P7+v7 历史） | QuickQaSheet（ModalBottomSheet）打开即自动发问，流式打字机（100ms 节流）；**v7 问答历史落库**：Ctx 补 bookId/chapterId（不进 user 消息），回答完成写 qa_history（appScope 关弹层不取消 + trim 每书 50 条）；引用块右侧「历史」入口 → 二级 ModalBottomSheet（本书最近 50 条：章名+时间+问题+答案，MdText 渲染）；仍不走 AiGate、问答 AI 调用次数零变化（历史只是展示，不做缓存） |
| 工具行收纳（P7 → **一章到底合并轮 2026-11-29** → **开关常驻+统一 chip 2026-11-29** → **单行合并 2026-11-29**） | 原 ActionBar 七态+NoteBar+总结按钮+要点卡四层堆叠 → **ChapterToolsRow 单行**（2026-11-29 单行合并轮：原「行 1 功能 chips + 行 2 指读/翻页/音量键」两行并成一行，省约 40dp 高度留给正文；功能组与开关组之间 1dp×16dp 细分隔线分组，横向滚动不丢分界）：横向滚动 chips（**「一章到底」chip（2026-11-29 老板拍板三钮合一：粗读/讲解/总结串行跑完，ChapterAnalysisRunner 单例走共享编排 runChapterSteps；完成态=数据推导三件齐 allMarked&&hasGist&&(noteUnitCount==0||noteValidCount==noteUnitCount)&&hasCurrentSummary → chip 变「总结包」直达；长按弹单步重做菜单——重读本章/重新生成讲解走原 force 确认弹窗与原 Runner，反馈链不变；「本章导图」chip（mindmapTree/mindmapJson 非空才显示，点达 SUMMARY?tab=mindmap）**、要点 chip（hasGist，展开态"收起要点"））；**同行尾部手势开关 chips（老板拍板「常用按钮全部显示，不进 Aa 找」；单行合并轮从第二行并进本行）**：指读/翻页/音量键三枚 ToolChip（selected 态主色描边+✓ 图标+主色字），点击即写对应 settings 键即生效（与 Aa 弹层开关双入口同键）；**行尾「Aa」chip** 直达字号/行距/主题弹层（与顶栏 Aa 同入口，省一次抬手）；**全部 chips 统一 `ToolChip` 自绘组件**（2026-11-29 老板报「一章到底和朗读高度不齐」：原 LongPressChip 的 Box heightIn(min=32) 会被中文 labelLarge 实测行高撑破成 33~34dp，与 M3 AssistChip 固定 32dp 顶对齐后底边错位；且 AssistChip 有 64dp 最小宽——统一改成固定 `height(32.dp)`+无最小宽自绘，surface 透明底/主题包描边语义照旧）；**状态行按需展开**：仅进行中（TaskProgressRow 进度+停止）/interrupted/failed（degraded 重试归并、keyIssue「去填写 API Key」直达「AI 模型」页）/succeeded/allMarked&&!hasGist（完成归并）时占位，`noteState is NoteRunState.Interrupted && noteState.chapterId == chapterId` 中断小字，gateLabel 占用提示「另一项 AI 任务进行中」，稳态 allMarked&&hasGist→标记读完/已读完；两个 force 确认 AlertDialog 保留 |
| 划词扩选（P7+扩选轮） | **长按默认选整句**：SelectableText 的 detectTapGestures.onLongPress → `getOffsetForPosition` 定位 → `SelectionBounds.phraseAt` 取汉字词组（连续汉字一段成词，ASCII/标点沿用 wordAt 规则）→ `expandToSentence` 扩整句（段无句中标点自然扩成整段）；高亮 SpanStyle(primaryContainer) + **两端 24dp 圆形拖拽把手**（SelectionHandle 纯视觉，悬在选区首字左/末字右侧 0.7 倍半径处，拖动中变 primary 色）；**拖拽手势在 SelectableText 外层 Box 的事件泵统一处理**（`pointerInput(Unit)+awaitPointerEventScope`，Initial pass 父先于子——把手子节点收不到 Main pass 后续事件、Main pass 父后于子会让纯点按 up 被 Text 的 detectTapGestures 判成 tap 误切沉浸，两坑均模拟器实测抓到）：Press 时按「距把手中心 ≤ 把手半径」判命中，down/up/move 全 consume（点把手不透传、拖动 move 消费后 LazyColumn 不滚），Move 经 `getOffsetForPosition` 换字符偏移（coerce 到段内、不动另一端），依赖经 rememberUpdatedState 每帧取最新（泵 Unit key 不重启，拖动中高亮变化导致 Text 重测不中断手势）；SelectionFloatBar **五按钮**：问含义/扩句/扩段（一键改选区）/复制/✕，`Popup(properties=PopupProperties(dismissOnClickOutside=false))` 必须显式关点外消失（否则拖把手 down 一落 Popup 就 onDismiss 清选区——模拟器实测踩坑）；拖动中经 onDragStateChange 藏浮条、松手随新锚点重现（LaunchedEffect(highlightRange) 校准 anchor）；**滚动即取消划词**（`LaunchedEffect(listState.isScrollInProgress)`） |
| 随手问 QuickQa（P7） | QuickQaSheet（ModalBottomSheet，heightIn(max=560dp)+imePadding）：打开即自动发问（defaultQuestion：「选中的内容是什么意思？」/问整段「这一段是什么意思？」）；上下文经 `QuickQa.userMessage()` buildJsonObject 组装（chapter/gist/selection/paragraph/prev/next/question，截断 gist 300/selection 500/paragraph 800/prev·next 400）；messages 首轮带全上下文 JSON、追问只发问题正文、history.takeLast(10)；走**讲解模型** `cfg.noteModel.ifBlank { cfg.model }`，PromptLoader 加载 assets/prompts/quick_qa.txt（读书搭子人设：先答再补上下文、≤300 字）；AiClient.chat 流式 onDelta 打字机渲染；**不走 AiGate 全局互斥**（单请求轻量，粗读讲解跑着也能随手问），弹层内 streaming != null 防重入、关闭取消 job；无 Key→引导卡+「去填写 API Key」按钮（直达「AI 模型」页）；错误→红字+重试；滚底自动 scrollToItem；问答不落盘（第一版，关掉即没） |
| P4-D FigureRow | `FigureEntity` 尺寸 `aspectRatio` 先占位（无布局跳动）→ `LaunchedEffect` 经 `FigureBitmapCache.decodeDispatcher`（`Dispatchers.Default.limitedParallelism(2)`，r5-P2-2）解码：先 LRU 命中（读前 `isRecycled` 防竞态）、decodeBounds → 官方采样算法按屏宽预算算 `inSampleSize` → 刷 State；**LRU 按字节** `maxMemory×15%` clamp [15MB, 50MB]（r7-P1-5），驱逐弃引用不显式 recycle（API≥26 像素在 Java 堆，recycle 与 Compose 持有引用竞态）；**失败双态**（r7-P2-7）：`file.exists()==false` → 灰底「图片已丢失」整块可点重试（仍失败维持提示）、BitmapFactory 返回 null → 「图片已损坏」+Log.w 记 file；圆角+1dp 描边+「图 {seqNo}（p{pageNo}）」角标；`contentDescription="示意图，第{n}页"`（TODO(P6) caption）；**vision DONE 命中 Log.w**（r11-P2-2）：produceState 预取 `donePageNosByBook(bookId)`，FigureRow 命中打「锚定可能偏 1-2 段」日志，logcat 直接定位错位图；**全屏预览 Dialog**（P2-1/r5-P2-10）：挂 ReadScreen 顶层（不进 LazyColumn，开关不重建列表、关闭回原滚动位），独立解码不占 LRU、按屏幕尺寸重算采样、`DisposableEffect.onDispose` 用完即回收；**点按归属（2026-11-29 老板拍板「点图不该放大而是翻页」）**：clickable 换 pointerInput+detectTapGestures——翻页/指读模式 `onBodyTap` 非 null 时点图=透传图内坐标给翻页分区（图 Box 与正文同为水平 16dp 起同宽，与 SelectableText 的 Text 本地坐标同口径，ReadScreen 直接传 handleBodyTap），滚动模式 null=点图开预览旧行为；**长按任意模式开预览**（预览入口不丢）；onBodyTap/onOpenPreview/bitmapReady 经 rememberUpdatedState 每帧取最新（pointerInput(Unit) 不重启）；未加载/失败态不响应（失败态重试由内部「图片已丢失」Box 子节点优先消费） |
| 操作条七态（已并入 ChapterToolsRow） | 进行中（进度条+停止）/ 中断（消息+从断点继续+全部重读）/ 成功（消息+标记读完；degraded 时加"重试归并"）/ 失败（重试；keyIssue 时加「去填写 API Key」）/ 待归并（全标注+无 gist→"完成归并"）/ 未开始（"开始粗读"）/ 部分标注（数据推导断点入口，进程重启后仍可用）——P7 起以 chips+状态行形态呈现，状态逻辑不变 |
| force 二次确认 | 所有"重读/全部重读"先弹确认框（"覆盖现有标注"），确认后才 force=true——防误触覆盖 |
| 确定性分块 | RoughReadChunks：8000 字 + 40 段双上限、段不跨块、超长段独立成块不丢弃；同输入同划分（断点续跑前提） |
| 逐块粗读 | prompt 三占位符（block_pos/block_total/unit_budget）+ user 消息每段截 200 字；**块级并发走弹性工人池 `aiGate.runWorkers(blocks.size, remaining)`（2026-12-13）**：起步开 `min(并发上限, 块数)` 个工人共享原子游标 `nextIdx`，并监听 `AiConcurrency.limit`——AI 页把并发调大就立刻补开工人，调小则多出的几路跑完不补位（跨章粗读合批 `RoughReadBatch`、讲解 `NotePlanner`、总结跨章合批 `SummaryBatch` 同一套）；块级重试 3 次，`AiException.retryable=false`（鉴权/额度耗尽）直断不重试；**退避可被渠道熔断提前唤醒**（2026-12-11：`AiChannelBreaker` 判死即整批停，不再各 lane 傻等 30/60/120 秒）；块完成即落库（断点） |
| 解析容错 | PlanParser：action 归一化→越界 id 丢弃→group 连续+2~3 段校验（违者降级 explain）→重复 id 后到生效→缺标>30% 抛异常计入块失败；LenientInt：null/非法 id → -1（幻觉条目静默丢弃，不撞真实 idx=0） |
| 归并 | 单块章直用块 gist（不发归并调用，省额度）；多块一次归并（temp 0.2 / maxTokens 800）；失败降级三态：非 force+旧 gist 非空→保留旧值 / 首块 gist 可用→写降级值 / 无可写→维持空；完成态可用"重试归并"（mergeOnly 只跑归并） |
| 全局互斥 | RoughReadRunner 由 StudyApp 持单例：start 前 cancel 旧 job（同时只允许一章粗读），返回书架粗读不中断（后台继续落库）；状态 StateFlow 五态（Idle/Running/Succeeded/Interrupted/Failed） |
| 空转保护 | 全部已标+gist 非空+非 force+非 mergeOnly → 零 API 调用直接返回 |
| 结构化错误 | 无 Key/密钥失效 → `MissingKeyException`（`PlannerException` 子类）→ Failed.keyIssue=true → UI「去填写 API Key」按钮（2026-12-13 起直达「AI 模型」页，不再先落设置页），避免文案字符串耦合 |
| 标记读完 | `app.appScope.launch` 写 readState=DONE——应用级作用域，用户点完立即返回上一页也不取消写库 |

## 入口文件

```
android/app/src/main/java/com/studyfriend/app/data/study/AiTaskRunner.kt     AiTaskRunner 基类（接入 LongTaskCoordinator 保活 + AiPauseController 暂停/stopIfActive）
android/app/src/main/java/com/studyfriend/app/data/study/BookAnalysisRunner.kt 四阶段跨章全书分析 + 多书自动读书队列 startQueue/resumeLast
android/app/src/main/java/com/studyfriend/app/data/study/ChapterAnalysisRunner.kt 单章一章到底流水线（接入 dataSync 保活与优雅暂停）
android/app/src/main/java/com/studyfriend/app/data/study/PlannerBackoff.kt   可被熔断与暂停信号提前唤醒的退避等待
android/app/src/main/java/com/studyfriend/app/ui/screens/ChapterListScreen.kt 章目录页（P5 章节树+搜索入口+四阶段全书分析卡+暂停/继续与通知权限引导）
android/app/src/main/java/com/studyfriend/app/ui/screens/ReadScreen.kt        阅读页 UI（沉浸/划词/伴读分栏渲染/翻页估算/位置恢复/应用级听书与跨章跟随/存疑集中解答弹窗）
android/app/src/main/java/com/studyfriend/app/ui/screens/ReadViewModel.kt     阅读页 ViewModel（Room 流编排/CompanionPane 状态/委托应用级 TtsPlaybackController/存疑销账/写库与 AI 调度）
android/app/src/main/java/com/studyfriend/app/ui/screens/ReadTools.kt         字号/行距/字体/阅读主题弹层（FontSizeSheet）与工具行
android/app/src/main/java/com/studyfriend/app/ui/screens/ReadFontFamily.kt    阅读字体选择行 ReadFontPicker 与「字体选项 → 排版字族」换算
android/app/src/main/java/com/studyfriend/app/data/ReadFonts.kt              阅读字体目录（内置三款 + 本机导入的增删查）与字体文件校验/读名（SfntNames）
android/app/src/main/res/font/source_han_serif_cn_regular.otf                内置思源宋体（OFL-1.1，许可全文见 assets/OFL-SourceHanSerif.txt）
android/app/src/main/java/com/studyfriend/app/ui/screens/ReadMemos.kt         划词记一笔弹窗（批注与存疑均支持填写具体疑问，展示 AI 解答与销账状态）
android/app/src/main/java/com/studyfriend/app/ui/screens/ReadTocSheet.kt      目录+书签+批注+存疑抽屉（存疑支持一键集中问 AI 与已弄懂销账）
android/app/src/main/java/com/studyfriend/app/ui/screens/SearchScreen.kt      全要素跨书检索页（FTS4 搜索/法条案例索引/同词对照）
android/app/src/main/java/com/studyfriend/app/ui/screens/QuickQaSheet.kt      随手问流式问答（历史补存 quote/myGuess 并显示原文与我的理解）
android/app/src/main/java/com/studyfriend/app/ui/components/DoubtBatchSheet.kt 存疑一键集中问 AI 与销账弹窗
android/app/src/main/java/com/studyfriend/app/data/study/QuickQa.kt           随手问消息组装（补书名/作者/已有讲解与居中选区截断）
android/app/src/main/java/com/studyfriend/app/data/study/DoubtBatchAssistant.kt 存疑批量提问与 XML 解析落库
android/app/src/main/java/com/studyfriend/app/data/study/LegalIndex.kt        法条引用继承与判例案号索引器
android/app/src/main/java/com/studyfriend/app/data/study/SearchFtsIndexer.kt  全要素 FTS4 索引与查询器
android/app/src/main/java/com/studyfriend/app/data/study/TermComparison.kt    跨书同词对照聚合
android/app/src/main/java/com/studyfriend/app/data/study/RoughReadPlanner.kt  粗读流水线（按 books.subject 路由模板 + applyDecisions 导出供合批复用）
android/app/src/main/java/com/studyfriend/app/data/study/RoughReadBatch.kt    跨章粗读合批规划与 `<章节 id="N">` 解析器
android/app/src/main/assets/prompts/rough_read.txt
android/app/src/main/assets/prompts/rough_read_batch.txt
android/app/src/main/assets/prompts/rough_read_humanities.txt
android/app/src/main/assets/prompts/rough_read_stem.txt
android/app/src/main/assets/prompts/quick_qa.txt
android/app/src/main/assets/prompts/quick_qa_humanities.txt
android/app/src/main/assets/prompts/quick_qa_stem.txt
```

完整文件清单（含测试与纯函数）见下节「关键文件」。

## 关键文件

```
data/study/RoughReadModels.kt   RoughReadPlan/PlanEntry/MergedOverview、LenientIntSerializer、PlanParser、MissingKeyException
data/study/RoughReadChunks.kt   确定性分块（8000 字 + 40 段双上限）
data/study/RoughReadPlanner.kt  流水线 run(force/mergeOnly)：逐块+落库+归并降级+空转保护+pause 接入
data/study/RoughReadBatch.kt    跨章粗读合批：batchRoughChapters（≤180 段/≤45K 字）+ RoughReadBatchParser + RoughReadBatchPlanner
data/study/RoughReadRunner.kt   全局单例：唯一 Job、五态 StateFlow、start/stop/mergeOnly、pauseController 续跑登记
data/study/KeyTermsCodec.kt     要点编解码（term+plain ListSerializer）
data/ai/PromptLoader.kt         assets prompt 加载（内存缓存）
assets/prompts/rough_read.txt   粗读 prompt（三占位符 + JSON 规格 + 宁少勿多）
assets/prompts/rough_read_batch.txt 跨章粗读合批包装 prompt（`<章节 id="N">` 分块规范）
assets/prompts/rough_read_merge.txt  归并 prompt
ui/screens/ChapterListScreen.kt 章目录页（P5 章节树：buildChapterTree 挂接+flattenTree 拍平+校准徽标+SectionRow 目录锚；行尾操作按数据推导）
ui/screens/ChapterTree.kt       P5 树纯函数：ChapterNode/TreeItem、buildChapterTree（onFallback 注入日志）、flattenTree、normalizeHighlight、findHighlightIndex
ui/screens/ReadStyles.kt        P5-F 次级角色判定 isSecondaryRole（TOC/FOOTNOTE/FRONT/BACK）
ui/screens/ReadScreen.kt        阅读页主屏：章三件套 TopAppBar（+目录按钮/进度小字/沉浸 AnimatedVisibility）+ 段落流 LazyColumn（混排 rows+单击切沉浸）+ 划词/问答/字号/预览/目录书签抽屉状态中枢 + 位置记忆/听书跟随 + force 确认弹窗 + highlight/scrollParaId 滚动定位；TextSelection/QaTarget 数据类、buildQaTarget；第五波：turnPage 走 PageTurn.target 估算锚行首（点两侧/左右滑共用）、底部 2dp 阅读进度线（derivedStateOf+draw 阶段实时读）
ui/screens/ReadTools.kt         ChapterToolsRow（粗读/讲解/总结/要点/朗读 chips 行 + 展开状态行）、ToolStatusRow、TaskProgressRow（progress<0=规划态不定进度条，2026-11-28 装机实录「0/0 死条看不到进度」改「规划中」文案）、FontSizeSheet（字号+行距双 Slider 无级）、SelectionFloatBar（划词浮条：问含义/扩句/扩段/记一笔/朗读/复制/✕，dismissOnClickOutside 显式关；第五波底板换 surfaceContainerHighest+0.5dp outlineVariant 描边，暗色下浮起感恢复；2026-11-28 起点朗读轮加「朗读」钮）
ui/screens/ReadCards.kt         ParaRow（段落行：SelectableText 长按整句+高亮+图锚+听书当前段淡染）、SelectableText（含外层拖拽事件泵）、SelectionHandle（纯视觉把手）、ParaTag、GistCard（要点卡）、NoteCard（讲解卡）
ui/screens/PageTurn.kt          第五波：B 形态翻页落点估算（estimateRowHeightPx 段行/图行高度模型 + target 累计 ≥0.88 视口选落点行；第 5 期 spike 拍板正式落地）
ui/screens/QuickQaSheet.kt      随手问流式问答弹层：会话卡 + 输入行 + 100ms 节流流式渲染（不走全局互斥）+ v7 历史落库（qa_history）与历史二级弹层
ui/screens/FigureGallery.kt     P4-D 插图混排：buildReadRows（sealed ReadRow 三态混排）、FigureRow（aspectRatio 占位/IO 解码/LRU/失败双态/角标/vision Log.w）、FigurePreviewDialog 全屏预览、FigureBitmapCache（decodeDispatcher limitedParallelism(2)+按字节 LRU）、calcInSampleSize 官方采样；第五波：figureToneFilter() 暗色主题插图降亮度（RGB×0.76，行内+预览双接入；**第九波改自适应**——figureToneFilter(bitmap) 按图 P95 亮度定压缩系数，目标亮部 0.55、下限 0.40、p95≤0.58 不动，详见最后更新）
ui/screens/ReadTocSheet.kt      v7 目录+书签抽屉：全书章列表（当前章高亮）+ 加书签/书签列表/删除/跳段
ui/screens/SearchScreen.kt      v7 全书搜索页：防抖 300ms LIKE 查询 + 命中片段染色 + 点结果跳段（snippet 纯函数）
ui/screens/SelectionBounds.kt   P7 划词纯函数：wordAt（ASCII 连续词/汉字标点单字+越界 coerce）、phraseAt（扩选轮：连续汉字成词组）、expandToSentence（句末标点+右引号吸收+SKIP_AT_SENTENCE_HEAD）、EMPTY
ui/screens/ChapterListScreen.kt 章目录页（P5 章节树 + v7 顶栏搜索入口）
data/study/QuickQa.kt           P7 随手问消息组装：Turn/Ctx（v7 补 bookId/chapterId 落库定位字段）、ASK_MEANING/ASK_PARA、userMessage()、messages()
data/tts/TtsPlaybackController.kt 应用级听书控制器（ReadScreen/ReadViewModel 改接 StudyApp.ttsController，详见语音朗读模块总览）
data/bg/LongTaskCoordinator.kt    dataSync 长任务保活调度器（BookAnalysisRunner/ChapterAnalysisRunner 接入）
data/db/Daos.kt                 v7 搜索/书签/历史/位置记忆 DAO（详见 M1）
ui/nav/AppNav.kt                BOOK/READ（highlight+paraId 可选参数）/SEARCH 路由
test/.../DataV7Test.kt             v7 8 例（书签/历史 trim/搜索通配转义/进度投影/markReading 排序/settingWatch）
test/.../TtsPlayerTest.kt          7 例（原 5 + sentenceToParaIndex 映射/拼接对齐 2 例）
test/.../MigrationTest.kt          6 例（含 6→7 位置记忆列+新表）
test/.../RoughReadChunksTest.kt    5 例
test/.../PlanParserTest.kt         14 例（含 LenientInt null→-1 专测）
test/.../RoughReadPlannerTest.kt   14 例（Robolectric+真内存库+FakeChat 按 deserializer 分流）
test/.../RoughReadBatchTest.kt     跨章粗读合批分批、解析落库与退回单章测试
test/.../BookAnalysisRunnerTest.kt 锁批大小为 1 的既有回归断言
test/.../BookAnalysisBatchTest.kt  默认四阶段跨章合批、多书队列 skips 与优雅暂停断点续跑端到端测试
test/.../RoughReadRunnerTest.kt    1 例（start A→start B 互斥，挂起门控）
test/.../ChapterAnalysisRunnerTest.kt 5 例（三件套串行落库/重跑零调用/粗读中断/无 Key/空章尽力而为）
test/.../M4aUiSmokeTest.kt         4 例（Compose 冒烟）
test/.../ChapterTreeTest.kt        12 例（P5：正常挂接/越界/null/前无章/零 level1/拍平/highlight 三级匹配+TOC 排除）
test/.../P5TreeUiSmokeTest.kt      4 例（P5 Compose 冒烟：树渲染+徽标/节行点击回调/收起隐藏/未校准无徽标）
test/.../ReadStylesTest.kt         3 例（P5-F 次级角色四值 true/BODY/未知值）
test/.../ReadScreenRowsTest.kt     9 例（P4-D：无图恒等/锚后插/ord=-1 三态/clamp 页末/同锚 DAO 序稳定/null 页码回退/采样真值表）
test/.../SelectionBoundsTest.kt    15 例（P7：中文单字/ASCII 连续词/CJK 夹数字/标点单字/越界 coerce/句扩展/句尾吸引号/无标点整段/换行收句/句首右弯引号跳过/句末标点收句/冒号引语/词范围扩句/空串）
test/.../QuickQaMessagesTest.kt    4 例（P7：首轮全上下文/追问仅正文/历史裁最近 10 轮/长字段截断）
test/.../FingerTraceGateTest.kt    8 例（指读闸门：点按低于阈值不放拦/按住不动不拦/划线超阈值锁定/累计位移判「划」不判「点」/双指锁定前放行粘性/锁定后补手指仍拦/reset 复位/锁定后 note 双指被忽略）
```

## 设计决策（与踩坑）

1. **Kotlin 禁止 `fun interface` 带泛型方法** → `ChatJsonFn` 用普通 interface + `suspend operator fun <T> invoke`（invoke 运算符约定保持调用处简洁）；Runner 次构造的泛型 SAM lambda（`ChatJsonFn { … }`）推断不可靠 → 改对象表达式 `object : ChatJsonFn { … }`。
2. **countUnits 必须从库重读段落**：blocks 里持有的是运行前实体引用（aiAction=NONE），标注只落库不回写内存——首次实现单元数恒 0；改为 run 末尾 `db.paragraphDao().byChapter(chapterId)` 重读。
3. **LenientInt 的 null/非法 → -1 而非 0**：0 会撞真实 idx=0 被"重复 id 后到生效"覆盖；-1 必不在块内 → 幻觉条目静默丢弃（专测锁定）。
4. **单块章直用不发归并**：省一次 API 调用；FakeChat 默认 onMerge 抛"意外的归并调用"，单块用例以 `mergeCalls==0` 断言锁定。
5. **Runner 取消防误抹**：`catch (CancellationException)` 里 `if (coroutineContext[Job] === job)` 才回 Idle——新任务 start 时旧 job 的取消异常不能抹掉新状态。
6. **空转保护与待归并并存**：全标注+gist 空（上次归并前中断）不触发空转（gist 条件排除），由"完成归并"入口走 mergeOnly；mergeOnly 不受空转保护限制。
7. **Robolectric 三坑**：chapters 表有 FK 必须先插父书；`ui-test-manifest` 必须 `debugImplementation`（testDebugUnitTest 读 debug variant merged manifest，testImplementation 不进）；Compose 测试视口小 → `waitUntil(5000)+assertExists` 替代 assertIsDisplayed。
8. **冒烟 seed 章必须 readState="NOT_READ"**：READING+gist 空会被数据推导判成"断点续跑"，"粗读"按钮变"继续"导致 ComposeTimeoutException；页内库经 StudyApp 拿（文件库落 Robolectric 沙盒），不 close（lazy 固化，关闭会污染同 JVM 后续测试）。
9. **归并类测试必须 2 块章**（paras=2, textLen=5000）：1 段=单块直用，归并路径根本不走；onBlock 按 call 序号返回对应块 plan，否则块 2 缺标 100% 触发重试噪音。
10. **`repeat {}` 里不能 break**：mergeOverview 改 `for (attempt in 0 until ATTEMPTS)`（成功 return、失败记录 lastError 继续循环）。
11. **构建备忘**：`lintVitalAnalyzeRelease` 在 768m 堆下 lint FIR 分析崩溃（`NoClassDefFoundError: ConeIntegerLiteralConstantTypeImpl`，分析 AiClient.kt 时类加载失败）——内存不足诱发的 lint 工具自身 bug，非代码问题；release 构建用 1280m 堆即稳定通过。
12. **SettingsSnapshot 是 SettingsRepository.kt 的顶层类**而非嵌套类，import 直接 `com.studyfriend.app.data.SettingsSnapshot`。
13. **E2E 点按坐标必须用 ui_describe 的 bounds（真实像素 1080×2400）**，不能按截图坐标换算——截图是缩放过的（900×2000），P7 第一轮按截图点 Aa 按钮点偏、弹层没弹出。
14. **Compose 冒烟 hasScrollAction() 会双匹配**：P7 后阅读页同屏有横向滚动 chips 行+纵向 LazyColumn 两个滚动容器，performScrollToNode 报"Expected exactly 1 node"→ 自定义 `hasVerticalScrollAction()`（读 SemanticsProperties.VerticalScrollAxisRange）。
15. **委托属性不能 smart cast**：`noteState by viewModel` 后 `noteState is X && noteState.chapterId==…` 编译不过 → 用 `(noteState as? X)?.chapterId == …` 或对参数（可 smart cast）写条件。
16. **弹性工人池必须是普通 `suspend fun` + 自带 `coroutineScope`**（2026-12-13）：先写成 `fun CoroutineScope.launchWorkers` 成员扩展，四个调用点全部 Unresolved reference——成员扩展的接收者解析在调用点不成立；改成 `AiConcurrency.runWorkers`，内部 `coroutineScope` 兜底，调用点去掉外层 `coroutineScope { }`。监听上限的协程靠 `combine(limit, allExited).takeWhile { !it }` 自行结束，**不能 `drop(1)`**：起步已暂停时工人在首个挂起点前就全退场，首帧的 `allExited=true` 被丢掉就永久挂死。
17. **许可池等待条件是「有空位」不是「状态变了」**（2026-12-13，上线前抓到的严重竞态）：`pool.first { it != s }` 会被「另一请求抢到空位又立刻归还、状态绕回原值」漏唤醒，输家永久等待——`NotePlannerTest.batch_401AbortsImmediately` 整类跑时卡死、单方法跑碰巧过。改成 `pool.first { it.active < it.limit }`，并加 400 轮 ×8 任务的压测回归。
18. **导入字体的显示名从字体文件自己读**（2026-12-13）：文件名常是 `SourceHanSerifCN-Regular.otf` 这种英文，`SfntNames.familyName` 解析 sfnt / OTTO / ttcf 文件头的 `name` 表，取 nameID 1/16、语言优先简体中文（0x0804）的 UTF-16BE 条目 →「思源宋体 CN」；读不到回退文件名。导入先落 `.import-*.part` 临时文件、边拷边算 SHA-256，校验不过不留半截文件；按内容哈希前 16 位命名，同一个文件导两次只留一份。Robolectric 里问不出「系统是否真能加载这个字体」，`ReadFonts.import` 的 `systemCanLoad` 做成可注入参数、由用例说了算——`FontFamily(Font(File))` 的真机渲染与文件选择器导入全流程仍属真机待验。

## 测试矩阵（M4a 新增 38 例，全项目 102/102 绿）

- Chunks（5）：确定性 / 段不跨块 / 8000 字恰好同块 / 40 段上限 / 超长段独立成块
- PlanParser（14）：合法混合 / 幻觉 id 丢 / action 归一 / group 非连续→explain / group>3→explain / 单段 group→explain / 重复 id 后到 / why 40 截断 / 缺标 30% 恰好过 / 缺标>30% 抛 / unitBudget 4:3 / 单块=10 / 宽松字符串数字 / **null+非法 id→-1 幻觉全丢不撞 idx=0**
- Planner（14，Robolectric+FakeChat）：单块直用（mergeCalls=0、占位符替换、200 字截断、terms 截断）/ 多块归并一次 / 归并失败保留旧值 / 归并失败写降级 / force 降级 / 块 2 失败中断+块 1 保留 / 缺标重试第二次过 / **重跑跳块（第二次 blockCalls=+1、gist=归并新值、onMerge 正常出值无噪音）** / force 单块覆盖 / 取消保留 / 无 Key 抛 MissingKeyException / 401 直断（blockCalls=2）/ 空转保护 / mergeOnly
- Runner（1）：start A（挂起门控）→ start B → A 取消 B 运行 + B 完成段落 EXPLAIN 落库
- UI 冒烟（4）：章目录渲染 / 阅读页段落流 / EXPLAIN 段 why 显示 / SKIP 半透明+GROUP 徽标
- 阅读字体（2026-12-13 新增 22 例）：`SfntNamesTest`（6：读内部中文名 / TrueType 与 OpenType 区分 / 两款内置字体过校验 / 非字体 / 截断文件 / 缺失与空文件）、`ReadFontsTest`（11：内置顺序 / 导入落位与命名 / TrueType 存 .ttf / 同文件导两次留一份 / 进列表可删 / 非字体拒收无残留 / 系统加载不了拒收 / 读不到的 Uri 拒收 / 非法 id 不删不崩 / 重名编号 / 上限 12 个）、`ReadFontPickerTest`（5：列出全部字体与导入入口 / 点选回报 id / 只有导入的才有「移除」/ 结果提示自动消失 / 系统默认与失效字体回退）

## 质检记录

| 轮次 | 分数 | 处理 |
| --- | --- | --- |
| 计划 v1 | 82 不通过（1 P0 + 6 P1 + 9 P2） | 逐条修订为 v2 |
| 计划 v2 | **92 通过** | 进入实现 |
| 实现质检第一轮 | 82（6 P1 + 5 P2，无 P0） | P1 全修复 |
| 复验 | **90 通过**（无 P0/P1，6 P2） | P2 趁热收尾 |

- **P1 六项**：单块直用不发归并 / 完成态待归并入口（数据推导）/ "标记本章读完"按钮 / 断点入口从数据推导（进程重启可用）/ Failed 态补操作按钮 / SKIP 段全文半透明仍可读
- **P2 六项收尾**：①完成态 degraded 时"重试归并"按钮；②force 二次确认弹窗；③onMarkDone 改应用级 appScope；④Failed 结构化 keyIssue（MissingKeyException）；⑤测试补强（LenientInt null→-1 专测、rerun 用例补 onMerge 断言消归并噪音）；⑥陈旧注释/测试名清理（ChapterListScreen"阅读态徽标"注释、冒烟测试改名 read_skipFullTextDimmedAndGroupTag）
- **P2 不修留档**：isLenient 不开（LenientInt 自定义序列化器已按字段粒度容错，全局 isLenient 反而放过裸 token 引入新风险，质检认可）；视觉规格延 M7（计划 §3.4 显式登记）
- 收尾后回归：**102/102 全绿 + 双 APK 重建成功**（debug 23:40 / release 00:03 时间戳）

## 对后续模块的接口承诺

- **M4b 讲解单元枚举**：`aiAction == "EXPLAIN"` 的段 + `aiAction == "GROUP" && groupId == idx` 的组首（groupId=组首段 idx，章内唯一、可从标注重建）；ParaNoteEntity 将带 promptVersion 落库（M4a 标注不落版本号的取舍已在计划 §2.1 声明）
- **M5 章末总结包**：chapter.gist/keyTermsJson 已就位；chapter_assets 表已建未写；ParaNote/讲解内容是总结包的输入
- **Runner/Planner 模式复用**：ChatJsonFn 构造注入 + StudyApp 单例 + StateFlow 五态 + 全局互斥——M4b 批量讲解队列沿用同一互斥纪律（讲解与粗读互斥或排队由 M4b 计划定）

## 最后更新

2026-12-13 · 字体扩充与并发即时生效：阅读字体内置加「思源宋体」（OFL）并支持导入本机 `.ttf` / `.otf`（`data/ReadFonts.kt` + `ReadFontFamily.kt`，按内容哈希去重、校验、上限 12 个）；粗读逐块（`RoughReadPlanner`）、粗读跨章合批（`RoughReadBatch`）、讲解（`NotePlanner`）、总结跨章合批（`SummaryBatch`）四处的并发改为弹性工人池 `aiGate.runWorkers`，AI 页调大并发时在跑的任务立刻补人。；缺 Key 的入口按钮统一写成「去填写 API Key」，直达「AI 模型」页
