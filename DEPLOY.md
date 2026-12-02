# MuseAnyConnect 生产部署与运维完整手册

本文档提供 **MuseAnyConnect** 基于 **`kejilion.sh` 应用市场脚本 + GitHub Actions + GitHub Container Registry (GHCR) + Docker Compose** 的完整生产部署、自定义宿主机数据卷挂载、存量容器无损接管、HTTPS 反向代理、平滑升级与备份运维指南。

---

## 一、部署架构与 CI/CD 流水线概览

```mermaid
flowchart LR
    Dev["本地开发机 git push main"] --> GHA["GitHub Actions 测试并构建多架构镜像"]
    GHA --> GHCR["GHCR 镜像仓库与国内镜像源"]
    KJ["kejilion.sh museAnyConnect"] --> Catalog["拉取 StanXu-symple/apps 配置"]
    Catalog --> Server["生产服务器自动编排运行"]
    GHCR --> Server
    Server --> Volume["自定义宿主机数据卷 MUSE_HOST_DATA_DIR -> /data"]
    Nginx["HTTPS 443 反向代理"] --> Server
    Muse["Muse / AI 调用方"] --> Nginx
```

### 核心约定
- **一体化多架构镜像**：容器镜像内置 `eclipse-temurin:17-jre` 主服务与静态编译的 Go `tg-user-bridge` 侧车（仅监听容器内回环 `127.0.0.1:8081`），无需在宿主机安装 JDK、Maven 或 Go。
- **单实例有状态架构**：使用嵌入式 **SQLite（WAL 模式）**，连接池固定为单连接（`maximum-pool-size: 1`），**严禁**将同一个 `muse-connect.db` 数据卷同时挂载给多个容器副本并发读写。
- **灵活数据卷挂载与免提示升级**：首次通过 `kejilion.sh` 安装时支持交互式手动填写宿主机数据卷挂载目录（支持 `~/` 路径展开，默认 `/home/docker/museAnyConnect/data`，亦可直接指向已有存量数据目录）；所选路径自动持久化至 `/home/docker/museAnyConnect/.env` 的 `MUSE_HOST_DATA_DIR`，后续更新时自动复用，无需再次填写。

---

## 二、标准部署参数与目录结构约定

> [!IMPORTANT]
> **零硬编码凭据与主密钥保护**：`MuseAnyConnect` 不通过环境变量接收明文密码。首次启动且 `${MUSE_HOST_DATA_DIR}/init/` 为空时，容器自动生成 24 位随机管理员密码（`credentials.properties`）与 AES-256-GCM 主加密密钥（`master.key`，用于加密 SQLite 中的连接器敏感配置）。**切勿丢失或覆盖 `init/master.key`**，否则数据库中已加密的连接器凭据将无法解密。

| 配置项 | 推荐值 / 路径 | 说明 |
| :--- | :--- | :--- |
| **快捷启动指令** | `bash ~/kejilion.sh museAnyConnect`（或 `k museAnyConnect`） | 集成安装、自定义数据卷选择、存量接管、更新、卸载、HTTPS 反代与端口防护 |
| **容器镜像（海外默认）** | `ghcr.io/stanxu-symple/museanyconnect:latest` | 由 `main` 分支 GitHub Actions 自动构建（支持 `amd64` / `arm64`） |
| **容器镜像（CN 加速）** | `ghcr.nju.edu.cn/stanxu-symple/museanyconnect:latest` | `CN` 环境自动启用南大 GHCR 镜像源，失败时自动回退 `ghcr.io` |
| **容器名称** | `muse-any-connect` | 配置 `restart: unless-stopped` 与容器内建 `HEALTHCHECK` |
| **端口映射** | `0.0.0.0:${HOST_PORT:-18080} -> 8080/tcp` | 安装时可自定义宿主机端口，容器内部固定监听 `8080`（侧车固定 `127.0.0.1:8081`） |
| **编排工作目录** | `/home/docker/museAnyConnect` | 存放项目仓库、`docker-compose.yml` 与 `.env` |
| **环境变量文件** | `/home/docker/museAnyConnect/.env`（权限 `600`） | 持久化 `MUSE_HOST_DATA_DIR`、`HOST_PORT`、`IMAGE_REF`、`JAVA_OPTS` 等参数 |
| **宿主机数据卷目录** | `${MUSE_HOST_DATA_DIR}`（默认 `/home/docker/museAnyConnect/data`） | 首次安装时可自由指定任意宿主机子目录（如 `~/museAnyConnect/data`）挂载至容器 `/data` |
| **管理员凭据与主密钥** | `${MUSE_HOST_DATA_DIR}/init/` | 含 `credentials.properties`（管理员初始随机密码）与 `master.key`（AES-256-GCM 主密钥），权限 `0600` |
| **SQLite 数据库** | `${MUSE_HOST_DATA_DIR}/sqlite/muse-connect.db` | 自动生成 `muse-connect.db-wal` 与 `muse-connect.db-shm`，权限 `0600` |
| **运行日志目录** | `${MUSE_HOST_DATA_DIR}/logs/muse-any-connect.log` | 滚动日志文件（单文件 10MB，保留 7 天，总上限 100MB） |
| **管理控制台入口** | `http://<服务器IP>:<HOST_PORT>/login` | 登录后管理连接器、在 `/api-keys` 签发中转密钥、使用 `/playground` 与 `/ai-docs` |
| **健康检查接口** | `http://127.0.0.1:<HOST_PORT>/health` | 正常返回 `{"status":"UP"}` |

