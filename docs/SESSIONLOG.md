# 执行日志

按时间正序记录每步动作与结论，供上下文压缩后恢复现场。凭据与验证码一律不记。

## 2026-11-24 · 技能市场 POST body（1.3.2）

- **10:20** 用户反馈：1.3.1 装上后「MCP 是正常的，技能市场还是打不开」，截图报错 `技能市场：method POST must have a request body.`
- **10:21** 读 `CloudHttp.kt:execute()`：`body?.toString()?.toRequestBody(JSON)`，body 为 null 时把 null 传给 `Request.Builder.method("POST", null)`。OkHttp 对 POST 强制要求 RequestBody，本地直接抛 `IllegalArgumentException`，错误文本与截图逐字一致 → 确认是客户端异常，不是服务端 400。
- **10:21** 读 `SkillApi.kt:market()`：1.3.1 改成 `POST /portal/enterprises/personal/skill-market/list`，参数在 query、body 不传。此前用 Python `requests` 抓包（自动带 `Content-Length: 0`）返回 200，掩盖了 OkHttp 的差异。
- **10:22** 对照实验：未登录下 `POST` 无 body / 空 body / `{}` 三种形态均 401，说明服务端先鉴权，不挑 body 形态；空 body 可用。
- **10:22** 决定：在 `CloudHttp` 统一给 POST/PUT/PATCH 的 null body 补空 JSON body，不改接口路径。
- **10:23** 改 `CloudHttp.kt`：新增 `bodyFor()`，POST/PUT/PATCH 的 null body 补空 JSON RequestBody；`execute()` 改用它。
- **10:24** 改 `SkillApi.kt` 注释，明确不传 body 由 HTTP 层补；未改接口路径。
- **10:25** 新增 `CloudHttpBodyTest.kt`（4 项），单测通过（109 项）。
- **10:26** 版本升 1.3.2 / versionCode 16，同步 README / AGENTS.md / FIXLOG.md。
- **10:29** `verify.sh` 全绿：109 单测 / lint 0 error / 正式签名；产物 `dist/CloudBuddy-1.3.2-release.apk`，sha256 `441cf86e390a20ffd116b2ac41816aa65be11ef4c9ff4835f81b9a69ba8280f7`。
- **10:30** 提交 `287dd11`，push main 首次 502、第二次成功；tag `v1.3.2` 已推送，等待 CI 自动发版。
## 2026-11-24 · 应用商店示意图

- **10:40** 用户确认 1.3.2 真机没问题，要求做 4 张应用商店示意图。
- **10:41** 读 `docs/ui-wireframe.png` 与 `Theme.kt`：底部三栏（会话/工作区/设置），深色主题 primary `#9EC0FF`、surface `#141A23`、background `#0D1117`。
- **10:42** 定 4 个卖点：①云端会话 ②智能对话（折叠+正文+产物）③沙箱工作区 ④技能与 MCP。
- **10:43** 用 HTML/CSS 画 1080x1920 宣传图（手机外框 + 文案），生成脚本在 artifact 目录 `store-shots/gen.py`。
- **10:44** Chromium headless 截图；发现视口比窗口少 88px、底部白边切掉副标题 → 窗口高度设 2008，裁回 1920。
- **10:45** 4 张 PNG 全部复核通过，输出 `promotion/01-sessions.png` ~ `04-skills.png`。

## 2026-11-24 · 三个真机问题（会话回放 / 客户端超时 / 输入栏串会话）

- **11:20** 用户报 3 个问题：①冷启动首个会话先加载再显示，但切到另一会话又变回放，要求全部加载完再显示；②云端任务还在跑（"正在 Get Task Output"转圈），客户端弹"请求超时，请稍重试"并标执行失败；③空闲会话的输入栏却显示另一个运行中会话的红色暂停按钮。附两张真机截图。
- **11:21** 开始定位：需在 ChatScreen / BuddyRepository / AcpConnection 三处分别找回放、超时、输入栏状态来源。
- **11:25** 根因确认：①看门狗 1.5s 静默提前 endReplay，闸门从 replaying 改成 !loadDone；②prompt 的等待实际由 OkHttp call timeout 控制（同步读 SSE），10.5 分钟掐断任务流，改用 2h 兜底 + PromptWaitTimeout 软超时；③ui.sending 全局，切会话未清 + 后台错误污染，加 applyIfActive(id) 锁定会话。
- **11:32** 改 AcpConnection.kt（watchReplay/publishCoalesced/rpc/postRpc/prompt）与 BuddyRepository.kt（send/answerQuestion/stop/三个会话切换入口）。
- **11:38** 新增 LoadGateTest（3 项），版本升 1.3.3 / versionCode 17，verify.sh 全绿：112 单测、lint 0、正式签名、sha256 34b2e7ad...d8f7。

## 2026-11-24 · 状态机全面混乱（列表假运行 / 客户端假停止 / 云端跑着却可发消息）

- **11:45** 用户反馈：任务做完列表仍显示进行中；云端还在跑（网页端能看到新输出）客户端却显示已停止、不刷新；云端实际在跑时客户端还能发消息打乱上下文。核心是 turn 状态与云端真实状态脱钩，需要系统性对齐而不是补丁。
- **11:52** 定位：ACP 每条 RPC 是独立短命 SSE，RPC 之间无推送；本地状态纯靠推断 → 三类错位。
- **11:58** 新增 `WorkBuddyApi.batchGet`（官方 batch-get）、`data/StateReconciler.kt`（纯策略 + 单测）。
- **12:05** `BuddyRepository` 加 `stateSyncLoop`/`reconcile`/`reconcileAfterOpen`/`silentResync`/`confirmIdle`；`send` 双重闸门；`stop` 支持无连接时临时下发 cancel；`MainActivity` 前后台切换驱动对账。
- **12:12** 性能收敛：后台停轮询、10s/30s/45s 分档、列表 60s、补历史按 updatedAt 去重并退避、UI 写锁 + 增量写入、列表浅比较。
- **12:18** 版本升 1.3.4 / versionCode 18，verify.sh 全绿：119 单测、lint 0、正式签名，sha256 7577871c...f28d。
- **12:26** 发现全局 `sending` 不可靠（切会话被清、切回不置位），改为按会话 `inFlightTurns` 跟踪在途轮次；`send`/`answerQuestion` 登记，`finally` 按真实 id 注销，`stop` 清理。
- **12:30** 版本升 1.3.5 / versionCode 19，verify.sh 全绿：119 单测、lint 0、正式签名，sha256 647c9341...f510。


## 2026-11-24 · 用真账号核对「Clone CloudBuddy repository locally」的状态

