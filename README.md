# 云伴 WorkBuddy · 第三方 Android 客户端

一个直接对接 WorkBuddy 官方云端会话协议的安卓客户端。**它不是把模型能力「反代」成本地 API 的壳子**：每一次对话仍然落在官方的云端沙箱里执行，客户端负责的是登录、ACP 事件流、以及沙箱 `/workspace` 的浏览与取回。

界面与交互参考 [RikkaHub](https://github.com/rikkahub/rikkahub) 的安卓端（Kotlin + Jetpack Compose + Material 3：思考卡片、消息折叠、模型与设置的组织方式），协议层参考 [Wearbuddy](https://github.com/Oride-it/Wearbuddy) 对 WorkBuddy 云端接口的复原。

```
登录（手机号 + 短信）
   └── console 网关（cookie 会话）
         ├── 会话列表 / 新建 / 重命名 / 删除
         ├── 模型列表（ACP session/load 的 availableModels 为主，/console/enterprises/{id}/models 为辅）
         ├── 积分额度（/billing/meter/*）
         └── 会话接入点（link + token）
               ├── ACP 长连接（SSE + JSON-RPC 2.0）→ 流式输出、思考、工具、产物
               └── 沙箱文件网关（49983 端口 / E2B envd）→ /workspace 浏览、预览、上传、下载
```

## 为什么强调「保留云端工作区」

很多第三方客户端只截取了 `session/prompt` 这一层，把 WorkBuddy 当成一个 OpenAI 兼容端点喂给本地 agent，结果丢掉了官方产品的核心语义：

| 反代做法 | 本客户端 |
| --- | --- |
| 只取模型输出，本地执行 | 任务在官方 E2B 沙箱里执行，`cwd=/workspace` |
| 文件落在手机本地 | 产物在沙箱内，可浏览、预览、下载、上传 |
| 状态靠猜（无 stopReason） | 用 `session/endTurn`、`state_update`、`stopReason` 判定 |
| 无 askuser 交互 | 云端提问可直接在会话里回答 |

因此这里维护的是「会话连接 + 沙箱文件系统」两套状态，而不是一次性的 HTTP 调用。

![界面结构线框](docs/ui-wireframe.svg)

> 用 AI 编码工具打开这个仓库时，先读 **[AGENTS.md](AGENTS.md)**：构建命令、版本号规则、
> 以及踩过的坑都在那里。各工具的适配文件（`CLAUDE.md`、`.github/copilot-instructions.md`、
> `.cursor/rules/`）都指向它这一份真源。
>
> 文档很多，但每份只回答一类问题——先看 **[docs/README.md](docs/README.md)** 的文档地图。

## 功能

### 会话与对话

- **登录**：原生 auth-v2 短信链路，SSO 静默续期；凭据（网关 `session` + Keycloak cookie）只存本机。
- **会话**：列表、状态角标、新建、重命名、删除；前台 30 秒轻量对账（按运行态调频）。
- **流式对话**：ACP 流式输出，思考与正文分别增量显示；中间步骤自动归组，最终回答完整保留。
  一段正文写完后光标立刻收掉——模型转去调工具时不留下「工具已经在跑、正文还在写」的错觉。
- **中断与接着做**：任务跑到一半退出应用，重进来能看到已经写下的提问、做过的工具与输出；
  接着发「继续」时，模型上下文里带着「上一步做到哪」的进度记录，不是从零开始猜。
- **提问与确认**：云端停下来问用户时，对话里弹出选择卡片，支持一次多个问题、多选、选项说明和
  「其他（自行输入）」；`allow_once` 这类机器值会翻译成「允许一次 / 总是允许 / 拒绝一次 / 总是拒绝」。
  答过的选择会作为一条用户消息留在对话里。
- **中间步骤折叠**：一轮里的思考、工具调用、过程叙述收进一个摘要行（如「5 个步骤 · 3 次工具调用」）。
  菜单里是**开关**：开启后不仅折叠已有的，之后新产生的步骤也自动折叠；单独展开某一轮只对本次有效。
  用户提问与最终回答始终可见，回答末尾一条分隔线下挂「复制全部」——只挂最终回答、且要等这一轮真正结束
  （还在跑的轮次里最后那句话只是过程叙述，挂上去等于让人复制半截话）。展开按页铺开：先给最近 24 步，
  更早的压成顶部一行按需补出。
- **上下文自动压缩**：三个阈值任一触发就把早期历史压成一份摘要——**轮数**、**估算长度**、
  **模型输出次数**。第三个针对中转站「一个会话最多输出 100 次」这类限制：到点把上下文整段换成摘要、
  计数清零，不触发限流。压缩期间时间轴末尾有一行「正在压缩（N 轮 · 约 X 千字符）」，压完换成摘要卡。
  摘要是一条标了 `summary` 的记录，回放窗口不会把它裁掉。
- **`/compact`**：手动压缩。输入框敲 `/` 会出现提示，发出去不经过模型、不占沙箱，
  历史整段换成一份摘要并清零计数——撞到限流时最省事的一条路。
- **停滞自动停止（可关）**：模型连续几步没有新进展、或连续几步工具调用全部失败时主动收工，
  说明里写清是哪条判据。探索期（`ls` 一个还没建的目录、试哪个包管理器可用）失败是信息不是停滞，
  所以阈值不设成 2，也可以在「设置 → 模型与推理 → 上下文」里整个关掉，只留硬顶。

### 两套引擎

- **云端会话**：扣积分，任务在云端 agent 里跑，对话记录在云端、可跨端回放。
- **本机会话（自定义 API）**：填任意 OpenAI 兼容端点的地址与 Key，由**本机 agent** 推理，
  工具仍通过 envd 在同一会话的云沙箱里执行——不扣积分、不产生云端对话记录。
  两套互不相通：类型在新建时定下，之后不再互转，列表里有「云端 / 本机」标签。
  Key 只存本机，不上传、不写日志、不进工作区。
- **模型管理**：模型不再是字符串，而是条目——可改显示名、标记是否思考模型、单独设思考强度 /
  历史轮数 / 系统提示词（留空跟随全局）。「拉取」只把端点清单放进候选池，勾选的才进「我的模型」；
  重新拉取不会冲掉已有的改名与参数。结构参考 RikkaHub：目录（`/models`）与配置（我的模型）分开。
- **思考强度**：关闭 / 低 / 中 / 高，默认「中」。写法可选「自动 / thinking / enable_thinking /
  reasoning_effort」——各家的开关并不统一（DeepSeek、智谱、Kimi 用 `thinking:{type:enabled}`，
  通义、硅基流动用 `enable_thinking`，OpenAI、xAI 只认 `reasoning_effort`），
  「自动」按接口地址猜，猜错能手改。设置页会实时显示「本次会附加：{...}」，方便核对。
- **提示词片段**：编码规范、项目约定这类内容不必挤进同一个系统提示词框——每条有名字、开关、
  注入位置（系统提示词之前 / 之后 / 每条消息之前）和顺序。全局系统提示词仍然单独设置：
  那是「这次任务的总体要求」，片段是「一批可复用的补充」。
- **本机技能**：一条技能一个目录（`SKILL.md` + 补充文件），支持导入、启停与 `use_skill` 渐进披露
  （系统提示只放名字与描述，模型按需读全文）。技能正文里的相对路径可读，逃出技能目录的一律拒绝。
  与云端技能是两套：云端技能由云端 agent 执行，这里的只在完整版/共存版生效。
- **本机 MCP**：url 型（SSE / streamable HTTP）服务器可桥进本机会话，远端工具与沙箱工具、技能工具
  合并成一张表；连不上时降级为空注册表并把问题写进工具说明，不会炸掉会话。
  卡片上「云端会话 / 本机会话」两个开关独立控制生效范围。stdio 型在 Android 上不可行（要 fork 子进程），直接标注不支持。

### 工作区与命令行

- **工作区**：按官方 E2B envd 协议（Connect RPC `filesystem.Filesystem/ListDir`）浏览沙箱目录，
  支持面包屑、新建文件夹、上传、删除、下载到本机（存到系统公共 Download 文件夹）。
- **附件**：回形针 + 二级菜单，**图片**与**其他文件**分开。图片走 `image/*`，选了读图模型且开关打开时
  直接随消息 `image_url` 发出（不落沙箱、不进工具链），气泡上方按 420px 降采样显示缩略图；
  其他文件先写入 `/workspace/uploads/…` 再把路径交给 agent（失败退回内联内容块）。
  分开的原因很实在：可执行、压缩包这类格式根本没法直发模型，只能进沙箱用工具读。
- **命令行窗口**：聊天页菜单或工作区顶栏进入。能看 agent 跑过的每条命令与完整输出（退出码、耗时、
  stdout/stderr 分色），也能自己敲命令直接在这个会话的沙箱里执行——不经过模型、不消耗积分。
  长命令边跑边出；按停保留已收到的输出；输出按 ANSI 16 色着色；回车重写的进度条不再叠成一行；
  超长输出每次展开 400 行。支持多标签（一个跑构建、一个看日志），切标签不打断在跑的命令。
  输入区带快捷符号键（`/ | $ &`）、`↑`/`↓` 双向翻历史并保留草稿、字号四档、上翻时「最新」浮标回底。
- **预览与产物**：图片、HTML（WebView，关闭 JS）、Markdown、纯文本/代码；其他类型提示下载。
  `agent://` / `file:///workspace|root/` 链接仍会识别并挂到会话上，产物文件统一在工作区查看。

### 外观与设置

- **主题与调色盘**：跟随系统 / 浅色 / 深色。调色盘是 MD3 的做法——**选一颗种子色，整套深浅配色由它算出来**
  （同一色相分 13 级明度，主色、容器、描边各取一级），九个预置种子 + 自定义 `#RRGGBB` +
  Android 12+ 壁纸取色（与调色盘互斥，避免分不清哪个在生效）。下面跟着一块**真实色板预览**：
  直接套一遍生成出来的 `ColorScheme`，看到的颜色就是选完之后的颜色。
- **设置按后端分栏**：首页只放入口与一行摘要，分「账号与额度」「会话引擎」「云端会话」「模型与推理」
  「通用」「其他」六栏。分栏主线是能力归属——技能、连接器、MCP 只随云端会话下发，
  端点、模型、提示词片段只作用于本机会话，两边都生效的（主题、折叠、回车发送）才进「通用」。
- **账号与额度**：首页第一栏是账号行（头像首字 + 昵称 + 脱敏手机号）、积分余额与等级、连续签到与签到按钮；
  二级页只放首页放不下的：多账号切换与删除、完整套餐额度（含有效期）、云端环境。
- **关于与更新**：版本号、档位、仓库入口，以及「检查更新」——直接读 GitHub Releases 比对版本
  （逐段按数字比，`1.0.10 > 1.0.9`），**按当前档位挑包**：基础版拿 `-base-`、共存版拿 `-plus-`、
  完整版拿不带中缀的那个。三个包同一把正式签名，各自覆盖升级都成立。
  网络不通时明确显示「检查失败」，不会伪装成「已是最新」。

## 三个发行包

同一份代码出三个包，桌面上都叫「云伴 WorkBuddy」。当前版本 **1.7.8**（versionCode 64）。
版本历史与每版要点见 **[docs/CHANGELOG.md](docs/CHANGELOG.md)**。

| 包 | 包名 | 包含 | 装法 |
|---|---|---|---|
| 基础版 | `cn.cloudbuddy.app` | 只有云端模型 | 与完整版**互斥**，可互相覆盖 |
| 完整版 | `cn.cloudbuddy.app` | 云端 + 本机 agent + 第三方 OpenAI 兼容 API + 终端命令行 | 装上就是基础版的升级，登录态与设置原样保留 |
| 共存版 | `cn.cloudbuddy.app.plus` | 内容同完整版 | 包名不同，可与上面两个**同时安装** |

基础版与完整版共用上游包名，所以是「同一个应用的两个档位」，覆盖安装不会新建图标、不丢数据；
共存版换包名，给「基础版留着、再装一个完整版」的人用，代价是要重新登录。
本机 agent、第三方 API、终端命令行**只在完整版与共存版里**——不是隐藏入口，而是依赖图与 dex 里都不存在。
三个包都开了 R8（`isMinifyEnabled` + `isShrinkResources`），基础版约 1.8 MB、完整版/共存版约 2.9 MB。

4096 位 RSA 正式密钥签名，有效期到 2054 年；覆盖安装要求签名一致，
若上游原版用的是别的密钥，第一次覆盖需先卸载。签名指纹（后续版本必须一致）：

```
SHA-256  59:29:B6:F4:7F:2B:C4:6F:B9:F5:4B:2F:15:BD:42:C4
         37:55:81:76:06:38:C0:66:49:93:B8:4A:2B:46:8F:90
```

签名密钥不进仓库：本地从 `local.properties` 读，CI 从 Actions Secrets 还原成文件后构建，
跑完随 runner 销毁。安装包从 [Releases](https://github.com/silverwolf-lv9999/CloudBuddy/releases) 下载，
仓库不保存 APK（`dist/` 在 `.gitignore` 里）。

## 构建与校验

要求 JDK 17+、Android SDK（compileSdk 35、build-tools 35.0.0）。

```bash
git clone https://github.com/silverwolf-lv9999/CloudBuddy.git
cd CloudBuddy

# local.properties
sdk.dir=/path/to/android-sdk

./gradlew :app:assembleDebug      # 产物 app/build/outputs/apk/debug/app-debug.apk
bash scripts/verify.sh            # 交付前唯一校验入口，见下
```

`scripts/verify.sh` 是交付前的唯一入口，任一环节失败非 0 退出：

1. 三变体编译（base / full / plus）；
2. 三变体 JVM 单测（当前 1527 项）；
3. 三变体 lint（当前 0 error）；
4. 沙箱脚本冒烟——把嵌在 Kotlin 里的 6 个 python 脚本抽出来用真 python3 跑一遍；
5. 正式包构建 + `aapt2 dump badging` + `apksigner verify` 体检，归档到 `dist/CloudBuddy-<版本>-release.apk`。

加 `--debug` 出 debug 包，`--base` / `--full` / `--plus` 只出某一档。签名凭据从 `local.properties` 读
（`release.storeFile` / `release.storePassword` / `release.keyAlias` / `release.keyPassword`），
**密钥和密码都不入库**。没有这四项时 release 构建直接失败——这是有意的，不给出一个用 debug key 签的「正式版」。

依赖源默认走阿里云镜像（`settings.gradle.kts`），`verify.sh` 以 `--offline` 跑，依赖需先在本地缓好。

## 项目结构

单模块 `:app`，38 000 行 Kotlin、154 个文件。`main` 放通用代码，`full` / `base` 是档位差异源集。

```
app/src/
├── main/java/cn/cloudbuddy/app/
│   ├── BuddyApp.kt / MainActivity.kt     应用装配、根导航（tab + 预览栈）
│   ├── data/
│   │   ├── BuddyRepository.kt            编排层：会话 / 工作区 / 本机会话的唯一入口（3.9k 行）
│   │   ├── agent/                        agent 契约、ACP 连接与事件归约、历史派生、
│   │   │                                 压缩策略与计时、去重判据
│   │   ├── session/                      会话落盘、备份导入导出、命令日志
│   │   ├── sandbox/                      路径规范化、文件网关、命令执行、ANSI 着色
│   │   ├── settings/                     偏好、模型与候选池、提示词片段、MCP、待办、档位
│   │   ├── skill/                        技能库与 SKILL.md 解析
│   │   ├── net/                          HTTP 与 cookie、各业务 API、端点探测、更新检查
│   │   ├── model/                        ChatMessage / 会话 / 附件等纯数据与注册表
│   │   └── util/                         提问解析、附件提示词、下载命名
│   └── ui/
│       ├── theme/                        MD3 调色盘：OKLCH → 色调板 → 30 多个角色
│       ├── components/
│       │   ├── Timeline.kt               消息 → 渲染项投影、按轮开窗、步骤分页
│       │   ├── ChatParts.kt              气泡、折叠组、思考卡、工具行、摘要卡
│       │   ├── ChainOfThought.kt         步骤行布局（图标槽 / 连线 / 展开动画）
│       │   ├── Markdown.kt               增量解析 + 渲染（链接色取主题）
│       │   ├── ToolKind.kt               工具名 → 类别（读/写/运行/搜索…）
│       │   └── AbilityTags.kt / DataTable.kt / Downloader.kt / ProviderManager.kt / SkillSections.kt
│       └── screens/                      登录 / 会话 / 对话 / 工作区 / 预览 / 设置
│           └── settings/                 二级页：通用与主题、提示词、本机技能、备份
├── full/java/…/data/                     本机会话：SessionAgent（工具循环）、流式客户端、
│   ├── agent/                            11 个工具、工具注册表、停滞判定、MCP 桥
│   └── …                                 Responses / Chat Completions 两种协议适配
├── base/java/…/                          基础版：AgentRuntime 的空实现、终端占位
└── test / testFull/                      1527 项纯 JVM 单测（不需要设备）
```

几条阅读顺序上的提示：

- **改聊天界面**去 `ui/components`，别去 `ui/screens`——screen 只负责拼装与事件转发；
- **改协议**从 `data/agent/AcpReducer`（事件 → 消息）和 `full/.../ChatStream`（SSE 帧）两头看；
- **改工具**只动 `full/.../agent/`，`base` 变体里没有这些文件，所以基础版的 dex 里也不会有；
- `BuddyRepository` 仍是跨领域的门面，拆分路线见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。

## 已知限制

1. **沙箱目录枚举按官方协议实现**：`POST {fileEndpoint}/filesystem.Filesystem/ListDir`（Connect RPC，`depth=1`），
   建目录/删除走 `MakeDir` / `Remove`，单文件读写走 `/files?path=...&username=user`。
   客户端保留少量兼容候选，并在 401/403/404 时自动重新拉取接入点重试一次——沙箱过期后旧的 49983 网关会失效，
   这是官方客户端的恢复方式。工作区错误页会显示每个候选的状态码与当前网关地址，方便定位。
2. **模型列表三路兜底**：ACP `session/load` → console `/models` → 官方默认模型。若账号返回结构变了，
   可在「模型与推理」里手动填模型 ID，或点「拉取模型」从端点取一次列表。
3. HTML 预览出于安全考虑关闭了 JavaScript。
4. 只使用个人账号的手机号登录，未实现企业 SSO / 企微登录。
5. 未实现云文档（spaces / tdocs）、插件市场、自动化等周边模块——它们与「会话 + 沙箱」主线无关。
   命令行窗口同理是一条 `sh -c` 通道（`stdin: false`），**不支持交互式命令**（`vim`、`top`、
   需要输入密码的 `sudo`），跑这类命令会挂到超时。
6. **本机 agent 的边界**：推理与工具循环都在本机（自研 SSE 层 + 自研循环），工具调用仍打到本会话的云沙箱。
   工具共 11 个，全部走 `sh -c` 或沙箱里的 `python3`：

   | 类别 | 工具 |
   |---|---|
   | 命令 | `run_shell` |
   | 读 | `read_file`（可按行分段）· `list_dir` · `tree` · `grep` · `find` |
   | 写 | `write_file` · `append_file`（分段写长文件）· `edit_file`（精确替换）· `multi_edit`（一次改多处） |
   | 计划 | `todo_write`（多步任务清单，会进系统提示） |

   框架层的能力：工具参数**宽容解析**（模型把真换行塞进 JSON、或输出被截断时能识别并给可执行的替代做法，
   而不是笼统报「缺少参数」）；停止条件按**有没有新进展**判定，不靠固定步数（长任务不会被误杀，
   原地打转会被提前停下），且可以整个关掉；工具失败标成失败而不是「已完成」。

   两个与云端沙箱直接相关的约束：命令走 `sh -c`，整条命令是单个 argv 参数，Linux 上限 128 KB，
   所以大文件按段分多次写；`grep` 用 `-E`（ERE），因为模型给的正则几乎总按 ERE 写。

   不接管云端提问卡片（AskUser）——那个交互只属于云端 agent。图片在开启「读图」且端点支持多模态时
   随消息直发，否则写进沙箱 `uploads/` 把路径交给模型。每个模型的实际能力取决于你填的端点：
   不支持 function calling 的模型用不了工具。

## 文档

| 想知道 | 看 |
|---|---|
| 每版改了什么 | [docs/CHANGELOG.md](docs/CHANGELOG.md) |
| 某个 bug 怎么坏的、怎么修的 | [docs/fixlog/](docs/fixlog/README.md) |
| 分层为什么这么切、下一步往哪走 | [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) |
| 协作规则与踩过的坑 | [AGENTS.md](AGENTS.md) |
| 云端接口与帧格式 | [docs/protocol.md](docs/protocol.md) |
| 性能排查 | [docs/PERFLOG.md](docs/PERFLOG.md) |
| 决策过程（为什么试了又退） | [docs/SESSIONLOG.md](docs/SESSIONLOG.md) |
| 全部文档的地图 | [docs/README.md](docs/README.md) |

## 合规

- 仅供个人学习与自己账号的客户端替换使用；请遵守 WorkBuddy 的服务条款。
- 不内置任何账号、密钥或代理服务；不收集、不上报用户数据。
- 登录凭据仅保存在应用私有目录（SharedPreferences），退出登录即清除。

## 许可

GPL-3.0。本项目的本地 Agent 框架移植自同为 GPL-3.0 的
[DSH-Watch](https://github.com/dsdzm/DSH-Watch)，按该许可证要求保留原始版权声明，
详见 [NOTICE](NOTICE)。1.6.x 及更早版本以 MIT 分发。
