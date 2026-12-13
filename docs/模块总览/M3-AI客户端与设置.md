# M3 AI客户端与设置 · 模块总览

> 状态：✅ 完成（M3 原始 91 分质检通过；2026-11-15 档案体系多模型轮收口）
> 验证：全项目单测全绿，assembleDebug 通过

## 模块职责

一句话：管 AI 的「连接」（OpenAI 兼容端点、Key 加密、SSE 流式、错误文案）和「配置面」（模型页 + 设置页）；2026-11-15 起配置面升级为**档案体系**——多个服务商档案 + 四个任务角色各自指派。

## 功能清单（2026-11-15 档案体系后）

| 功能 | 所在页面 | 说明 |
| --- | --- | --- |
| 模型页（三张书房卡） | ModelsScreen（设置页入口二级页，Routes.MODELS） | ①模型档案（列表+新建+编辑弹层）②按任务指派（四行任务各挂档案胶囊+视觉开关）③本地识别（OCR） |
| 模型档案（LlmProfile） | 模型页 | 一个档案 = 一家服务商：名称 + API 地址 + Key（每档独立加密）+ 默认模型名 + 温度 + 输入单价 / 输出单价（元/百万 token；AI 页「Token 与成本账本」据此估算花费）+ 每分钟请求上限（可选，服务商限制请求数时才填）。档案列表永不为空（无配置自动建「主力」默认档）。编辑弹层含查找模型、测试连接（流式 ping）、删除（至少留一档；删除自动回收指派） |
| 按任务指派（LlmAssign） | 模型页 | 四角色各自指派档案，**即点即存**：主力（总结/总览/导图/粗读章级合并）、讲解（段落讲解/粗读批注/随手问/换个讲法/判卷——未指派跟随主力）、视觉转写（扫描页整页转写——未指派跟随主力）、备用视觉接力（主视觉限流时自动接力——未指派不启用，不回退主力 Key） |
| 「查找模型」 | 模型页编辑弹层 | `AiClient.listModels`：GET `{base}/models`（Bearer）拉服务商模型列表 → 搜索弹窗点选回填。宽松解析 `data[].id`（兜底 `model`/`name` 字段、裸数组、只认字符串值），排序去重；解析不动返回空列表、401/404 等抛人话 AiException。**拉取失败仍可手填**。地址/Key 用编辑器当前值（未保存的新 Key 优先） |
| Key 加密存储与启动自愈（第 4 期升级） | StudyApp / 设置 / 模型页 | AndroidKeyStore AES-256（失败回退 `SoftwareKeyFileStore`）+ `SecretCrypto` 协议（12B IV + 128 位 GCM tag，`Base64(iv||ct)`），每档案独立密文 `llm_key_<id>_enc`。`SecretCryptoException` 新增 `permanent` 标记：区分 `AEADBadTagException`/损坏 Base64/密钥文件缺失等**永久失效**（`permanent = true`，解密路径不再顺手新建密钥文件，立即清理旧密文）与 KeyStore 偶发异常（`permanent = false`，保留密文防误删）。App 启动通过 `SettingsRepository.auditUnreadableSecrets()` 审计全部 `*_enc` 键并在 `StudyApp.secretResetNotice` 置提示，设置页与模型页顶部展示醒目 `SecretResetNoticeBanner` 引导重新填写 API Key 或同步密码。 |
| 流式 ZIP 备份与选项（第 4 期） | 设置页 / SettingsViewModel | `BackupSection` 默认导出 ZIP v2（SAF `CreateDocument("application/zip")`，文件名为 `studyfriend-backup-yyyyMMdd-HHmm.zip`），同时在恢复选择器中按文件头魔数兼容旧版 JSON v1。界面提供「包含 PDF 插图文件」与「包含复习评分日志」两档开关，导出与恢复全部迁至 `Dispatchers.IO` 后台执行，恢复确认弹窗展示格式版本、插图张数与复习日志条数。 |
| 旧配置迁移 | — | 首次 loadLlm 一次性迁移：主力→「主力」档；讲解模型名≠主力模型→「讲解」档；视觉组→「视觉转写」档（保持旧默认 LongCat 行为）；备用视觉三键齐→「备用视觉」档。Key 密文原值平移（同一 SecretStore 格式）。旧键不删（降级安全），幂等（llm_profiles 键存在即跳过） |
| URL 规范化 | — | trim → 去尾 / → 非 `/chat/completions` 结尾自动拼上；`normalizeModelsUrl` 同理拼 `/models` |
| SSE 流式 | — | OpenAI 兼容 `/chat/completions`，`stream:true`，onDelta 逐块回调。**2026-11-28 起传输层换 OkHttp 4.12 单例（依赖朗读模块已引入）共享连接池**：旧 HttpURLConnection 每次 `disconnect()` 连接零复用，一键分析逐章连环调用每章重付 DNS+TCP+TLS（首字平白多零点几秒）；OkHttp 池默认 5 空闲连接/5 分钟 keep-alive，同端点连续调用复用握手。readTimeout 按请求不同 → per-call `newBuilder` 覆盖（共享连接池不分池）；取消哨兵从 `disconnect()` 换 `call.cancel()`（同样立即打断阻塞读）；错误头读取 `errorStream` 手工 300 字节 → `peekBody(300)`。对外签名/错误文案/日志埋点全部不变 |
| 取消 | — | 哨兵子协程 `awaitCancellation()` + finally disconnect；取消型 IOException 还原 CancellationException |
| 错误分层 | — | 401→Key 无效、402→余额不足/额度耗尽、403→（body 含余额/额度关键词则按额度耗尽，否则 Key 无权限）、404→路径不存在、429→**按 body 分两义**：含 `insufficient_quota`/`余额`/`欠费`/`额度` 等强信号 = 额度耗尽（不可重试），否则 = 限流（可退避重试）。错误 body 限读 300 字节。分类结果落在 `AiException.kind`（`AiFailKind`）与 `AiException.retryable` |
| JSON 剥壳与修复重试 | — | stripFence + 配平扫描；chatJson 失败重试 1 次（空正文翻倍 maxTokens + 换提示）。**P0-② 降档梯子**（借鉴 bilingual_book_maker，MIT）：`ChatRequest.jsonMode=true` 时请求体带 `response_format={"type":"json_object"}`（OpenAI 兼容 JSON mode）；网关 400/422 拒收或解析/校验不过 → 自动降纯 prompt 档（被拒档位本轮不重打），已有输出作 assistant 上下文带入；`validate` 钩子对解析结果做结构校验、失败带纠正语重试一次。`jsonMode=false` 调用方行为与旧版逐字节一致（签名 validate 在 onDelta 前，尾随 lambda 语义不变）。当前唯一消费方：QuizJudge 判卷 |
| AI 运行日志（2026-11-28 立项，**2026-12-12 升为一级页**） | **一级 tab「AI」**（`Routes.AILOG`，`AiLogScreen`；宽屏进左侧 `NavigationRail`、窄屏进底部栏第 3 位，与书架/复习/设置同级） | 老板诉求「以前完全不知道 AI 有没有运转、速度如何」，第二轮「设置页太冗杂，日志该独立一页，思考别抢正文」——`AiLogBus` 内存态日志中枢，埋点收口在 `AiClient.chat`：begin（建记录）→ streaming（首字延迟/实时字数/字/秒）→ finish（完成/失败）或 cancel；`ChatRequest.source` 来源标签（粗读/段落讲解/随手问/章末总结/全书总览/AI 判卷/换个讲法/连通测试/视觉四类）由 12 处构造点传入；chatJson 降档重试落多条=真实反映打了几次请求。日志页每卡显状态徽章+统计行+流式正文（`TEXT_TAIL_MAX` 2026-12-13 由 3000 放宽至 24,000 字以完整装下多章合批输出；折叠态按 `BODY_COLLAPSED_SLICE = 800` 字切片防重排卡顿，发生超限截断时折叠提示「点开看已保留内容（末尾 24000 字）」、展开顶部明示省略字数且实际输出完整未丢失），活跃时 250ms 跳动刷新；条数上限 50：**只裁已结束的最旧记录，在途请求的卡片不裁**（2026-12-13：在途比上限还多时列表暂时超限，各自结束再裁回；在途的那张要腾位置时改裁一条早就结束的）；页头「清空」只清已结束的、在途留着，「清零成本账本」先弹确认（`concurrencyNote`：调小并发后在途数仍高于上限时，卡上明示「在途 N 路照常跑完、前 N−上限 路不补位」）；完成时顺手写一行 DiagLog（`AiCall` 标签，导出诊断日志带每次调用耗时字数）。纯内存不落库。**2026-12-12 卡片美化轮**：三态——排队 / 思考中 / 出正文；思考过程进独立**思考小栏**（`ThinkingPanel`，surfaceContainerHighest 底 + 思考中呼吸圆点，实时跟流），**正文一出字即自动收起成一行「已思考 X 秒 · 点开看」**（`thinkOverride`：用户手动点过后以手动为准，不会被状态推进再次弹开）；正文升为 `bodyMedium`、六行截断（`BODY_PREVIEW_LINES`）、点卡片展开全文、流式末尾挂呼吸光标；进行中卡片 `primaryContainer` 底 + 左缘 3dp 竖色条，失败/系统提示条 `errorContainer` 底 + 红条，列表里一眼能挑出在跑的那几条。思考小栏刻意**不复用** M4b 的 `ThinkingFoldBlock`（那个挂聊天口吻、被讲解卡回归测试盯着），交互一致但实现独立 |
| 思考强度（2026-11-28） | 模型页编辑弹层（温度行下） | 档案级五档 FilterChip（`FlowRow` 横排）：默认 / 关闭（`none`）/ 低 / 中 / 高（`LlmProfile.reasoningEffort`，默认空=不发参数，旧档案 JSON 缺字段自动回默认；「关闭」档在界面上的说明是「只想快点出结果、省费用时选这个」——2026-12-13 界面补齐这一档，之前数据层认得、界面上点不到）。非空时请求体带 `reasoning_effort`（OpenAI 兼容口径，中转站透传最广；不支持的端点一般忽略未知参数，报错把档案调回「默认」即可）。仅文本链路消费：粗读/粗读归并/段落讲解/章末总结/全书总览/随手问/换个讲法/AI 判卷/连通测试 9 处构造点经 `ResolvedLlm` 透传；视觉转写不传（纯提取任务+部分视觉模型拒收） |
| 云同步（WebDAV，第 2 期） | 设置页（`SettingsScreen` 云同步卡 + 配置弹窗） | **运作流程**：用户填写服务器地址（内置「坚果云」快捷填充 `https://dav.jianguoyun.com/dav/`）、账号、应用密码与远端目录 `StudyFriend` → `SettingsRepository.saveWebDavConfig` 将密码交 `SecretStore` 加密后存 `webdav_password_enc`（`_enc` 后缀随 `BackupManager.SETTING_ENC_SUFFIX` 自动排除导出/恢复）；点击「测试连接」走 `SettingsViewModel.testWebDavConnection` 调用 `OkHttpWebDavClient.testConnection()`；点击「立即同步」先检查并按需保存改动再跑 `WebDavSyncEngine.sync()`，实时推送进度并写回 `webdav_last_sync_at`/`webdav_last_sync_summary`，失败同步记入 `DiagLog`。 |
| AI 最大并发（2026-12-11） | **AI 日志页「请求节奏」卡**（2026-12-12 由设置页迁入；步进 1..10，默认 3） | 老板诉求「能并发的地方按最大并发来，只能串行的一个个来」。存 `ai_max_concurrency`（`SettingsRepository.aiMaxConcurrency`，坏值回退 3）。`data/ai/AiConcurrency.kt` = **可调容量的许可池**（`MutableStateFlow<Pool(limit, active)>` + `compareAndSet` 抢位；等待条件是「有空位」而不是「状态变了」——后者会被「抢到又立刻归还」的竞争者绕回原值，漏唤醒），全社会把**同一个实例**传给粗读/讲解/总结三个 Planner，章级并行 × 章内单元级并行合计在途请求恒 ≤ 设置值。**改动对正在跑的任务即时生效（2026-12-13）**：AI 页步进 → `AiLogViewModel.changeAiConcurrency` 先调 `AiConcurrency.resizeAll(n)` 广播给全部在用的池（弱引用表 `LIVE_POOLS`，顺带清死引用），再落库；落库失败就回读库里的值再广播一次纠正。**调大**：排队中的请求立刻放行，各阶段的弹性工人池 `runWorkers(taskCount, remaining)` 监听上限变化补开工人；**调小**：不掐在途请求——调小那一刻多出来的那几路跑完后不补位，其余照旧（5 路调到 4 路：第 1 路结束不补，第 2 路结束才补，之后保持 4 路）。三项合批大小仍然只影响之后新启动的任务。可并发：章与章、讲解单元、粗读块；只能串行：章内粗读→讲解→总结、收尾全书总览。许可只包住单次请求（重试退避在许可外）。1 = 全串联（旧行为）。**全局 RPM 限流（旧 `AiRateLimiter` 每分钟 15 次）已于 2026-12-11 按老板要求整体删除**（文件与测试一并删除）：现在只有「同时在途」这一道自设闸，请求节奏交给服务商——撞 429 由各 Planner 的块级/单元级退避重试兜底（不计失败）。 |
| **三阶段合批与请求节奏（2026-12-12 升级）** | **AI 日志页「请求节奏」卡**（最大并发 1..10；粗读批 `ai_rough_batch` 1..6 默认 4；讲解批 `note_batch_size` 1..10 默认 5；总结批 `ai_summary_batch` 1..6 默认 4） | 全书/单章按设置批大小跨章或跨单元合批，减少按次计费 API 调用次数；**任意批设为 `1` 立即退回旧版逐章/逐单元路径**。`SettingsRepository` 写入 settings KV 表（无 Room 迁移）；输出上限与字数预算收口在 `AiBudgets`（`roughBatchTokens` / `noteBatchTokens` / `summaryBatchTokens`，单批输入上限分别为粗读 45K 字 / 讲解 80K 字 / 总结 120K 字），既有产物版本 `NOTE_VERSION` / `SUMMARY_VERSION` / `OverviewCodec.VERSION` 一概不升，绝不作废存量缓存。 |
| **优雅暂停与抽干续跑（2026-12-12 新增）** | `data/ai/AiPauseController.kt` + **AI 日志页「AI 运行开关」卡**（三态：运行中可点暂停 / 抽干等待在途流式 / 已暂停点恢复） | 老板诉求「点暂停后把正在流式传输的写完落库就不再发新请求」。点击暂停后 `AiPauseController.requestPause()` 置 `paused=true`：① `AiConcurrency` 禁止任何新请求入池并即时抛出 `AiPausedException`（不计错误、**绝不触发 `AiChannelBreaker` 渠道熔断**）；② `AiClient` 重试/降档前查 `shouldAbortRetry`，退避等待 `plannerBackoff` 立即唤醒退出；③ **已在 `withSlot` 内流式接收的请求正常收尾落库**，`inFlightCount` 归零后状态切为「已暂停」；④ 暂停收尾自动登记 `ResumableAiTask`，点「恢复运行」原处续跑（已有成果走缓存跳过）。 |
| 断流检测（2026-12-11） | AiClient.chat | SSE 收到 EOF 不再一律当成功：**一个 data 行都没收到就结束**（服务端 200 后立刻断，网关抖动/中间设备掐连接）→ 抛可重试的 `AiException`（旧实现会当成功返回空串，上层只能靠解析失败间接兜）；有内容但没发 `[DONE]` 的中转照旧按正常结束（进程内只记一次 DiagLog 警告防刷屏）。卡住不动仍由 `readTimeout`（默认 90s，视觉 180s）断开并重试。 |
| 渠道熔断（2026-12-11） | `data/ai/AiChannelBreaker.kt`（挂在 `AiConcurrency` 上） | 老板诉求「限流/额度耗尽不会自动停反而一直重试；十并发一定要留着（快），但要能及时停，我好切渠道」。旧状：10 并发 × 每单元 3 次重试 = 同一面墙撞 30 次，各 lane 互不知情，谁都停不下来。现在：①**额度耗尽/欠费一次即熔断**（重试必回同一个 429）；②**限流需连续 5 次 429 且期间无任何成功**才熔断——部分请求照样成功时（服务商只是压并发）不误停。熔断范围 = 同一个 `AiConcurrency` 池（全书分析章级×单元级共用），任一 lane 判死即整批停发新请求；**退避等待可被熔断提前唤醒**（不傻等 30/60/120 秒），归并步骤熔断时直接进降级保留旧 gist。熔断是**运行级**：老板切渠道后重跑即新的一次运行，已生成内容走缓存零重烧。日志页插一条「已自动停止」提示条（红色卡片，写明原因+「请切换渠道后重试」），不再只剩一片「失败」 |
| **中转站 AI 深度升级（第 3 期）** | AiClient / Models / AiLog | ① `AiClient` 兼容解析流式与非流式 `delta.reasoning_content` / `delta.reasoning`，推给 `ChatRequest.onThink` 折叠思考区并计入 `AiLogBus`；② 模型档案「思考强度」新增 `"none"`（「关闭」）档，`LlmProfile` 请求撞 HTTP 400 自动剥离 `reasoning_effort` / `stream_options` 后降级重发并保留原有 `jsonMode` 回落路径；③ 修复 `chatJsonFallback` 末尾误挂 `assistant` 消息导致部分端点 400 拒收，统一改在末尾追加 `user` 纠偏提示；④ `include_usage` 捕获 `promptTokens`/`completionTokens`/`totalTokens`，按 `LlmProfile` 单价计算人民币费用写入 `ai_usage_logs`，`AiLogScreen` 新增「Token 与费用账本」页签统计今日与累计花销；⑤ 新增 `ProfileRateLimiter.kt` 实现按 `LlmProfile` 独立可配 RPM 平滑限流（默认 0=不限）。 |

