# M4a 阅读页与粗读流水线 · 模块总览

> 状态：✅ 完成（计划 v2 92 分通过 → 实现质检修复 → P5 章节树 UI → P4-D 示意图混排 → P7 阅读页美化+长按随手问 → **功能补齐轮（2026-10-25）：阅读位置记忆/全书搜索/字号行距无级调节/进度显示与继续读/正文听书/目录书签抽屉/沉浸模式/屏幕常亮**）
> 验证：功能补齐轮前全模块 **834+ 单测全绿**（1 skipped，含新增 DataV7Test 8 例 + TtsPlayerTest 2 例 + MigrationTest 6→7），assembleDebug 构建通过；模拟器手工验证与真机体验见 docs/当前进度.md

## 功能清单

| 功能 | 说明 |
| --- | --- |
| 章目录页 | 路由 `BOOK/{bookId}`；书架点书进入（**2026-11-15 起：有阅读记忆的书从书架点书直接进阅读页，章目录页改从书架长按菜单「查看章节目录」进入**）；**P5 章节树**：`byBookTreeFlow` 全行投影（章+节）→ `buildChapterTree` 按 parentOrder 挂接（防御：越界/null 挂前最近 level1、零 level1 扁平自成树）→ `flattenTree` 拍平渲染，章行尾「展开/收起小节」箭头（无节行不显示）；**校准徽标**「✓ 已按目录校准」（任一行 calibrated=true 即显示）；章行 = 序号/标题/一行摘要/在读·读完·未读徽标/本章包徽标，行尾操作按数据推导：未粗读→"粗读"、中断或断点数据（READING+gist 空）→"继续"、已完成→"重读"、进行中→"进度 x/y+停止"；**节行**（level=2）= 缩进小字次级样式，无粗读按钮，点击=目录锚跳父章+highlight 滚动定位；点行进阅读页；**顶栏搜索图标（v7）→ Routes.SEARCH 全书搜索页** |
| 翻页模式（2026-11-15 体验优化轮） | settings 键 `read_page_mode`（SettingsRepository readPageModeFlow/saveReadPageMode），**FontSizeSheet 底部 Switch 开关即开即存即生效**；关（默认）= 上下滚动、单击正文切沉浸（v7 原行为）；开=**点屏幕左 1/3 上一屏、右 1/3 下一屏、中间切沉浸** + **左右滑超 1/6 屏宽翻页**（滑向左=下一屏）；翻页=LazyColumn `animateScrollBy(±视口高×0.88, tween 340ms FastOutSlowIn)` 平滑滚动留 12% 重叠方便接读；滚停后位置记忆照常写库（翻页停留处即新的续读点）；实现：ReadScreen `turnPage/handleBodyTap` 局部函数 + LazyColumn `pointerInput(pageMode)` 两段手势（detectHorizontalDragGestures 累积消费水平拖动，竖滚不受影响）+ `onSizeChanged` 采正文宽；**ParaRow/SelectableText 的 onTap 升级为 `(Offset) -> Unit` 透传文本内点击坐标**（SelectableText detectTapGestures 消费 tap 的既有关必须从这里透传——划词泵坑的翻页版）；图行点击仍被 FigureRow 消费（预览），翻页靠滑动 |
| 全书搜索（v7） | `SearchScreen.kt`：输入防抖 300ms → `paragraphDao.searchInBook(bookId, escapeLikePattern(q), limit=200)`（LIKE 含匹配 + %/_/\ 转义 ESCAPE '\'，join chapters 按章序段序排列）；结果行 = 章名 + 命中片段（首个命中位前后各 24 字，片段内全部命中词 primaryContainer 染色，snippet 内部函数）；点结果 → `Routes.read(chapterId, paraId=paraId)` 跳阅读页（scrollParaId 锚滚动，优先级最高）；入口在章目录页顶栏 |
| 阅读位置记忆（v7） | 进章即 `bookDao.markReading`（books.lastReadChapterId/lastReadAt——书架继续读+排序）；滚动停止（snapshotFlow isScrollInProgress filter !it）经 itemKey "p{id}" 反查可视首段的段 idx → `chapterDao.updateLastReadPara` 写库（appScope 退页不取消）；重进恢复优先级：搜索 paraId > 节锚 highlight > lastReadParaIdx（scrollToItem 静默失败可接受）；图行/要点卡不是位置锚自动跳过 |
| 阅读页 | 顶栏章标题+返回+**目录按钮（v7）**+上/下章+**Aa 字号按钮**；标题下小字「书名 · 已读 x/y 章」（getProgressFlow 首个消费方，标记读完即时刷新）；**P7 观感**：段落无分隔线；正文字号 **14-30sp 无级（v7，旧四档 16/18/20/22 天然兼容）+行距 1.4-2.2 倍（默认 1.7）**，FontSizeSheet 双 Slider 即拖即预览、关弹层统一存库（settings 表 KV `read_font_size`/`read_line_height`，「恢复默认」= 18/1.7）；**阅读体验轮（2026-11-21）排版重做**：正文首行缩进两字（TextIndent firstLine=2×字号）、段间 16dp（原 24dp 收紧）、章内节标题走标题样式（第X节级=字号+2 加粗主色+上留白 18dp；一、/（一）/1. 级=加粗，判级纯函数 ParaHeadings.level，误杀兜底=超 40 字或含句号逗号正文标点不判标题）、**「已跳过」标签与半透明删除**（SKIP 段正常渲染，老板拍板）、**「★ 讲/合并讲」胶囊删除**（why 收成一行「◆ 」主色小字）；本章要点卡默认收起「要点」chip；role=TOC/FOOTNOTE/FRONT/BACK 次级样式（ReadStyles.isSecondaryRole）；**章尾「下一章」卡片**（NextChapterCard，点卡片直接进下一章，与顶栏左右箭头双入口）；**P5 highlight 定位** + **v7 scrollParaId 搜索锚**（优先级最高）+ **v7 位置记忆恢复**（第九波 freshOpen=true 的箭头/章尾卡/抽屉跳章落章头不恢复）；**v7 屏幕常亮**（DisposableEffect FLAG_KEEP_SCREEN_ON，离页清除）；**P4-D 示意图混排**（buildReadRows/FigureRow/预览，详见下）；**第九波章扉页**（ChapterHero 恒为 head item 0，splitChapterTitle 拆编号眉+章名，见最后更新） |
| AI 一键分析全书（阅读体验轮 2026-11-21；**总结+总览并入 2026-11-28**） | BookAnalysisRunner（data/study，全局单例走 StudyApp.bookAnalysisRunner，AiGate 互斥）：按 BookAnalysisScope.plan 挑正文章——正文起点=第一个「第X章/节/篇/回/讲/部分、Chapter N、专题N、单元N、第N课」格式的章，起点前（封面/开篇/序言/目录）全跳过；全程再剔「目录/参考文献/参考书目/附录/索引/后记/致谢/年表/凡例…」命中章；无正文章格式书从 0 起全分析不误杀。逐章串行「粗读→讲解→**总结**」复用 RoughReadPlanner/NotePlanner/SummaryPlanner（不经过各单章 Runner，状态不打架）：无正文假章 PlannerException 跳过不中断；块/单元/总结中断即整书 Interrupted（已完成章落库保留）；MissingKeyException 直上抛映射 Failed(keyIssue)。**收尾生成全书总览**（OverviewPlanner，best-effort：PlannerException/网络失败只写进结果行不推翻整书成果）。**续跑=重跑即续跑，四层缓存全命中零 API**：已标章空转保护、已有讲解缓存判定、已有当前版本总结资产跳过（chapterAssetDao.byChapter + isCurrentSummary + summaryMd 非空）、总览已是 overview-v1 跳过。入口=章目录页顶部「AI 一键分析全书」卡（BookAnalysisCard）：空闲→确认弹窗（报分析 N 章/跳过清单）→启动；运行中=进度条（章内子进度折算小数平滑推进；phase=总览时显示「正在生成全书总览」）+停止；结束=结果行+「知道了」清态。运行中其他书只显示忙碌不给启动（全局单例 start 是替换语义防误杀）；单章 MiniPill 粗读按钮同步禁用（排队 10 分钟必超时） |
| 正文听书（v7，TTS 三模式） | 工具行「朗读」chip（本章 BODY 段非空才显示）→ 拼接本章 BODY 段文本（\n 连接）喂 TtsPlayer（**2026-11-22 起三引擎：Edge 在线（新默认，零依赖真机即用）/手机自带系统 TTS / 本地离线模型 sherpa kokoro，按设置选、离线不可用自动回落系统并在 notice 行说明、Edge 失败直接报错不回落——引擎/协议细节见语音朗读模块总览**）；**句→段映射**：每段 splitSentences 计数做前缀和（sentenceToParaIndex 纯函数+单测），Speaking(sentenceIdx) 经映射定位当前段 → ParaRow 淡染底色（primary 8% alpha）+ 滚出视口才自动 animateScrollToItem（用户手动翻走不打扰）；朗读中 chip 变「停止朗读」；**起点朗读（2026-11-28 起点朗读轮，老板诉求「不能指定开始位置」）**：划词浮条加「朗读」按钮（长按任意段落→`startTtsFrom(idx)` 从该 BODY 段开始听书，选目录/脚注段不动作）+ 悬浮条「上一段/下一段」跳段按钮（`jumpTts` 全局段表 ±1，暂停态可跳即换起点重播，最后一段的「下一段」停在本段重读）；切片三件（拼接文本/段句数/段 id 表）由 `ttsSliceFrom` 统一产出口径一致，句→段映射/暂停续播/悬浮条句进度对切片自动适配、TtsPlayer 无感起点（详见语音朗读模块总览）；**换章即停**（拼接文本是旧章的）、离页 DisposableEffect shutdown；错误行（分级诊断文案）与回落 notice 显示在工具行下；**第九波暂停/恢复+悬浮条**（TtsState.Paused + pause/resume 句级续播 splitSentenceStarts 口径对齐，底部悬浮条「暂停朗读/停止朗读/句 x/y」+ 点当前朗读段暂停恢复 + chip「继续朗读」态，详见最后更新）；**2026-11-28 防崩加固+诊断埋点**（真机点朗读仍闪退实录后的兜底网：TtsPlayer.toggle/resume 的 launch 全包 try/catch——rememberCoroutineScope 协程未捕获异常会直接带崩 App，引擎任何异常转人话 Error 态；stop/pause 里引擎 stop、AndroidTtsEngine.stop/shutdown 全 runCatching（少数 ROM binder 死抛 DeadObjectException 形态）；toggle/prepare 失败/引擎报错/未捕获异常全写 DiagLog 带 mode——真机再出问题导出诊断日志即可见「当时用的哪个引擎、错在哪」，详见语音朗读模块总览） |
| 目录+书签抽屉（v7） | 顶栏目录按钮 → ReadTocSheet（ModalBottomSheet，window 级弹层挂 Column 内使书签操作函数同作用域）：上半=全书章列表（byBookFlow level=1，当前章高亮，点击跳章）；下半=书签区（「加书签」= 取当前可视首段（itemKey 反查）作锚落 bookmarks 表（preview 取段前 40 字）；书签列表 = 章名+段摘+删除（byBookWithChapterFlow 自动刷新）；点书签 → 查 byChapterAndIdx 拿 paraId，同章本地 scrollToItem、跨章 `Routes.read(chapterId, paraId)` 导航） |
| 沉浸模式（v7） | 单击正文切换顶栏/工具行 AnimatedVisibility 显隐；rememberSaveable 记忆状态；BackHandler 沉浸时返回键先退出沉浸。**单击事件必须经 ParaRow→SelectableText 的 onTap 参数透传**（SelectableText 的 detectTapGestures 挂上即消费 tap，外层 LazyColumn 再挂 detectTapGestures 收不到；图行 FigureRow clickable 消费点图预览不触发） |
| 随手问 QuickQa（P7+v7 历史） | QuickQaSheet（ModalBottomSheet）打开即自动发问，流式打字机（100ms 节流）；**v7 问答历史落库**：Ctx 补 bookId/chapterId（不进 user 消息），回答完成写 qa_history（appScope 关弹层不取消 + trim 每书 50 条）；引用块右侧「历史」入口 → 二级 ModalBottomSheet（本书最近 50 条：章名+时间+问题+答案，MdText 渲染）；仍不走 AiGate、问答 AI 调用次数零变化（历史只是展示，不做缓存） |
| 工具行收纳（P7） | 原 ActionBar 七态+NoteBar+总结按钮+要点卡四层堆叠 → **ChapterToolsRow 一行横向滚动 chips**：粗读 chip（目录章灰/进行中"粗读 x/y"灰/重读→force 确认/继续 k/n/粗读）、讲解 chip（noteUnitCount>0 才显示，"讲解 x/y"进行中/"讲解 ✓"→force 确认/"讲解 k·n"）、总结 chip（markedCount>0）、要点 chip（hasGist，展开态"收起要点"）；**状态行按需展开**：仅进行中（TaskProgressRow 进度+停止）/interrupted/failed（degraded 重试归并、keyIssue 去设置）/succeeded/allMarked&&!hasGist（完成归并）时占位，`noteState is NoteRunState.Interrupted && noteState.chapterId == chapterId` 中断小字，gateLabel 占用提示「另一项 AI 任务进行中」，稳态 allMarked&&hasGist→标记读完/已读完；两个 force 确认 AlertDialog 保留 |
| 划词扩选（P7+扩选轮） | **长按默认选整句**：SelectableText 的 detectTapGestures.onLongPress → `getOffsetForPosition` 定位 → `SelectionBounds.phraseAt` 取汉字词组（连续汉字一段成词，ASCII/标点沿用 wordAt 规则）→ `expandToSentence` 扩整句（段无句中标点自然扩成整段）；高亮 SpanStyle(primaryContainer) + **两端 24dp 圆形拖拽把手**（SelectionHandle 纯视觉，悬在选区首字左/末字右侧 0.7 倍半径处，拖动中变 primary 色）；**拖拽手势在 SelectableText 外层 Box 的事件泵统一处理**（`pointerInput(Unit)+awaitPointerEventScope`，Initial pass 父先于子——把手子节点收不到 Main pass 后续事件、Main pass 父后于子会让纯点按 up 被 Text 的 detectTapGestures 判成 tap 误切沉浸，两坑均模拟器实测抓到）：Press 时按「距把手中心 ≤ 把手半径」判命中，down/up/move 全 consume（点把手不透传、拖动 move 消费后 LazyColumn 不滚），Move 经 `getOffsetForPosition` 换字符偏移（coerce 到段内、不动另一端），依赖经 rememberUpdatedState 每帧取最新（泵 Unit key 不重启，拖动中高亮变化导致 Text 重测不中断手势）；SelectionFloatBar **五按钮**：问含义/扩句/扩段（一键改选区）/复制/✕，`Popup(properties=PopupProperties(dismissOnClickOutside=false))` 必须显式关点外消失（否则拖把手 down 一落 Popup 就 onDismiss 清选区——模拟器实测踩坑）；拖动中经 onDragStateChange 藏浮条、松手随新锚点重现（LaunchedEffect(highlightRange) 校准 anchor）；**滚动即取消划词**（`LaunchedEffect(listState.isScrollInProgress)`） |
| 随手问 QuickQa（P7） | QuickQaSheet（ModalBottomSheet，heightIn(max=560dp)+imePadding）：打开即自动发问（defaultQuestion：「选中的内容是什么意思？」/问整段「这一段是什么意思？」）；上下文经 `QuickQa.userMessage()` buildJsonObject 组装（chapter/gist/selection/paragraph/prev/next/question，截断 gist 300/selection 500/paragraph 800/prev·next 400）；messages 首轮带全上下文 JSON、追问只发问题正文、history.takeLast(10)；走**讲解模型** `cfg.noteModel.ifBlank { cfg.model }`，PromptLoader 加载 assets/prompts/quick_qa.txt（读书搭子人设：先答再补上下文、≤300 字）；AiClient.chat 流式 onDelta 打字机渲染；**不走 AiGate 全局互斥**（单请求轻量，粗读讲解跑着也能随手问），弹层内 streaming != null 防重入、关闭取消 job；无 Key→引导卡+去设置按钮；错误→红字+重试；滚底自动 scrollToItem；问答不落盘（第一版，关掉即没） |
| P4-D FigureRow | `FigureEntity` 尺寸 `aspectRatio` 先占位（无布局跳动）→ `LaunchedEffect` 经 `FigureBitmapCache.decodeDispatcher`（`Dispatchers.Default.limitedParallelism(2)`，r5-P2-2）解码：先 LRU 命中（读前 `isRecycled` 防竞态）、decodeBounds → 官方采样算法按屏宽预算算 `inSampleSize` → 刷 State；**LRU 按字节** `maxMemory×15%` clamp [15MB, 50MB]（r7-P1-5），驱逐弃引用不显式 recycle（API≥26 像素在 Java 堆，recycle 与 Compose 持有引用竞态）；**失败双态**（r7-P2-7）：`file.exists()==false` → 灰底「图片已丢失」整块可点重试（仍失败维持提示）、BitmapFactory 返回 null → 「图片已损坏」+Log.w 记 file；圆角+1dp 描边+「图 {seqNo}（p{pageNo}）」角标；`contentDescription="示意图，第{n}页"`（TODO(P6) caption）；**vision DONE 命中 Log.w**（r11-P2-2）：produceState 预取 `donePageNosByBook(bookId)`，FigureRow 命中打「锚定可能偏 1-2 段」日志，logcat 直接定位错位图；**全屏预览 Dialog**（P2-1/r5-P2-10）：挂 ReadScreen 顶层（不进 LazyColumn，开关不重建列表、关闭回原滚动位），独立解码不占 LRU、按屏幕尺寸重算采样、`DisposableEffect.onDispose` 用完即回收 |
| 操作条七态（已并入 ChapterToolsRow） | 进行中（进度条+停止）/ 中断（消息+从断点继续+全部重读）/ 成功（消息+标记读完；degraded 时加"重试归并"）/ 失败（重试；keyIssue 时加"去设置"）/ 待归并（全标注+无 gist→"完成归并"）/ 未开始（"开始粗读"）/ 部分标注（数据推导断点入口，进程重启后仍可用）——P7 起以 chips+状态行形态呈现，状态逻辑不变 |
| force 二次确认 | 所有"重读/全部重读"先弹确认框（"覆盖现有标注"），确认后才 force=true——防误触覆盖 |
| 确定性分块 | RoughReadChunks：8000 字 + 40 段双上限、段不跨块、超长段独立成块不丢弃；同输入同划分（断点续跑前提） |
| 逐块粗读 | prompt 三占位符（block_pos/block_total/unit_budget）+ user 消息每段截 200 字；块级重试 3 次，401/403/404 直断不重试；块完成即落库（断点） |
| 解析容错 | PlanParser：action 归一化→越界 id 丢弃→group 连续+2~3 段校验（违者降级 explain）→重复 id 后到生效→缺标>30% 抛异常计入块失败；LenientInt：null/非法 id → -1（幻觉条目静默丢弃，不撞真实 idx=0） |
| 归并 | 单块章直用块 gist（不发归并调用，省额度）；多块一次归并（temp 0.2 / maxTokens 800）；失败降级三态：非 force+旧 gist 非空→保留旧值 / 首块 gist 可用→写降级值 / 无可写→维持空；完成态可用"重试归并"（mergeOnly 只跑归并） |
| 全局互斥 | RoughReadRunner 由 StudyApp 持单例：start 前 cancel 旧 job（同时只允许一章粗读），返回书架粗读不中断（后台继续落库）；状态 StateFlow 五态（Idle/Running/Succeeded/Interrupted/Failed） |
| 空转保护 | 全部已标+gist 非空+非 force+非 mergeOnly → 零 API 调用直接返回 |
| 结构化错误 | 无 Key/密钥失效 → `MissingKeyException`（`PlannerException` 子类）→ Failed.keyIssue=true → UI"去设置"按钮，避免文案字符串耦合 |
| 标记读完 | `app.appScope.launch` 写 readState=DONE——应用级作用域，用户点完立即返回上一页也不取消写库 |

