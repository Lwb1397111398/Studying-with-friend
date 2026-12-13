# M4b 讲解生成与讲解卡 · 模块总览

> 状态：✅ 完成（计划 v1 76 分不通过 → v2 93 分通过 → 实现 → **实现质检 93 分通过**（无 P0/P1，5 P2 趁热全修））
> 验证：**130/130 单测全绿**（M4b 首轮新增 28 例），assembleDebug + assembleRelease 双绿（debug 19.7MB / release 15.6MB）
> 2026-12-12 批次化追加：**全量 136 类 1262 例（1261 通过 / 1 跳过 / 0 失败）+ assembleDebug 绿**，本模块新增 28 例

## 功能清单

| 功能 | 说明 |
| --- | --- |
| AiGate 全局互斥 | Mutex.tryLock 原子占锁 + label/busy StateFlow；粗读与讲解共用一把锁，任何时刻只跑一个 AI 任务；end() 仅持有者 finally 调用（tryBegin 失败路径不触发 end） |
| join 模式自替换 | start 捕获旧 job → cancel → 新协程 `old?.join()` 后再 tryBegin——旧 job 的 finally gate.end() 必先于 join 返回，消除"cancel 异步、旧锁未释放、新任务假失败"竞态；stop() 只 cancel 不清 job 引用（供下次 join） |
| 讲解单元枚举 | `enumerateUnits`：EXPLAIN 段→单段单元；GROUP 按 groupId 值聚合（与 M4a countUnits 口径一致），锚=组内 idx==groupId 成员、缺失（孤儿组员）回退组内最小 idx；组员<2 退化单段、>3 截前 3；SKIP/NONE/groupId null 不成单元 |
| 批量讲解流水线 | NotePlanner：前置检查（无 Key→MissingKeyException）→ 枚举 → 孤儿 note 清理（在空单元早退之前）→ 空单元直接 Succeeded → 缓存判定 → 分批 chat 文本流（**批次级 N 路并发**，走弹性工人池 `aiGate.runWorkers(batches.size, remaining)`，N = AI 页「最大并发」——跑的中途调大会立刻补开工人，调小则多出的几路跑完不补位（2026-12-13）；1 = 全串联；单元级重试 3 次，`AiException.retryable=false` 的直断=鉴权/额度耗尽；退避可被渠道熔断提前唤醒）→ 标签解析 → 先删后插（同 paraIds 唯一化）→ 即时落库（天然断点，中断保留已完成） |
| **跨章批次化（2026-12-12 请求合并与跨章拼批升级）** | 一次请求打包 1~10 个讲解单元（AI 页「讲解批大小」，默认 5，1 = 逐单元旧行为）。单章入口 `run()` 用 `units[]`；全书分析入口 `NotePlanner.runBook()` 把未缓存单元跨越章界混合凑批（同批跨多章时打包为 `{"chapters":[...]}`，单批唯一一章自动退回 `units[]`；输入字数上限 `NOTE_BATCH_CHARS_MAX = 80_000`）。批调用在学科化 `explain_note` 之后追加 `explain_note_batch.txt`（已消除"批大就少写细节"的减量表述）；`NoteBatchParser` 与 `NoteTaggedParser` 按开放式切片与已知标签界兜底捞取 `<单元 id="N">`（兼容漏写 `</自测>` 或中间 `</单元>` 及严格 1-based 编号自适配）并按各单元所属章校验 `〔p编号〕` 白名单；**部分成功即落库**，缺单元退回单单元路径补跑；接入 `AiPauseController` 后暂停触发时跳过补跑并保住已落库卡片。 |
| 缓存判定 | paraIds 精确匹配 + promptVersion==NOTE_VERSION + friendly 非空三条件；版本过期/force 先删旧行再重生成，插入前再删一次防重 |
| prompt 输入 | 章 gist/terms（按批或按分组只发一次）+ 组内 why（"；"连接）+ 前后段各 200 字 + 段落文本（每段 10000、合计 40000 封顶，批输入总字数 `NOTE_BATCH_CHARS_MAX = 80_000`）；temperature 0.5 / maxTokens = `AiBudgets.noteBatchTokens(批大小, 详略档)`（`OVERHEAD_TOKENS = 3_000`，上限 32768） |
| 输出规整 | NoteParser：friendly 缺失按单元失败走重试；title 回退锚段前 16 字；analogy 80 / keyPoints 过滤截 5 条各 30 字 / memoryHook 40 / check_questions 过滤截 3（M5 自测卡输入） |
| 讲解工具条四态 | NoteBar（ActionBar 之下、要点卡之上）：进行中（进度 x/y+停止）/ 另一任务占用（禁用提示）/ 全部生成（N 处+重新生成）/ 部分·无（"让搭子讲解本章（共 N 处）"或"继续生成（已有 x/N）"）；中断原因以小字同现；单元空不渲染；状态按数据推导，进程重启可恢复"继续"入口 |
| force 二次确认 | "重新生成"先弹确认框（覆盖现有讲解），确认才 force=true |
| 讲解卡 | NoteCard 渲染在锚段 ParaRow 之下：标题+大白话+打个比方+要点列表+记忆钩子（primary 色）；生成中本章 Running 时全部未成卡单元统一"搭子正在讲这一段…"占位；只认 promptVersion 匹配且 friendly 非空的行；**P1-③ 引用溯源**：onJumpPara 非空时 friendly 里的〔p编号〕渲染成可点胶囊「段N」（foundation InlineTextContent），点击滚动到对应段。**长按复制暂未开放**（2026-12-13 调研后暂缓，结论见决策 21）：要点卡 `GistCard` 同。总结 / 记忆 / 串联 / 随手问那几处已可长按选中复制（走 M5 的 `MdText`） |
| 结构化错误 | 无 Key → Failed.keyIssue=true（UI 引导「去填写 API Key」，直达「AI 模型」页）；占用拒绝 → Failed("另一项 AI 任务进行中") |