- **15:05** 用户要求用已登录账号看这个会话的真实状态。短信重新登录（验证码不记），`probe_connector.py send/verify` 走通，cookie 落 `/tmp`，随后清掉。
- **15:09** `GET /console/as/conversations/?type=cloud&page=1&size=40` 列出 17 条会话，字段名是 `name`（不是 `title`），状态取 `status` / `sessionStatus`，时间是 `updatedAt`。
- **15:10** `POST /console/as/conversations/batch-get {ids}` 取单条：目标会话 `status=completed`、`sessionStatus=completed`、`updatedAt=2026-11-24T14:45:53+08:00`、`createdAt=13:12:36`、`agentDirty=false`。
- **15:11** 关键发现：`lastActivityAt` 在**所有**会话上都等于 `createdAt`（包括正在跑的当前会话），是死字段；`currentVersionId` 恒为 0；`agentDirty=true` 会残留在旧会话上（`agentDirtyAt` 都停在 11:02:00）。→ 只有 `sessionStatus`/`status` + `updatedAt` 可信，客户端正好只用这两个（`WorkBuddyApi.parseConversation` 注释已写明 `sessionStatus` 优先）。
- **15:12** 子资源（`/conversations/{id}/session`、`/messages`、`/versions`）对这份登录态一律 401 `invalid_token`，而 `batch-get`/列表 200；`GET {link}/acp` 也报 `missing bearer token`。→ 沙箱侧拿不到 ACP token，读不到消息正文，只能读 console 记录的元数据。
- **15:13** 结论：该会话云端早已 `completed`（跑了约 1 小时 33 分后结束），现在没有任何任务在跑；「列表一直转圈 / 界面一直显示进行中」如果仍出现，只能是本地状态没被对账覆盖，不是云端滞后。

## 2026-11-24 · 「假运行」锁死（1.3.6）

- **15:22** 用户补充：这个会话在客户端一直显示运行中、发不出消息；点「结束」后能发，但一发就提示云端在运行。与云端 `completed` 直接矛盾 → 转为查本地状态机。
- **15:24** 定位 `send()` 第一道闸 `isActive(state)` 与提示语；确认用户撞的是**本地**状态残留，不是云端。
- **15:26** 读 `AcpConnection.cancelTurn()`：只发 `session/cancel` + `markStopped()`，**没有打断阻塞中的 `call.execute()`**（prompt 的 SSE 同步读）。而 `inFlightTurns` 要等 `prompt()` 返回才注销，`decide()` 又「本地在途优先」→ 状态永久锁在 RUNNING，直到 2 小时 callTimeout。
- **15:30** 改 `AcpConnection`：加 `promptCall`/`cancelRequested`/`TurnCancelled`/`isStreamActive`；`cancelTurn()` 先打断本地流再异步通知云端；`postRpc` 对用户停止静默收敛（不关连接、不报错）；`close()` 也按主动停止处理。
- **15:34** 改 `BuddyRepository`：新增 `hasLiveTurn(id)`（登记 + 90s 内 SSE 有事件），对账/补历史/发送闸门全部改用它；提示语改为「上一轮还没收尾」。
- **15:36** 编译通过；版本升 1.3.6 / versionCode 20，`verify.sh` 后台开跑。
- **15:38** `verify.sh` 全绿：119 单测、lint 0、正式签名；产物 `dist/CloudBuddy-1.3.6-release.apk`，sha256 `f28d0e62...3268`。
- **15:40** 提交 `85a983e`，push main 与 tag `v1.3.6` 均成功，CI 自动发版。

## 2026-11-24 · 重装仍转圈（1.3.7）

- **15:42** 用户补充：重装 1.3.5 后该会话仍显示运行中、发不了消息；网页端正常，且在网页端发了一条消息后会话恢复。
- **15:44** 重新短信登录复核 `batch-get`：该会话 `completed`，`updatedAt` 从 14:45:53 跳到 15:25:35（用户网页端那一发）。凭据已删。
- **15:46** 确认 1.3.6 修不了重装场景（内存态已清空），且 `finishReplay()` 会把历史 RUNNING 收敛成 IDLE → 状态只能来自 SSE 滞留的 working 事件。
- **15:50** 改 `AcpReducer.allowRemoteRunning` + `AcpConnection.setLocalTurnActive()` + Repository 发送/回答的登记与清理；新增单测。
- **15:53** `verify.sh` 全绿：120 单测、lint 0、正式签名；`dist/CloudBuddy-1.3.7-release.apk`，sha256 `ececd0a6...f310`。

## 2026-11-24 · 抄 rikkahub 的消息渲染（进行中）

- **16:02** 用户要求优化对话界面：思考内容能点击展开/收回、表格能渲染，明确「直接抄 rikkahub」「展开收回方式也抄过来，最好整个都抄」。
- **16:03** 克隆 rikkahub 到 artifact 目录，通读关键实现：
  - `ui/table/DataTable.kt`：SubcomposeLayout 两阶段测量、横向滚动、行内等高、列宽 min/max、对齐覆盖；
  - `ui/components/ui/ChainOfThought.kt`：时间线卡片、整行 clickable、箭头翻转、animateContentSize、collapsed 折叠尾部步骤；
  - `ui/components/message/ChatMessageReasoning.kt`：三态 Collapsed/Preview/Expanded、生成中渐隐预览+自动滚底、完成后自动收回。
- **16:05** 定位 CloudBuddy 两个根因：`ThoughtRow` 标题行没有 `.clickable`（所以点了没反应）；`parseMarkdown` 把 `|...|` 行拍平成纯文本（所以表格不渲染）。
- **16:06** 方案：把 rikkahub 的 DataTable 与 ChainOfThought 交互整段移植，图标改用它已有的 material-icons-extended（不引 bettertext/HugeIcons 重依赖）；Markdown 解析器加真正的表格 block。
- **16:12** 新增 `DataTable.kt`（rikkahub 表格组件）、`ChainOfThought.kt`（rikkahub 时间线交互，图标换 material-icons）；`Markdown.kt` 加 `MdBlock.Table` 解析与渲染；`ChatParts.kt` 的 `ThoughtRow` 换成 rikkahub 三态交互并传 streaming。
- **16:16** 修 3 处编译错误（ExpandLess/ExpandMore 导入误删、Alignment 重复导入、DataTable 局部变量遮蔽参数）；编译通过。
- **16:18** 新增 `MarkdownTableTest` 6 个单测全绿；版本升 1.3.8 / versionCode 22；`verify.sh` 开跑。
- **16:22** `verify.sh` 全绿：126 单测、lint 0、正式签名；`dist/CloudBuddy-1.3.8-release.apk`，sha256 `fdd1e544...2856b`。
- **16:24** 提交 `5157335`，push main 与 tag `v1.3.8` 成功，CI 自动发版。

## 2026-11-24 · 折叠动画补全 + 输入框（进行中）

- **16:30** 用户澄清：要的是**整个折叠组**都有动画（不只是思考卡），且输入框也要抄 rikkahub。
- **16:31** 重写 `StepsGroup`：整行点击、箭头旋转 180°、`animateContentSize` 高度过渡，圆角改 20dp，标题升 titleSmall——与思考卡同一套 rikkahub 交互。
- **16:34** 编译遇到 Compose 编译器 `NotImplementedError: Unknown file`（增量缓存脏），`gradle clean` 后通过。
- **16:40** 抄 rikkahub 重做 `Composer` 输入框：圆角 Surface + 细边框容器、透明 BasicTextField + 占位符、附件 chip、模型 chip、圆形发送键（primary/禁用/error 三态 + fade/scale 动画）、ImeAction.Send 回车发送。
- **16:42** `gradle clean` 编译通过（增量缓存的 Compose 编译器 `Unknown file` 错误靠 clean 解决）。
- **16:44** `verify.sh` 全绿：126 单测、lint 0、正式签名；`dist/CloudBuddy-1.3.9-release.apk`，sha256 `9e60948f...01f1`。
- **16:45** 提交 `94c204c`，push main 与 tag `v1.3.9` 成功，CI 自动发版。