## 入口文件

- `android/app/src/main/java/com/studyfriend/app/data/ai/`（`AiClient.kt`、`AiChannelBreaker.kt`、`AiPauseController.kt`、`AiBudgets.kt`、`ProfileRateLimiter.kt`、`AiLogBus.kt`、`AiConcurrency.kt`、`PromptLoader.kt`、`SecretCrypto.kt`、`SecretStore.kt`）
- `android/app/src/main/java/com/studyfriend/app/data/LlmProfiles.kt`、`android/app/src/main/java/com/studyfriend/app/data/SettingsRepository.kt`
- `android/app/src/main/java/com/studyfriend/app/ui/screens/ModelsScreen.kt`、`ModelsViewModel.kt`、`AiLogScreen.kt`、`AiLogViewModel.kt`、`SettingsScreen.kt`、`SettingsViewModel.kt`
- `android/app/src/test/java/com/studyfriend/app/data/ai/AiClientTest.kt`、`AiChannelBreakerTest.kt`、`AiConcurrencyTest.kt`、`AiPauseControllerTest.kt`、`ProfileRateLimiterTest.kt`、`AiLogBusTest.kt`、`SecretCryptoTest.kt`、`android/app/src/test/java/com/studyfriend/app/data/SettingsRepoTest.kt`、`android/app/src/test/java/com/studyfriend/app/ui/AiLogScreenTest.kt`