## 入口文件

- `android/app/src/main/java/com/studyfriend/app/data/study/NotePlanner.kt`、`NoteModels.kt`、`NoteRunner.kt`、`ReNote.kt`
- `android/app/src/main/java/com/studyfriend/app/ui/components/AiStreamBlock.kt`
- `android/app/src/main/java/com/studyfriend/app/ui/screens/ReNoteSheet.kt`
- `android/app/src/main/assets/prompts/explain_note.txt`、`explain_note_humanities.txt`、`explain_note_stem.txt`、`explain_note_batch.txt`、`renote.txt`
- `android/app/src/test/java/com/studyfriend/app/data/study/NotePlannerTest.kt`、`NotePlannerBatchTest.kt`、`NoteBatchParserTest.kt`、`PromptAndPlannerCalibrationTest.kt`、`android/app/src/test/java/com/studyfriend/app/ui/AiStreamBlockTest.kt`

## 关键文件

```
data/ai/AiGate.kt               全局互斥 Gate（Mutex.tryLock + label/busy StateFlow）
data/ai/AiBudgets.kt            批大小常量（1..10 默认 5、OVERHEAD_TOKENS=3_000）+ noteBatchTokens(批大小, 详略档)
data/study/NoteModels.kt        ExplainUnit/enumerateUnits/textsForPrompt/NOTE_BATCH_CHARS_MAX(80_000)/batchUnits/NoteBatchParser
data/study/NotePlanner.kt       流水线 run()（单章）与 runBook()（跨章拼批 {"chapters":[...]} + 部分落库 + 暂停安全跳过补跑）
data/study/NoteRunner.kt        全局单例：唯一 Job、五态 StateFlow、start/stop、pauseController 续跑登记
data/study/RoughReadRunner.kt   join 模式改造 + gate 注入（与讲解共用 AiGate）
data/study/RoughReadPlanner.kt  AiClientChatJsonFn 注入点 + 共享顶层 jsonEsc
data/db/Daos.kt                 ParaNoteDao：byChapterFlow/byChapterOnce/deleteByParaIds/deleteById
data/SettingsRepository.kt      aiNoteBatch()/saveAiNoteBatch()（settings KV，无需 Room 迁移）
StudyApp.kt                     database/appScope/aiGate/settingsRepo + 双 Runner 注入
ui/components/AiStreamBlock.kt 共用流式 AI 对话状态机与 ThinkingFoldBlock/AiStreamingBubble/AiStreamErrorBlock（100ms 节流+思考完成自动折叠）
ui/screens/QuickQaSheet.kt     随手问内容（QuickQaContent，抽屉与平板右侧伴读分栏双态复用+侧栏内历史切屏）
ui/screens/ReNoteSheet.kt      换个讲法内容（ReNoteContent，抽屉与平板右侧伴读分栏双态复用）
ui/screens/SettingsScreen.kt   「讲解批大小」步进（1=逐段 … 8 段/批）
ui/screens/ReadScreen.kt        NoteBar 四态 + NoteCard + 锚段卡片挂载 + force 确认框（托管至 ReadViewModel）
assets/prompts/explain_note.txt 搭子人格 + user 字段说明 + 六个标签段规格（300~600 字主体/check_questions 0~3）
assets/prompts/explain_note_batch.txt  批包装说明：units[] 输入、<单元 id> 包裹、批约束（叠在学科化 explain_note 之后，无学科变体）
test/.../NoteModelsTest.kt      12 例（枚举 5 / 截断 1 / 解析 5 / codec 1）
test/.../NoteBatchParserTest.kt 16 例（解析 10 / 切批 5 / 空输入 1；纯 JVM 无 Robolectric）
test/.../NotePlannerTest.kt     10 例（Robolectric+真内存库+FakeChat；**全体锁 batch=1** 保住逐单元口径）
test/.../NotePlannerBatchTest.kt 9 例（一次请求多卡/合法 JSON/批1旧行为/部分补跑/截断兜底/截断补跑/缓存夹心/中断序号/整批失败/单元级白名单）
test/.../NoteRunnerGateTest.kt  3 例（Gate 互斥 2 + 自替换 1）
test/.../AiStreamBlockTest.kt   3 例（ThinkingFoldBlock 流式/完成点击展开收起 + ErrorBlock 回调）
test/.../M4bUiSmokeTest.kt      3 例（Compose 冒烟）
```