## 2026-11-24 · 卡顿排查与优化（1.4.0，进行中）

- **17:00** 用户反馈「现在有点卡顿」。逐层排查流式渲染链路：
  1. `AcpConnection.PUSH_INTERVAL_MS=60`：SSE 每 60ms 推一次快照 → UI 每秒 ~16 次全链路重组；
  2. `ChatScreen window=remember(ui.messages)`：每次推送 messages 换新 list，全量重跑 windowTimeline（filterNot/map/distinct/filter/projectTimeline）；
  3. `ThoughtRow LaunchedEffect(streaming, text)`：text 做 key，每 60ms 取消重启一次协程并 `animateScrollTo`，思考流式输出时持续重启滚动动画；
  4. `durationMs` 每秒写 state → 整个思考卡（ChainOfThought+MarkdownText）重组，只为更新「Xs」三个字；
  5. `StepsGroup` 外层 + `ChainOfThought` 内层双层 `animateContentSize`：步骤组默认展开，assistant 文本每 60ms 增长就反复触发高度测量+动画。
- **17:02** 方案：降推送频率、修滚动 effect 的 text key、隔离耗时计时、流式期禁用高度动画。均为局部改动，不动状态机与网络。
- **17:05** 落地四处优化：
  1. `AcpConnection.PUSH_INTERVAL_MS` 60→100ms（16fps→10fps，重组 -40%）；
  2. `ThoughtRow` 去掉 `LaunchedEffect(streaming, text)` 的 text key，改 `rememberUpdatedState` + `snapshotFlow{长度}` 采样 + 120ms 节流 + 无动画 `scrollTo`；
  3. 思考耗时抽成独立 `ThinkingSeconds` 组件，每秒只重组一行文字，不再拖整个卡片；`ReasoningState.durationMs` 移除；
  4. `ChainOfThought` 加 `animate` 参数，生成中关掉高度动画；`StepsGroup` 外层在运行中也关掉动画——消除双层 animateContentSize 在流式期反复测量。
- **17:08** `gradle clean compileDebugKotlin` 通过。
- **17:10** `verify.sh` 全绿：126 单测、lint 0、正式签名；`dist/CloudBuddy-1.4.0-release.apk`，sha256 `4e1aa4e1...8a4`。
- **17:12** 提交 `53fce43`，push main 与 tag `v1.4.0` 成功，CI 自动发版。

## 2026-11-24 · 会话永久「运行中」第三次复发（1.4.1）

- **17:0x** 用户报 `Refactor CloudBuddy UI using open source designs` 又卡在运行中。此前两次定位都在客户端本地（僵尸 prompt 流 1.3.6、滞留 working 事件 1.3.7）。
- **17:0x** 尝试用短信重新登录查云端 `sessionStatus` 区分「本地漏判 / 真在跑」；两次验证码都因导出 cookie 后 session 被轮换而失效，改写 `conv_state.py`（登录与查询同一 requests.Session）。
- **17:1x** 用户打断并给出关键新线索：本机同时装着 1.3.3 与最新版，**旧版里点进该会话后恢复正常，切回新版也跟着正常** → 说明服务端状态位是「agent 还挂着这条会话」，`session/load` 一挂上就收敛，不需要用户真看它。放弃继续查云端，直接按这条因果改代码。
- **17:2x** 读 `BuddyRepository.reconcile/reconcileAfterOpen/confirmIdle/send/openConversation` 与 `AcpConnection.setLocalTurnActive/initializeAndLoad`，确认两处闸门漏点：`active || replaying`、`endReplay` 不在 finally。
- **17:3x** 改 `StateReconciler`：新增 `shouldHeal` + 三个常量（IDLE 5 分钟 / 观察 2 分钟 / 最多 3 次）；`AcpConnection` 两处修正；`BuddyRepository` 新增 `settleIfStale`/`scheduleHeal`/`healStaleRun` 并在 `refreshConversations`、`reconcile`、`reconcileAfterOpen`、`confirmIdle` 四处接入。
- **17:4x** 新增 4 条 `shouldHeal` 单测；版本升 1.4.1 / versionCode 25。
- **17:5x** `verify.sh` 全绿：130 单测 / lint 0 error / 正式签名；`dist/CloudBuddy-1.4.1-release.apk`，sha256 `fe842208f5a06605d16088c9416713f4cbe481c3b8fbf69209ea54c524ab7c1e`。
- **17:5x** 补一条保护：本地连接还在推流（别的设备驱动）时不算滞留，避免自愈打断真任务；随 commit `8c22ae0` 重打 tag，CI 重建。

## 2026-11-24 · 同一问题补充证据，改成三层兜底（1.4.2）

- **17:5x** 1.4.1 打包期间用户补了一条更硬的事实：**旧版 1.3.3 里加载完历史就正常，最初触发这条会话的客户端重进、刷新都好不了**。
- **18:0x** 据此推翻 1.4.1 的因果：1.3.3 没有「打开后对账」，加载完只是本地把 running 擦成 IDLE，服务端 `status` 没变；新版采纳远端，所以重进无效。→ 服务端运行标志可能永远不自愈，不能等它收敛。
- **18:0x** 改 `AcpConnection.resetRemoteTurn`（请求形式 session/cancel）；`healStaleRun` 改成 load + cancel；`confirmIdle` 清不掉时降级放行（只认「本地有事件流 / 内容 5 分钟内更新」为真在跑）；`SessionsScreen` 菜单加「解除卡住的运行状态」→ `forceResetConversation`。
- **18:1x** 版本升 1.4.2 / versionCode 26；`verify.sh` 全绿：130 单测 / lint 0 error / 正式签名；`dist/CloudBuddy-1.4.2-release.apk` sha256 `c93e86a22dace03e7a53cfec19e25fc71f961739db6434ca06ed6440c8944d79`。

## 2026-11-24 · 大退重进后云端在跑却显示空闲（1.4.3）

- **18:2x** 用户反馈：布置任务后大退 App，重进时消息在加载、新消息往外冒，但右上角与输入框都显示空闲。
- **18:2x** 读 `AcpReducer.accept/updateState` 与 `AcpConnection.setLocalTurnActive/endReplay/close`：定位 `endReplay` 里 `allowRemoteRunning = localTurnActive`——大退重进后 localTurnActive=false，实时 working 被 `updateState` 挡掉，而消息分片不走该闸门，正好解释「文字在流、状态空闲」。
- **18:2x** 确认 `accept` 已用 `!history` 过滤回放期状态，实时期无需再按「谁发起的」拦截。改 `endReplay` 为 `true`、`setLocalTurnActive` 结束时不再关闸、`close` 保持 false。
- **18:2x** 新增回归测试（非本地发起的实时 working 点亮状态）；版本升 1.4.3 / versionCode 27。

## 2026-11-24 · 设置页打码 + 下载进度/打开 + 文件分流（1.4.4）

