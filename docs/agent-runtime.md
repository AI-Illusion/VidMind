# VidMind 的 Video Agent 怎样工作

以「比较视频前后两次对线程的讲解，并给出原片依据」为例。难点在于讲者可能在片尾纠正前面的说法。模型需要多次查证，用户也可能在写到一半时追加要求。VidMind 让模型选择下一步，让 Java 代码负责校验引用、控制写入顺序和提交结果。

设计借鉴 [Pi Agent Core 的上下文转换、工具调用与事件流](https://github.com/badlogic/pi-mono/blob/main/packages/agent/README.md)。项目沿用 Java 21、Spring Boot 和 LangChain4j。模型适配器仍使用 LangChain4j 的工具描述，Agent 通过自己的接口调用它。

## 一轮决策

从 [AgentLoopService.investigate](../server/src/main/java/com/example/server/service/AgentLoopService.java) 的循环读起。一次模型决策可能包含多个工具步骤。历史记录按步骤编号，不能把步骤数当成模型调用次数。

```mermaid
flowchart TD
  A["读取视频目录和草稿"] --> P{"新建笔记且没有检查点？"}
  P -->|是| Q["规划主题与证据范围，校验并保存大纲"]
  P -->|否| B["合并用户补充要求，按预算组装上下文"]
  Q --> B
  B --> C["AgentModel.decide"]
  C -->|查询或写作| D["AgentToolBatch 分组执行"]
  D --> E["按原顺序记录结果，保存检查点，发送进度"]
  E --> B
  C -->|单独交付| F{"任务完成且符合修订范围？"}
  F -->|否| E
  F -->|是| I["核对章与引文，按来源编号校正顺序"]
  I --> G["发布事务再次检查用户要求"]
  G -->|要求有变| E
  G -->|一致| H["保存最终文稿"]
```

图中展示完整分析的写作流程。追问与它共用模型、视频索引和查证能力，单独限制工具和执行时间。

| 关注点 | 代码入口 | 关键约束 |
| --- | --- | --- |
| 模型调用 | [AgentModel](../server/src/main/java/com/example/server/service/AgentModel.java) · [DeepSeekUtils](../server/src/main/java/com/example/server/utils/DeepSeekUtils.java) | 支持普通决策、流式决策、摘要、复核和概览。测试可以给定一串决策，复现执行顺序 |
| 长视频上下文 | [AgentPrompt](../server/src/main/java/com/example/server/service/AgentPrompt.java) · [AgentWorkingMemory](../server/src/main/java/com/example/server/service/AgentWorkingMemory.java) | 从笔记生成本轮输入。可重新读取的原文优先移出窗口，按步号回查完整结果 |
| 工具 | [AgentTools](../server/src/main/java/com/example/server/service/AgentTools.java) · [AgentToolBatch](../server/src/main/java/com/example/server/service/AgentToolBatch.java) | 每个工具一起注册参数、处理函数和执行方式。连续独立读取可并发，遇到写入先合并此前的结果 |
| 证据与修订 | [EvidenceIndex](../server/src/main/java/com/example/server/service/EvidenceIndex.java) · [SectionEditor](../server/src/main/java/com/example/server/service/SectionEditor.java) | 用句子或画面编号绑定来源和时间。局部替换要求原文唯一匹配。引用存在性校验无法证明论点正确 |
| 发布与恢复 | [AgentPublication](../server/src/main/java/com/example/server/service/AgentPublication.java) · [AgentCheckpointService](../server/src/main/java/com/example/server/service/AgentCheckpointService.java) | 校验未完成任务和修订范围。发布事务调用 `AnalysisRuns.seal()`，防止遗漏决策期间到达的补充要求 |

### 一键生成笔记

1. **规划**　[NotePlanner](../server/src/main/java/com/example/server/service/NotePlanner.java) 把视频目录编号为 D1、D2 等，保留它们到原片段 E1、E2 等的映射。一次工具调用给出章标题、小节要点和来源。默认全片目标检查所有目录项，指定范围的笔记只选相关项。目录过长时将相邻项合为最多 48 组，按组抽样。覆盖检查只说明原片范围已分配，不能保证每个知识点都写进了正文。
2. **写作**　大纲保存在 `AgentNotebook.tasks`，每章有固定 ID。程序把当前章的原文与画面编号送入工作区。写入时检查章节 ID、标题和来源，正文与完成状态在同一检查点保存。恢复时从第一个未完成章节继续。即使上下文压缩，章节与证据范围也仍在。
3. **审阅**　[NoteWriting](../server/src/main/java/com/example/server/service/NoteWriting.java) 列出已写小节与尚无直接引用的范围。模型可以回查、修订或补章。程序核对每章都有正文和本章来源的引文，再由 [NoteRenderer](../server/src/main/java/com/example/server/service/NoteRenderer.java) 统一编号，最多三级正文标题。明确的用法、步骤、例题顺序优先于调查顺序。交付时不再调用模型重排这份大纲。

**出错时**　大纲结构无效时带上具体缺陷重新规划一次。仍无效则按原片顺序分组，在写作时补足标题。耗时、错误类型和修复结果可从 `NOTE_PLAN`、`notePlanError.*`、`notePlanRepaired`、`notePlanFallbacks` 查看。单次运行最多 16 章，每章最多 5 轮决策，前 3 轮允许取证，写入失败优先纠正本章。无法完成时保留草稿，不把缺章的笔记标为完成。审阅允许局部修改和最多两次补章，新章节仍计入总数。暂停、取消和资源耗尽仍服从外层控制。

**其他请求**　普通问题继续使用原有工具循环。无预设大纲的多章结果仍可由 [NoteOutline](../server/src/main/java/com/example/server/service/NoteOutline.java) 建议分组。指定章节修订只修改该章，旧稿和手工编辑内容不会被新规划覆盖。

### 追问怎样尽快回答

[FollowUpAgent](../server/src/main/java/com/example/server/service/FollowUpAgent.java) 只读已有材料。比如用户问「为什么这两条直线只有一个交点」，先读当前笔记和最近 5 轮对话。笔记超过 8,000 字符时保留前 5,000 和后 3,000，并标明省略。材料充分就直接回答。

需要查证时，先检索本视频一次，再按需读一个命中片段或核对一帧画面。没有分块缓存时直接检索已有转写和画面文字。每轮最多执行一个工具，不写章节，不扫视频片段。最多调用对话模型 4 轮，最后一轮只回答。执行上限 60 秒，剩余 12 秒内停止发起新的工具调用。检索和视觉模型按需调用，共用时间预算。

网页通过 `POST /analysis/follow-up/stream` 接收阶段和回答片段，支持随时停止。收到完整结果后才追加到页面。后端只把生成完整的问答写入该视频与目标的对话历史，保留最近 10 轮，7 天过期。追问不会覆盖原文稿。

### 长任务怎样控制上下文

- **会话**由 [AgentSession](../server/src/main/java/com/example/server/service/AgentSession.java) 管理。按任务恢复草稿、合并用户补充要求，并把每轮决策和工具原文留在历史里。
- **工作记忆**由 [AgentWorkingMemory](../server/src/main/java/com/example/server/service/AgentWorkingMemory.java) 生成。每轮保留目标、修订范围、任务、章节索引和阅读进度，按剩余空间展示摘要、近期发现和工具结果。回查旧资料可用 `readHistory` 读指定步骤，或用 `searchHistory` 查找步号。
- **压缩**由 [AgentCompaction](../server/src/main/java/com/example/server/service/AgentCompaction.java) 控制。按整个窗口估算输入占比，包含模型系统提示、工具定义和本轮上下文。超过 70% 时先移出能回查的旧资料。仍超过 85% 时，保留最近的结果，仅对移出的语义内容尝试生成增量摘要。摘要服务不可用时采用本地裁剪，取消和预算中止仍会生效。

例如窗口为 10,000 Token，本轮输入估算为 9,000。先移出 2,500 Token 的旧原文页，剩下约 6,500 即可直接决策。原文仍能通过步号调取。若固定内容过大，无法为工作记忆预留 1,024 Token，循环会停止并保留上次检查点。

Flyway V11 为 `agent_history` 增加可空的 `turn_message`。每轮首个提交的工具步骤记录目标、累计补充要求和模型决策，同轮后续步骤只存工具结果。旧记录的该字段为空。最终交付仍按原有发布事务保存，历史查询只访问当前会话已提交的步骤。

### 为什么不把所有工具一起并发

两个独立的 `readEvidence` 可以共享草稿快照，在虚拟线程中执行，按模型给出的原顺序写入历史。并行组通过进程内的 4 个信号量许可限制并发量。遇到 `reviseSection`，后面的读取必须看到写入后的草稿。前序写入失败时拦截同批后续写入，独立读取仍可继续。

例如以下四步属于同一轮模型回复。

```text
writeSection("初稿") → readSection("jvm") → reviseSection("新稿") → readSection("jvm")
```

原先整批调用做一次去重，最后一次读会消失。现在每次执行串行操作都会清空本批次已读集合，两次读分别得到初稿和新稿。相同写入在该批次内仍只执行一次。

### 新增工具时怎样选择

- `CACHED_READ` 用于会话内可以复用的视频查询。缓存保留完整结果，分页时再裁剪。
- `LIVE_READ` 用于章节、结论和历史。每次从当前快照或历史存储读取，避免用草稿哈希值判断内容是否相同。
- `SERIAL` 用于写入、复核与扩展。简单的只读草稿检查可实现 [AgentExtension](../server/src/main/java/com/example/server/service/AgentExtension.java) 并注册为 Spring Bean。扩展默认串行，名称不能覆盖内置工具或控制消息。能改稿的内置工具还需经过 `AgentNotebook` 的修订范围校验。

## 面试时可以现场演示什么

在项目根目录用 PowerShell 执行以下命令。需要 JDK 21 和 Maven 依赖，模型与持久化服务由测试替身提供。

```powershell
Set-Location server
.\mvnw.cmd "-Dtest=AgentRuntimeTest,AgentContextTest" test
```

打开 [AgentRuntimeTest](../server/src/test/java/com/example/server/service/AgentRuntimeTest.java) 选一个场景讲清输入、错误结果和断言。

1. **同批读写**。在 `sameReadAfterAWriteInOneBatchSeesTheUpdatedSection` 中，展示重复调用如何合并，再看两次历史记录里的正文。
2. **发布冲突**。在 `steeringDuringPublicationReturnsToTheLoopWithoutLosingDraft` 中，第一次提交模拟用户追加要求。模型接收反馈后修改原章，第二次提交成功。该用例覆盖循环对冲突的响应，数据库锁与事务需另做集成验证。
3. **压缩后恢复**。在 `repeatedBatchSurvivesCompactionButDoesNotResetStallCounter` 中，展示阅读进度如何跨压缩保留，以及系统如何识别重复调查。

简历可写成「重构 Java 视频分析 Agent，将模型决策、工具调度和证据校验分离。基于虚拟线程并行读取证据，按调用顺序提交检查点，修复同批修订后重读被错误去重的问题。」如要补充性能数据，可在同一视频、模型与并发配置下测量耗时和 Token 用量，并单独报告引用核对结果。
