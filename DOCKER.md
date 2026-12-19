# VidMind 本机 Docker 使用说明

先启动 Docker Desktop，等待引擎就绪。以下脚本都在项目根目录。

- 日常启动双击 start-docker.bat，等待服务就绪后自动打开 http://localhost:5173/ 。也可在 Docker Desktop 的 Containers 页启动整个 vidmind 组，然后手动打开网址。
- 停止双击 stop-docker.bat，容器和数据保留。
- 首次从源码构建、修改源码或更新后端 .env 后双击 rebuild-docker.bat。需要 JDK 21、Node.js、npm 和项目自带的 Maven Wrapper。新机器需先参考 .env.example 准备 .env。依赖锁文件变化后先在 client 下运行 npm ci。
- 修改中间件配置需单独核对并更新相应容器。日常脚本使用 --no-recreate 保留现有容器。
- 本机调试先停止 Docker 组，再运行 start-vidmind.bat。切回前先运行 stop-vidmind.bat。两种模式共享数据库和文件，端口也相同。

## 连接与数据

前端 Nginx 转发 API 到 backend:9090。后端用 Compose 服务名连接 MySQL、Redis、Qdrant 和 RocketMQ NameServer。容器内通过回环转发兼容已有的 MinIO localhost 地址和 Broker 通告地址。请保持 MINIO_ENDPOINT 端口与 MINIO_API_PORT 一致。容器不读取 Windows 浏览器 Cookie。

在根目录用 docker compose ps 查看服务，用 docker compose logs --tail 100 backend 查看后端日志。检查 http://localhost:5173/health 应返回 UP。

保留原有数据目录和 RocketMQ 卷。不要使用 docker compose down -v 清卷。Git 只保存源码、配置模板和脚本，.env、真实密钥和运行数据请另行安全保管。