- **18:3x** 用户发设置页截图：顶部账号卡副标题显示完整手机号、下面账号行打码，要求统一。另提两点：下载加进度指示、完成弹窗「知道了」改「打开」；点击 APK 这类应用内打不开的文件应直接下载并跳转外部应用。
- **18:3x** 定位：顶部卡片 `SettingsScreen.kt:162` 直接用 `accountHint`；账号行走 `Account.maskHint`。下载 `readWorkspaceFile` 一次性 `body.bytes()` 无进度；notice 横幅固定「知道了」；点击文件非目录一律 `onPreview`。
- **18:3x** 实现：顶部改 `Account.maskHint`；`SandboxFs.read` 加流式进度回调、`BuddyRepository.readWorkspaceFile` 透传；`Downloads.open` 经 FileProvider + ACTION_VIEW，`file_paths.xml` 加公共 Download 授权；`SandboxPath.canPreviewInApp` 分流点击；工作区与预览页加进度条 + 「打开」按钮。
- **18:3x** 新增 `SandboxPathTest` 分流测试；版本升 1.4.4 / versionCode 28。

## 2026-11-24 · 四项体验修复（1.4.5）

- 思考折叠开关失效根因：`ThoughtRow` 非流式分支只处理 Preview，历史思考卡停在 Collapsed 不响应设置；改为双向跟随。
- 新增 `AppSettings.enterSend`；`Composer` 按 `ImeAction.Send/Default` 分支，关闭后回车换行。
- 关于区加「提交反馈」→ GitHub Issues。
- 工作区：`downloaded` 记录已下载文件，点击直接打开；下载气泡加「取消」（`SandboxFs.read` 流式循环检测取消标记抛 CloudException 499）。
- 版本升 1.4.5 / versionCode 29。

## 2026-11-24 · 折叠组动画与小字（1.4.6）

- 用户问执行中的折叠组没有展开/折叠动画是否 bug；确认是 1.4.0 性能规避，现恢复 `animateContentSize` 全程生效，并删除「展开/收起」尾注文字。版本 1.4.6 / versionCode 30。

## 2026-11-24 · 旁观时角标提前跳「已完成」（1.4.7）

- 用户实测任务就是在 App 里发起的（初判「旁观」不成立）：agent 等后台工具期间，中途的 completed 上报把角标顶成「已完成」，工具卡还在转圈。旧 updateState 只挡 IDLE 不挡 DONE，与谁发起无关，守卫改按「有 RUNNING 工具」判定即可覆盖两种场景。
- 修 `AcpReducer.updateState`：有 RUNNING 工具时不采信 DONE/IDLE 上报；`session/endTurn` 收尾清理残留转圈工具。新增 2 条测试，134。
- 版本 1.4.7 / versionCode 31。

## 2026-11-24 · 1.4.7 守卫补静默间隙（1.4.8）

- 用户问「还会不会出现任务在跑却显示已完成」；盘点发现工具间隙（无 RUNNING 工具 + 本地轮次）仍漏。
- updateState 终态拦截扩为 `turnActive || hasRunningTool`；新增静默间隙回归测试，135。版本 1.4.8 / versionCode 32。

## 2026-11-24 · 已下载文件重启后仍重复下载（1.4.9）

- 内存记录只覆盖当次；新增 Downloads.findExisting 查公共 Download 目录同名文件，点击命中直接打开。版本 1.4.9 / versionCode 33。

## 2026-11-24 · 折叠组卡顿（1.4.10）

- 用户反馈滑动卡、集中折叠处；去掉双层 animateContentSize（组内思考卡不再自带）、DropdownMenu 按需组合、两列表加 contentType。版本 1.4.10 / versionCode 34。

## 2026-11-24 · 工具调用中重进：角标跳已完成 + 消息刷不出来（1.4.11）

- **19:xx** 用户报：工具调用进行中刷新/重进，状态变「已完成」，之后的消也刷不出来，云端其实一直在跑。
- **19:xx** 定位两处：①`finishReplay` 擦掉 running 工具后 `turnActive`/`hasRunningTool` 全假，一条 completed 上报把状态写成 DONE；②`scheduleResync` 只认 `updatedAt` 前进，工具期记录不动 → 不补历史，而重进后的连接早就不推事件。
- **19:xx** 改：`AcpReducer.openTurn`（回放悬在工具上则保留 RUNNING 并拦终态上报）；`reconcile`/`reconcileAfterOpen` 拒绝可疑终态；`scheduleResync` 加「本地静默兜底」但本地有流时不重建；`settleIfStale` 遇 openTurn 不自愈（避免 cancel 真任务）。
- **19:xx** 新增 2 条 reducer 测试，137；版本 1.4.11 / versionCode 35。

## 2026-11-26 · 折叠组展开变卡 / 行距 / 动画（1.6.2）

- **21:10** 用户反馈「用了 PR 的改动折叠内容变卡了」，随后追问「PR 之前挺流畅，改了之后明明元素更少了，为什么不流畅」——这句是本轮的关键线索。
- **21:20** 对比 `main` 与 PR 分支的单行结构：PR 把工具行从 `Row` 换成 `Card` + `Column`×2 + `Row(clip+clickable)`，每行多两个 RenderNode（阴影 + `clip` 各一层），外加 `detail.trim()`（可达 2000 字）与 `rememberSaveable`。滚动不重组只重绘 → 绘制层数是主因；流式每帧重组 → 行内计算是主因。
- **21:35** 第一轮改动：抽出顶层 `ChainStep`、工具行去掉 Card（`cardElevation` 默认 0）、展开按 24 步分页（`pageSteps` 纯函数）、摘要合并成一次遍历（`stepsFacts`）、`animateContentSize` 加条件。
- **21:50** 用户反馈「行距太大」：行距是「留白 8 + 间距 8 + 留白 8」三段相加 = 24dp，而行本身只有 14dp 高。改 `ChainStep.rowPadding`（工具行 4dp）+ 组内 `spacedBy` 4dp。
- **22:00** 用户反馈「展开收回的动画全没了」：上一版把动画条件写成 `steps.size <= 12`，长组全走了无动画分支。改用 `AnimatedVisibility` + `expandVertically/shrinkVertically`——只在 `visible` 翻转时播，流式期间不播。
- **22:10** 再修条件粒度：原来用会话级 `state`，会话在跑时翻历史组也没动画；改为只判本组 `facts.busy`（有工具在跑 / 有消息在流式）。
- **22:20** 第二轮改动：`ChatMessage` / `ChatItem` 标 `@Immutable`（未变项直接跳过重组，收益最大）、工具行文案 remember、去掉逐行 `clip`、`drawBehind` 按入参 remember、图标槽去掉空盒、缩略图 420px 降采样 + LruCache、流式正文暂不挂 `SelectionContainer`。
- **22:30** 测试：`compileBaseDebugKotlin` + `testBaseDebugUnitTest`（331）/ `testFullDebugUnitTest`（367）全绿；`TimelineProjectionTest` 新增 3 项分页用例。
- **22:40** 文档同步：README（功能/目录/更新日志/单测数）、FIXLOG 两条、PERFLOG 追加一节、ARCHITECTURE 加现状注记、AGENTS 补两个坑（75 动画、76 绘制层与 `@Immutable`）。版本号回到 1.6.2 / versionCode 41（接 v1.6.1）。

## 2026-11-26 · 版本号回正（发现 PR 把 1.6.1 顶到了 1.6.9）

- 用户问「版本号命名不要搞乱了，看一下上一个 release 是什么」。
- 查 `git ls-remote --tags`：最后一个 tag 是 **v1.6.1**（8fe3800，versionCode 40）。
- PR 分支上 `versionCode` / `versionName` 被一路递增：1.6.1/40 → 1.6.2/41 → 1.6.3/42 →
  1.6.7/43 → 1.6.8/44 → 1.6.9/45。递增理由是「FIXLOG 里 1.6.2–1.6.6 已被占用，避免撞号」——
  那些号其实属于更早的**本地测试线**（构建过、从未打 tag），不是发布序号。