## 关键文件

```
data/LlmProfiles.kt            （新）LlmProfile/LlmAssign/LlmRole/ResolvedLlm/LlmSettings 数据类
data/SettingsRepository.kt     loadLlm/saveProfile/deleteProfile/saveAssign/resolveLlm/seedMainProfile（测试）
                               + aiMaxConcurrency / aiRoughBatch / aiNoteBatch / aiSummaryBatch
                               + migrateLegacyLlmIfNeeded（迁移）+ loadWebDavConfig/saveWebDavConfig/decryptWebDavPasswordOrNull（第 2 期）
data/ai/AiClient.kt            SSE 客户端 + listModels/normalizeModelsUrl + 断流检测 + shouldAbortRetry 暂停急停钩子
data/ai/AiPauseController.kt   （新，2026-12-12）全局优雅暂停：paused/inFlightCount/resumableTask 状态机 + AiPausedException
data/ai/AiBudgets.kt           （2026-12-12 扩展）粗读/讲解/总结三阶段合批上限与 token 预算函数
data/ai/AiLogBus.kt            （新）AI 运行日志中枢：begin/streaming/delta/finish/cancel + snapshots StateFlow
data/ai/AiConcurrency.kt       全局 AI 并发闸：可调容量许可池（1..10，resize/resizeAll 即时生效）+ 弹性工人池 runWorkers + 全局在途计数 activeTotal
                               （AiRateLimiter.kt 已于 2026-12-11 删除：全局 RPM 限流按老板要求移除，
                                 请求节奏交给服务商 429 + 各 Planner 退避重试）
data/ai/SecretCrypto.kt        AES/GCM 协议（纯 JVM object，含 SecretCryptoException.permanent 永久失效标记）
data/ai/SecretStore.kt         接口 + KeyStoreSecretStore + SoftwareKeyFileStore + ResilientSecretStore + FakeSecretStore（解密不新建密钥）
ui/screens/ModelsViewModel.kt  （重写）档案列表/编辑弹层状态机（ProfileEditor）/指派/查找/测试连接/OCR
ui/screens/ModelsScreen.kt     （重写）三张书房卡 + 跨机密钥失效重填横幅（SecretResetNoticeBanner）+ 编辑弹层
ui/components/SectionCard.kt   （新）书房分区卡共用组件（设置页/模型页）
ui/screens/SettingsViewModel.kt refreshSummary + WebDAV 配置/同步 + 流式 ZIP v2 备份选项状态机（Dispatchers.IO 调度）
                               （2026-12-12 交出 aiConcurrency / noteBatch 两个旋钮，由 AiLogViewModel 持有）
ui/screens/SettingsScreen.kt    设置页主列表 + SecretResetNoticeBanner + WebDAV 卡片 + ZIP 备份/恢复开关卡片
                               （2026-12-12 拆掉「AI 运行日志入口卡」「AI 最大并发卡」「讲解批大小卡」）
ui/screens/AiLogViewModel.kt   AI 页专属轻量 VM：持有最大并发 + 粗读批/讲解批/总结批四个步进状态与 pauseController 控制接口
ui/screens/AiLogScreen.kt      一级 tab「AI」：页头 + 优雅暂停三态卡（运行中/在途抽干/已暂停一键恢复）+ 四项请求节奏步进卡 + 账本卡 + 日志卡片流
data/study/NotePlanner.kt      resolveLlm(NOTE)（讲解档案；落库记实际模型供缓存判定）
data/study/RoughReadPlanner.kt 逐块批注 resolveLlm(NOTE)；章级归并 resolveLlm(MAIN)
data/study/SummaryPlanner.kt   resolveLlm(MAIN)（落库 ChapterAssetEntity.model）
data/study/OverviewPlanner.kt  resolveLlm(MAIN)
data/study/QuizJudge.kt        resolveLlm(NOTE)（判卷跟讲解）
ui/screens/QuickQaSheet.kt     resolveLlm(NOTE)（随手问）
ui/screens/ReNoteSheet.kt      resolveLlm(NOTE)（换个讲法）
test/.../SettingsRepoTest.kt   档案 CRUD/回退/迁移 9 用例（重写 AI 部分）
test/.../MiniHttpServer.kt     迷你 HTTP（listModels 用例）
test/.../AiClientTest.kt       14 用例（listModels 解析/裸数组容错/脏 body/401）
```