---

## 三、GitHub Actions 镜像构建与发布说明

每次推送代码至 `main` 分支（或推送 `v*.*.*` 标签）时，`.github/workflows/docker-publish.yml` 会自动执行：

1. **Java 单元与集成测试**：基于 Temurin JDK 17 运行 `mvn -B test`。
2. **Go 侧车测试**：基于 Go 1.25 在 `tg-user-bridge/` 下运行 `go test -v ./...`。
3. **多架构一体化镜像构建与推送**：构建 `linux/amd64` 与 `linux/arm64` 镜像并推送至 GHCR：
   - `ghcr.io/stanxu-symple/museanyconnect:latest`
   - `ghcr.io/stanxu-symple/museanyconnect:main`
   - `ghcr.io/stanxu-symple/museanyconnect:sha-<7位CommitHash>`（用于精准版本回滚）

---

## 四、部署与存量接管操作步骤

### 方式一：基于 `kejilion.sh` 一键脚本部署（生产首选推荐）

本项目已入驻定制版 `kejilion.sh`（`StanXu-symple/sh` 与 `StanXu-symple/apps` 的 `stanxu` 分支），支持首次安装交互选择数据卷路径、存量 `docker run` 容器无损接管以及一键免提示平滑升级。

#### 1. 下载并安装定制版 `kejilion.sh` 启动脚本

- **海外服务器（直连 GitHub，推荐生产环境）**：
  ```bash
  curl -fsSL -o ~/kejilion.sh https://raw.githubusercontent.com/StanXu-symple/sh/stanxu/kejilion.sh
  chmod +x ~/kejilion.sh && cp -f ~/kejilion.sh /usr/local/bin/k 2>/dev/null || true
  ```
- **中国大陆服务器（CN 环境，经 `gh.kejilion.pro` 加速）**：
  ```bash
  curl -fsSL -o ~/kejilion.sh https://gh.kejilion.pro/raw.githubusercontent.com/StanXu-symple/sh/stanxu/cn/kejilion.sh
  chmod +x ~/kejilion.sh && cp -f ~/kejilion.sh /usr/local/bin/k 2>/dev/null || true
  ```

#### 2. 启动 `museAnyConnect` 专属管理菜单并安装

```bash
bash ~/kejilion.sh museAnyConnect
# 首次运行后脚本会自动注册全局快捷命令 k，后续也可直接执行：
# k museAnyConnect
# 或：bash ~/kejilion.sh app museAnyConnect
```