- 结论：下一个正式版是 **1.6.2 / versionCode 41**，一次发布攒多少修复都只前进一位。
- 改动：`app/build.gradle.kts` 版本回 1.6.2/41 并把口径写进注释；FIXLOG 把 1.6.7/1.6.8/1.6.9×3
  与 1.6.2/1.6.3 两条共七项合并成一条 `## 1.6.2`（内部分 #### 子节），删掉作废版本的 SHA 表；
  README 更新日志三条并一条、旧测试线条目加标注、`git tag` 示例改 v1.6.2；ARCHITECTURE / PERFLOG
  的版本标记同步；AGENTS「版本号」补第 0 条（用 tag 说话，不数 commit）；新增
  `docs/releases/v1.6.2.md`（workflow 优先取它当 Release 说明）。
- **23:14** 打 tag `v1.6.2` 推送（首次 `git push origin v1.6.2` 超时，重试一次成功），CI run
  45847110016 触发；**23:27** 完成，`success`。Release 三个包：base 1,769,215 B / full 2,867,652 B /
  plus 2,867,660 B，body 取自 `docs/releases/v1.6.2.md`。
- **23:28** 下载校验：`aapt2 dump badging` 两个包均为 `versionCode='41' versionName='1.6.2'`、
  包名 `cn.cloudbuddy.app`；`apksigner verify --print-certs` 的 SHA-256 为
  `5929b6f4…468f90`，与 README 记录的正式密钥指纹一致。本地 `testFullDebugUnitTest` 367 项全绿。

## 2026-11-27 · 九个提交署到了别人名下（contributors 多出一个 Silverwolf）

- 用户问「仓库里现在有三个 contributors，我只合过一个 PR」。查 contributors API：除了
  `silverwolf-lv9999`（63）与 PR 作者 `xiaoyangtao55`（5），多出一个 **`Silverwolf`（9）**。
- 根因：在 `/tmp/cb-pr2` worktree 里提交时图省事写了
  `-c user.email="silverwolf@users.noreply.github.com"`。GitHub 的 noreply 地址格式是
  `<username>@users.noreply.github.com`，**字符串匹配即归属，不做验证**——这个地址属于
  另一个真实账号 `Silverwolf`，于是 9 个提交的 commit 头像与贡献统计全记在了他身上。
- 修法：`git filter-branch --env-filter` 限定 `v1.6.1..HEAD`（正好 9 个），把
  author/committer 换成 `silverwolf-lv9999@users.noreply.github.com`；`git diff
  backup/pre-email-fix HEAD` 为空，树内容一字未变；`--force-with-lease` 推 main，
  删 tag 重打 `v1.6.2` 指向新 SHA（583ce83）后强推，CI 重跑一次（run 45914608047，success），
  Release 三个包体积与改前完全一致（1769215 / 2867660 / 2867652）。
- 线上核对：`GET /commits/bb4426c|583ce83|1504e23` 的 `author.login` 全部为
  `silverwolf-lv9999`。contributors 列表仍是旧值，属 GitHub 侧缓存，需等刷新。
- 固化：AGENTS 补坑 77（提交身份不许 `-c` 覆盖），README 坑数同步为 77。

## 2026-12-03 · 发 v1.7.0：把本地测试线的编号收回到正式序列

- 用户复测「正文说两遍」通过（第六轮，判据换成 `OverlapText` 之后）。紧接着提出：可以发 GitHub 了，
  Release 版本号定 **1.7.0**，`versionCode` 不要变小——他要的是「发出去的版本号连续」。
- 查 tag：`git tag --sort=-v:refname | head -3` → `v1.6.2 / v1.6.1 / v1.6.0`。也就是说 1.7.1→1.7.14
  这十四个号**一个都没发出去**，按 1.7.14 发就成了 v1.6.2 之后跳十几号的版本。
  于是 versionName 收回 `1.7.0`、versionCode 保持 `56`。versionCode 不能跟着退：
  它只受 Android 覆盖安装约束（必须升序），退到 1.7.0 名义上的 42，装了本地线的机器就再也装不上。
- 文档同步：新建 `docs/releases/v1.7.0.md`（CI 拿它当 Release 正文），FIXLOG 首条改
  「1.7.0 / 56（合并本地线 1.7.1–1.7.14）」，原来那条 1.7.0 标成「本地线 1.7.0 / 42」避免重号；
  README 版本 / tag 示例 / 单测数（1405）同步；AGENTS 补规则 5（唯一允许两个号不同步的情形）。
- 发布：`scripts/verify.sh` 全绿（单测 1405 / lint 0 / 冒烟 6/6 / 三包同证书）→ 提交 `434748e`
  → push main（首次 502，重试成功）→ 打 tag `v1.7.0` 推 tag → CI run 47039720530，success。
- 线上核对：Release 三个资产齐全；下载 `CloudBuddy-1.7.0-release.apk` 验
  `versionCode 56 / versionName 1.7.0`、`CN=CloudBuddy`、SHA-256 `5929b6f4…8f90`（与 README 指纹一致）。
  **CI 产物的 sha256 与本地构建不同**（`91e83620…` vs `9c2e06ea…`），大小却完全一致（2933188）：
  差异只来自签名块，不是代码——AGENTS 里那条「产物 sha256 贴进说明」要按 CI 那份念，别抄本地的。
- 记一笔对外口径：Release 地址 `https://github.com/silverwolf-lv9999/CloudBuddy/releases/tag/v1.7.0`，
  这版是 v1.6.2 之后第一个正式发布，下次发布在它上面 +1 → `1.7.1`。

## 2026-12-03 · 1.7.1：中断可续 + 自动压缩上下文

- 用户先问「任务跑到一半退出软件，回来说继续，能接上吗」。查下来不能：模型上下文是从
  消息流派生的（`Transcript.turnsOf`），工具行只作为 `note` 挂在**当轮回答**上；
  他描述的场景恰好是「工具跑完、正文一个字没输出」，没有回答就没有挂载点，
  那十几条工具行在派生时被整批丢掉，模型只看到一条孤立提问。
  **注意：上一条回复我说「工具进度没落盘」是错的**——UI 消息其实逐条落盘了，
  丢的是"派生给模型的那一份"。这个区别很重要：修的地方是 `turnsOf`，不是落盘。
- 用户让看 rikkahub 怎么做。它 `ChatService.runTurn` 里每完成一步 `saveTurnCheckpoint`
  （30 秒节流，注释直指 issue #2377「中途被杀整轮操作丢失」），取消时
  `withContext(NonCancellable) { finishGeneration() }` 再兜一次；上下文就是消息流本身。
  它的 429 风险靠 `compressMidTurn` + `reachesAutoCompressThreshold`（单一维度：
  占模型 contextLength 的比例）解决。
- 用户拍板「刚好可以把自动压缩也加上，阈值要在设置里调（轮数、上下文长度、模型输出次数）」。
- 改动：`CompressPolicy`（三维度 + keepTurns）、`ContextBudget`（估算与切点）、
  `CompressPrompt`（七段式中文提示词）、`ContextCompressor`（调对话自己的模型，失败返回 null）、
  `SummaryMemory`/`appendSummary`（摘要落进消息流，`StoredMessage.summary`）、
  `Transcript.turnsOf` 从最后一条摘要开始 + 孤儿工具补进度、`SessionAgent` 两处触发、
  设置页开关与三个输入框、摘要渲染成弱化卡片且不挂「复制全部」。
