# VidMind Docker 部署与使用说明

先启动 Docker Desktop 并等待引擎就绪。以下批处理脚本均位于项目根目录，首次部署前请先参考 `.env.example` 创建并配置 `.env`。

## 常用操作脚本

- **日常启动**：双击 `start-docker.bat`，等待全套服务健康就绪后自动打开 `http://localhost:5173/`。也可以在 Docker Desktop 的 Containers 页面启动整个 `vidmind` 容器组。
- **停止服务**：双击 `stop-docker.bat`，仅停止容器，所有数据库、对象存储与消息卷数据均完整保留。
- **源码构建与部署**：首次从源码构建、修改源码或调整后端 `.env` 配置后，双击 `rebuild-docker.bat`。脚本会依次执行后端编译验证、前端单测与构建，并重新构建部署容器（本机需安装 JDK 21、Node.js 22.12+ 与 npm；依赖锁文件变化后请先在 `client` 目录运行 `npm ci`）。
- **本机源码调试切换**：如需切回本地进程调试，先运行 `stop-docker.bat` 停止容器，再运行 `start-vidmind.bat`；切回容器模式前先运行 `stop-vidmind.bat`。两种模式共享同一套数据目录与端口。

## 服务与端口规划

| 服务 | 宿主机端口 | 说明 |
| :--- | :--- | :--- |
| `frontend` | `127.0.0.1:5173` | Nginx 静态站点与 API / SSE / `/ready` 反向代理 |
| `backend` | `127.0.0.1:${SERVER_PORT:-9090}` | Spring Boot Video Agent 后端服务 |
| `mysql` | `127.0.0.1:3307` | MySQL 8 业务数据库（`media_db`，Flyway 自动管理表结构） |
| `redis` | `127.0.0.1:6379` | 缓存、令牌桶限流、分布式锁与 SSE 事件通道 |
| `minio` | `127.0.0.1:${MINIO_API_PORT:-9000}` / `${MINIO_CONSOLE_PORT:-9001}` | 视频原片、分片与关键帧对象存储及控制台 |
| `qdrant` | `127.0.0.1:6333` | 1024 维视频分块向量索引（默认集合 `video_chunks_v3`） |
| `rmqnamesrv` | `127.0.0.1:${ROCKETMQ_NAMESRV_PORT:-9876}` | RocketMQ NameServer |
| `rmqbroker` | `127.0.0.1:20911` / `20909` | RocketMQ Broker 服务端口（`20912` 仅供容器内 HA 使用） |

> 如需调整 RocketMQ Broker 端口，请同步修改 `rocketmq/broker.conf`、`docker-compose.yml` 中的端口与健康检查，以及 `infra/app/entrypoint.sh` 后再重建。

## 网络连接与健康检查

- 前端 Nginx 将业务接口、SSE 流及 `/health`、`/ready` 代理至 `backend:9090`。
- 后端通过 Compose 内部服务名访问 MySQL、Redis、Qdrant 和 RocketMQ NameServer，并在容器内通过回环转发兼容宿主机地址的 MinIO 预签名链接与 Broker 通告地址；请保持 `MINIO_ENDPOINT` 端口与 `MINIO_API_PORT` 一致。容器环境不读取宿主机浏览器 Cookie。
- 全组容器均配置 `restart: unless-stopped`，随 Docker Desktop 自动拉起。
- 常用巡检命令与端点：
  - 查看容器状态：`docker compose ps`
  - 查看后端日志：`docker compose logs --tail 100 backend`
  - 存活检查：`GET http://localhost:5173/health` 返回 `UP`
  - 就绪检查：`GET http://localhost:5173/ready` 返回 `READY`（校验 MySQL、Redis、MinIO 与 RocketMQ 依赖）
  - 向量库检查：`GET http://127.0.0.1:6333/healthz`

## 数据持久化与配置建议

- MySQL（`./mysql/data`）、Redis（`./redis/data`）、MinIO（`./minio/data`）、Qdrant（`./qdrant/data`）及 RocketMQ 命名卷均做持久化挂载；切勿使用 `docker compose down -v` 清理卷，也不要按目录名手动删改对象存储内部文件。
- `.env`、真实密钥、数据库与媒体数据均在 `.gitignore` 中忽略，请独立做好备份与保管。
- 关键运行参数可在 `.env` 中按需调整：
  - `AGENT_MAX_ACTIONS`、`AGENT_MAX_DURATION_MS`、`AGENT_MAX_ESTIMATED_TOKENS`、`AGENT_MAX_ESTIMATED_COST`：控制单次 Agent 执行预算。
  - `AI_DEEPSEEK_REQUESTS_PER_MINUTE`：控制模型调用共享速率上限。
  - `AGENT_REVISION`、`EMBEDDING_REVISION`、`QDRANT_COLLECTION`：用于区分不同提示词、嵌入模型或向量集合配置，更换嵌入模型维度时请同步调整集合名称。
