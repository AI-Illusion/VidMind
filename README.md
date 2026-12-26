<h1 align="center">VidMind</h1>

<p align="center">
  <strong>长视频多模态分析与跨视频知识库（Video Agent）平台</strong><br>
  支持大文件断点续传与在线视频链接导入、Java 21 虚拟线程并发多模态解析、自主工具调用图文笔记生成、章节定向修订与跨视频 RAG 问答。
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Java-21-E76F00?style=flat-square" alt="Java 21">
  <img src="https://img.shields.io/badge/Spring%20Boot-3.5.9-6DB33F?style=flat-square" alt="Spring Boot 3.5.9">
  <img src="https://img.shields.io/badge/Vue-3-42B883?style=flat-square" alt="Vue 3">
  <img src="https://img.shields.io/badge/Qdrant-Vector%20RAG-DC244C?style=flat-square" alt="Qdrant">
  <img src="https://img.shields.io/badge/LangChain4j-Agent-20232A?style=flat-square" alt="LangChain4j">
  <a href="./LICENSE"><img src="https://img.shields.io/badge/License-MIT-22c55e?style=flat-square" alt="MIT License"></a>
</p>

---

## 核心功能

### 1. 视频接入、断点续传与资源去重
- **大文件分片上传**：支持 5 MiB 并发分片上传、指数退避重试与断点续传；MySQL 持久化分片摘要与完成状态，Redis 缓存上传元信息，Redisson 读写锁隔离分片写入与合并操作。
- **内容校验与物理去重**：分别校验分片清单指纹与整文件 SHA-256 摘要，相同视频内容通过资产引用计数复用物理存储对象，删除记录时保障引用安全。
- **在线链接导入**：支持通过 `yt-dlp` 导入在线视频链接，任务状态持久化在 MySQL，支持超时接管与失败自动重试（最多 3 次）。
- **媒体预览与导出**：提供基于 MinIO 预签名链接的原视频播放、全量语音转写提取以及 MP3 音频流式转码下载。

### 2. Java 21 虚拟线程并发多模态解析
- **受控并发预处理**：使用 `Executors.newVirtualThreadPerTaskExecutor()` 与 `Semaphore` 控制并发度，并行完成 **60s 切片语音转写（`qwen3-asr-flash`）**、**画面抽帧与 OCR（`qwen-vl-ocr` / 本地 Tesseract）** 以及 **主题摘要与 1024 维向量化**。
- **视觉去重与降级**：抽帧阶段先通过 dHash 感知哈希过滤高度重复画面，再分发云端 OCR；本地 Tesseract 模式下自动串行执行以控制 CPU 占用。
- **动态语义分段**：结合语音停顿、相邻文本重合度与画面变化动态划分主题分块，保留相邻上下文重叠，不以固定时长硬切分知识点。
- **上下文透传**：显式封装超时预算（`AgentExecutionBudget`）、执行遥测（`AgentTelemetry`）与 W3C MDC 链路追踪（`TraceScope`），跨虚拟线程完整透传。

### 3. 自主工具调用 Video Agent 与文稿工作台
- **有界自主工具循环**：主模型围绕用户目标自主选择下一步行动，内置 12 项工具，覆盖全片目录浏览（`getVideoOverview`）、证据检索（`searchEvidence`）、时间轴精读（`readTimeline`）、单帧与短片画面回看（`inspectFrame` / `inspectClip`）、双路并行子问题调研（`delegateResearch`）、保存发现（`saveFinding`）、按知识点撰稿（`writeSection`）、章节阅读（`readSection`）、独立语义审阅（`reviewSection`）、局部重写（`reviseSection`）与成稿发布（`finish`）。
- **结构化图文笔记与双模式**：提供 **「图文精讲」**（按视频内容类型自适应学习讲义或影视/纪录片精讲）与 **「极速概览」**（高密度重点、关键时间线与待办）两种模式，支持留空直提交、快捷方向胶囊、动态预签名关键帧插图（`[[frame:MM:SS|说明]]`）与 KaTeX 数学公式渲染。
- **文稿历史与定向修订**：每步持久化工作记忆与章节 Checkpoint；支持查看并导出最近 30 份历史文稿，支持针对**全文或指定单个章节**提交 1～5 条修订要求重新执行，不误改无关章节。
- **互动溯源与执行预算**：支持单视频证据检索与原文展开、点击时间戳跳转原片画面、基于视频内容的多轮追问与用户反馈评分；通过最大决策次数、时长、Token 与费用预算共同约束执行边界。

### 4. 多路混合检索与跨视频知识库问答（Multi-Video RAG）
- **三路混合排序**：基于 Qdrant（`text-embedding-v4` 1024 维 Cosine）实现多视频联合语义检索（`mediaId match.any`），结合 **Dense 向量 + BM25 文本检索 + 画面 OCR** 三路 RRF 融合排序与单视频结果多样性上限。
- **多轮补证与故障降级**：问答过程支持按需补充检索跨视频证据；当 Qdrant 不可用时自动降级至本地余弦相似度检索。
- **多租户权限隔离**：所有检索、问答与工具调用严格校验登录用户对目标 `mediaIds` 的归属（越权返回 HTTP 403），回答附带 `[视频名 · MM:SS]` 溯源卡片，点击可一键切换并跳转到对应视频时间点。