- 一处顺带修正：`SessionStore.trim` 超限从队首删会把摘要一路挤掉 → 改成先丢摘要之前的内容。
- 单测 1441（base 407 / full 517 / plus 517）0 失败。版本 1.7.1 / 57（两个号重新同步）。

## 2026-12-03 · 1.7.2：第三档改成「模型输出次数」+ `/compact`

- 用户纠正：1.7.1 的第三档（单轮步数）判据错了。他要的是**模型输出次数**——
  中转站按「一个会话最多输出 100 次」限流，数的是请求，不是「执行了几个步骤」。
  到点之后要把上面的上下文**整体**压缩；另外要一条像 DSH 的 `/compact`。
- 判据为什么必须换：一次工具调用会带来一次请求，但重试、协议探测、压缩自己也各花一次，
  这些都不算「一步」。按步数判断，到点时还差一截，差的那一截正好是被拒的那次。
- 计数为什么要落盘：一轮里模型可能被调用十几次，而落盘的只有最终回答，消息流反推不出来；
  只放内存则退出软件再进来从 0 重数，永远到不了 100。新增 `OutputMeter` +
  `PrefsOutputMeter`（一条 key 存 `会话 id → 次数` 的表，上限 400 条，`drop` 会话时清）。
- 到点后压法是「整段压」：`slice(turns, keepTurns = 0)` 全部要压、一段不留。
  轮数/长度触发仍是「压早期、留最近 2 轮」——两件事的目的不同：一个是省 token，
  一个是把上下文清成最短。压完 `reset` 计数，否则下一条消息立刻又压一次。
- 单轮中途折叠工具输出的触发点改成固定 `FOLD_FROM_STEP = 8`：这是「一轮里发胖」的止损，
  与用户的三个阈值无关（阈值是给上下文总量用的）。
- **顺手修掉一个 1.7.1 就存在的 bug**：摘要是一条 assistant 记录，而 `replayWindow`
  会把开头「不是提问」的消息丢掉 —— 于是压缩完的链路是「摘要落盘 → 回放从摘要开始 →
  窗口把摘要裁掉 → 模型拿到压之前的残史，连被压掉的部分也没了」。
  修法：`AgentTurn.summary` 标记（`Transcript.turnsOf` 从 `StoredMessage.summary` 带过来），
  `replayWindow` 把摘要单独摘出来常驻。这条没有用户能直接描述的现象，是写 `/compact`
  时对着链路推出来的——反过来也说明：UI 上看不出问题的 bug，得靠读链路找。
- `/compact`：`SlashCommand.isCompact`（容忍空白/大小写，带附件不认）→
  `AgentRuntime.compact()`（默认实现给基础版）→ 整段摘要 + 清零 → 推摘要卡（只进界面，
  消息流那份由 `appendSummary` 写）。**不走沙箱**：用户敲它往往正因为上游限流、
  沙箱已睡，还要先等沙箱醒就白费了。失败推 `failed` 卡片说明原因，但不进 FAILED 状态
  （没有可重试的提问）。输入以 `/` 开头时输入框上方给一行提示。
- 设置页第三格「步数」→「输出次数」，默认 100。旧字段 `compress_steps` 不再读。
- 单测 1460（base 412 / full 524 / plus 524）0 失败；新增 `OutputMeterTest`（4 条）、
  `ContextBudgetTest` 加「整体压缩」1 条、`SessionAgentPersistenceTest` 加 2 条
  （摘要必进上下文 / 输出次数到点整体压缩并清零）。

## v1.7.3：把「正在压缩」摆到界面上

- 用户提的是「压缩的时候要有压缩中的状态标识，参考 dsh」。压缩是同步等模型的请求，
  十几到几十秒里这一轮零产出，而 UI 只有一个 `sending` 布尔量管输入栏——用户看到的
  是「卡死」。参考 dsh 的做法：在时间轴末尾写清现在在干什么，不是只转个圈。
- 关键判断：这一行**不能做成消息**。做成消息就要落盘、会被回放给模型、压完还得删，
  而它只活几十秒。加 `AppUiState.compacting: String`（纯界面态，空串=没有），
  压完由回调清空。
- 回调挂在 `AgentRuntime.get(..., onCompacting)`：`SessionAgent.compressHistory` 里
  「要压 → 压完」之间包 try/finally。**finally 是重点**：压缩失败也得收回，
  否则界面永远停在「正在压缩」，而那一轮早就带着原样历史往下跑了。
- 文案带轮数与估算字符数（`ContextBudget.estimateChars`）：用户得能判断要等多久。
  整段压缩（输出次数到点、`/compact`）用另一套措辞——那是「最近几轮也不留」。
- 收尾三处：一轮 finally、`restoreCustomConversation`（上个进程可能就在压缩时被杀，
  留着会一直显示）、`/compact` 的 job 结束。`/compact` 是自己设状态（它不走
  `SessionAgent` 实例，见 1.7.2 的记录），不走回调。
- 编译踩坑：`AgentRuntime.get` 加带默认值的参数后，`base` 的 `CoreAgentRuntime`
  与 `full` 的 `SessionAgentHub` 两处 override 都要补参数；override **不能再写默认值**
  （Kotlin 不允许），默认值只留在接口上。
- 单测 1464（base 412 / full 526 / plus 526）0 失败；`SessionAgentPersistenceTest`
  加 2 条：压缩时回调开始+结束、普通轮次一次都不回调。

## v1.7.4：把「显示层推断位置」这一层整个删掉

- 现象：正文 → 思考 → 工具，被显示成 思考 → 正文 → 工具。用户补充：**刷新后正常，
  只有实时是错的**——范围锁死在实时投影上，落库顺序不用查。
- 用户的追问值得记：*「为什么 rikkahub 都没问题？差别只有工作区和工具」*。
  去读了它的源码：`ai/.../StreamChunkHandler.kt` 收到 `ReasoningDelta` 就
  `parts + UIMessagePart.Reasoning(...)`，渲染按 parts 顺序铺
  （`ui/.../ChatMessageCot.kt`）。**它从不重排**，所以不会搬错位置。
- 而我们的消息模型是「N 条平铺消息」，`ChatMessage` 只有 `turn` 一个坐标，
  没有「这条属于哪一步」。要挪动就只能靠显示层推断，而推断在流式乱序到达时必然出错。
- 第一版修法是「收紧两条条件」（尾部全是思考才提、不是第一段正文才提）——那是
  第三层补丁叠在已有的两层上（`liftTrailingThoughts` + `finalAnswerIndex` 的尾部思考特判）。
  用户选择「改成结构归属」，于是改成：**顺序就是结构**，删掉 `liftTrailingThoughts`，
  投影只做露出/折叠的取舍，不移动任何消息。
- `finalAnswerIndex` 同步简化：最后一段正文 + 其后无工具调用/无失败留痕，
  不再需要「跳过尾部思考」这种特判。