## 设计决策

10. **（已由 15 取代）按用途拆模型只拆一个角色** → 15 扩为四角色档案指派。
11. **查找模型用 GET /models 宽松解析**：OpenAI 兼容端点理论上都实现该接口，但中转站形状不一（裸数组、model/name 字段、数字 id）。策略：字符串值才收、排序去重、解析失败给空列表（VM 层转「服务商没返回模型列表，直接手填」）；HTTP 错误走 friendlyHttp 人话。**手填永远保留**。
12. **（已由 15 取代）讲解只配模型名跟主力端点** → 15 升级为完整档案。
13. **Key 无跨档回退**：resolveLlm 对指派档案只用自己的 Key，没 Key 即该角色不可用（UI 显示「还没填 Key」）——不做「回退主力 Key」：异家 Key 打异家 URL 无意义，且配置错误该直接暴露。
14. **旧配置迁移平移不重加密**：迁移把旧 `api_key_enc` 密文**原值**拷到新档案键（同一 SecretStore 加解密格式，无需重加密）；旧键不删（降级/回滚安全）；迁移读在事务内做存在性检查防并发双跑。
15. **档案体系（2026-11-15）**：档案 = 服务商连接单元（名称/地址/Key/模型/温度，存 settings KV JSON），四角色指派即点即存。盘点全项目 AI 任务挂到角色：总结/总览/导图/粗读归并 → MAIN；讲解/粗读批注/随手问/换个讲法/判卷 → NOTE；扫描页转写/目录探针/前置探针 → VISION；备用轮转 → VISION2。**档案列表永不为空**（首次自动建默认档），MAIN 指派失效回退第一档、NOTE/VISION 失效或未指派跟随主力、VISION2 未指派不启用。
16. **模型页信息架构**：三张卡——档案（是什么）/指派（怎么用）/本地识别（OCR 独立）。档案行首字圆徽 + 角色徽标（secondaryContainer 4dp 小矩形）+ 缺 Key 红字提示；指派行=任务名+说明+描边胶囊（当前档案名）；编辑弹层 12dp 圆角输入框（DESIGN.md 输入规范），测试连接与查找模型内聚在弹层里。

