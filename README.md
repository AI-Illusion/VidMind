<h1 align="center">VidMind</h1>

<p align="center">
  <strong>长视频多模态分析与跨视频知识库（Video Agent）平台</strong><br>
  支持大文件断点续传与在线视频链接导入、Java 21 虚拟线程并发解析、图文精讲学习笔记生成、证据核验与跨视频 RAG 问答。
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

## 核心亮点

### 1. Java 21 虚拟线程受控并发提速
- 针对长视频多模态预处理耗时瓶颈，使用 `Executors.newVirtualThreadPerTaskExecutor()` + `Semaphore` 受控并发，并行处理 **ASR 60s 音频切片**、**云端视觉 OCR（`qwen-vl-ocr`）+ MinIO 上传** 以及 **5 分钟分段摘要 + 1024 维向量化**。
- 视觉抽帧先做低成本 dHash 感知哈希前置去重再分发云端 OCR；本地 Tesseract 模式自动降级串行避免 CPU 争抢。
- 显式封装任务超时预算（`AgentExecutionBudget`）、指标链路（`AgentTelemetry`）与 W3C MDC（`TraceScope`）跨虚拟线程透传，杜绝 `ThreadLocal` 丢失导致的超时失效或日志断链。

### 2. 跨视频知识库问答（Multi-Video RAG）
- 基于 Qdrant（`text-embedding-v4` 1024 维 Cosine）实现多视频联合语义检索（`mediaId match.any`），融合**语义向量 + 文本关键词 + 画面 OCR** 三路打分与单视频结果多样性上限。
- 严格先按登录用户校验 `mediaIds` 归属（越权返回 HTTP 403）再访问向量库与模型；Qdrant 故障时自动降级本地余弦检索。
- 前端支持自由勾选多视频范围提问，输出带 `[视频名 · MM:SS]` 溯源引用的 Markdown / KaTeX 回答，点击证据卡片直接切换并跳转到对应视频播放时间戳。

### 3. 多模态融合与图文精讲学习笔记
- 异构模型协同：`qwen3-asr-flash`（语音转写）+ `qwen-vl-ocr` / 本地 Tesseract（板书与 PPT 文字提取）+ `DeepSeek` 推理模型（规划、生成与核验）。
- 支持动态预签名关键帧插图（`[[frame:MM:SS|说明]]` 实时解析为可点击跳转的原片画面卡片）与安全 KaTeX 数学公式渲染。
- 前端与扩展采用精简双模式直达：**「图文精讲」（默认，按视频内容类型自适应学习讲义或影视/纪录片精讲并自动隐藏空段落）** 与 **「极速概览」（高密度重点、时间线与待办）**，支持留空直提交、动态快捷方向胶囊，并保留后端多模式注册表与路由兼容接口。

### 4. 文档优先 Planner-Executor-Critic 闭环核验
- **目录规划（Planner）**：直接基于全片 5 分钟分层目录判定视频题材（`TUTORIAL / NARRATIVE / CONVERSATION / PRACTICAL`）与分析范围，按真实话题自然切分不定长章节蓝图（带随视频时长动态计算的防失控上限）。
- **分章并发撰稿（Executor）**：按章节精准加载 60 秒原始证据，通过 Java 21 虚拟线程并发流式生成图文正文与同源事实锚点；正文底部按题材按需附高频易错点与自测题，时间线与原始证据清单统一沉底折叠。
- **三级风险漏斗与局部修补（Critic）**：第 1 级 Java 确定性规则 0 Token 扫描正文时间戳/关键帧自愈与高危数字句硬校（安全章节毫秒直通）；第 2 级仅对高危疑似句自动补捞上下文并单次 Verify-and-Patch 原地修补错句，不推翻整章重写；完整保留 108 组反事实用例与中文口语数字/跨边界防御防回归。

### 5. 异步可靠性与成本护栏
- **大文件上传**：5 MB 分片上传 + Redis 分片状态记录 + MinIO 对象合并，支持弱网断点续传；同时支持 `yt-dlp` 在线视频链接解析。
- **异步解耦与幂等**：RocketMQ 异步消费长耗时分析任务，结合 Redisson 内容级分布式锁（MD5 复用）与 MySQL/Redis 双层 Checkpoint 实现去重、异常续跑与死信兜底。
- **限流与容错**：Redis 令牌桶限制 AI 请求频次，指数退避重试兜底第三方接口抖动，SSE 实时推送执行阶段。

---

## 系统架构流程

```mermaid
flowchart LR
    U[Vue 3 工作台 / 浏览器扩展] -->|分片上传 / 链接导入| API[Spring Boot API]
    API -->|投递任务| MQ[RocketMQ]
    MQ --> W[异步分析 Worker]
    W -->|虚拟线程并发 ASR| ASR[qwen3-asr-flash]
    W -->|dHash 去重 + 虚拟线程 OCR| OCR[qwen-vl-ocr / Tesseract]
    ASR --> CTX[时序多模态 VideoContext]
    OCR --> CTX
    CTX -->|虚拟线程分块摘要 + 向量化| QD[(Qdrant 1024维向量库)]
    CTX --> LOOP[Planner -> Executor -> Critic]
    LOOP <-->|按需检索 / 定向补证| QD
    LOOP -->|Checkpoint / 结果落库| DB[(MySQL + Redis + MinIO)]
    U -->|SSE 实时进度 / 图文笔记| API
    U -->|跨视频知识库 Multi-Video RAG| KB[CrossVideoKnowledgeService]
    KB -->|多租户归属校验 + match.any| QD
```