- 为什么没加 `step` 字段：考虑过给消息加「第几次模型调用」的归属字段，但核对下来
  最终回答判定与折叠分组都不需要它——需要的是「不再推断」，而不是多一个坐标。
  加一个用不上的字段是另一种补丁。
- 测试：`thought arriving after the answer still shows before it` 改成
  `...stays after it`；三条命名带「不会被提到正文上方」的用例改为锁真实顺序。
  测试名里带否定句容易骗过自己，改成正述。35 个投影用例全过。
- 追记：用户随后报「云端会话也这样，任务结束后恢复正常」。云端与自定义 API 共用
  `ChatScreen` 里唯一的 `windowTimeline`，所以是同一个 bug；「结束后恢复」是因为旧实现
  在实时态把 `displayIndex` 落在中间那段正文上（没有最终回答），结束时最后一段正文
  成了 `displayIndex`，`answerIndex == lastIndex` 原样返回、不再上提。
  补了一条测试 `云端会话结束前后分组一致`，锁住实时态与结束态的分组完全相同。
- 只改投影，`stored` 与回放给模型的序列不动。

## v1.7.5：把「停滞就停」的决定权交回用户

- 用户问「为什么只要失败 2 次就停了？也没有设置来关闭」。查下来是
  `ProgressTracker.FAILED_STREAK_LIMIT = 2` 写死，`stallThreshold` 是构造参数但
  失败阈值不是，`SessionAgent` 又永远传默认值——两条路都堵死。
- 关键认识：「全部失败」按**步**算。一步通常只有一个调用，于是 2 步 = 连续两次失败。
  探索期（`ls` 没建的目录、试包管理器）就是这样，失败是信息不是停滞。
- 改三处：failedLimit 参数化 + 默认 3；`stallDetection = config.stallGuard`；
  设置页加开关（设置 → 自定义 API → 上下文）。
- 没删这条判据：真卡死时（同一条错命令反复调）不拦就是白烧额度。默认开、可关。
- 顺带把「最大迭代」的说明补了一句「那条判据可以在下面关掉」，避免用户以为只能调数字。

## v1.7.6：主题从「几张写死的表」变成「一颗种子算出来」

- 用户要的是「MD3 规范的调色盘主题设置」。落点不是加几套预设配色，而是把
  「种子色 → 色调板 → 角色表」这条链做出来：换一颗色，30 多个角色一起变。
- 色彩空间选了 OKLab/OKLCH，不用 HCT。理由是可以写清的那种：tone 仍按 CIELAB 的 L*，
  角色表能照抄 material-color-utilities；而 OKLab 的转换是闭式的，几十行、无依赖。
  **没有引 material-color-utilities**：它是个 Java 库，为一个配色拉进来不划算，
  而 app 的构建是离线的（verify.sh 带 --offline）。
- 关键取舍：删掉手写的 LightScheme/DarkScheme。两份真值迟早不一致，
  而「我调了这个角色它却没变」是最难查的一类 bug。
- 用 Python 把同一套算法复现了一遍，画成九行 × 深浅两列的色板图肉眼过了一遍。
  单测只能保证「读得清」（对比度），保证不了「好不好看」——这一步抓到赭石种子的
  tertiary 转成了军绿，于是加了「黄绿区再 +60°」的规则。**这是唯一一处偏离规范的地方，
  已经在代码注释与 FIXLOG 里写明理由。**
- 默认值改动：`dynamicColor` 由 true 改 false。开着它的时候调色盘不生效，
  「我选了青色怎么还是灰的」比「我打开发现是蓝的」更糟。壁纸改成色板里的一颗，
  与调色盘互斥——两种来源同时开，用户永远分不清现在生效的是哪个。

## v1.7.7：光标要跟着「这一步说完了」收，不是跟着「下一段开始了」收

- 用户截图：过渡正文下面工具已经在转圈，正文末尾的光标还在闪。
- 根因不是渲染，是**定稿时机**：定稿只挂在 `onStreamRestart` 与整轮收尾上，
  而模型说完过渡话去调工具，这两件事都不发生；下一个 `onStreamRestart` 要等工具跑完。
- 云端为什么没这毛病：`AcpReducer` 处理 `tool_call` 时第一句就 `closeStream()`。
  改法是把同一条规则补到自定义 API 侧——「工具开始 = 前面那段正文结束」。
- 没有借用 `onStreamRestart`：它的语义是「要开始新的一段」，在工具执行前并不成立，
  借来用会让下一个人以为工具之后必定还有正文。加 `onContentEnd`，语义单一。
- 顺序是关键：必须在 `executeTools` **之前**回调，否则工具卡片先出现、正文后定稿，
  时间轴上会出现短暂的「工具在前、正文还在写」。
- 整轮结束时不回调：收尾还要用气泡正文做对账，提前清空会丢最后一段。
- 测试踩坑记一笔：MockWebServer 只有一个队列，工具 exec 请求会把第二轮的帧抢走，
  表现为「HTTP 500」。用 dispatcher 按 path 分流才是对的。

## 2026-12-04 · v1.7.8：把「文件都堆在一层」和「文档一个文件」这两件事收掉

- 用户要求「全面更新项目文档，优化项目结构」，并选了「文档 + data 包分包」这一档
  （另外两档是「只改文档」和「连 3947 行的 BuddyRepository 一起拆」）。
- **分包怎么做的**：`git mv` 保留历史 → 改 `package` 行 → 按「类名 → 包」映射重写全限定引用
  → 给跨包引用补 `import`。中间踩了两个坑：
  1. 第一次按**文件名**建映射，漏了 `Models.kt` 里的 `ChatMessage`、`Conversation`、
     `AppUiState` 等 60 多个类——一个文件可以有多个顶层类，映射要以声明为准；
  2. 顶层**函数与常量**（`parseAskItems`、`TOOL_DETAIL_LIMIT`）原先靠同包可见，
     编译器的第一条错误只报「Unresolved reference」，不告诉你要 import 什么。补完才全绿。
- **doc diff 的可验证性**：这次改动只动了 `package` 与 `import` 两种行，128 个文件、
  494 增 133 删。单测 1527 项与改前完全一致，说明没有行为漂移。
- **文档拆分的判断**：`FIXLOG.md` 237 KB 是单文件上限的实际问题（手机打不开、review 一屏一行）。
  拆成 4 卷时按**位置**切而不是重排——重排 3 847 行的条目边界太容易串行，第一次按行号切
  就切歪了一行（`ViewCompat...` 那句跑到了下一卷开头）。改用文本锚点才准。
- 顺手在三处把「当前版本」的去向统一：README 只留当前版本，历史进 `docs/CHANGELOG.md`，
  每版说明进 `docs/releases/`。三处各写一份是这类项目最常见的失同步来源。
- `docs/ARCHITECTURE.md` 是 1.0.7 的评审稿，**没有重写**——它作为「当时怎么判断的」有价值。
  做的是给每条诊断补「状态（1.7.8）」，文末加进度表，并说明分包为什么没照抄
  `core` / `feature` 命名（这个项目只有一个 `:app`、屏幕之间不共享状态，硬套反而更糊）。


## 2026-12-05 · 停止后状态卡死 / 上限太低 / 消息迟到（1.7.9）

