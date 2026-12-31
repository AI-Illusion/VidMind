# VidMind Docker 部署与运行指南

先启动 Docker Desktop 并等待引擎就绪。以下批处理脚本均位于项目根目录，首次部署前请先参考 `.env.example` 创建并配置 `.env`。

## 常用操作脚本

- **日常启动** 首次部署后可在 Docker Desktop 启动整个 `vidmind` 组，包括 GPU 语音识别服务。双击 `start-docker.bat` 还会等待服务就绪并自动打开 [工作台](http://localhost:5173/)。
- **停止服务** 停止整个组或双击 `stop-docker.bat`，会释放 ASR 显存，保留数据库、对象存储、向量索引与消息卷。
- **源码构建与部署**：首次从源码构建、修改代码或调整后端 `.env` 配置后，双击 `rebuild-docker.bat`。脚本依次执行后端编译测试、前端测试与构建、镜像重建及服务启动（本机需安装 JDK 21、Node.js 22.12+ 与 npm；依赖锁文件变动时先在 `client` 目录运行 `npm ci`）。
- **本机源码调试切换**：切回本机进程调试前先运行 `stop-docker.bat`，再运行 `start-vidmind.bat`；切回容器模式前先运行 `stop-vidmind.bat`。两种模式共享同一套数据目录与端口。

## 服务与端口规划

| 服务 | 宿主机端口 | 说明 |
| :--- | :--- | :--- |
| `frontend` | `127.0.0.1:5173` | Nginx 静态站点与业务 API / SSE / `/health` / `/ready` 反向代理 |
| `backend` | `127.0.0.1:${SERVER_PORT:-9090}` | Spring Boot Video Agent 后端服务（支持 `/agent/:id` 独立工作台与跨视频 RAG） |
| `mysql` | `127.0.0.1:3307` | MySQL 8 业务数据库（`media_db`，Flyway 自动管理全部表结构） |
| `redis` | `127.0.0.1:6379` | 缓存、令牌桶限流、分布式锁与 SSE 事件流通道 |
| `minio` | `127.0.0.1:${MINIO_API_PORT:-9000}` / `${MINIO_CONSOLE_PORT:-9001}` | 视频原片、分片与关键帧对象存储及管理控制台 |
| `qdrant` | `127.0.0.1:6333` | 1024 维视频分块向量索引（默认集合 `video_chunks_v3`） |
| `rmqnamesrv` | `127.0.0.1:${ROCKETMQ_NAMESRV_PORT:-9876}` | RocketMQ NameServer |
| `rmqbroker` | `127.0.0.1:20911` / `20909` | RocketMQ Broker 服务端口（`20912` 仅供容器内 HA 使用） |
| `rmq-init` / `rmq-topics` | 一次性初始化容器 | `rmq-init` 校准 RocketMQ 存储卷属主，`rmq-topics` 在 Broker 就绪后创建正常与死信主题，退出码 `0` 表示完成 |
| `asr` | `127.0.0.1:18000` | GPU 语音识别，后端通过容器网络访问 `http://asr:18000` |

> 如需调整 RocketMQ Broker 端口，请同步修改 `rocketmq/broker.conf`、`docker-compose.yml` 中的端口与健康检查以及 `infra/app/entrypoint.sh` 后再重建。

## 后端镜像构建

先在 `server` 目录执行 `.\mvnw.cmd package`，再回到项目根目录执行 `docker compose build backend`。首次构建会从 Ubuntu 和 PyPI 下载依赖，后续仅更新 JAR 时可复用依赖层。

## 本地语音识别与云端视觉、检索

1. 使用 Docker Compose 2.30+，在 Docker Desktop 中启用 WSL 2 和 Linux 容器。需要支持 CUDA 12.8 和 BF16 的 NVIDIA GPU 及相应驱动。可用 `docker compose version` 检查版本。
2. 将模型文件放在 `local-models/Qwen3-ASR-0.6B/`，确保 `config.json`、`model.safetensors`、分词器和预处理配置直接位于该目录。服务只读挂载到 `/models/asr`，运行时离线加载。首次构建会下载数 GB 的 PyTorch 镜像和 Python 依赖，宿主机无需启动 Python。
3. 首次部署运行 `rebuild-docker.bat`。Compose 等待语音模型加载后启动后端。直接在 Docker Desktop 启动已有容器时，后端也会等待模型就绪，单次最长等待 150 秒。随后检查 [ASR 健康状态](http://127.0.0.1:18000/health)，确认 `status=ok`、`cudaAvailable=true` 和预期的显卡型号。
4. 查看状态可运行 `docker compose ps -a` 和 `docker compose logs --tail 80 asr`。如果原来单独启动过 Windows 语音服务，首次部署前请先停止该进程以释放端口 18000。切换到本机 JVM 调试时，开发脚本也会启动同一个 ASR 容器。

Compose 的本地 ASR 固定使用 `http://asr:18000/v1/chat/completions`。下面的 `ASR_URL` 供宿主机 JVM 调试。已有安装只变更网络地址时，可把变更前的 ASR 地址填入 `ASR_CACHE_ID`，让已有媒体缓存和章节检查点继续命中。这个值只参与版本计算，不会向该地址发送请求。

在 `.env` 中设置以下配置，密钥只保存在本机：

```dotenv
ASR_URL=http://127.0.0.1:18000/v1/chat/completions
ASR_CACHE_ID=qwen3-asr-local
ASR_MODEL=qwen3-asr-0.6b
ASR_CONCURRENCY=2
DEEPSEEK_API_KEY=
DEEPSEEK_BASE_URL=https://api.deepseek.com/v1
DASHSCOPE_API_KEY=
DASHSCOPE_BASE_URL=https://dashscope.aliyuncs.com/compatible-mode/v1
# 视觉解析二选一：deepseek（默认，使用 deepseek-flash）或 qwen（使用百炼 qwen3.7-flash）
VISION_PROVIDER=deepseek
VISION_CONCURRENCY=3
EMBEDDING_MODEL=text-embedding-v4
RERANK_URL=https://dashscope.aliyuncs.com/api/v1/services/rerank/text-rerank/text-rerank
RERANK_MODEL=qwen3.7-text-rerank
RERANK_CONCURRENCY=2
RERANK_TIMEOUT_SECONDS=30
AGENT_MAX_TOTAL_TOKENS=0
```

## 切换模型

只调整要更换的能力。修改根目录 `.env` 后，在项目目录执行 `docker compose up -d --no-deps --force-recreate --wait backend`，不需要重新构建镜像。直接重启容器不会重新加载环境变量。原有 DeepSeek 和百炼配置仍是默认值。自定义地址请同时填写该能力自己的密钥，避免把旧供应商密钥发往新地址。

| 能力 | 配置 | 接口要求 |
| --- | --- | --- |
| Agent | `LLM_BASE_URL`、`LLM_API_KEY`、`LLM_MODEL` | OpenAI 兼容基础地址，通常以 /v1 结尾，支持流式和工具调用。不支持推理强度时清空 `LLM_REASONING_EFFORT`，按模型限制设置 `LLM_MAX_OUTPUT_TOKENS` |
| 画面理解 | `VISION_PROVIDER=openai`、`VISION_URL`、`VISION_API_KEY`、`VISION_MODEL` | 完整 /chat/completions 地址，支持图像输入。内置 deepseek 和 qwen 可直接复用各自的密钥与地址 |
| 向量化 | `EMBEDDING_BASE_URL`、`EMBEDDING_API_KEY`、`EMBEDDING_MODEL` | OpenAI 兼容基础地址，程序会追加 /embeddings |
| 重排 | `RERANK_URL`、`RERANK_API_KEY`、`RERANK_MODEL`、`RERANK_PROTOCOL` | 完整地址。百炼原生选 dashscope，顶层 query、documents 和 results 的接口选 standard。服务不可用则保留 RRF 排序 |
| 云端语音 | `ASR_CLOUD_URL`、`ASR_CLOUD_API_KEY`、`ASR_CLOUD_MODEL` | 完整地址。支持 multipart 上传 MP3 并返回 JSON text，或以 /chat/completions 结尾的千问音频接口 |

`ASR_MODE=auto` 在云端三项齐全时优先调用云端，缺项则直接用本地。云端调用失败后当前分片转本地，接下来 60 秒的新分片也走本地，已成功分片保留。设为 `local` 可禁止向云端 ASR 发送音频。设为 `cloud` 则只用云端，配置不全时拒绝启动。现有 Compose 仍启动本地 ASR 容器。视觉和 Agent 仍独立调用各自的模型。

上传时可在 `/media/complete-upload` 或 `/media/upload` 的 multipart 表单中附带 `subtitle`。新上传的外挂字幕随媒体记录保存，删除视频时一并删除。倒序、覆盖不足或长时间缺失的字幕会回退到下一来源。内嵌字幕优先默认轨，最多尝试四条非强制文本轨。网页需要同时选中视频和字幕，不能自动读取浏览器未选中的同目录文件。

向量索引和切片缓存会按向量地址、模型及版本隔离。已有视频下次需要索引时会按需重建，可能产生向量化费用。旧集合仍保留。更换同名模型权重时递增 `EMBEDDING_REVISION`。

## 推理资源与异常处理

本地网关单进程、单路 ASR 推理。排队请求等上一次 ASR 完成再检查资源，避免推理中的临时占用触发熔断。容器从 Linux 的 `/proc/meminfo` 读取可用内存和空闲交换空间，综合余量为两者之和，GPU 余量包含 PyTorch 可复用的分配器缓存。

| 条件（满足任意一项） | 网关行为 |
| --- | --- |
| 可用物理内存低于 4096 MiB、综合余量低于 4096 MiB 或显存余量低于 1536 MiB | 标记资源紧张，ASR 维持串行。资源稳定 5 秒后恢复正常标记 |
| 可用物理内存低于 1024 MiB、综合余量低于 1536 MiB 或显存余量低于 384 MiB | 暂停新推理并向调用方报告资源不足 |
| CUDA 错误、系统内存分配失败或同一模型连续 3 次普通异常 | 熔断 60 秒。下一次请求只放行一路试探，成功后恢复，失败则继续冷却 |

排队满时返回 HTTP 429。熔断返回 HTTP 503 和 X-VidMind-Circuit 标记。Java 收到熔断标记后结束当前分析或推荐任务，保留成功的分片缓存供手动重试。ASR、视觉和重排客户端各自独立统计连接及服务端故障，连续 3 次后暂停调用 60 秒。ASR 进程异常退出后 Docker 按 `unless-stopped` 策略自动重启。单独的 `unhealthy` 标记不会触发重启。若持续出现 CUDA 故障，确认没有进行中的任务后运行 `docker compose restart asr`。

在 /health 的 inference 字段可查看资源余量、压力、运行和等待数量、熔断原因与冷却时间。推荐工作台和分析页每 3 秒刷新实际完成数，识别阶段显示语音分片、去重画面和调用重试次数，知识整理阶段显示分块数量。命中整份缓存会跳过对应计算，尚未得知总量时只显示阶段。长视频推荐仍需全片解析。

## 网络连接、接口特性与健康检查

- 前端 Nginx 将业务接口、SSE 事件流及 `/health`、`/ready` 代理至 `backend:9090`，并透传 `X-Run-Id` 响应头。
- 后端通过 Compose 内部服务名访问 MySQL、Redis、Qdrant 与 RocketMQ NameServer，并在容器内通过回环转发兼容宿主机地址的 MinIO 预签名链接与 Broker 通告地址；请保持 `MINIO_ENDPOINT` 端口与 `MINIO_API_PORT` 一致。容器环境不读取宿主机浏览器 Cookie。
- 分析提交、定向修订与运行中状态查询均返回 `X-Run-Id`，任务所有者可在运行期间通过 `POST /analysis/steer` 提交不超过 500 字的补充要求（任务发布封口后返回 HTTP 409）。
- 离线 Markdown 导出会将当前文稿内受支持的 MinIO JPEG 关键帧插图内嵌进 `.md` 文件；若预签名链接过期，重新打开文稿即可刷新。
- 全组常驻容器配置 `restart: unless-stopped`，随 Docker Desktop 自动拉起。
- 常用巡检命令与端点：
  - 查看容器状态：`docker compose ps`
  - 查看后端日志：`docker compose logs --tail 100 backend`
  - 存活检查：`GET http://localhost:5173/health` 返回 `UP`
  - 就绪检查：`GET http://localhost:5173/ready` 返回 `READY`（校验 MySQL、Redis、MinIO 与 RocketMQ 依赖）
  - 向量库检查：`GET http://127.0.0.1:6333/healthz`

## 数据持久化与关键配置

- MySQL（`./mysql/data`）、Redis（`./redis/data`）、MinIO（`./minio/data`）、Qdrant（`./qdrant/data`）及 RocketMQ 命名卷均持久化保存；切勿使用 `docker compose down -v` 清理卷，也不要直接修改对象存储目录内部文件。
- `.env`、真实 API Key、数据库与媒体数据均在 `.gitignore` 中忽略，不要提交到版本库。
- 常用运行参数可在 `.env` 中按需调整：
  - `AGENT_CONTEXT_WINDOW_TOKENS` 控制模型上下文窗口，`AGENT_MAX_DURATION_MS`、`AGENT_MAX_ESTIMATED_TOKENS`（基础额度默认 250 万，长视频按时长与内容密度在 1x–4x 间自适应伸缩）与 `AGENT_MAX_ESTIMATED_COST` 控制执行资源。费用上限 `0` 表示不启用。
  - `ANALYSIS_QUEUE_TIMEOUT_MS` 与 `ANALYSIS_TOTAL_TIMEOUT_MS` 分别控制排队和执行超时，默认 2 小时和 4 小时。`MEDIA_MAX_UPLOAD_BYTES` 默认 10 GiB，调整时同步设置前端构建参数 `VITE_MAX_UPLOAD_BYTES`。
  - `AI_DEEPSEEK_REQUESTS_PER_MINUTE`：控制模型调用共享速率上限。
  - `MEDIA_REVISION`、`AGENT_REVISION`、`EMBEDDING_REVISION`、`QDRANT_COLLECTION`：用于隔离不同媒体模型权重、提示词版本、嵌入模型或向量集合缓存；原地替换同名 ASR 权重时递增 `MEDIA_REVISION`，同名嵌入模型改变维度时递增 `EMBEDDING_REVISION`。

### 用量与验证

AGENT_MAX_TOTAL_TOKENS 默认关闭。设为正值后，每次执行按主模型用量和服务返回的视觉、向量及重排 Token 检查后续请求。正在并发执行的请求可能超出阈值，未返回用量的辅助调用会标记缺失。重试、推荐和新一轮分析单独统计。主模型费用依赖配置价格，辅助服务仅展示已知价格的估算。实际扣费以供应商账单为准。

默认测试不访问百炼。仅在明确允许扣费时设置 VIDMIND_LIVE_RERANK=true 和 DASHSCOPE_API_KEY，单独运行 RerankLiveTest。该测试仅发送固定的三条合成文本。