---

## 实测基准数据

### 1. 虚拟线程并发提速对比（同视频、无缓存、真实云端 API）

测试样本：10.3 分钟真实英文视频（8 × 60s ASR 分片、31 帧抽帧）与 17.6 分钟真实中文视频（4 × 5min 知识块），`concurrency=1` vs `concurrency=4`：

| 预处理阶段 | 模型 | 串行基线 (`c=1`) | 虚拟线程 (`c=4`) | 提速 / 降幅 |
| :--- | :--- | ---: | ---: | ---: |
| ASR 分片转写（8 片） | `qwen3-asr-flash` | 15.10 s | **4.28 s** | **3.53x** (-71.7%) |
| 云端 OCR（31 帧 → 去重 11 帧 → 20 帧） | `qwen-vl-ocr` | 25.49 s | **7.82 s** | **3.26x** (-69.3%，去重 35.5%) |
| 分层摘要 + 1024 维向量化（4 块） | `deepseek-flash` + `text-embedding-v4` | 12.05 s | **4.21 s** | **2.86x** (-65.1%) |
| 预处理总流水线 (`max(ASR,OCR)+Chunk`) | 端到端预处理 | 37.54 s | **12.03 s** | **3.12x** (-68.0%) |

### 2. 跨视频知识库问答实测（3 视频 / 8 个 Qdrant 向量块）

| 测试场景 | 纯检索耗时 | 完整问答耗时 | 验证结果 |
| :--- | ---: | ---: | :--- |
| 跨语言中英多视频对比（含 1 个无关主题干扰视频） | 2.67 s | 23.59 s | 同时精准命中中英 2 个目标视频，**0% 干扰污染**，生成对比表并引用双视频时间戳 |
| 单主题精准召回（Java/Redisson vs 2 个 Transformer 干扰视频） | 1.58 s | 11.72 s | **Top-1 命中率 100%**，引用画面 OCR 并声明证据边界 |
| 指定 `mediaIds` 子集检索 | 1.85 s | — | 8/8 返回片段 100% 严格限定在目标视频内 |
| 跨账号越权访问校验 | — | — | 直接返回 HTTP `403`，零向量与模型泄露 |

---

## 技术栈

| 模块 | 核心技术 |
| :--- | :--- |
| 前端 & 扩展 | Vue 3、Vite、SSE、Marked、KaTeX、Chrome MV3 SidePanel |
| 后端服务 | Java 21（虚拟线程）、Spring Boot 3.5.9、Undertow、MyBatis-Plus、Flyway |
| 中间件与存储 | MySQL 8、Redis 7.4、Redisson、RocketMQ 5.3.4、MinIO、Qdrant |
| 多模态与 Agent | LangChain4j、DeepSeek、Qwen ASR/OCR/Embedding、FFmpeg、Tesseract、yt-dlp |

---

## 目录结构

```text
VidMind/
├── server/              # Spring Boot 后端、Video Agent 与跨视频 RAG
├── client/              # Vue 3 Web 工作台
├── extension/           # Chrome 侧边栏扩展
├── scripts/             # 本地环境启动与集成测试脚本
├── ops/                 # Prometheus 监控告警规则
├── infra/               # MinIO 镜像构建配置
├── rocketmq/            # RocketMQ Broker 配置
├── docker-compose.yml   # 中间件编排文件
└── .env.example         # 环境变量配置模板
```

---

## 本地快速启动

### 前置依赖
- JDK 21、Node.js 22+、Docker Compose v2
- `ffmpeg` / `ffprobe`；如需本地兜底 OCR 安装 `tesseract`（含 `chi_sim`、`eng`）；如需在线视频链接解析安装 `yt-dlp`

### 1. 配置环境变量

```bash
cp .env.example .env
```

在 `.env` 中填好数据库/Redis/MinIO/Qdrant 密码以及模型 API Key（`.env` 已加入 `.gitignore`，切勿提交至远程仓库）。

### 2. 启动基础中间件

```bash
docker compose --env-file .env --profile vector up -d
```

### 3. 启动后端服务

```bash
cd server
./mvnw spring-boot:run
```

检查服务健康状态：`GET http://localhost:9090/health` 返回 `{"code":0,"message":"success","data":"UP"}`（如自定义了 `SERVER_PORT` 请替换为对应端口）。

### 4. 启动前端工作台

```bash
cd client
npm ci
npm run dev
```

访问 `http://localhost:5173`（如需纯前端演示可访问 `http://localhost:5173/?demo`）。

---

## 自动化测试

```bash
# 后端全量单测、ArchUnit 架构约束与代码格式检查
cd server && ./mvnw -B spotless:apply test

# 前端格式检查、单测与生产构建
cd client && npm run format:check && npm test && npm run build

# 浏览器扩展单测
cd extension && node --test
```

---

## License

本项目基于 [MIT License](./LICENSE) 开源。