- **15:05** 用户报三件事（两张截图）：①自定义 API 会话手动停止后再发消息，内容在输出但顶部仍是「已停止」、发送按钮灰色；②设置里「最大迭代 / 历史轮数」的上限太低；③报错信息与压缩结果要退出会话再回来才出现在消息列表里。
- **15:10** 定位状态卡死：`stop()` 只 `cancel()`，旧 job 的 `catch (CancellationException)` 与 `finally` 仍会写 `STOPPED` / `sending=false`；`finally` 里还无差别 `customJobs.remove(id)`，晚到时会删掉新一轮的登记。两个 job 抢写同一份 UI 状态。
- **15:12** 首次修复尝试：只在 `customJobs[cid] === selfJob` 时写状态。发现仍有空窗——新一轮从 `sending=true` 到登记 job 之间要拿沙箱、建会话（几百毫秒），此刻表里是空的，旧 job 依然能覆盖 → 改用轮次序号。
- **15:15** 加 `customTurnSerial`（AtomicLong）+ `customTurnLatest`，`stillCurrent()` 先比号再比 job 身份；三处状态写入与 `sending` 清理全部过判断；`finally` 的 remove 也只在登记是自己时才删。改 `customJobs[id] = selfJob`（`coroutineContext.job`，非空类型）。
- **15:20** 定位上限：`AppSettings` 的 setter `coerceIn(1, 200)` / `coerceIn(1, 50)`，设置页输入框 `take(3)` / `take(2)`，两处叠加导致「框里 1200、实际存 200」。抽 `MAX_ITERATIONS_CAP=1000` / `CONTEXT_TURNS_CAP=200` 共用，输入超限即停在限值，说明文字由常量拼。
- **15:26** 定位消息迟到：压缩摘要（`appendSummary`）、「已中断」（`CancellationException` 分支 remember）、失败说明（重试耗尽后 remember）都只写消息流、不经界面；投影层还把「整轮无正文的失败留痕」折进步骤组。三处都补：新增 `onSummary` 回调 → `pushSummaryCard`；收尾 `syncUiFromStore` 与磁盘对账（按 id + 正文去重）；投影让失败留痕（无正文时）与摘要单独露出。
- **15:32** 三变体编译通过；`TimelineProjectionTest` 新增 3 条（失败留痕露出、有正文时不抢最终回答、摘要单独露出），全量单测 1533 通过。
- **15:33** 版本升 1.7.9 / versionCode 65；写 `docs/releases/v1.7.9.md`、CHANGELOG 索引、本卷三条修复记录。
- **15:34** `verify.sh` 全量校验启动（三变体 release + lint + APK 体检 + 签名比对）。

## 2026-12-05 · 长任务最终正文重复 / 只剩一个字（1.7.10）

- **15:52** 用户报：本地 API 会话在长任务输出最终正文时又重复输出，退出重进只剩前面一个字（与 1.7.0 修过的那条同症状）。
- **16:00** 逐层核对：`openAnswer`/`streamingAnswerId`/`reconcileTurnLocal`/`syncUiFromStore` 全都以 `turn` 为键，而 `turnOf` 是「提问条数 - 1」现算。
- **16:05** 找到楔子：`SessionStore.trim`（maxMessages=400）单轮超限时 `while (size > max) removeAt(0)` 会把**本轮提问**删掉 → 之后轮次整体漂移 → 定稿对账捞不到 → 磁盘停在首段增量、界面重复开气泡。1.7.9 把最大迭代放开的背景下更容易撞上。
- **16:10** 改法四处：①`customTurnOf` 开轮定号、整轮不重算；②`trim` 整块丢旧轮次、单轮超限只丢本轮最早过程消息、保住提问与末尾；③流式正文每 250ms/512 字补写磁盘（`saveStreamProgress`）+ `update` 补截断；④`endStreamLocal` 以界面文本为准且空正文跳过判重，`syncUiFromStore` 过滤流式残片。
- **16:18** 顺带修 `SessionStore.append(dedupe=false)`（首段增量撞上一条文本会被整条吞）与 `SessionAgent` 的 `coerceIn(1,200)`（设置已放开 1000，这行没跟）。
- **16:22** 新增 2 条 `SessionStoreTest`；全量单测 1542 通过；`full` 编译通过。
- **16:25** 版本升 1.7.10 / versionCode 66；写 `docs/releases/v1.7.10.md`、CHANGELOG 索引、本卷修复记录。

## 2026-12-05 · 下载没有进度条（1.7.11）

- **19:00** 用户报：下载文件时提示框弹出，但没有进度条，文件能正常下载。
- **19:04** 定位：`WorkspaceScreen` 把 `progress = -1`（不确定）当成 0 传给确定型 `LinearProgressIndicator`，0% 只有同色轨道，视觉上等于没有。
- **19:06** 追到数据层：`SandboxFs.read` 只按 `Content-Length` 算总量，网关 chunked 传输时是 -1，进度一次都不回调。
- **19:10** 改：`totalBytes(contentLength, hint)` 三级兜底（响应头 → `SandboxEntry.size` → 0），下载入口传 `totalHint = entry.size`；界面有长度画确定条 + 百分比，没长度画滚动条。
- **19:16** 新增 1 条 `SandboxFsTest`；全量单测 1545 通过；版本升 1.7.11 / 67。
- **19:18** `verify.sh` 全量校验启动。

## 2026-12-05 · 补充：下载进度条为何「某版本之后才消失」（1.7.11 追记）

- 用户补充：进度条刚加入时是正常的，是某个版本之后才不见的。
- 考证：`git log -S onProgress` / `-S LinearProgressIndicator` 只命中引入提交 `a0d336b`（1.7.0）
  与分包、以及本次修复——读取循环与界面写法在 1.7.10 之前**一行未改**。
- 结论：逻辑没被改坏，是 1.7.6 换 MD3 调色盘后 `secondaryContainer` 与
  `surfaceContainerHighest` 同为 tone 90，0% 的轨道彻底融进卡片；1.7.6 之前手写配色
  明度差更开，同样 0% 还看得见一条浅灰细线。
- 已把这段考证写进 `docs/fixlog/v1.7-current.md` 的 1.7.11 条目。

## 2026-12-06 · 云端会话第一轮后卡在运行中（1.7.12）

- **12:05** 用户报：新开的云端会话第 1 轮答完后一直卡在「运行中」，结束不了、发不了消息。
- **12:08** 逐层排查状态机：`beginTurn` 置 RUNNING；终态只来自 `finishTurn` / `session/endTurn` / `updateState`。
- **12:10** 找到第一处：`finishTurn` 只在 `stopReason` 非空时改状态，空 result 时原地停在 RUNNING（`git blame` 显示自 1.0.10 就这么写，新版网关回空 result 才暴露）。
- **12:12** 第二处：`stop()` 把「写 STOPPED」放在建临时连接、`delay(600)` 之后，连接慢时按钮没反应。
- **12:14** 第三处：`publish()` 用快照的 state 整份覆盖界面，reducer 仍 RUNNING 时会把「已停止」顶回去。
- **12:18** 三处一起改：`finishTurn` 缺 stopReason 按 DONE 收尾；`stop()` 先本地收敛再通知云端；`publish` 保留 STOPPED 不被 RUNNING 覆盖。
- **12:22** 新增 1 条 `AcpReducerTest`；三变体编译通过；全量单测 1548 通过；版本升 1.7.12 / 68。
- **12:24** `verify.sh` 全量通过：三变体 release + lint + APK 体检 + 签名比对，包大小 1818367 / 2965956 / 2965968。