## 设计决策（与踩坑）

1. **自替换竞态（计划评审 P0）**：`old?.cancel()` 后旧 job 的 finally gate.end() 是异步的，新协程若立即 tryBegin 会假失败——join 模式让新协程先 `old?.join()`（join 返回时旧 job 已完全退出含 finally）再 tryBegin。stop() 保留 job 引用正是为了让下一次 start 能 join 到已停任务。
2. **枚举按 groupId 值聚合**（不是"组首段"）：PlanParser 保证 groupId=组首段 idx，但孤儿组员（锚段缺失/被截）仍需成组——锚缺失回退组内最小 idx；组员<2 退化单段单元，保证"共 N 处"计数与卡数一致。
3. **孤儿 note 清理在空单元早退之前**：force 粗读后全章变 SKIP 时 units 为空，若先早退旧 note 行永远残留；专测锁定（emptyUnitsSucceedsAndCleansOrphans）。
4. **CancellationException 全程重抛**（planner 单元循环 catch 首位、retry catch 首位、Runner 单独 catch）——中断是状态（Interrupted，保留已完成），取消不是失败；Runner 的 catch 里 `coroutineContext[Job] === job` 才回 Idle（防旧 job 取消异常抹掉新任务状态，沿 M4a 决策 5）。
5. **先删后插双保险**：过期/force 预删 + 插入前再删一次（同 paraIds 唯一化，重生成不累积行）；缓存快照在孤儿清理之后获取。
6. ** textsForPrompt 余量耗尽即止**（质检 P2-2 修复）：合计到 6000 后直接 break，后继成员整体不进 prompt——原实现 `take(0)` 仍 append 会产生 `{"id":n,"text":""}` 空串条目。
7. **jsonEsc 提取共享**（质检 P2-3）：粗读/讲解两份逐字重复的私有转义合并为 RoughReadPlanner.kt 顶层 internal fun（同包直接可见）。
8. **GateTest entered 信号**（实现期踩坑）：假 chat 靠"第 1 次调用"挂住旧 job，但 cancel 可抢在第 1 次调用落地前到达（旧 job 还在 planner 前置步骤），"挂住资格"错移给新 job → 新 job 挂死在永不完成的 hold 上、测试超时。修复：假实现在挂起前先 complete(entered)，测试确认第 1 次已被旧 job 消费后再触发自替换——生产代码无需改动。
9. **Robolectric 视口再踩**：M4b NoteBar 挤占纵向空间后，M4aUiSmokeTest 4 段 seed 的第 4 行（GROUP）落在懒列表合成区外，"合并讲"永远等不到——断言前 `performScrollToNode(hasText("合并讲"))`（该测试唯一改动）。M5 UI 测试注意预留滚动。
10. **委托属性不能 smart cast**：ReadScreen 里 `val noteStateV = noteState` 先取快照再做类型判断。
11. **NoteBar 位置微调留档**（质检 P2-1）：计划 §3.1 写"要点卡之下"，实现放要点卡之上——要点卡要粗读完成后才出现，讲解入口在其上方任何时刻可达；已在计划案 §3.1 补留档。
12. **Interrupted 原因小字展示**（质检 P2-4）：NoteBar 部分/无 note 分支下以 bodySmall 同现"已完成 x/y 条讲解，中断于第 N 条：原因"，对齐 M4a ActionBar 做法。
13. **StudyApp 共享 settingsRepo**（质检 P2-5）：SettingsRepository 无状态（读时解密），双 Runner 共享一份。
14. **构建备忘**：release 用 1280m 堆（M4a 踩坑 11 沿用）；测试与双 APK 一条命令跑齐 `:app:testDebugUnitTest :app:assembleDebug :app:assembleRelease`。
15. **批次化不升 NOTE_VERSION（2026-12-12 留档决策）**：批次化只改"怎么发"（一次发几个单元、批输出怎么包裹），产物规格（`ParaNoteEntity` 六字段、六个标签、字数区间）完全不变，两条路径产出的卡结构一致。升版本号会让老板机器上所有已生成讲解卡全部失效重生成，直接违反"防烧钱"红线。**质量若在实测中明显变差，回退手段是"讲解批大小调回 1"，不是升版本号清缓存。**
16. **批 prompt 用"叠加"而不是"复制"**：批次说明单独放 `explain_note_batch.txt`，运行时拼在学科化 `explain_note(_humanities/_stem).txt` 之后。理由是三个学科变体各复制一份批版会立刻漂移（改了单单元版忘了改批版）；叠加以单单元版为唯一真相源，学科语气零损失（`PromptLoader` 找不到 `explain_note_batch_humanities` 会平滑回退本文件）。
17. **批次化的天花板是输出不是输入**：输入侧已有十万字预算，卡住的是每单元 1000~1400 字正文。因此批大小上限 10 由 `noteBatchTokens` 与上下文预算协同确定（`OVERHEAD_TOKENS = 3_000`，封顶 `32768`），**批内输入字符另设 80000 硬上限**（`NOTE_BATCH_CHARS_MAX`）：既让跨章小单元充分凑够默认 5 单元甚至 10 单元，又严格守住单次输入远低于 20 万 token。
18. **部分成功即落库 + 缺单元单路径补跑**（不是重发整批）：批输出被截断时，重发整批等于把已写好的单元重烧一遍钱；补跑后最坏请求数（1 批 + 缺数）仍 ≤ 逐单元的总数，不比现状贵。补跑用单单元 prompt（批说明里的 `units[]` 对单单元调用是噪音）。
19. **补跑失败要报准序号**：`NoteUnitException(ordinal)` 专为"中断于第 N 条"服务——不做这个信号，中断点会退化成"批首单元序号"，UI 上的小字会把责任指到没出错的那条。
20. **默认批 3 会改既有测试的调用计数**：`NotePlannerTest`（10 处 `assertEquals(n, noteCalls)`）、`PromptAndPlannerCalibrationTest`、`ChapterAnalysisRunnerTest`、`BookAnalysisRunnerTest`、`LongTaskCoordinatorTest` 全是"N 单元 = N 次调用"口径，**必须显式 `saveAiNoteBatch(1)` 锁死**（不是放宽断言）；批路径的默认设置端到端由 `ChapterAnalysisRunnerTest.runChapter_defaultBatchSizePacksUnitsIntoOneRequest` 单独覆盖。
21. **讲解卡「长按复制」暂缓（2026-12-13 调研结论，代码已撤回、未上线）**：目标是讲解卡 / 要点卡能长按选中复制。实测（Robolectric 逐通道打点）得到三条事实：①这版界面库（foundation 1.7.5）的 `SelectionContainer` **不消费**按下与抬起事件——阅读页外层 `LazyColumn` 的 `detectTapGestures` 照样收得到，所以轻点切沉浸栏 / 翻页不会被它吃掉；②但外层那个轻点识别**没有长按分支**，「长按选完字松手」在它看来也是一次轻点——翻页模式下选完一松手就翻一页；③〔p编号〕胶囊放在 `SelectionContainer` 里照旧可点（胶囊自己的 `clickable` 先消费按下）。要做成，得让讲解卡自己接管整套手势（消费按下以挡住外层、自己识别轻点再转发给 `handleBodyTap`、长按不转发），而 Robolectric 里走不了真长按（选择框长按会拉起系统放大镜 `android.widget.Magnifier`，测试环境没有 Surface，`dismiss()` 抛空指针），这部分没法在上线前验证。阅读页是全 App 手势最密的一屏，**不在无法实测时冒险**——留到能在真机上验证时再做；做过一版的教训：不能拿「按下有没有被消费」区分点胶囊还是点正文，也不能用布尔标记在各节点间传手势状态（协程恢复先后无保证）。