按终端提示依次完成首次安装：
1. 选择当前网络环境（大陆服务器选 `1. CN`，海外服务器选 `3` 或直接回车 `default`）。
2. 在应用管理菜单输入 `1`（**安装**）。
3. **存量容器自动检测（若存在）**：若服务器上此前已通过 `docker run` 手动运行了 `muse-any-connect`，脚本会自动识别其当前挂载的 `/data` 宿主机路径并询问是否优雅停止移除旧容器以释放端口（**宿主机原有数据卷完整保留**）。
4. **选择对外服务端口**：直接回车默认使用 `18080`（若被占用会提示更换）。
5. **选择宿主机数据卷挂载目录**：
   - 新部署可直接回车使用默认路径 `/home/docker/museAnyConnect/data`；
   - 如需挂载到自定义磁盘或接管已有数据目录，直接输入宿主机绝对路径或 `~/` 路径（例如 `~/museAnyConnect/data` 或 `/mnt/data/museAnyConnect`）。若目录内已存在 `init/credentials.properties` 或 `sqlite/muse-connect.db`，脚本会自动识别并原样复用，绝不覆盖。
6. 等待镜像拉取与容器启动完成，按终端提示执行 `cat '<数据卷目录>/init/credentials.properties'` 查看初始管理员登录密码。

> [!TIP]
> **后续更新无需再填路径**：执行菜单中的 `2. 更新` 时，脚本会自动从 `/home/docker/museAnyConnect/.env` 读取首次安装保存的 `MUSE_HOST_DATA_DIR` 与 `HOST_PORT`，直接完成镜像拉取与容器滚动重建，不会再次弹出目录或端口询问。

#### 3. 非交互式自动化部署与升级（适用于 SSH 远程一键运维）

```bash
# 非交互式一键安装（默认挂载 /home/docker/museAnyConnect/data）
KJ_APP_NONINTERACTIVE=1 KJ_APP_ACTION=install KJ_APP_PORT=18080 bash ~/kejilion.sh museAnyConnect

# 非交互式安装并指定自定义宿主机数据卷目录
KJ_APP_NONINTERACTIVE=1 KJ_APP_ACTION=install KJ_APP_PORT=18080 \
  KJ_MUSE_HOST_DATA_DIR=/data/museAnyConnect bash ~/kejilion.sh museAnyConnect

# 非交互式一键平滑升级（自动保留已绑定的数据卷目录、端口与自定义环境变量）
KJ_APP_NONINTERACTIVE=1 KJ_APP_ACTION=update bash ~/kejilion.sh museAnyConnect

# 非交互式卸载（若数据卷位于 /home/docker/museAnyConnect 之外，将自动保留外部数据目录以防误删）
KJ_APP_NONINTERACTIVE=1 KJ_APP_ACTION=uninstall bash ~/kejilion.sh museAnyConnect
```

支持的可选环境变量：

| 环境变量名 | 默认值 | 用途说明 |
| :--- | :--- | :--- |
| `KJ_MUSE_HOST_DATA_DIR` | `/home/docker/museAnyConnect/data`（更新时读取 `.env`） | 显式指定或迁移宿主机数据卷挂载目录（须为绝对路径或 `~/` 开头子目录） |
| `KJ_MUSE_ADMIN_USERNAME` | `admin` | 指定首次生成 `credentials.properties` 时的默认管理员账号名 |
| `KJ_MUSE_IMAGE_REF` | 按环境自动选择 GHCR 源 | 显式覆盖容器镜像地址或锁定历史 `sha-<Hash>` 标签 |
| `KJ_MUSE_JAVA_OPTS` | `-Xms32m -Xmx128m` | 自定义容器内 JVM 启动参数 |
| `KJ_MUSE_BUILD_FROM_SOURCE` | `0` | 设为 `1` 时跳过镜像拉取，直接在宿主机基于 `Dockerfile` 多阶段构建 |
| `KJ_APPS_SKIP_REFRESH` | `0` | 设为 `1` 时跳过 `~/apps` 远端 Git 刷新，直接使用本地 `~/apps/museAnyConnect.conf` |

#### 4. 验证启动状态

```bash
# 查看容器运行及 (healthy) 状态
docker ps --filter name=muse-any-connect

# 验证公开健康检查接口
curl -fsS http://127.0.0.1:18080/health
```

---

### 方式二：原生 Docker Compose / `docker run` 部署（无脚本环境备选）

#### 1. 使用项目自带 `docker-compose.yml`