### 5. 高可靠异步调度、幂等治理与限流
- **异步消息与执行隔离**：分析任务通过 MySQL 待投递表与 RocketMQ 异步解耦执行，消费重试采用执行序号防并发覆盖，异常任务支持死信追踪与重放。
- **分层幂等与三级限流**：提交分析支持客户端 `requestId` 幂等去重（7 天内同参数返回原 `X-Run-Id`，同编号改参数返回 409）；采用 Redis Lua 原子令牌桶实现用户级、全局级与模型调用级独立限流。
- **实时 SSE 进度与断线回放**：通过 SSE 实时推送 Agent 工具调用步骤与执行阶段，支持断线自动重连并携带 `after` 序号增量回放最近事件，最终状态以持久快照为准。

---

## 系统架构流程

```mermaid
flowchart LR
    U[Vue 3 Web 工作台] -->|分片上传 / 链接导入| API[Spring Boot API]
    API -->|任务持久化 + 投递| MQ[RocketMQ]
    MQ --> W[异步分析 Worker]
    W -->|虚拟线程并发 ASR| ASR[qwen3-asr-flash]
    W -->|dHash 去重 + 虚拟线程 OCR| OCR[qwen-vl-ocr / Tesseract]
    ASR --> CTX[时序多模态 VideoContext]
    OCR --> CTX
    CTX -->|动态语义分段 + 向量化| QD[(Qdrant 1024维向量库)]
    CTX --> LOOP[有界自主 Agent 工具循环]
    LOOP <-->|RRF 多路检索 / 画面回看| QD
    LOOP -->|Checkpoint / 文稿版本落库| DB[(MySQL + Redis + MinIO)]
    U -->|SSE 工具进度 / 图文精讲 / 定向修订| API
    U -->|跨视频知识库 Multi-Video RAG| KB[CrossVideoKnowledgeService]
    KB -->|归属权限校验 + match.any| QD
```

---

## 技术栈

| 模块 | 核心技术 |
| :--- | :--- |
| 前端 | Vue 3、Vite、SSE、Marked、KaTeX |
| 后端服务 | Java 21（虚拟线程）、Spring Boot 3.5.9、Undertow、MyBatis-Plus、Flyway |
| 中间件与存储 | MySQL 8、Redis 7.4、Redisson、RocketMQ 5.3.4、MinIO、Qdrant |
| 多模态与 Agent | LangChain4j、DeepSeek、Qwen ASR / OCR / Embedding、FFmpeg、Tesseract、yt-dlp |

---

## 目录结构

```text
VidMind/
├── server/              # Spring Boot 后端、Video Agent 与跨视频 RAG
├── client/              # Vue 3 Web 工作台
├── infra/               # 前后端与 MinIO 容器构建及 Nginx 代理配置
├── rocketmq/            # RocketMQ Broker 配置
├── ops/                 # Prometheus 监控告警规则
├── scripts/             # 本地环境启动与集成测试脚本
├── docker-compose.yml   # 全栈容器编排文件
├── DOCKER.md            # Docker 一键启动与部署说明
└── .env.example         # 环境变量配置模板
```

---

## 快速启动

### 方式一：Docker 全栈部署（推荐）

参考 [DOCKER.md](./DOCKER.md)，准备好 `.env` 后即可通过 Docker Compose 或根目录脚本一键构建并启动全套服务，启动完成后访问 `http://localhost:5173`。

### 方式二：本地源码调试

#### 前置依赖
- JDK 21、Node.js 22.12+、Docker Compose v2
- `ffmpeg` / `ffprobe`；如需本地 OCR 安装 `tesseract`（含 `chi_sim`、`eng`）；如需在线视频链接导入安装 `yt-dlp`

#### 1. 配置环境变量

```bash
cp .env.example .env
```

在 `.env` 中填入数据库、Redis、MinIO、Qdrant 凭据以及模型 API Key（`.env` 已在 `.gitignore` 中忽略，切勿提交至远程仓库）。

#### 2. 启动基础中间件

```bash
docker compose --env-file .env up -d mysql redis minio qdrant rmqnamesrv rmqbroker
```

#### 3. 启动后端服务

```bash
cd server
./mvnw spring-boot:run
```

检查服务状态：`GET http://localhost:9090/health` 返回 `UP`，`GET http://localhost:9090/ready` 返回 `READY`（如自定义了 `SERVER_PORT` 请替换为对应端口）。

#### 4. 启动前端工作台

```bash
cd client
npm ci
npm run dev
```

访问 `http://localhost:5173`。

---

## 自动化测试

```bash
# 后端单测、ArchUnit 架构约束与代码格式检查
cd server && ./mvnw -B spotless:apply test

# 前端格式检查、单测与生产构建
cd client && npm run format:check && npm test && npm run build
```

---

## License

本项目基于 [MIT License](./LICENSE) 开源。