## 测试矩阵（M4b 新增 28 例，全项目 130/130 绿）

- NoteModels（12）：枚举 5（EXPLAIN 单段 / GROUP 按 groupId 值聚合 / 孤儿组员锚回退最小 idx / 组员<2 退化与 >3 截 3 / SKIP·NONE·groupId null 不成单元）+ textsForPrompt 每段 2500·合计 6000 封顶 + 解析 5（合法全保留 / friendly 缺失抛 PlannerException / title 空回退锚段前 16 字 / keyPoints 过滤空白截 5 各 30 字 / questions 过滤截 3）+ ParaIdsCodec 确定性往返

> 上表为 M4b 首轮口径（textsForPrompt 现已放宽到每段 10000·合计 40000，见"功能清单·prompt 输入"）。

### 批次化（2026-12-12 新增 26 例）

- NoteBatchParser（16，纯 JVM）：整批解析 / 缺一个只回其余 / 一个都解析不出=空 map / 最后一个单元未闭合仍捞回 / 截断在 `<讲解>` 之前丢弃交补跑 / id 乱序按值映射 / 幻觉 id 丢弃 / 重复块先到生效 / 单元内 friendly 缺失跳过 / id 不带引号也认 / batchBy 按数量切 / 按字符先切 / 超限单元独占一批 / batchUnits 批 1 = 逐单元粒度 / 默认 60000 字符上限 / promptChars 与 textsForPrompt 同口径 / 空输入
- NotePlannerBatch（9，Robolectric+真库）：3 单元 1 次请求写 3 张卡 / 批 user JSON 合法且 gist·terms 只发一次 / 批 1 不带批说明（旧行为）/ 部分输出只补跑缺的那个 / 截断兜底零补跑 / 截断在讲解前则补跑 / 缓存夹心只发未命中 / 补跑失败中断点指向自己的序号 / 整批不可解析按 ATTEMPTS 重试后中断 / 每单元各自的〔pN〕白名单
- 集成（1，ChapterAnalysisRunnerTest）：默认批 3 下"一章到底"端到端跑通且讲解只发 1 次
- NotePlanner（10，Robolectric+FakeChat）：批量生成落库（字段映射+questionsJson 解码断言）/ 缓存命中全跳（noteCalls=0）/ 版本过期重生成 / 重生成不累积（两行旧版→run 后 1 行）/ 中断保留已完成+续跑补齐（首次 4 调用成功、续跑 1 调用）/ 401 直断（1 调用）/ 无 Key 抛 MissingKeyException / force 全重生成 / 空单元 Succeeded+孤儿清理（rogue 行删净）/ 有效 note 清理保留
- NoteRunnerGate（3，共享同一 AiGate 实例）：讲解进行中拒粗读（"另一项 AI 任务"）/ 粗读进行中拒讲解 / 自替换 join 后重获 gate 正常 Succeeded（entered 信号消竞态）
- M4bUiSmoke（3，StudyApp 文件库沙盒）：NoteCard 全区块渲染 / 无 note 时生成按钮 / 全部生成态+重新生成