## 测试矩阵（档案体系部分）

- SettingsRepo 重写 AI 部分 9 用例：全新安装自动建默认档+幂等 / saveProfile 往返+明文不落库+不传 Key 不清旧 / resolveLlm 四角色回退+没 Key 不跨档回退 / deleteProfile 回收指派与 Key / 解密失败保留+结构性损坏删除 / clearProfileKey / 完整旧配置迁移 4 档案 / 讲解=主力模型不立档 / 仅主力的迁移仍有默认视觉档
- Planner/Runner 测试播种改 `seedMainProfile`（8 处），NotePlannerTest 换讲解模型用例改「另立档案+指派」

## 已知坑与约束

- MiniHttpServer 仅支持单请求短连接；listModels 用例沿用该设施（AGP --release 无 jdk.httpserver）。
- 「查找模型」对未保存的地址也生效（fetchModels 直接用编辑器值），但 Key 必须已保存或在输入框里。
- 视觉开关与视觉/备用指派变更都会触发 VisionScheduler.reenqueueAllPending（OPT-F）；讲解/主力指派变更不影响队列（讲解按需同步调用）。
- 设置页入口摘要（refreshSummary）只在进入设置页时刷新；模型页改完 popBack 回来 LaunchedEffect 会重跑。
- 档案 temperature 只对「直接用 cfg.temperature 的调用」生效（旧模型页测试连接）；各 Planner 的温度均为硬编码（讲解 0.5、总结 0.4、粗读 0.2、判卷 0.2），档案温度不覆盖任务温度——行为与旧版一致。2026-12-13 起编辑弹层在温度行下直接写明「只在测试连接时生效」，不再让人调了以为没用。
- 「去填写 API Key」按钮（阅读页、章末总结页、全书总览页）2026-12-13 起直达**模型页** `Routes.MODELS`（Key 在那里填），不再先落到设置页让人再点一层。
- 设置页两处保存不再「失败即崩」（2026-12-13）：每日目标写库失败回读库里的旧值；WebDAV 配置保存失败时弹窗保持打开并红字显示「保存失败：原因」。
- 诊断日志导出：所选位置写不进去（`openOutputStream` 返回 null）时提示「导出失败：无法写入所选位置」，不再谎报成功（2026-12-13）。
- 熔断阈值不随并发数缩放（2026-12-13 复核后维持原样）：`AiChannelBreaker` 数的是「连续 5 次 429 且期间没有任何成功」，计数跨单元累加——并发 1 路时 1 个单元重试 3 次失败、下个单元再失败 2 次照样熔断，绝对次数与 10 并发相同。
- 新装用户视觉角色默认跟随主力档案：主力模型须带视觉，否则应在指派里给视觉单独指派带视觉的档案（编辑弹层副标题有提示）。

## 对后续模块的接口承诺

- 新增 AI 功能时按「用量×质量」决定挂哪个角色：逐段高频 → `resolveLlm(LlmRole.NOTE)`；低频高质量 → `resolveLlm(LlmRole.MAIN)`。返回 null = 未配置好（Key 缺失/无档案），调用方给「请到设置页填写」人话。
- 模型列表拉取复用 `AiClient.listModels(baseUrl, apiKey)`；档案编辑器内已内聚查找/测试，新角色只需加进 LlmRole 与指派卡。
- 加密键沿用 `_enc` 后缀约定，备份层（BackupManager SETTING_ENC_SUFFIX）自动排除，无需改备份代码。

## 最后更新

2026-12-13 · 细节打磨：AI 最大并发改动对在跑任务即时生效（可调许可池 + 弹性工人池 `runWorkers` + `resizeAll` 广播；调小不掐在途、多出的几路跑完不补位）；AI 日志在途卡片不被条数上限裁掉、清空只清已结束、清零账本加确认；模型页补单价与每分钟请求上限输入框、思考强度「关闭」档、温度说明说实话；「去填写 API Key」直达模型页；设置保存失败不崩。