```bash
git clone https://github.com/StanXu-symple/museAnyConnect.git /home/docker/museAnyConnect
cd /home/docker/museAnyConnect

cat > .env <<'EOF'
# MuseAnyConnect 生产环境变量配置
IMAGE_REF=ghcr.io/stanxu-symple/museanyconnect:latest
TZ=Asia/Shanghai
HOST_PORT=18080
SERVER_PORT=8080
MUSE_HOST_DATA_DIR='/home/docker/museAnyConnect/data'
MUSE_ADMIN_USERNAME=admin
JAVA_OPTS='-Xms32m -Xmx128m'
EOF
chmod 600 .env

mkdir -p /home/docker/museAnyConnect/data
docker compose pull
docker compose up -d
```

#### 2. 单条 `docker run` 快速启动

```bash
docker run -d \
  --name muse-any-connect \
  -p 18080:8080 \
  -v ~/museAnyConnect/data:/data \
  --restart unless-stopped \
  ghcr.io/stanxu-symple/museanyconnect:latest
```

---

## 五、配置 HTTPS 反向代理与受信任代理安全策略

1. **一键配置域名与 SSL**：执行 `bash ~/kejilion.sh museAnyConnect` 进入菜单，选择 `5. 添加域名访问`，输入已解析到本机的域名即可自动申请证书、生成反代并收紧公网直连端口。
2. **受信任反向代理配置（推荐）**：
   - `MuseAnyConnect` 默认关闭无条件信任 `X-Forwarded-*`（防止客户端伪造来源 IP 绕过限流与 CIDR 白名单）。
   - 当置于本机或内网 Nginx 反向代理之后时，建议在 `/home/docker/museAnyConnect/.env` 中补充：
     ```dotenv
     MUSE_TRUSTED_PROXIES='127.0.0.1/32,::1/128,172.16.0.0/12'
     MUSE_AUTH_FORCE_SECURE_COOKIE=true
     ```
   - 修改 `.env` 后执行 `docker compose --project-directory /home/docker/museAnyConnect up -d` 即可生效。
3. **接入 Cloudflare CDN 代理说明**：
   - 应用已内置启用相对路径重定向（`server.tomcat.use-relative-redirects: true`）并默认兼容 Cloudflare 自动注入的 Web Analytics 脚本（可通过 `MUSE_CSP_ALLOW_CLOUDFLARE_INSIGHTS=false` 关闭）。
   - 若源站 Nginx 已配置 SSL 证书，建议在 Cloudflare 控制台 **SSL/TLS → 概述** 中将加密模式设为 **完全（Full）** 或 **完全（严格 / Full strict）**，避免使用 `Flexible` 明文回源。

---

## 六、日常升级、版本回滚与数据卷安全备份

### 1. 日常发版与一键平滑升级

```bash
# 1. 本地推送代码至 main 分支，等待 GitHub Actions 构建推送完成
git push origin main

# 2. 远程触发目标服务器一键更新（自动复用原挂载数据卷目录与端口）
ssh <your-server> "KJ_APP_NONINTERACTIVE=1 KJ_APP_ACTION=update bash ~/kejilion.sh museAnyConnect && docker image prune -f"
```

### 2. 快速版本回滚

```bash
ssh <your-server> "KJ_APP_NONINTERACTIVE=1 KJ_APP_ACTION=update KJ_MUSE_IMAGE_REF=ghcr.io/stanxu-symple/museanyconnect:sha-<7位CommitHash> bash ~/kejilion.sh museAnyConnect"
```

### 3. 数据卷一致性备份（务必同时备份 `init/` 与 `sqlite/`）

> [!CAUTION]
> 备份时**必须完整包含 `init/master.key`、`init/credentials.properties` 与 `sqlite/` 目录**，且因 SQLite 启用了 `WAL` 模式，切勿在容器运行期间仅单独拷贝 `muse-connect.db` 单文件。

```bash
# 停机数秒执行完整一致性打包备份（将 <DATA_DIR> 替换为实际挂载的宿主机数据卷路径）
ssh <your-server> "docker compose --project-directory /home/docker/museAnyConnect stop \
  && umask 077 \
  && tar -czpf /root/museAnyConnect-backup-\$(date +%Y%m%d-%H%M%S).tar.gz -C '<DATA_DIR>' . \
  && docker compose --project-directory /home/docker/museAnyConnect start"
```