## 质检记录

| 轮次 | 分数 | 处理 |
| --- | --- | --- |
| 计划 v1 | 76 不通过（1 P0 + 3 P1 + 7 P2） | 逐条修订（join 模式/finally 守卫/聚合口径/对齐总计划 §75/P2 全落实） |
| 计划 v2 | **93 通过**（残余 5 P2 趁热修入定稿） | 进入实现 |
| 实现质检 | **93 通过**（无 P0/P1，5 P2） | P2 趁热全修 |

- **实现质检 P2 五项（全部已修）**：①NoteBar 位置微调在计划案留档；②textsForPrompt 余量耗尽即止不出空串条目；③jsonEsc 提取共享顶层函数；④NoteBar 补 Interrupted 原因小字；⑤StudyApp 双 Runner 共享 settingsRepo
- **实现期两项偏差均获认可**：GateTest entered 信号（仅测试内改动，修真实测试竞态）；M4aUiSmokeTest 滚动适配（最小合理改动，断言语义未变）
- 收尾后回归：**130/130 全绿 + 双 APK 重建成功**（09:03 / 09:04 时间戳）

## 对后续模块的接口承诺

- **M5 章末总结包**：`decodeCheckQuestions`/`check_questions` 已就位（自测卡直接消费）；ParaNoteEntity（paraIds/title/friendly/analogy/keyPointsJson/memoryHook）是总结的讲解上下文输入；NoteCard"卡只挂锚段"的渲染约定 M5 引用时保持
- **AiGate 是全应用互斥纪律**：M5 章末总结包的 AI 任务必须同样经 aiGate.tryBegin/end + join 模式，StudyApp 注入共享 gate
- **版本化缓存约定**：NOTE_VERSION="explain-note-v1"，prompt 语义变更必须升版本号触发全量重生成
- **UI 测试教训**：Robolectric 小视口 + 新增工具条会挤占懒列表合成区，断言屏外内容先 performScrollToNode

## 最后更新

2026-12-13 · 讲解批次级并发改走弹性工人池 `aiGate.runWorkers`（AI 页把并发调大时，在跑的讲解立刻补开工人；调小不掐在途、多出的几路跑完不补位）；调研「讲解卡长按复制」后暂缓，实测结论见决策 21。；缺 Key 的引导统一为「去填写 API Key」，直达「AI 模型」页