## 入口文件

```
ui/screens/ReadScreen.kt        阅读页主屏（状态中枢：沉浸/划词/问答/字号/目录书签/位置记忆/听书跟随）
ui/screens/ReadTools.kt         工具 chips 行 + 字号行距 Slider + 取词浮条
ui/screens/ReadCards.kt         段落行渲染（SelectableText/高亮/图锚/听书淡染）+ 要点卡/讲解卡
ui/screens/ChapterListScreen.kt 章目录页（P5 章节树）
ui/screens/ReadTocSheet.kt      目录+书签抽屉
ui/screens/SearchScreen.kt      全书搜索页
ui/screens/QuickQaSheet.kt      随手问流式问答弹层
ui/screens/FigureGallery.kt     插图混排与全屏预览
ui/screens/PageTurn.kt          B 形态翻页落点估算纯函数（估算+锚行首）
ui/nav/AppNav.kt                BOOK/READ/SEARCH 路由（与 M0 共享）
data/study/RoughReadPlanner.kt  粗读流水线 run() 入口
data/study/RoughReadRunner.kt   粗读全局单例状态机
data/study/BookAnalysisRunner.kt 一键分析全书：逐章「粗读→讲解→总结」+ 收尾全书总览编排 + BookAnalysisState 五态
data/study/BookAnalysisScope.kt  一键分析跳章规则纯函数（正文起点/后置件剔除）
ui/screens/ParaHeadings.kt       章内节标题判级纯函数（第X节/一、/（一）/1.）
data/study/QuickQa.kt           随手问消息组装
data/tts/TtsPlayer.kt           朗读控制状态机（正文听书；详见语音朗读模块总览）
data/tts/AndroidTtsEngine.kt    系统 TTS 封装（详见语音朗读模块总览）
data/tts/SherpaTtsEngine.kt     离线 TTS 引擎（详见语音朗读模块总览）
data/tts/TtsModelManager.kt     离线模型下载管理（详见语音朗读模块总览）
data/tts/TtsChunkCallback.java  sherpa JNI 回调（详见语音朗读模块总览）
```

