# VidMind

**把视频整理成可以回看原片、继续追问的学习笔记。**

上传一门数据结构课，输入「按知识点梳理 BFS 和 DFS，标出老师纠正口误的位置」。VidMind 会结合讲解和画面整理文稿。你可以点击引用回到原视频，也可以再选一门课，对比两位老师的讲法。

[功能一览](#features) · [快速启动](#start) · [部署手册](./DOCKER.md)

<a id="features"></a>
## 可以做什么

| 使用场景 | 功能 |
| --- | --- |
| 导入视频 | 本地大文件分片续传、在线链接异步导入、相同内容复用存储 |
| 查阅原片 | 播放与时间跳转、语音转写、音轨下载、资料库管理 |
| 找到学习方向 | 按需生成视频概览与推荐问题，也可以直接输入分析目标 |
| 生成学习笔记 | Agent 检索原文、回看画面、分章写作，为结论附上可定位的证据 |
| 跟进长任务 | 查看语音分片、关键画面与分块进度，追加要求、暂停、继续或取消 |
| 打磨文稿 | 阅读配图与公式，追问、反馈、定向修订、查看版本，导出带图 Markdown |
| 跨视频学习 | 在 [知识库](http://localhost:5173/kb) 中搜索片段或提问，点引用回到对应视频 |

知识库默认取最近上传的 50 个视频，也可加载更早的记录，手动选择最多 50 个。知识库对话按账号保存在当前浏览器，换设备不会自动同步。可检索范围还取决于视频是否已有可用的解析材料。

## 一段视频如何变成答案

```mermaid
flowchart TD
  UI["Vue 3 工作台"] --> API["Spring Boot 接口"]
  API --> Store["MinIO 原片与画面"]
  API --> Jobs["MySQL 任务台账"]
  Jobs --> MQ["RocketMQ 异步处理"]
  MQ --> Parse["FFmpeg 音频与关键帧"]
  Store --> Parse
  Parse --> Speech["外挂字幕 → 内嵌文本字幕 → 按需语音识别"]
  Parse --> Vision["VLM 提取关键帧文字"]
  Speech --> Evidence["按时间轴融合语音与画面证据"]
  Vision --> Evidence
  Evidence --> Agent["Video Agent 调查与写作"]
  Evidence --> Index["文本分块与 Qdrant 向量索引"]
  Index --> Search["混合检索与精排"]
  Search --> Agent
  Agent --> Inspect["按需回看单帧或抽样对比画面"]
  Inspect --> Agent
  Search --> KB["跨视频知识库"]
  Agent --> Doc["可修订的章节与引用"]
  Doc --> UI
  KB --> UI
```

[多模态解析模块](./server/src/main/java/com/example/server/media) 由 `VideoContextService` 并行调度音频和视觉任务。文字分支优先读取可用字幕，缺失或覆盖不足时转写语音，视觉分支抽帧、去重并提取文字。`TimelineBuilder` 按分钟对齐两路结果，保留原始时间戳。遇到图表关系或操作变化，Agent 通过 `FrameInspector` 回看指定时刻或抽样对比多个时刻。两种视觉任务共用同一个视觉模型和并发额度。

[关键帧选择](./server/src/main/java/com/example/server/media/vision/FrameSelector.java) 先用 FFmpeg 生成低分辨率灰度预览，通常每 0.25 秒左右采样一次。九宫格各自检测文字边缘和画面变化，连续三次采样稳定后与最近三张已选画面比较。首帧保留，持续运动的片段在间隔达到 20 秒后可放宽稳定性判定。第二遍只导出入选时刻的完整画面供视觉模型读取。MEDIA_MAX_FRAMES 和可用磁盘空间共同限制帧数。选帧策略更新后，已有文稿保持原样，重新分析会使用新版本的视觉缓存。

**两条使用路径共用视频证据。** 写一篇完整讲义时，Agent 会根据目标选择工具并保存章节。只想找一句话时，可以直接搜索已解析的视频片段。图中箭头表示数据流，上传后可以自行决定何时发起分析。

| 目录 | 主要职责 |
| --- | --- |
| [client](./client/src) | Vue 3、Vite、SSE、Markdown 与 KaTeX 渲染 |
| [server](./server/src/main/java/com/example/server) | Java 21、Spring Boot、MyBatis-Plus、Agent 工具调用、任务调度与检索 |
| [local-media-ai](./local-media-ai) | Python、FastAPI、PyTorch，本地语音推理与资源保护 |
| [infra](./infra) · [Compose](./docker-compose.yml) | Nginx、MySQL、Redis、RocketMQ、MinIO、Qdrant 与应用容器 |
| [scripts](./scripts) · [ops](./ops) | 启停、集成测试、监控和告警配置 |

<a id="start"></a>
## 快速启动

以 Windows + Docker Desktop 为例。首次从源码构建需要 **JDK 21、Node.js 22.12+、npm 和 Docker Compose 2.30+**。语音识别由同组的 `asr` 容器运行，需启用 WSL 2 Linux 容器和 NVIDIA GPU 支持。模型权重和密钥不随仓库分发。

1. 在项目根目录复制 [配置模板](./.env.example) 为 `.env`。已有配置请保留。替换示例口令，填写 `DEEPSEEK_API_KEY`、`DASHSCOPE_API_KEY` 等参数。
2. 按 [部署手册](./DOCKER.md) 把完整语音模型放到 `local-models/Qwen3-ASR-0.6B`。容器会只读挂载该目录，镜像内含 FFmpeg 和推理依赖。
3. 启动 Docker Desktop，首次运行 `rebuild-docker.bat`。之后可直接在 Docker Desktop 启动整个 `vidmind` 组，或使用 `start-docker.bat`。代码变更后重新构建。
4. 打开 [工作台](http://localhost:5173)，注册、上传一段允许处理的视频，输入一个具体问题。可通过 [应用就绪检查](http://localhost:5173/ready) 和 [语音网关状态](http://127.0.0.1:18000/health) 分别排查服务。

**上传字幕**　在文件选择框里同时选中一个视频和一份 UTF-8 的 SRT 或 VTT（最大 4 MiB），也可以把两者一起拖入。仅上传视频时会检测内嵌文本字幕。字幕通过时间范围和覆盖度检查后，完整分析和单独转写都会跳过 ASR，画面分析仍会执行。硬字幕、图像字幕或残缺字幕不能代替语音转写。

**切换模型**　按[配置说明](./DOCKER.md#切换模型)修改根目录 `.env`，执行 `docker compose up -d --no-deps --force-recreate --wait backend`。默认保留本地 ASR。填齐云端 ASR 三项参数后，自动模式会向该服务发送音频分片，失败时转本地。

**数据边界与费用**　默认配置在本机转写音频。画面、问题、转写文本或候选片段可能发送给配置的云端视觉、推理、向量化和精排服务，可能产生费用。视觉默认使用 DeepSeek，可通过 `VISION_PROVIDER=qwen` 切换至百炼。请确认有权处理素材并留意服务商的数据政策。

在 Docker Desktop 停止整个 `vidmind` 组或运行 `stop-docker.bat`，会释放 ASR 占用的显存并保留数据。本机源码调试、端口和服务配置见 [DOCKER.md](./DOCKER.md)。

<details>
<summary>开发者自检命令</summary>

以下命令从仓库根目录在 Bash 中运行。前端需先安装依赖，Python 测试在运行中的 ASR 容器内执行，依赖中间件的用例需提供测试环境。

```bash
(cd server && ./mvnw -B verify)
(cd client && npm run format:check && npm test && npm run build)
docker compose exec -T asr python -m unittest discover -p 'test_*.py'
```

[集成测试脚本](./scripts/stack-test.sh) 使用模拟模型服务，在隔离的 Linux 测试环境中运行。真实模型的识别质量、响应时间和费用需另行验证。

</details>

[MIT License](./LICENSE)
