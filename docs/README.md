# 文档地图

先看这一页，再决定读哪份。**每份文档只回答一类问题**，重复的内容会互相打脸。

## 按你是谁

| 你是谁 | 从哪开始 | 再读 |
|---|---|---|
| 想装来用 | [README](../README.md) 的「功能」与「已构建产物」 | [releases/](releases/) 最近一版 |
| 想改代码 | [README](../README.md) 的「项目结构」 | [ARCHITECTURE.md](ARCHITECTURE.md) → 需要的 [fixlog/](fixlog/) 条目 |
| 用 AI 编码工具 | [AGENTS.md](../AGENTS.md) | 它要求先读的那几节 |
| 想接协议 / 换客户端 | [protocol.md](protocol.md) | — |

## 各文档的职责

| 文档 | 回答什么问题 | 什么时候更新 |
|---|---|---|
| [README.md](../README.md) | 这是什么、能做什么、怎么构建、代码在哪 | 功能变化、目录结构变化、发版 |
| [AGENTS.md](../AGENTS.md) | 协作者（人或 AI）必须遵守的规则、命令、踩过的坑 | 定下新规则、踩新坑 |
| [ARCHITECTURE.md](ARCHITECTURE.md) | 分层怎么切、为什么这么切、下一步该往哪走 | 结构调整（不只是文件移动） |
| [fixlog/](fixlog/README.md) | **这个 bug 是怎么坏的、怎么修的** | 每次修完 bug |
| [SESSIONLOG.md](SESSIONLOG.md) | 当时为什么做这个决定、试过什么又退回 | 有取舍的决策 |
| [PERFLOG.md](PERFLOG.md) | 卡顿的排查路径、热点、改动依据 | 性能相关改动 |
| [protocol.md](protocol.md) | 云端接口、帧格式、字段含义 | 协议层变化 |
| [releases/](releases/) | 这一版用户能感知到什么 | 每个 tag |
| [NOTES.md](NOTES.md) | 1.0.x 时代的调研与待验证项 | **已冻结**，只作历史 |

## 几条不写在别处的约定

1. **release notes 面向用户，fixlog 面向维护者。** 同一件事两边都写，但 release 里写「你能感觉到什么」，
   fixlog 里写「为什么坏、改的哪一行」。不要把 fixlog 整段粘进 Release。
2. **版本号只有一个真源**：`app/build.gradle.kts` 的 `versionName`。文档里出现版本号时，
   要么是历史记录（写清是历史），要么指向那个文件，不要各写一份「当前版本」。
3. **过时的文档比没有文档更糟。** 判断某段结论失效时，宁可在开头加一句「本节停留在 1.x」，
   也不要让它继续以现在的语气陈述。
4. **图片只留需要的**：`ui-wireframe.svg` 是结构说明用的矢量图，`ui-wireframe.png` 是它的位图副本，
   README 引用 svg（缩放不糊）。