完整文件清单（含测试与纯函数）见下节「关键文件」。

## 关键文件

```
data/study/RoughReadModels.kt   RoughReadPlan/PlanEntry/MergedOverview、LenientIntSerializer、PlanParser、MissingKeyException
data/study/RoughReadChunks.kt   确定性分块（8000 字 + 40 段双上限）
data/study/RoughReadPlanner.kt  流水线 run(force/mergeOnly)：逐块+落库+归并降级+空转保护；ChatJsonFn 注入点
data/study/RoughReadRunner.kt   全局单例：唯一 Job、五态 StateFlow、start/stop/mergeOnly、keyIssue/degraded 结构化
data/study/KeyTermsCodec.kt     要点编解码（term+plain ListSerializer）
data/ai/PromptLoader.kt         assets prompt 加载（内存缓存）
assets/prompts/rough_read.txt   粗读 prompt（三占位符 + JSON 规格 + 宁少勿多）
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
data/tts/TtsPlayer.kt           朗读控制状态机 + splitSentences 分句 + v7 sentenceToParaIndex 句→段映射（正文听书跟随定位）
data/tts/AndroidTtsEngine.kt    系统 TTS 封装 + v7 @Volatile var rate 语速（设置页 0.5~2.0 倍，prepare 时生效）
data/tts/SherpaTtsEngine.kt     离线 TTS 引擎（kokoro/AudioTrack/App 级单例，2026-10-25）
data/tts/TtsModelManager.kt     离线模型下载管理（hf-mirror 断点续传，2026-10-25）
data/tts/TtsChunkCallback.java  sherpa JNI 回调（必须 Java 实现，2026-10-25）
data/db/Daos.kt                 v7 搜索/书签/历史/位置记忆 DAO（详见 M1）
ui/nav/AppNav.kt                BOOK/READ（highlight+paraId 可选参数）/SEARCH 路由
test/.../DataV7Test.kt             v7 8 例（书签/历史 trim/搜索通配转义/进度投影/markReading 排序/settingWatch）
test/.../TtsPlayerTest.kt          7 例（原 5 + sentenceToParaIndex 映射/拼接对齐 2 例）
test/.../MigrationTest.kt          6 例（含 6→7 位置记忆列+新表）
test/.../RoughReadChunksTest.kt    5 例
test/.../PlanParserTest.kt         14 例（含 LenientInt null→-1 专测）
test/.../RoughReadPlannerTest.kt   14 例（Robolectric+真内存库+FakeChat 按 deserializer 分流）
test/.../RoughReadRunnerTest.kt    1 例（start A→start B 互斥，挂起门控）
test/.../M4aUiSmokeTest.kt         4 例（Compose 冒烟）
test/.../ChapterTreeTest.kt        12 例（P5：正常挂接/越界/null/前无章/零 level1/拍平/highlight 三级匹配+TOC 排除）
test/.../P5TreeUiSmokeTest.kt      4 例（P5 Compose 冒烟：树渲染+徽标/节行点击回调/收起隐藏/未校准无徽标）
test/.../ReadStylesTest.kt         3 例（P5-F 次级角色四值 true/BODY/未知值）
test/.../ReadScreenRowsTest.kt     9 例（P4-D：无图恒等/锚后插/ord=-1 三态/clamp 页末/同锚 DAO 序稳定/null 页码回退/采样真值表）
test/.../SelectionBoundsTest.kt    15 例（P7：中文单字/ASCII 连续词/CJK 夹数字/标点单字/越界 coerce/句扩展/句尾吸引号/无标点整段/换行收句/句首右弯引号跳过/句末标点收句/冒号引语/词范围扩句/空串）
test/.../QuickQaMessagesTest.kt    4 例（P7：首轮全上下文/追问仅正文/历史裁最近 10 轮/长字段截断）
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

## 测试矩阵（M4a 新增 38 例，全项目 102/102 绿）

- Chunks（5）：确定性 / 段不跨块 / 8000 字恰好同块 / 40 段上限 / 超长段独立成块
- PlanParser（14）：合法混合 / 幻觉 id 丢 / action 归一 / group 非连续→explain / group>3→explain / 单段 group→explain / 重复 id 后到 / why 40 截断 / 缺标 30% 恰好过 / 缺标>30% 抛 / unitBudget 4:3 / 单块=10 / 宽松字符串数字 / **null+非法 id→-1 幻觉全丢不撞 idx=0**
- Planner（14，Robolectric+FakeChat）：单块直用（mergeCalls=0、占位符替换、200 字截断、terms 截断）/ 多块归并一次 / 归并失败保留旧值 / 归并失败写降级 / force 降级 / 块 2 失败中断+块 1 保留 / 缺标重试第二次过 / **重跑跳块（第二次 blockCalls=+1、gist=归并新值、onMerge 正常出值无噪音）** / force 单块覆盖 / 取消保留 / 无 Key 抛 MissingKeyException / 401 直断（blockCalls=2）/ 空转保护 / mergeOnly
- Runner（1）：start A（挂起门控）→ start B → A 取消 B 运行 + B 完成段落 EXPLAIN 落库
- UI 冒烟（4）：章目录渲染 / 阅读页段落流 / EXPLAIN 段 why 显示 / SKIP 半透明+GROUP 徽标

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

- 2026-11-29 **提取轮 E2E 实测 + 先猜重试 bug 修复**：模拟器全链路实测三件全过（复述 Tab 联动与失败兜底/浮条两行/先猜弹层/问含义默认路径），**抓到 bug 已修**——先猜请求失败后点「重试」只重发 lastQuestion 不带 myGuess，校对请求降级成普通提问（AI 直接讲解剧透）；修复=QuickQaSheet 加 `lastGuess` 状态（ask 记录、重试透传）。**重要发现：MCP `android_ui_tap`（input tap，物理坐标）可以点中浮条 Popup 内按钮——推翻起点朗读轮「input tap 点不中浮条」旧结论（当时走的是 uiautomator instrumentation 路径）**，后续浮条按钮 E2E 直接点即可。模拟器断网（宿主代理不可达）AI 成功路径待真机；测试造景=chapter_assets 表直插总结包（复述/自测 Tab 验证无需真生成）。

- 2026-11-29 **提取轮：随手问「先猜再看」（读书方法调研落地，老板拍板「取其精华去其糟粕」）**：划词浮条加「先猜」按钮——打开 QuickQaSheet(guessMode=true) **不自动发问**（打破「选中即答」默认，保留浮条「问含义」原零摩擦路径），先让用户写下猜测（placeholder「写下你的猜测…」+按钮「让搭子校对」+顶部提示行），AI 按 quick_qa.txt 校对模式**只指错/漏前提/给反例、不剧透答案**（调研改动一：AI 从讲解人降级成校对员，报告原话「它会把『我以为我懂了』当场戳破」）；校对完成后追问回普通问答。数据层 `QuickQa.userMessage/messages` 加 `myGuess` 可选参数（非空白才带 `my_guess` 字段触发校对模式；追问轮不带）+ `ASK_GUESS_CHECK` 固定触发语。**浮条改两行布局**（此前第七波记录「第七按钮会挤爆 393dp 屏宽」——第八按钮单行必爆，两行是唯一解）：行1 问含义/先猜/记一笔/朗读，行2 扩句/扩段/复制/✕，`barHpx` 52→104dp 锚点计算同步。测试：QuickQaMessagesTest 4→8 例（my_guess 带发/空白不发字段/追问轮掉字段/500 字截断）。

- 2026-11-28 **随手问/换个讲法思考过程亮出+折叠（老板诉求「可以把思考亮给用户……思考完后折叠即可」）**：推理模型思考实时上屏灰字（与正文同款 100ms 打字机节流），正文首字到达折叠成「已思考 x.x秒 · 点开看思考过程」可展开行——回答等待期不再干等，思考文字本身就是反馈；落库与问答历史仍只存正文。底层见 M3 同日条（ThinkSuppressor.onThink 可选回调，ChatRequest.onThink 透传；讲解/总结/粗读等后台任务不亮思考零变化）。QuickQaSheet 与 ReNoteSheet 同款交互，滚动联动补 thinking 长度 key；QuickQa 占位文案随思考区拆分（正文卡「搭子正在写…」、思考区「搭子正在想…」）。
- 2026-11-28 **一键分析并入总结+全书总览（老板诉求「自动一次弄完一本书，不用一个个点」）**：BookAnalysisRunner 逐章从「粗读→讲解」扩为「粗读→讲解→**总结**」（SummaryPlanner 直接复用，phase=「总结」进 Running 状态与卡片显示），收尾自动跑 **全书总览**（OverviewPlanner；best-effort——PlannerException（如全书仅 1 正文章）/网络失败只写人话进结果行，不推翻整书成果）。**零浪费四层缓存**：①粗读空转保护（既有）②讲解缓存判定（既有）③总结资产跳过=chapterAssetDao.byChapter 且 isCurrentSummary 且 summaryMd 非空（新）④总览 overview-v1 版本匹配跳过（新）——全部完成后再点一次零 API 调用（新用例锁定）。总览生成后章目录页「全书总览」入口卡（≥2 已总结章门控）随之解锁，一键直达总览/总导图/主线。UI：确认弹窗文案改「粗读 → 讲解 → 总结，最后生成全书总览」；BookAnalysisCard 空闲副文案同步；phase=总览显示「正在生成全书总览（要点、导图、主线一次带走）」。测试：BookAnalysisRunnerTest 4→5 例（FakeText 按 ChatRequest.source 分流讲解/总结/总览三路假文本；主路径补总结/总览调用数与落库断言；续跑例补总结总览计数；新增全部完成后重跑零调用例），快速层 7 类全绿；全量按频控留最终验收。成本申报：每章总结 +1 次调用、全书总览 +1 次（重跑零调用）；此前老板须逐章手点总结，现在一键到底。
- 2026-11-28 **粗读续跑可见化（老板问「读了一部分断开，再点是继续还是重新读？感觉是低效的重新读」）**：核实结论=**续跑一直在，四条入口全是续跑不是重读**——断点=块完成即落库（applyDecisions），续跑=逐块 allMarked 检查、已标块零 API 跳过（RoughReadPlanner.run 块循环）；章目录「继续」/阅读页 chip「继续 k/n」/中断条「从断点继续」全走 `start(force=false)`；仅「重读/全部重读」force=true 且有覆盖确认弹窗；讲解按缓存三条件逐单元跳过、一键分析按章续跑同源。真实浪费上限=中断时正在跑的那 1 块（块=8000 字/40 段原子单位）。**误会根源=界面看不出「续跑」**，修复：①`RoughReadPlanner.run` 的 onProgress 加 `skipped` 参数（跳过的已完成块数，跳块分支一并上报）；②`RoughRunState.Running` 加 `skipped` 字段（默认 0 兼容旧构造）；③UI 三处显示——ReadTools 粗读 chip「续跑 x/y」、状态行「从断点续跑 x/y（已完成 n 块直接跳过）」、ChapterListScreen 行尾「续跑 x/y」；BookAnalysisRunner 内联进度 lambda 三参适配。测试：RoughReadPlannerTest 重跑跳块用例补 skipped=1+终态 2/2 断言；快速层 Planner 15/Runner 1/BookAnalysis 4/M4aUiSmoke 4 全绿。未动续跑机制本身（只加可见性），全量回归留给下次最终验收。
- 2026-11-28 **起点朗读轮（老板诉求「朗读完全不可以自己调整开始的位置，这个很不好」）**：①`ReadScreen` 新 `startTtsFrom(startIdx)`（stop 现场→`ttsSliceFrom` 切片→toggle，正在播/暂停中换起点直接重播）+ `jumpTts(delta)`（当前段全局 ±1，coerceIn 钳边界）；②划词浮条（SelectionFloatBar）加「朗读」按钮 onSpeakFrom——选中文字所在 BODY 段开始听书，非正文段（目录/脚注）不动作不误关浮条；③悬浮条加「上一段/下一段」图标按钮（TtsPrevParaGlyph/TtsNextParaGlyph 自绘「竖线+三角」，SkipPrevious/SkipNext 不在 material-icons-core——Icon 换自绘与暂停/停止同先例）；④**浮条块从 Box 外挪进 Column 内**（onSpeakFrom 要读 Column 内局部 ttsParagraphs/startTtsFrom；Popup 是 window 级弹层挂载位置不影响渲染）；⑤TtsPlayer.kt 新 `TtsSlice` + `ttsSliceFrom` 纯函数（切片三件口径一致），TtsPlayer 完全无感起点。测试：TtsPlayerTest +3（中段切片三件一致+映射对上/起点 0 与越界收敛/空输入）。**模拟器 E2E 受限实录**：浮条按钮 input tap 点不中（Compose Popup 独立 window，旧按钮同样点不中=环境限制，见语音朗读总览坑 16）；模拟器 NAT 断网+无系统 TTS 引擎三引擎全灭，完整发声链路 UNMEASURED 待真机验收；UI 入口渲染（浮条「朗读」钮/悬浮条）已模拟器截图验证。
- 2026-11-22 **实景体验轮第九波（本轮，主测《民法思维-王泽鉴2022》（王泽鉴方法论/论述体，前八轮未测书型）装机，主题=借鉴开源做增强之三：调研第四轮 19 候选 Top3 转正 + 装机实录两件）阅读页五件**：①**章扉页（章首过渡区）**——ParaHeadings 新 `splitChapterTitle`（编号眉「第一章/附录一/Chapter N」与章名拆分，**编号眉与章名之间必须分隔符，无分隔符「第三编债」拆点不可知回退整体大字**）+ ReadCards 新 `ChapterHero`（小字眉 letterSpacing 3sp 次级色 + 26sp 大字章名 + 44×3dp 主色装饰线，字体/颜色走 LocalReadFontFamily/LocalReadingTheme 成套）；LazyColumn 恒渲染第 0 个 head item（`chapter-hero` key，章未到显「阅读」占位防 extraHeadItems 竞态），借鉴 readest issue #1889（AGPL 只学思路）。②**切章落章头**——`ReadScreen.freshOpen` 新参数 + Routes.read 加 `fresh` 导航参数（onOpenChapter 的 paraId=-1 口径=箭头/章尾卡/抽屉跳章→fresh=true **落章头不恢复该章旧位置**，并把 lastReadParaIdx 重置 0；位置恢复只留给点书直达/复习续读卡 fresh=false 路径）——装机实录从目录章 > 切第一章落在上次旧位置不是章头的语义混乱。③**rows↔item 下标平移防漏**——章扉使 head items 恒 1 起：`extraHeadItems = 1 + gist卡(展开时)`，所有 rows.indexOfFirst 滚动点（highlight/scrollParaId/位置恢复/书签/批注/TTS 跟随/引用胶囊跳段共 7 处）统一 + `extraHeadItemsLatest`（rememberUpdatedState 防 LaunchedEffect 捕获旧值）；PageTurn 的 extraHeadItems 同步含章扉。④**TTS 暂停/恢复 + 悬浮控制条**（借鉴 anx-reader v1.14.0 MIT）——TtsPlayer 新 `TtsState.Paused(下一句, total)` + `pause()/resume()`：resume 按 `splitSentenceStarts`（分句原文偏移版，与 splitSentences 逐句对齐、空白句剔除同步；**口径不齐返回空表→回退整篇重播**宁重播不错位）从暂停句偏移重切子文本续播，onSentence 回调 +base 保持全文句号口径（句→段映射/进度不跳变）；ReadScreen 底部悬浮条（暂停[自绘双竖条]/停止[自绘方块]/句 x/y，Pause/Stop 图标不在 material-icons-core、extended 要 +9MB 不引）+ 点当前朗读段暂停/恢复 + ChapterToolsRow 加 ttsPaused（chip 变「继续朗读」）。⑤**插图自适应暗化**——`figureToneFilter(bitmap)`：wave-5 定值 ×0.76 压不住高亮彩色图（《民法思维》青底比较表装机实录仍炸眼），改采样图 P95 亮度（网格抽点 luma 排序 95 分位，白底线图均值被黑字拉低而 P95≈0.97 更贴体感），目标亮部 0.55 定系数（白图≈0.57、青底表格≈0.65、暗图 p95≤0.58 不动、下限 0.40），FigureRow+全屏预览双接入。测试：TtsPlayerTest +4（暂停记下一句/恢复全文口径+子文本断言/Idle 暂停不动+stop 清现场/分句偏移对齐）、AiRateLimiterTest 4、ParaHeadingsSplitChapterTitleTest 8、Wave9UiSmokeTest 2（FlipCard 翻面/ChapterHero 渲染）；装机复测见 docs/当前进度.md。
- 2026-11-22 **实景体验轮第八波（本轮，主测《中国民法典释义与案例评注：合同编（上）》（杨立新）装机，主题=释义/评注体条文书的结构增强 + 弹层加固）阅读页五件**：①**法条号段首判级渲染**——ParaHeadings 新 `ARTICLE` 正则 + `articleNoRange(text)`（段首「第X条(之X)」返回原文字符区间，容前导空白；**用 `matchAt(text, off)` 而非 `find(text, off)`——`^` 锚在 find+offset 下仍按输入 index 0 判定，前导空白段整体落空，实测踩坑**）；不设长度/标点拦截（条文段必有句读，走 BODY_PUNCT 会全军覆没），段首判据天然排除正文「根据第X条」引用；ParaRow 正文段 `emphasisPrefix` 传 SelectableText 渲染主色加粗 + 上留白 14dp——释义/评注体条文书「第四百六十三条本编调整……」条号黏段首与正文同款、条文骨架隐形的实录痛点，纯渲染零迁移存量书直接生效。②**【区块标记】inline 高亮**——ParaHeadings 新 `BLOCK_MARK` 正则 + `findBlockMarks(text)`（段内全部「【…】」2~14 字子串区间）；SelectableText 新 `blockMarks` 参数，正文段统一扫（黏在段尾「……进行调整。【案例评注】」/段中「……视为书面形式。【条文释义】」都命中）——释义/评注体的结构骨架此前糊在正文里无区分度。③**跳转回位 chip**——ReadScreen 新 `ReadJumpBack` 进程级单例（与书架 cachedShelfBooks 同款跨实例先例）：抽屉跳章/书签跨章/批注跨章三处 `recordJumpBack()`（记当前可视首段 paraId + 章名），目标章底部（进度线上方）浮「回到刚才的位置 · 原章名」chip（chromeVisible 同步隐藏），点击 `onOpenChapter(原章id, 原段id)` 精确回位后清单例；**装机实录 bug：`takeIf` 返回 receiver 自身，点击时先 `clear()` 后取字段全变 -1 落进无效章「阅读」空页——先取值再 clear**；可视首段不在视口（paraId=-1）时保守不显示 chip。④**Aa/抽屉弹层显式关闭按钮**——装机实录 ModalBottomSheet 点 scrim/下拉关闭手势在模拟器实测全部无效（抽屉对照实验同病，BACK 是唯一途径，疑与 API 35+edge-to-edge 相关，真机待验），FontSizeSheet 首行右侧 + ReadTocSheetContent「目录」标题行右侧加 ×（Content 加带缺省空实现的 `onDismiss` 参数，测试直渲染零改动）。⑤SelectableText 新 `emphasisPrefix`/`blockMarks` 两可选参数（annotated 构造合并三来源 span：条号强调/标记高亮/选区底色，remember key 含 primary 防主题切换脏缓存）。测试：ParaHeadingsTest +3 例（条号命中含前导空白与「之一」修正案条/引用与标题与空串不误伤/标记区间含黏连双标记与超长不吞）；装机复测见 docs/当前进度.md。

- 2026-11-21 **实景体验轮第七波（上一轮，主测《民法概要-王泽鉴第2版》装机，第六波存档候选转正）阅读页三件 + 测试四例**：①**阅读字体霞鹜文楷**——`res/font/lxgw_wenkai_lite_regular.ttf`（v1.530 Lite，OFL-1.1，许可文本随包 `assets/OFL-LXGWWenKai-Lite.txt`；调研 `docs/调研/开源同类App调研与借鉴.md` 第十节），`read_font_family` settings 键（default/lxgw）watch；ReadCards 新 `LocalReadFontFamily` CompositionLocal（ReadScreen 根部与主题包同处 provide），`bodyTextStyle` 加 fontFamily 参数——正文段+节标题段（ParaRow 两处调用）下发；Aa 弹层「阅读字体」FilterChip 行（系统默认/霞鹜文楷，chip 文字用该字体渲染所见即所得），示例预览文字同步跟随。②**阅读页亮度**——`read_brightness` settings 键（-1=跟随系统 / 0.15~1.0），ReadScreen `DisposableEffect(readBrightness, window)` 写 `window.attributes.screenBrightness`（**只覆盖阅读页窗口，离页 onDispose 恢复 -1**）；Aa 弹层「亮度」滑条拖动即生效（内存态），关弹层统一落库，「跟随系统」按钮恢复 -1；滑条范围 READ_BRIGHTNESS_MIN 0.15~1.0（防全黑摸不到回来）。③**待弄懂清单（存疑）**——记一笔弹层 MemoDraftDialog 加「存疑」开关（勾上后标题变「记存疑」、感想输入框隐藏、允许空内容保存，kind='doubt'，数据层见 M1 v13）；ReadTocSheet 双 Tab→三 Tab（书签/批注/存疑，批注计数只算 note），存疑 Tab=引用列表（章名+quote，点击跳段可删）——划词浮条不加按钮（第七按钮会挤爆 393dp 屏宽），改走「记一笔→勾存疑」路径；**抽屉内容拆 `ReadTocSheetContent`（memoTab 参数化，sheet 壳薄化）**——Compose 测试直渲染 Content 即可锁存疑 Tab（弹层独立 window 的语义树测试点不到 Tab，装机实录）。测试：新 ReadTocSheetDoubtTabTest 4 例（三 Tab 计数分流/存疑列表 quote 渲染且不含 note/批注 Tab 兼容/存疑空态引导；**@Before 先碰 database 稳定 Robolectric 连接**——StudyApp.onCreate 的 VisionScheduler 异步协程会跨用例泄漏连接指针）。装机复测见 docs/当前进度.md。

- 2026-11-21 **实景体验轮第六波（上一轮，主测《中国民法典评注·条文选注(第3册)》装机，主题=借鉴开源做增强）阅读页四件**：①**阅读背景主题包五套**——新 `ReadingTheme.kt`（纸白/羊皮纸/护眼绿/墨玉/纯黑，每主题 bg/text/secondary/cardBg 四色成套；"follow"=跟随书房现状零迁移），`read_theme` settings 键 watch 即时切换；ReadScreen 根 Box 染主题底色 + `CompositionLocalProvider(LocalContentColor=主题文字色)` 包正文区（Text 无显式 color 自动取它）、TopAppBar 三色槽位单独染（title/navigation/action），ParaRow 次级角色段/三张卡（NextChapterCard/GistCard/NoteCard）走主题色兜底，`figureToneFilter` 暗色判据改读「阅读页实际底色」（墨玉/纯黑+浅色全局也降亮度）；Aa 弹层加色卡行（跟随=浅暖纸+深暖墨 4 象限示意）。②**音量键翻页**——StudyApp 加 `volumeKeyTurnHook`（App 级 @Volatile），MainActivity.dispatchKeyEvent 拦音量加/减（ACTION_DOWN + repeatCount==0）转 `turnPage(-1/+1)` 并消费防系统音量条，ReadScreen 在 turnPage 定义后注册（DisposableEffect(volumeKey, chapterId)，离页引用比对注销）；`read_volume_key` 键默认关，Aa 弹层开关。③**前置/后置章徽标**——新 `ChapterKinds.kt` 纯函数（FRONT 词族=开篇/序言/目录/凡例/绪论…、BACK=附录/参考文献/索引/后记…、starts-with 判定；「债编总论绪论」这类以词收尾的真章不误伤）；三处章行接入：章目录页 ChapterRow（序号位换「前置/附录」小徽标+标题弱化 onSurfaceVariant）、ReadTocSheet 抽屉章行（同款）、TocConfirmScreen 确认目录页（标题旁徽标+弱化，删除态不受影响）——《条文选注》14 万字「目录」章夹正文零提示的实录痛点。④**简目页码尾巴不判级**——ParaHeadings 加 `PAGE_TAIL` 正则（点串/省略号 + 数字或中文数字区间收尾 → 0）：《条文选注》书前简目行「一、规范目的与内容沿革......1-5」此前整页误判成加粗假标题；真节标题无点串尾巴判级不受影响。测试：ParaHeadingsTest +2 例（页码尾巴 6 断言+防误伤 4 断言）、ChapterKindsTest 新 4 例、M4aUiSmokeTest 不受影响（默认 follow 主题零视觉变化）。装机复测见 docs/当前进度.md。

- 2026-11-21 **实景体验轮第五波（本轮，主测《侵权行为-王泽鉴第3版》装机，主题=借鉴开源做增强）阅读页四件**：①**B 形态翻页落地**（第 5 期 spike 拍板转正）——turnPage 从 `animateScrollBy(±0.88 视口)` 改为「PageTurn.target 估算累计 ≥0.88 视口选落点行 + animateScrollToItem 锚行首」：页首恒为完整段开头（旧落点常在段中截断），LazyColumn 只合成落点页内容（spike 实测 p50 帧 33ms→16ms）；估算模型随字号/行距设置联动（estFontPx/estLineHpx/estGapPx），gist 卡展开时 rows 下标 ↔ item 下标按 extraHeadItems 平移；落点逻辑抽 `PageTurn.kt` 纯函数 + PageTurnTest 9 例回归锁定（ReadScreen.kt）。②**暗色主题插图降亮度**——figureToneFilter()：暗色下 RGB 三通道 ×0.76（白底→194 灰底不再炸眼；彩色插图整体变暗不失真，不做黑白反转防彩色变补色），FigureRow 行内与 FigurePreviewDialog 全屏预览双接入；亮色主题返回 null 不动（FigureGallery.kt；《侵权行为》装机实录暗色下白底大图炸眼）。③**划词浮条底板浮起感**——SelectionFloatBar Surface 底板 surface→surfaceContainerHighest + 0.5dp outlineVariant 描边：暗色主题下原底板与页面背景同色系、阴影不可见，浮条文字直接叠在正文上「文字叠文字」（ReadTools.kt；装机复测底板清晰分层）。④**底部阅读进度细线**——2dp LinearProgressIndicator（primary 55% 进度段+14% 轨道段，沉浸模式随顶栏隐藏）：长章读到哪里没有感知；**实现坑**：progress lambda 在 draw 阶段才执行，frac 在 AnimatedVisibility content 里按普通 val 计算会冻结在首帧值（装机实录进度恒 0），改 derivedStateOf（依赖压到跨 item 才变）+ progress lambda 内读 derived state 实时取值（ReadScreen.kt）。验证：PageTurnTest 9 例+TreeTextTest 6 例+ReadScreenRowsTest+M4aUiSmokeTest 快速层绿；全量结果见本轮 commit message；装机复测 B 形态正反双向落点锚段首、进度线随滚动增长、暗色白图/青图均柔化（青色印刷页为原书双色印刷非滤镜产物）、浮条底板分层清晰（截图 bookocr-kit/.e2e/user_exp5/）。**存档未做**：插图区域占点击翻页热区（点图=全屏预览，图占位大时翻页失灵感，交互重构单独期）；章目录页前置章（0 开篇/1 序言）与真章序号无视觉区分。

- 2026-11-21 **实景体验轮第四波阅读顶栏一件**：顶栏进度小字「已读 x/y 章 · 书名」→「粗读 x/y 章 · 书名」——与书架继续读横幅（M0 同日条）同口径修正：计数是粗读完成章数（readState=DONE），写「已读」名不副实（ReadScreen.kt）。

- 2026-11-21 **实景体验轮第三波（本轮，主测《债法原理-王泽鉴2022》装机）阅读页两件**：①**划词浮条水平安全边距**——SelectionFloatBar 定位 `coerceIn(0, 屏宽)` → `coerceIn(16dp, 屏宽-16dp)`：装机实录选中屏幕左端文字时浮条「问含义」按钮顶死屏幕边（x=0），窄屏/全面屏手势区观感差（ReadTools.kt）。装机复测：浮条左缘离屏 16dp（截图 user_exp3/）。②**款级判级容 OCR 混淆字**——L2_KUAN「第」扩展为 `[第笫苐]` 等价类：《债法原理》装机实录「**笫**一款债之意义」（OCR 高频混淆字）此前漏判款级样式；并列句防护同步生效（「笫三款、第四款规定的适用」回正文）。ParaHeadingsTest +3 断言（l2_kuanOcrVariants）。笫款判据单测锁定；渲染链路（ParaRow→level）上轮已装机验证，本轮笫一款实机渲染图未截到（UNMEATED 如实申报）。

- 2026-11-21 **实景体验轮第二波（《不当得利-王泽鉴2023》装机实测）阅读页三件**：①**翻页模式默认改开**——SettingsRepository.readPageModeFlow/readPageMode 判据 `=="true"`→`!="false"`（无键=开、显式关过才关）；装机实录：pm clear 全新装态点右侧 1/3 全是切沉浸，老板 11-15 点名的翻页要进 Aa 弹层手动开才生效，新用户根本发现不了。②**顶栏副行进度前置**——「书名 · 已读 x/y 章」→「已读 x/y 章 · 书名」：长书名吃掉省略号时进度保住（「不当得利-王泽鉴2023 · 已读 0/…」实录）。③**款级标题判级**——ParaHeadings 加 L2_KUAN「第X款」归二级（王泽鉴书「第一款问题的提出」此前与正文同款渲染）；防误杀：款后不接顿号（「第三款、第四款规定的适用」并列句回正文），逗号形态由既有 BODY_PUNCT 拦。测试 +3 例（l2_kuanTitle 3 例 + l2_kuanGuards 3 例）。装机复测五件全过（截图 bookocr-kit/.e2e/user_exp2/）。
- 2026-11-21 **实景体验轮（老板指令「当真人用户用《民法总论_Kit图包》实景找优化点，自己提自己改」）两件落地**：①**粗读零成果不再卡「在读」**——RoughReadPlanner 标 READING 后若中断/取消且零成果（done==0 且 gist==null），回滚 NOT_READ；有部分成果保留 READING（真实反映读到一半，重跑空转保护续跑不烧钱）。根因：429 限流首块即挂时章永远卡「在读 0/0」+粗读按钮全禁用（装机实录 bookId=15 idx8）。②**一键分析残章跳过**——ParagraphDao.charsByBook 一次性汇总每章字数，BookAnalysisScope.plan 加 charCounts 可选参数（<50 字残章进跳过清单不烧 API；0 段章 RoughReadPlanner 原有 PlannerException 兜底不变）。装机复测：删书重导《民法总论》全链路（书名自动+章目录净化）通过。
- 2026-11-21 **阅读体验轮（老板五连点名「粗读后显示已跳过难看/排版差/没上下章按钮/没 AI 一键分析/节标题没样式」全清）**：①**SKIP 段正常渲染**——「已跳过」标签 + alpha(0.55) 半透明全删（AI 标注数据层不动，讲解枚举/总结口径零变化）；②**排版**——正文首行缩进两字（TextIndent）、段间 24dp→16dp、「★ 讲/合并讲」胶囊删、why 收成一行「◆ 」主色小字；③**章内节标题**——ParaHeadings.level 纯函数判级（一级=第X节/篇/回/讲/部分→字号+2 加粗主色+上留白 18dp；二级=一、；三级=（一）/1./1.1→加粗），误杀兜底：超 40 字/含句号逗号正文标点/纯孤编号不判标题，只动视觉零迁移；④**章尾「下一章」卡片** NextChapterCard（与顶栏左右箭头双入口）；⑤**AI 一键分析全书**——BookAnalysisRunner+BookAnalysisScope（详见功能清单行），入口在章目录页顶部卡片。测试：ParaHeadingsTest 8 例 + BookAnalysisScopeTest 8 例 + BookAnalysisRunnerTest 4 例（Robolectric 双假 chat；坑：讲解 2 路并发下 FakeText 计数必须 AtomicInteger，NotePlannerTest 早有先例注释）；M4aUiSmokeTest 两断言改版（read_skipRendersNormallyAndNoTags 断言「已跳过/合并讲」不存在）。

- 2026-11-16 **P2-⑦ 低成本分页体验 spike 收官（第 5 期）——拍板：值得小改立项「视口估算+锚段首」（B 形态），「LazyColumn 预加载」放弃（C 形态无收益），真分页维持否决**。demo 在 `spike/pager-demo/`（独立 Gradle 项目，不进主构建树，applicationId `com.studyfriend.spike.pagerdemo` 与产品并存）：同一 400 段法律风长文（18sp/1.7 行距/12dp 段距与产品一致），三模式对比——**A 现款复刻**（`animateScrollBy(±0.88 视口, tween 340ms)`，现行翻页模式）/ **B 视口估算分页**（段高估算累计 ≥0.88 视口→`animateScrollToItem` 锚段首）/ **C 估算+预热**（落点前 `scrollToItem(target-2)` 合成一帧再滚）。**模拟器实测**（emulator-5554 软件渲染，自动连翻 20 页×2 遍，方差 <2%，Choreographer 逐帧统计）：
  | 模式 | 墙钟 | 帧数 | p50 | jank>32（占比） | jank>50 |
  | --- | --- | --- | --- | --- | --- |
  | A 现款 | 6714ms | 220 | 33ms | 120（55%） | 9 |
  | B 估算分页 | 6684ms | 252 | **16ms（满帧）** | 103（41%） | 4 |
  | C 估算+预热 | 2919ms | 92 | 33ms | 56（61%） | 2 |
  - **读数**：B 的中位帧率满帧、jank>50 减半、落点页首恒为完整段落（现款任意像素落点的半截段痛点消除）——**值得小改立项**：ReadScreen 翻页函数改「段高估算+animateScrollToItem」（Compose 原生 spring 动画），一处改动零新表，不碰划词/图混排/听书；**C 预热无收益还添乱**（jank 占比最高，scrollToItem 落点同步合成本已够快），拍板里「LazyColumn 预加载」一项放弃；**真分页维持否决**——B 的页首完整段已消解假翻页最大痛点，若老板上手 B 仍不满意再议「换阅读器内核」大决策。
  - **局限声明**：模拟器软件渲染+自动连翻高压口径，jank 绝对值是环境下限（真机只会更好）；A=tween340/B·C=spring 默认（动画规格变量未对齐，但 spring 正是产品用 animateScrollToItem 立项后的真实形态）；样本各 2 遍。**老板手感拍板**：装 demo（`spike/pager-demo/app/build/outputs/apk/debug/app-debug.apk`）切 A/B 对比。
  - demo 踩坑（防重蹈）：①`LazyListState.animateScrollToItem(index, scrollOffset)` 第二参是 Int 不是 AnimationSpec，tween 误传编译不过（子代理实测时最小编译修复，B/C 走 spring 默认动画=产品立项真实形态）；②模拟器顶部 128px 被 StatusBar+ScreenDecorOverlay 覆盖吞触摸，自动化点击 chip 要用 y=135 窄条；③`adb shell input tap` 在该模拟器部分场景不注入事件，自动化一律 MCP `android_ui_tap`。数据明细 `spike/pager-demo/results/auto20.md`。

- 2026-11-15 **UI 打磨轮：章目录页 + 阅读页顶栏**：①**章目录页行尾大按钮瘦身**——每章行尾实心「粗读」大按钮（10 行 10 个又吵又挤）改 MiniPill 轻量胶囊（labelMedium 小字+主色 12% 淡染，停止=中性灰染），逻辑四态不变（粗读/继续/重读/进度+停止）；行间 HorizontalDivider 全删改留白；**全书总览入口卡片化**——OutlinedButton 改 surfaceContainer 卡片行（书名级标题「全书总览」+ 副行「已总结 N 章 · 思维导图与要点都在这里」+ 尾部箭头），M6OverviewUiSmokeTest 断言同步适配新副文案。②**阅读页顶栏**——章标题 maxLines 1→2（修「第一章 总 …」半截截断），字号降 titleMedium；上一章/下一章 KeyboardArrowUp/Down 改 AutoMirrored KeyboardArrowLeft/Right（左右=前后章更直觉）。模拟器浅/深两主题实测。**已知数据问题待查**：《民法物权_Kit图包》章序号乱（idx2=第六章排在 idx4=第一章前），属导入/切章数据层，与本次 UI 无关。
- 2026-11-15 **体验优化轮：翻页模式 + 直达进度**：①**翻页模式**（上表新增行）——老板点名「没有翻页的形式么」；选型说明：真分页（一段文本按行测量切页+HorizontalPager）与现有划词把手/事件泵/图混排/听书跟随全部冲突，工程风险失控，故采用「点按/滑动翻屏」方案：保留 LazyColumn 与全部既有交互，点两侧+左右滑=按视口 88% 平滑翻屏，翻页体感成立且零交互损失；FontSizeSheet 加开关，`read_page_mode` settings 键 watch 即时生效。②**点书直达**——书架点书不再固定进章目录页，有阅读记忆直接进阅读页恢复到段（老板报「不会自动跳转到上次阅读的进度」的根因：位置记忆功能一直在，但入口要两跳、继续读横幅不显眼）；AppNav 判定改传 BookEntity。模拟器实测六项过：开关渲染/点右翻下页/点左翻上页/左滑翻页/点中切沉浸/翻页位置退出重进精确恢复（详见 M0 总览同日条）。

- 2026-10-31 **优化轮批A4+D1**：①**阅读统计碎片结转**——原「每次 ON_PAUSE 四舍五入、不足 1 分钟丢弃」改零头结转：`readingFlushMath(pendingMs, elapsedMs)` 纯函数返回 (入账分钟, 新零头)，合计=上次零头+本次，整分钟入账、余数存 `StudyApp.readingPendingMs`（@Volatile 应用级）留到下次，ON_PAUSE 哨兵防双计保留（ReadStatsCarryTest 4 例）；②**粗读 200 字瓶颈**——`RoughReadPlanner.sampleForClassify`：段 ≤200 字全发，超长取「前 150 + … + 尾 50」（首尾最能判定文体），块预算与调用量不变、单块请求体约 +25%（RoughReadSampleTest 2 例）。

- 2026-10-26 **数据安全与体验增量轮**：①**阅读时长统计**（ReadScreen）：markReading 后加计时 DisposableEffect——页面可见期间计时，ON_PAUSE/离开页 flush 按「分钟」入账 reading_stats（四舍五入，不足 1 分钟丢弃，ON_PAUSE 置哨兵 -1 防双计，写库走 appScope 不随退页取消）；②**粗读排队**：RoughRunState 加 Queued 态（AiTaskRunner 骨架排队化，见 M3），ReadTools chip 显示「粗读排队中/讲解排队中」+ 状态行「排队等待中（搭子正忙别的 AI 任务）」可停止；③**429 退避递增**：RoughReadPlanner 两处 plannerBackoff 传 attempt，429 按重试次数 30→60→120s 封顶（backoffDelayMs 纯函数，PlannerBackoffTest 2 例）。


- 2026-10-25 **学习闭环轮：段落批注 + 换个讲法**：①划词浮条五按钮→六按钮（+「记一笔」）：SelectionFloatBar 宽 292→356dp，选中态快照进 memoDraft（弹 Dialog 时浮条先关）；②MemoDraftDialog（ReadMemos.kt：预览选中原文+输入笔记，空白不保存）与 ParaMemosDialog（段内批注列表：引用+内容+时间+逐条删除）；③ParaRow 有批注的段右上角 16dp 铅笔标记（Icons.Filled.Edit，Icons/IconButton/Alignment import 补齐；次级角色段不显示）；④ReadTocSheet 下半区改「书签/批注」双 FilterChip Tab（批注 Tab=全书笔记列表：章名+「quote」+内容预览+删除+点击跳段；paraId 直接定位无需像书签按 idx 反查，scrollToItem 包 scope.launch——挂起函数坑）；⑤NoteCard 加「没看懂？换个讲法」按钮 → ReNoteSheet 流式弹层（抄 QuickQaSheet 核心：打开即问/100ms 节流/无 Key 引导/不走 AiGate；**不落库不覆盖原讲解**，explain-note-v2 缓存语义不动；prompt `renote.txt`，走讲解模型 temp 0.6/4000 tokens；输入=单元成员原文 4000 字+旧 friendly 1500+旧 analogy 500）。数据层见 M1（para_memos v8）。

- 2026-10-25 **TTS 双模式轮**（老板点名「同一台手机听的思维系统语音 OK、学伴报未识别到语音模型」→ 根因修复+扩双引擎，详见语音朗读模块总览）：①根因修复——Manifest 补 `<queries>` TTS_SERVICE（targetSdk 30+ 包可见性，缺它 TextToSpeech 绑不上引擎）+ setLanguage 放宽（国产引擎返回 MISSING_DATA 不再一票否决）+ 初始化 6 秒超时；②本地离线引擎 SherpaTtsEngine（sherpa-onnx kokoro 205MB，经验学自听的思维：官方完整 aar + pickFirst 解同名 ort 冲突——剔除共享微软 1.22.0 方案实测失败（versioned symbol），JNI 回调必须 Java）；③TtsModelManager 模型下载（hf-mirror 直连 + .part 断点续传 + 200 自愈 + **小文件 8 路并发**（串行实测 13s/个要 40 分钟），M7 同款思路）；④TtsPlayer 双模式分发 + 自动回落 + notice；⑤设置页「朗读引擎」选择与模型下载管理。模拟器实测：系统模式分级文案正确（AOSP 无引擎报「本机没有可用的系统朗读引擎」）、模型下载全量完成（205.3MB 就绪判定过）、**离线朗读完整跑通**（模型加载→逐句合成→AudioTrack 出声→进度推进→自动滚动跟随）。
- 2026-10-25 **划词扩选轮**（老板点名「长按只能高亮一个字、选框一句一段实现不了」）：①`SelectionBounds.phraseAt` 汉字词组取词（连续汉字一段成词，22 例单测，wordAt/expandToSentence 不动）；②长按默认扩整句（所见即所选），查词场景拖首把手收缩；③两端 24dp 拖拽把手 + 五按钮浮条（问含义/扩句/扩段/复制/✕，扩句/扩段替代旧"问整段"）；④拖拽手势收口在 SelectableText 外层 Box 手写事件泵。**三个模拟器实测抓到的坑**：A. Popup 点外消失默认会把拖把手的 down 判成 outside → onDismiss 清选区（拖动 48ms 内 selection 变 null，snapshotFlow 监听定位到 CLEAR onDismiss）→ `PopupProperties(dismissOnClickOutside=false)` 显式关；B. 把手子 Box 节点收不到 Main pass 后续事件（down 只到首个 pointerInput）→ 拖动泵挂外层 Box；C. Main pass 父后于子，纯点按 up 未消费被 Text 的 detectTapGestures 判成 tap 误切沉浸 → 泵改 Initial pass（父先于子消费）。卸载临时调试（snapshotFlow 监听/OUTER/INNER 日志/userScrollEnabled=false）后全链路复测：长按整句高亮+双把手+浮条、拖尾把手实时缩短、拖首把手收缩开头、扩句扩回、问含义弹 QuickQaSheet 带引用块、滚动清选区、✕ 关闭、点把手不切沉浸、拖动中浮条隐藏+把手变色——9 项全过。
- 2026-10-25 **模拟器实测收口**：12 项全过（JingBianAVD 真数据迁移）——搜索「243」5 命中+点结果 paraId 锚跳段、位置记忆闭环（滚停存 idx→BACK 不变→重进精确恢复，sqlite 实证 236）、沉浸单击修复后双向切换过、字号 20→29sp 实时预览、深色主题即时生效、目录抽屉+加书签（章名+40 字预览）+继续读横幅+最近在读排序。听书发声模拟器验不了（缺中文语音包，错误兜底行正确显示），留真机。
- 2026-10-25 **功能补齐轮**（老板点名「字体调整/全文搜索等缺失功能」→ 盘点后选 A+B+C+D 四组全做）：①阅读位置记忆（进章 markReading + 滚停写 lastReadParaIdx + 重进恢复，优先级 搜索paraId>highlight>lastReadParaIdx）；②全书搜索 SearchScreen（防抖 300ms、escapeLikePattern 转义、命中片段染色、点结果 paraId 锚跳转，入口章目录页顶栏）；③字号 14-30 无级+行距 1.4-2.2 双 Slider（关弹层统一存库，旧四档值天然兼容）；④阅读页顶栏进度小字（getProgressFlow 首个消费方）+ 书架进度条/继续读横幅（见 M0/书架部分归 M0 总览）；⑤正文听书（BODY 段拼接喂 TtsPlayer、sentenceToParaIndex 句→段映射跟随高亮+滚出屏自动滚、换章即停、语速设置）；⑥目录+书签抽屉 ReadTocSheet（章列表跳章+加书签/删书签/跳段——同章本地滚、跨章带 paraId 导航）；⑦沉浸模式（单击正文切顶栏/工具行 AnimatedVisibility、BackHandler）；⑧屏幕常亮（DisposableEffect FLAG_KEEP_SCREEN_ON）；⑨随手问历史落库 qa_history（每书 50 条 trim+二级历史弹层，AI 调用零变化）。**踩坑**：①Kotlin inline lambda 内只有 fun 声明泄露到外层作用域（val 不行）——ReadTocSheet 挂载挪进 Column 内与书签操作函数同作用域；②StudyApp.onCreate 无条件调 WorkManager 崩 21 个 Robolectric UI 冒烟（WorkManager is not initialized）——注册必须 runCatching；③ESCAPE '\' 在 Kotlin 三引号字符串里写单反斜杠即可（`\\` 是两字符会报错）；④SelectableText 的 detectTapGestures 挂上即消费 tap（哪怕只写 onLongPress），沉浸单击在正文上永远到不了外层 LazyColumn——模拟器实测抓到，修法=ParaRow/SelectableText 加 onTap 参数透传，外层 pointerInput 仅兜底段间空隙。

- 2026-10-24 **P8 顺带修复：上/下章按钮跳空节行**——ReadScreen 上/下章按钮取 siblings 用的 `chapterDao().byBook` 不带 level 过滤，目录校准书的表里混有 level=2 节行（段落恒空），「下一章」会跳到空节行（显示「本章还没有内容」）。修法：查询结果 `.filter { it.level == 1 }`（不动 DAO，byBook 其他消费方零影响）。同日 M2 落地 P8 前置分块（封面/作者介绍/初版序/第二版序各自成章、role=FRONT 走本模块 isSecondaryRole 次级小字展示），详见 M2 总览 2026-10-24 条。

- 2026-10-11 **ReadScreen.kt（原 1555 行）拆五文件**：ReadScreen.kt 450 行（主屏+TextSelection/QaTarget/buildQaTarget）、ReadTools.kt 368（工具 chips 行/状态行/字号弹层/划词浮条）、ReadCards.kt 247（段落行/要点卡/讲解卡）、QuickQaSheet.kt 216（流式问答弹层）、FigureGallery.kt 272（插图混排全家）。纯搬运，跨文件符号升 internal、文件内 private 不动；单测依赖面（buildReadRows/calcInSampleSize）不变，ReadScreenRowsTest 绿；模拟器实测阅读页渲染/插图解码/全屏预览正常。教训：import 按简单名裁剪会误删 `by remember` 依赖的 getValue/setValue 操作符导入（正文无字面名），引发 146 个连锁编译错误，已按字母序补回。

- 2026-10-11 **优化批次：随手问流式节流**——QuickQaSheet 流式回答改 StringBuilder+100ms 节流刷新（原逐 delta 全文重拼 O(n²)+整卡重组+逐 delta 强制滚动，长回答越生成越卡）；发问前 KeyStore 解密/提示词加载挪 Dispatchers.IO（原主线程卡 10-100ms 量级）。

- 2026-10-03 P5 章节树 UI：章目录页树形挂接（buildChapterTree/flattenTree+越界防御）、校准徽标、节行=目录锚（点击跳父章+findHighlightIndex 滚动定位）、FRONT/BACK 次级展示（ReadStyles.isSecondaryRole 展示与加工解耦）；新增 ChapterTree.kt/ReadStyles.kt，ChapterTreeTest 12 例+P5TreeUiSmokeTest 4 例+ReadStylesTest 3 例；E2E J1-J9 全过（详见 docs/plans/P5-章节树UI计划案.md）
- 2026-10-04 P4-D 阅读页示意图混排（commit 795592e）：sealed ReadRow 段图混排（ordAfterPara 锚+ord=-1 三态+clamp）、FigureRow（aspectRatio 占位/limitedParallelism(2) IO 解码/按字节 LRU clamp[15,50MB]/失败双态「图片已丢失可重试·图片已损坏 Log.w」/seqNo 角标）、vision DONE 页命中 Log.w（donePageNosByBook）、全屏预览 Dialog 挂顶层独立解码用完即回收、TocConfirmScreen 图片提取明细展开区（figureNoteDetail）；ReadScreenRowsTest 9 例，全模块 572 绿。**已知取舍**：LRU 驱弃不 recycle（API≥26 像素在 Java 堆，recycle 与 Compose 引用竞态，isRecycled 读取守卫兜底）；失败态无断图图标（material-icons-extended 未引入，纯文案）；J3 走查随 J2 E2E 模拟器实测
- 2026-10-04 六跑渲染回归（largeHeap 修复后 630 页真书 mfzz）：FigureRow 混排代码零改动，图 2（p482）真机渲染实证——真图+「图 2（p482）」seqNo 角标+锚位与 buildReadRows 一致（截图 .e2e/j8_s22.png），figures 表 4 行+4 文件+J3 历史走查共同构成四图回归证据链；渲染链路不受五跑 OOM 影响（OOM 根因在 Java heap 上限=导入链 PDFBox，见 M2 r12-P0-4，FigureRow 解码在阅读页 IO 线程独立发生）
- 2026-10-11 P7 阅读页美化+长按随手问：①删段间 HorizontalDivider 改留白（12dp）；②正文字号四档 16/18/20/22（默认 18）Aa 按钮+FontSizeSheet+settings 表 KV（`read_font_size`，新键无需 DB migration）；③顶部四层工具堆叠收纳为 ChapterToolsRow chips 行+状态行按需展开+要点卡默认收起；④长按取词 SelectionBounds（15 例单测）+SelectionFloatBar 浮条（问含义扩句/问整段/复制）；⑤QuickQaSheet 流式问答：走讲解模型、QuickQa 消息组装（4 例单测）、quick_qa.txt prompt、不走 AiGate、无 Key 引导、错误重试、问答不落盘（第一版）。M4a/M4b 冒烟测试改 hasVerticalScrollAction 自定义 matcher+新 chip 文案断言。全模块 750 绿；E2E 八项过（观感/弹层/即时生效/重启记忆/长按浮条/问答 429 错误链路/重试/滚动取消）。**已知取舍**：流式 200 分支因老板 Key 限流未实测（UNMEASURED，共用 AiClient.chat 已被既有功能覆盖）；划词第一版无拖拽手柄（易碎，三粒度按钮补足）；问答不存历史
