# MuseAnyConnect — Muse HTTP 连接器中转站

**MuseAnyConnect** 是专为 **Muse** 设计的轻量级 HTTP 中转服务（Relay Gateway），基于 **JDK 17 + Spring Boot 3.5 + SQLite 持久化数据库 + Thymeleaf** 构建，将外部平台与远程主机能力统一封装为标准 HTTP REST 接口：

- **X (Twitter) 连接器**：支持 Bearer Token（OAuth 2.0 App-Only / User Token）、OAuth 1.0a（HMAC-SHA1 自动签名）与普通用户网页 Cookie（`auth_token` + `ct0`），支持通用转发以及发推、搜索、用户查询等快捷接口。
- **Telegram 连接器**：同时支持 **Bot API Token（`BOT_TOKEN`）** 与 **个人账号 MTProto（`USER_SESSION`，基于 Go `gotd/td` 极简侧车）**，除机器人收发外，支持直接以个人账号列举所有群组/频道、读取群历史消息、搜索消息、发送/回复/编辑/删除/转发消息与标记已读。
- **SSH 远程服务器连接器**：基于 JSch 支持密码认证与私钥（RSA / Ed25519 / ECDSA）认证，提供 HTTP 命令执行与 SFTP 文件读写接口。
- **Thymeleaf 管理控制台**：轻量级服务端渲染界面，无需 Node/前端构建，支持连接配置增删改查、连通性测试、配置 JSON 导入/导出、在线调试（Playground）与 curl 生成、面向注解的 AI 文档预览，以及实时 SQLite 存储与 JVM 内存监控。

---

## 1. 核心架构与技术选型

| 组件 | 选型 | 说明 |
| :--- | :--- | :--- |
| 运行时 | JDK 17 | 现代 Java 特性与轻量容器运行基线 |
| 框架 | Spring Boot 3.5.11 | Web + Thymeleaf + JDBC（不使用 JPA/Hibernate 以降低内存占用） |
| 出站 HTTP 客户端 | Apache HttpClient 5 (`httpclient5`) | 强制禁用重定向与默认 Cookie/认证缓存，绑定自定义 `DnsResolver` 拦截私网/元数据与 DNS Rebinding，响应体硬上限 8MB |
| 数据库 | SQLite (`sqlite-jdbc`) | 单文件嵌入式持久化（WAL 模式），挂载数据卷后重启不丢配置 |
| SSH 引擎 | `com.github.mwiede:jsch` 0.2.21 | 轻量单包，支持现代 OpenSSH 密钥算法 |
| Telegram 个人账号侧车 | Go 1.25 + `gotd/td` (`tg-user-bridge/`) | 约 15~20MB 静态镜像，支持无状态 `StringSession`、HTTP/SOCKS5 代理与 MTProto 全能力 |
| 前端界面 | Thymeleaf + 原生 CSS/JS | 零构建步骤，开箱即用 |

### 目录结构

```text
museAnyConnect/
├── .github/workflows/
│   └── docker-publish.yml           # GitHub Actions 自动测试、构建并推送 GHCR 多架构镜像
├── AGENTS.md                        # 全局项目约定与 AI 协作规范
├── DEPLOY.md                        # 生产部署与 kejilion.sh 运维完整手册
├── Dockerfile                       # 多阶段轻量级 JDK 17 镜像构建配置
├── .dockerignore                    # Docker 构建上下文忽略规则
├── docker-compose.yml               # 基于 GHCR 镜像的 Docker Compose 部署模板
├── README.md                        # 全局项目文档（本文件）
├── pom.xml                          # Maven 构建配置
├── tg-user-bridge/                  # Telegram 个人账号 MTProto (gotd/td) Go 轻量侧车服务
│   ├── Dockerfile                   # 多架构极简 Alpine 侧车镜像（约 15~20MB）
│   ├── go.mod                       # Go 模块定义
│   ├── main.go / manager.go / ...   # HTTP 桥接服务、Session 池与交互登录逻辑
└── src/
    ├── main/
    │   ├── java/com/muse/connect/
    │   │   ├── MuseAnyConnectApplication.java
    │   │   ├── aidoc/               # 面向注解的 AI 文档引擎 (@AiApiGroup / @AiEndpoint / @AiField)
    │   │   ├── config/              # 配置属性、HttpClient 工厂、Relay 鉴权过滤器
    │   │   ├── controller/          # Thymeleaf 视图控制器 & REST 中转接口
    │   │   ├── model/               # 枚举、连接配置模型、统一响应模型
    │   │   ├── repository/          # Spring JDBC 仓库 & JVM 环形日志缓冲区
    │   │   └── service/             # X / Telegram / SSH 中转与签名核心逻辑
    │   └── resources/
    │       ├── application.yml      # 服务配置与 SQLite / 日志目录参数
    │       ├── schema.sql           # 极简单表 DDL
    │       ├── static/css/app.css   # 控制台样式
    │       └── templates/           # Thymeleaf 页面模板
    └── test/                        # 单元测试与集成测试
```

---

## 2. SQLite 持久化与数据卷设计（核心设计）

为兼顾**容器重启不丢配置**与**极低内存占用**，本项目采用单数据卷 + 极简 SQLite 架构：

1. **移除 JPA / Hibernate**：直接使用 `spring-boot-starter-jdbc` (`JdbcTemplate`)，避免 ORM 元数据、一级缓存、动态代理和额外内存开销。
2. **统一数据卷目录结构**（容器内默认挂载 `/data`，本地默认 `./data`）：
   ```text
   data/
   ├── init/
   │   ├── credentials.properties   # 首次启动自动生成的管理员登录密码（0600 权限，重启自动复用）
   │   └── master.key               # 首次启动自动生成的 AES-256-GCM 主加密密钥（0600 权限，用于加密 SQLite config_json）
   ├── sqlite/
   │   └── muse-connect.db          # SQLite 单文件数据库（WAL 模式，目录 0700 / 文件 0600）
   └── logs/
       └── muse-any-connect.log     # 滚动应用日志（单文件 10MB，保留 7 天，总上限 100MB，目录 0700 / 文件 0600）
   ```
3. **SQLite 参数调优**：
   ```text
   jdbc:sqlite:${MUSE_DATA_DIR}/sqlite/muse-connect.db?journal_mode=WAL&busy_timeout=5000&synchronous=NORMAL&foreign_keys=ON
   ```
   - `HikariCP` 连接池收紧为 `maximum-pool-size=1`，避免 SQLite 并发写锁竞争并压低内存占用。
4. **极简配置 Schema**：SQLite 仅持久化 `connector_profile`（连接器配置）与 `api_key`（托管 API 密钥随机盐/SHA-256 摘要与权限策略）两张低频配置表，**不在数据库中存储明文 API Key、调用日志、审计流水、最近使用时间或登录会话**。
5. **观测与风控状态走有界 JVM 内存**：最近 100 条请求记录存放在 `RelayActivityBuffer`（`ConcurrentLinkedDeque` 定长淘汰），速率限制令牌桶、按 IP 防爆破计数与密钥最近使用时间均驻留有界 JVM 内存，数据库文件不会随调用次数膨胀。

---

## 3. 快速启动

### 环境要求
- JDK 17+
- Maven 3.8+
- Go 1.25+（可选，仅本机源码运行 `tg-user-bridge` 侧车时需要；使用 Docker Compose 部署时无需本机安装）

### 启动命令

```bash
mvn spring-boot:run
```

或打包运行：

```bash
mvn clean package -DskipTests
java -Xms32m -Xmx128m -jar target/muse-any-connect-0.1.0-SNAPSHOT.jar
```

启动后访问：
- **管理控制台 (Thymeleaf)**：`http://localhost:8080/`（开启登录保护后自动跳转 `/login`）
- **在线调试台 (Playground)**：`http://localhost:8080/playground`
- **公开健康检查**：`http://localhost:8080/health`
- **运行状态与 SQLite 存储统计**：`http://localhost:8080/api/stats`

### 可选环境变量 / 配置项 (`application.yml`)

| 配置项 | 环境变量 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `server.port` | `SERVER_PORT` | `8080` | HTTP 服务端口 |
| `muse.data.dir` | `MUSE_DATA_DIR` | `./data`（Docker 内为 `/data`） | 持久化数据根目录（自动创建 `init/`、`sqlite/` 与 `logs/` 子目录） |
| `muse.data.init-dir` | `MUSE_INIT_DIR` | `${MUSE_DATA_DIR}/init` | 初始化目录；首次启动自动生成 `credentials.properties`（管理员随机强密码）与 `master.key`（AES-256-GCM 主加密密钥） |
| `muse.data.sqlite-dir` | `MUSE_SQLITE_DIR` | `${MUSE_DATA_DIR}/sqlite` | SQLite 数据库文件目录 |
| `muse.data.log-dir` | `MUSE_LOG_DIR` | `${MUSE_DATA_DIR}/logs` | 应用滚动日志文件目录 |
| `spring.datasource.url` | `MUSE_SQLITE_URL` | `jdbc:sqlite:${muse.data.sqlite-dir}/muse-connect.db?...` | 可选：自定义完整 SQLite JDBC 连接串 |
| `muse.auth.username` | `MUSE_ADMIN_USERNAME` | `admin` | 首次生成 `credentials.properties` 时的默认管理员账号（密码与初始 API Key 不再支持硬编码或环境变量注入） |
| `muse.auth.session-ttl-minutes` | `MUSE_AUTH_SESSION_TTL_MINUTES` | `720` | 管理员默认会话空闲有效期（分钟，默认 12 小时；未勾选保持登录时下发浏览器会话级 Cookie） |
| `muse.auth.remember-me-days` | `MUSE_AUTH_REMEMBER_ME_DAYS` | `7` | 登录页勾选“保持登录状态”时的长效 `HttpOnly` 会话有效期（天数，范围 `1~30`） |
| `muse.auth.max-failed-attempts` | `MUSE_AUTH_MAX_FAILED_ATTEMPTS` | `5` | 单个 IP 连续登录失败触发锁定的阈值 |
| `muse.auth.lockout-minutes` | `MUSE_AUTH_LOCKOUT_MINUTES` | `15` | 触发防爆破锁定后的冷却时间（分钟） |
| `muse.auth.allow-raw-export` | `MUSE_ALLOW_RAW_EXPORT` | `false` | 默认禁止导出含明文凭据的连接器 JSON；仅在临时迁移备份时显式设为 `true` 开启 |
| `muse.auth.force-secure-cookie` | `MUSE_AUTH_FORCE_SECURE_COOKIE` | `false` | 生产纯 HTTPS 部署建议设为 `true`，强制会话 Cookie 携带 `Secure` 并始终下发 `Strict-Transport-Security`（HSTS）；本机/局域网明文 HTTP 访问保持 `false` |
| `muse.security.allowed-cidrs` | `MUSE_API_ALLOWED_CIDRS` | `""` | 可选：全局 API 来源 IP / CIDR 白名单（逗号分隔，支持 IPv4/IPv6，如 `127.0.0.1/32,100.64.0.0/10`） |
| `muse.security.trusted-proxies` | `MUSE_TRUSTED_PROXIES` | `""` | 可选：受信任反向代理 IP / CIDR 列表；仅直连对端命中时才解析 `X-Forwarded-For` / `X-Forwarded-Proto`，防止伪造转发头绕过限流与白名单 |
| `muse.security.rate-limit-rpm` | `MUSE_API_RATE_LIMIT_RPM` | `120` | API 密钥默认每分钟请求上限（RPM，基于 JVM 有界令牌桶） |
| `muse.security.rate-limit-burst` | `MUSE_API_RATE_LIMIT_BURST` | `30` | API 密钥默认令牌桶突发容量 |
| `muse.security.max-failed-attempts` | `MUSE_API_MAX_FAILED_ATTEMPTS` | `10` | 单个 IP 连续提交无效 API Key 触发锁定的阈值（与 `/login` 独立计数） |
| `muse.security.lockout-minutes` | `MUSE_API_LOCKOUT_MINUTES` | `15` | API 防爆破锁定冷却时间（分钟） |
| `muse.security.default-key-ttl-days` | `MUSE_API_DEFAULT_KEY_TTL_DAYS` | `90` | 控制台签发 API Key 的默认有效期天数（`0` 表示不过期） |
| `muse.security.rotation-grace-hours` | `MUSE_API_ROTATION_GRACE_HOURS` | `24` | 平滑轮换 API Key 时旧密钥自动保留的宽限小时数（`0` 表示立即吊销旧密钥） |
| `muse.security.allow-cloudflare-insights` | `MUSE_CSP_ALLOW_CLOUDFLARE_INSIGHTS` | `true` | 是否在 `Content-Security-Policy` 中放行 Cloudflare 代理自动注入的 Web Analytics 脚本与信标（设为 `false` 则切换为纯同源严格策略） |
| `muse.relay.telegram-bridge-url` | `MUSE_TELEGRAM_BRIDGE_URL` | `http://127.0.0.1:8081` | Telegram 个人账号 `gotd/td` 侧车服务固定地址；出于防 SSRF 强制钉死为本机 `http://127.0.0.1:8081`（不允许修改主机、端口或表单/逐请求覆盖） |
| `muse.relay.telegram-bridge-token` | `MUSE_TELEGRAM_BRIDGE_TOKEN` | `""` | 可选：调用侧车时附带的 `X-Bridge-Token` 共享鉴权密钥（容器内置侧车会自动同步该值） |
| `muse.relay.outbound-proxy-url` | `MUSE_OUTBOUND_PROXY_URL` | `""` | 可选：运维级静态出站代理地址（如 `http://<代理主机>:<端口>`；留空严格直连并走 `SafeDnsResolver`；禁止通过连接器表单或 API 传入自定义代理） |
| — | `MUSE_EMBEDDED_TG_BRIDGE` | `true`（仅 Docker 镜像） | 是否在容器启动时自动拉起内置 `tg-user-bridge` 侧车（仅监听 `127.0.0.1`） |
| `muse.relay.default-timeout-ms` | `MUSE_DEFAULT_TIMEOUT_MS` | `15000` | 外部请求默认超时（毫秒） |
| `muse.relay.activity-buffer-size` | `MUSE_ACTIVITY_BUFFER_SIZE` | `100` | JVM 环形日志最大条数 |

#### 登录权限与安全机制说明
- **基于 `@ApiAccess` 注解的管理面与数据面隔离（默认拒绝）**：
  - `ApiRoutePolicy` 在启动期自动扫描 Spring MVC 的 `RequestMappingHandlerMapping` 与 `@ApiAccess` 注解（方法级优先于类级），并按 `PathPattern.SPECIFICITY_COMPARATOR` 排序，确保字面量管理路由严格优先于模板路径。
  - Web 控制台（`/`、`/connectors/**`、`/api-keys/**`、`/playground`、`/ai-docs`）以及未标注数据面 `@ApiAccess` 或显式标注 `@ApiAccess(adminOnly = true)` 的管理类 API（`GET /api/connectors/export`、`POST /api/connectors`、`POST /api/connectors/import`、`POST /api/connectors/{id}/toggle`、`DELETE /api/connectors/{id}`、`/api/connectors/telegram/auth/**` 等）**仅允许管理员会话 Cookie + CSRF Token 访问，所有 API Key 一律返回 `403`**。
  - 标注了数据面 `@ApiAccess(scope = ..., profileIdParam = ...)` 的中转与只读接口（`/api/relay/**`、`/api/ai/**`、只读 `GET /api/connectors`、`GET /api/connectors/{id}`、`POST /api/connectors/{id}/test`、`GET /api/stats`）通过控制台 `/api-keys` 签发的托管 API Key（格式 `mk_<id>_<secret>`）鉴权，支持细粒度 **Scope**（`relay:x`、`relay:telegram`、`relay:ssh`、`connectors:read`、`ai:docs`）、**连接器 Profile 级绑定**、**单密钥/全局 IP CIDR 白名单**、**过期时间**、**平滑轮换（双密钥宽限期）**与**即时吊销**。
- **零硬编码凭据与数据卷自动初始化**：
  - 彻底移除 `123456` / `123456789` 等硬编码弱默认凭据，也不再通过环境变量写入明文密码或 API Key；
  - 首次启动时仅自动生成高熵随机管理员密码（24 位，存入 `data/init/credentials.properties`）与独立 AES-256-GCM 主加密密钥（存入 `data/init/master.key`），目录 `0700` / 文件 `0600`，不输出明文到日志；**程序不再自动生成任何默认 API Key**，所有机器中转 API Key 均需登录控制台后在 `/api-keys` 按最小权限手动签发；
  - **连接器配置静态加密与数据卷权限收紧**：SQLite `connector_profile.config_json` 在落盘前自动经 AES-256-GCM 加密（按条随机 96-bit IV + 绑定 `profileId` 作为 AAD，兼容并自动加密升级旧版明文记录）；容器启用 `umask 077`，且应用启动期自动将 `data/`、`init/`、`sqlite/`、`logs/` 收紧为 `0700`，将数据库主文件、WAL/SHM 与日志文件收紧为 `0600`；明文导出开关 `MUSE_ALLOW_RAW_EXPORT` 默认关闭（`false`）；
  - 管理员密码在启动期读取后立即在内存派生为 PBKDF2-HMAC-SHA256 摘要并清除明文；托管 API Key 仅在 SQLite 存储随机盐 + SHA-256 摘要（明文仅签发/轮换时展示一次）；
  - 内置独立分桶的按 IP 防爆破锁定（`/login` 与 `/api/**` 独立计数）与纯 JDK 有界内存令牌桶限流（返回 `429` 与 `Retry-After` / `X-RateLimit-*`）；
  - 关闭框架自动信任 `X-Forwarded-*`（`server.forward-headers-strategy: none`），仅在直连对端命中 `MUSE_TRUSTED_PROXIES` 时才采信转发头；同时启用嵌入式 Tomcat 相对路径重定向（`server.tomcat.use-relative-redirects: true`），确保在 Cloudflare / Nginx 等反向代理 HTTPS 终止场景下返回纯相对路径 `Location`（如 `/`、`/login`），避免重定向降级为 `http://` 触发 CSP `form-action 'self'` 拦截；
  - 全量响应自动下发 `Content-Security-Policy`（CSP，默认兼容 Cloudflare Web Analytics 自动注入脚本，可通过 `MUSE_CSP_ALLOW_CLOUDFLARE_INSIGHTS=false` 切回纯同源严格模式）、`X-Content-Type-Options: nosniff`、`X-Frame-Options: DENY` 与 `Referrer-Policy`；公开登录页不暴露任何服务端文件路径、默认账号或数据库配置明细；Cookie 强制 `HttpOnly` + `SameSite=Lax`（未勾选“保持登录状态”时使用关闭浏览器即失效的会话级 Cookie，勾选时下发受控长效 `HttpOnly` Cookie，严禁在前端 `localStorage` 缓存明文凭据），在 HTTPS（含受信任代理 `X-Forwarded-Proto: https`）或显式启用 `MUSE_AUTH_FORCE_SECURE_COOKIE=true` 时自动开启 `Secure` 并下发 `Strict-Transport-Security`（HSTS）；所有 Web 变更表单与管理员写操作 API 强制校验 CSRF Token。
- **纵深防 SSRF 与出站安全锁定（Apache HttpClient 5）**：
  - **官方 HTTPS 强约束**：X 连接器仅允许直连官方 `https://api.x.com`、`https://upload.x.com`（`BEARER_TOKEN` / `OAUTH1A`）或 `https://x.com` + `https://upload.x.com` + `https://abs.twimg.com`（`COOKIE_AUTH`）；Telegram Bot 连接器仅允许直连官方 `https://api.telegram.org`；彻底禁止自定义第三方 `apiBaseUrl`，从根源杜绝把 Bearer / OAuth1 / Cookie / Bot Token 转发到任意目标；
  - **本机侧车严格钉死**：Telegram 个人号 `tg-user-bridge` 侧车通道在策略层与传输层双重钉死本机精确端点 `http://127.0.0.1:8081`（不允许 `localhost`、远程主机、任意本机其他端口或任意 `bridgeUrl` 表单/逐请求覆盖），仅允许请求 14 条固定 `/bridge/*` 路径白名单；
  - **传输层防重定向与防 DNS Rebinding**：基于 Apache HttpClient 5 显式 `disableRedirectHandling()` / `disableCookieManagement()` / `disableAuthCaching()`，公网与侧车双连接池严格隔离；公网通道默认强制直连并通过自定义 `SafeDnsResolver` 在 TCP 建连瞬间校验所有解析 IP 均为公网可路由地址（拒绝私网、回环、链路本地 `169.254.0.0/16` 与云元数据地址）；彻底禁止通过连接器表单或请求体传入自定义 `proxyHost`/`proxyPort`（防止借代理探测内网或绕过 `SafeDnsResolver`），如需代理仅支持由运维在服务端静态配置 `MUSE_OUTBOUND_PROXY_URL` / `TG_BRIDGE_PROXY_URL`（同样拦截云元数据地址），且上游响应体限制最大 8MB。

### Docker 与 GitHub Actions (GHCR) 自动构建部署（单镜像开箱即用）

每次推送代码到 `main` 分支（或推送 `v*.*.*` 标签）时，GitHub Actions（`.github/workflows/docker-publish.yml`）会自动：
1. 执行 `mvn test` 与 `tg-user-bridge` 的 `go test ./...` 验证全部单元测试与集成测试；
2. 多阶段编译 **Java 主服务 + Go `tg-user-bridge` 静态二进制**，打包推送为**一体化多架构镜像**（`linux/amd64` + `linux/arm64`）：
   - 镜像地址：`ghcr.io/stanxu-symple/museanyconnect:latest`
   - 同时生成 `main`、`sha-<commit>` 以及语义化版本标签。
   - 容器启动时由 `docker-entrypoint.sh` 自动以后台非 root 进程拉起内置 `tg-user-bridge`（仅监听容器内回环 `127.0.0.1:8081`，不对外暴露），**单条 `docker run` 即可直接支持 Telegram 个人账号 MTProto 登录与全能力**。

#### 方式一：基于 `kejilion.sh` 一键脚本部署（生产推荐，支持交互选择挂载卷与免提示升级）

详细完整手册请参阅 [DEPLOY.md](DEPLOY.md)。本项目已入驻定制版 `kejilion.sh` 应用市场，首次安装时支持交互式指定任意宿主机数据卷目录（或直接接管已有存量数据目录），升级时自动复用原挂载路径无需重复填写：

```bash
# 海外服务器下载脚本（中国大陆服务器将 raw.githubusercontent.com 前加 https://gh.kejilion.pro/ 并替换为 cn/kejilion.sh）
curl -fsSL -o ~/kejilion.sh https://raw.githubusercontent.com/StanXu-symple/sh/stanxu/kejilion.sh
chmod +x ~/kejilion.sh && cp -f ~/kejilion.sh /usr/local/bin/k 2>/dev/null || true

# 启动专属管理面板（首次安装按提示选择对外端口与宿主机 /data 挂载目录；更新选 2 自动复用）
bash ~/kejilion.sh museAnyConnect

# 或通过环境变量执行非交互式平滑升级
KJ_APP_NONINTERACTIVE=1 KJ_APP_ACTION=update bash ~/kejilion.sh museAnyConnect
```

#### 方式二：单条 `docker run` 直接拉取运行

```bash
docker pull ghcr.io/stanxu-symple/museanyconnect:latest

docker run -d \
  --name muse-any-connect \
  -p 18080:8080 \
  -v ~/museAnyConnect/data:/data \
  --restart unless-stopped \
  ghcr.io/stanxu-symple/museanyconnect:latest
```

挂载 `/data` 后，宿主机 `~/museAnyConnect/data` 目录会自动生成：
- `~/museAnyConnect/data/init/credentials.properties`（首次启动自动生成的管理员登录密码，执行 `cat ~/museAnyConnect/data/init/credentials.properties` 查看后登录控制台并在 `/api-keys` 按需签发 API Key）
- `~/museAnyConnect/data/sqlite/muse-connect.db`（连接器与托管 API Key 哈希持久化，容器升级/重启后自动保留）
- `~/museAnyConnect/data/logs/muse-any-connect.log`（滚动运行日志）

> **自动权限适配**：容器入口脚本会在启动时自动创建 `/data/init`（`0700`）、`/data/sqlite` 与 `/data/logs` 并修正挂载目录属主为非 root 用户 `muse`（UID `10001`），随后自动降权以 `muse` 身份同时启动内置 `tg-user-bridge` 与 Java 主进程，Linux 宿主机直接挂载本地目录也无需手动 `chown`。

#### 方式三：Docker Compose 部署

项目自带的 `docker-compose.yml` 已支持 `IMAGE_REF`、`HOST_PORT`（默认回退 `SERVER_PORT`）与 `${MUSE_HOST_DATA_DIR:-./data}:/data` 数据卷挂载：

```bash
docker compose pull
docker compose up -d
# 查看首次自动生成的管理员登录密码（登录后前往 /api-keys 手动签发 API Key）
cat ./data/init/credentials.properties
```

如需配置可信反代、全局 IP 白名单或限流阈值，可在同目录创建 `.env` 文件后执行 `docker compose up -d`：

```env
MUSE_TRUSTED_PROXIES=127.0.0.1/32,172.16.0.0/12
MUSE_API_ALLOWED_CIDRS=127.0.0.1/32,100.64.0.0/10
MUSE_API_RATE_LIMIT_RPM=120
```

> **提示（首次拉取权限）**：GHCR 首次由 Actions 推送生成的包默认可能是私有状态。如需免登录直接 `docker pull`，请打开 GitHub 仓库右侧 **Packages** → 点击 `museanyconnect` → **Package settings** → **Change visibility** 设为 **Public**；若保持私有，需先用带 `read:packages` 权限的 PAT 执行 `echo "<PAT>" | docker login ghcr.io -u StanXu-symple --password-stdin`。

---

### Telegram 个人账号侧车 (`tg-user-bridge`) 运行与排障说明

- **Docker 部署**：官方镜像已内置 `tg-user-bridge` 二进制并在容器内自动启动（固定监听 `127.0.0.1:8081`），若未显式传入 `MUSE_TELEGRAM_BRIDGE_TOKEN`，入口脚本会自动为容器内主服务与侧车同步生成 256-bit 随机临时共享密钥，**无需额外部署第二个容器**。出于防 SSRF 约束，侧车通道在策略层与传输层均严格钉死 `http://127.0.0.1:8081` 与固定 `/bridge/*` 路径白名单，禁止连接任意其他本机端口或外部主机。
- **本机源码开发模式（需 Go 1.25+）**：若本机直接运行 `mvn spring-boot:run`，需另开一个终端启动侧车；侧车默认且仅允许绑定本机回环 `127.0.0.1:8081`，且**强制要求配置至少 16 位的 `TG_BRIDGE_TOKEN`**（留空将直接拒绝启动，禁止无鉴权运行），并与主服务的 `MUSE_TELEGRAM_BRIDGE_TOKEN` 保持一致：

```bash
cd tg-user-bridge
go mod tidy
# 必须配置不少于 16 位的共享鉴权令牌（默认仅监听 127.0.0.1:8081，禁止 0.0.0.0）
TG_BRIDGE_TOKEN="replace-with-random-secret-32chars" go run .

# 主服务侧同步携带同一令牌启动：
# MUSE_TELEGRAM_BRIDGE_TOKEN="replace-with-random-secret-32chars" mvn spring-boot:run
```

验证侧车健康状态：

```bash
curl -s http://127.0.0.1:8081/health
# 预期返回：{"ok":true,"status":"UP"}
```

#### 本地自行构建镜像

```bash
# 构建一体化镜像（自动编译 Java 主服务 + 内置 tg-user-bridge 侧车）
docker build -t muse-any-connect:local .
docker run -d --name muse-any-connect -p 8080:8080 -v ./data:/data muse-any-connect:local

# 如需单独构建独立侧车镜像：
# docker build -t muse-tg-user-bridge:local ./tg-user-bridge
```

#### 常见配置注意点

| 侧车环境变量 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `TG_BRIDGE_HOST` | `127.0.0.1` | 侧车监听地址；仅允许本机回环 `127.0.0.1`，禁止绑定 `0.0.0.0` 或局域网地址 |
| `TG_BRIDGE_PORT` | `8081` | 侧车 HTTP 监听端口（与主服务钉死端口 `8081` 一致） |
| `TG_BRIDGE_TOKEN` | **必填（≥16 位）** | 强制共享鉴权密钥（空值或少于 16 位直接拒绝启动）；Docker 内置模式未配置时由入口脚本自动生成 256-bit 随机临时密钥并同步给主服务 |
| `TG_BRIDGE_PROXY_URL` | `""`（空表示直连） | 可选：运维级静态出站代理地址（支持 `http://`、`https://`、`socks5://`、`socks5h://`，自动同步 `MUSE_OUTBOUND_PROXY_URL`）；禁止通过请求体传入自定义代理 |

- **无需填写 Telegram 官方 DC IP 与 RSA 公钥**：`https://my.telegram.org/apps` 页面展示的 `Production configuration`（如 `149.154.167.50:443`）与 `-----BEGIN RSA PUBLIC KEY-----` 均已内置在 `gotd/td` 官方协议栈中，连接器表单仅需填写 `App api_id` 与 `App api_hash`，**切勿将 `149.154.167.50:443` 填入表单或接口参数**。
- **网络代理配置（仅限服务端静态环境变量）**：出于防 SSRF 保护，连接器表单与 API **禁止自定义 `proxyHost` / `proxyPort`**；如果部署环境无法直连 X 或 Telegram，请由运维在服务端启动参数或 `.env` 中统一配置 `MUSE_OUTBOUND_PROXY_URL`（或侧车专属 `TG_BRIDGE_PROXY_URL`，默认留空直连）。
- **无状态极简设计**：侧车本身不落地数据库或文件，仅将活跃 MTProto 长连接缓存在内存中；登录生成的 `tg_sess_v1:...` 会话字符串统一保存在主服务的 SQLite 中，重启容器不会丢失登录态。

---

## 4. 连接器配置与认证方式

> 控制台的新建 / 编辑连接器页面已内置各平台与各认证方式的**分步获取教程**（切换应用类型与认证方式时自动联动展示）。

### 4.1 X (Twitter)
- **认证方式 (`authMode`)**：
  - `BEARER_TOKEN`：使用 Bearer Token 调用 X API v2（App-Only Bearer Token 仅读公开数据；OAuth 2.0 User Access Token 支持读写，默认 2 小时过期）。
  - `OAUTH1A`：配置 `apiKey`、`apiSecret`、`accessToken`、`accessTokenSecret`，中转站自动生成 HMAC-SHA1 `Authorization: OAuth ...` 请求头（**推荐长期自动发推**，凭证不会自动过期）。
  - `COOKIE_AUTH`：普通用户免开发者账号模式，配置浏览器 Cookie 中的 `authToken`（`auth_token`）与 `ct0`，中转站自动注入 `Cookie`、`x-csrf-token`、Web Bearer Token 以及动态计算的 `x-client-transaction-id` 签名头（参考 twscrape 算法，遇 403 / 404 自动刷新签名并重试），并自动从 X Web 前端脚本解析最新的 GraphQL `queryId` 与 `featureSwitches`（遇 403 / 404 自动刷新并重试），同时仍支持通过 `graphqlQueryIds` 手动热覆盖（手填值过期时亦会自动降级动态刷新自愈）。
- **如何获取**：
  - **App-Only Bearer Token**：登录 `developer.x.com/en/portal/dashboard` → 打开 App → **Keys and tokens** → **Bearer Token** → **Generate**。
  - **OAuth 2.0 User Access Token (PKCE)**：在 **Settings → User authentication settings** 开启 `Read and write` 与 Callback URI → 记录 `Client ID` → 通过 `https://x.com/i/oauth2/authorize` 授权拿 `code` → 调 `POST https://api.x.com/2/oauth2/token` 换取 `access_token`。
  - **OAuth 1.0a 四元组**：先在 **User authentication settings** 将 **App permissions** 设为 `Read and write` 并保存 → 到 **Keys and tokens** 生成/复制 **Consumer Keys**（API Key & Secret）与 **Access Token and Secret**（确认标注 `Created with Read and Write permissions`，若此前已生成过须点击 **Regenerate**）。
  - **Web Cookie (`auth_token` + `ct0`)**：浏览器登录 `https://x.com` → 按 `F12` 打开开发者工具 → **Application → Storage → Cookies → https://x.com** → 分别复制 `auth_token` 与 `ct0` 的 Value 填入即可。
- **支持字段**：`bearerToken`、`apiKey`、`apiSecret`、`accessToken`、`accessTokenSecret`、`authToken`、`ct0`、`graphqlQueryIds`、`timeoutMs`（上游端点固定为官方 `https://api.x.com` / `https://x.com` / `https://upload.x.com`，禁止自定义第三方 `apiBaseUrl` 与连接器级代理）。

### 4.2 Telegram
- **认证方式 (`authMode`)**：
  - `BOT_TOKEN`：标准 Bot API 模式，自动拼接 `https://api.telegram.org/bot<botToken>/<method>`。
  - `USER_SESSION`：个人账号 MTProto 模式（基于仓库内置的 Go `gotd/td` 侧车 `tg-user-bridge/`），通过单行 `tg_sess_v1:...` 会话字符串持久复用登录态（同时原生兼容直接粘贴 **Python Telethon `StringSession`** 字符串），支持读取任意已加入群组/频道的历史消息、搜索、发/回/改/删/转发消息等完整客户端能力。
- **如何获取**：
  - **Bot Token**：在 Telegram 联系 `@BotFather` 发送 `/newbot` 获取 Bot Token；向机器人发消息后调用 `GET /updates` 从 `message.chat.id` 获取 Chat ID。
  - **个人账号 (`USER_SESSION`)**：登录 `https://my.telegram.org/apps` 申请 `api_id` 与 `api_hash` → 在控制台新建 Telegram（`USER_SESSION`）连接器页面支持 3 种方式获取 Session：
    1. **二维码扫码登录（推荐，免收验证码）**：点击“生成登录二维码”，用手机 Telegram `设置 → 设备 → 连接桌面设备` 扫码确认（若开启两步验证则输入 2FA 云密码），登录成功后自动回填 `telegramSession`；
    2. **手机号验证码登录**：输入带 `+` 国际区号的手机号接收验证码（含可选 2FA）并自动回填；
    3. **导入 Telethon `StringSession`**：支持直接粘贴通过 Python `Telethon` 导出的 `StringSession` 字符串，侧车自动转换识别。
- **支持字段**：
  - Bot 模式：`botToken`、`allowedBotMethods`（可选，逗号分隔方法子集白名单，留空沿用内置安全业务方法白名单，自动拦截 `setWebhook`/`deleteWebhook`/`logOut`/`close`/`setMyCommands` 等管理与生命周期方法）、`defaultChatId`、`parseMode`（`MarkdownV2` / `HTML` / 空）、`timeoutMs`（上游端点固定为官方 `https://api.telegram.org`，禁止自定义 `apiBaseUrl` 与连接器级代理）。
  - 个人账号模式：`telegramApiId`、`telegramApiHash`、`telegramSession`、`telegramBridgeToken`、`defaultChatId`、`parseMode`（`HTML` / 空）、`timeoutMs`（严格直连本机固定端点 `http://127.0.0.1:8081/bridge/*`，禁止自定义 `apiBaseUrl` / `bridgeUrl` 与连接器级代理）。

### 4.3 SSH 远程服务器
- **认证方式 (`authMode`)**：
  - `PASSWORD`：`host`、`port`、`username`、`password`。
  - `PRIVATE_KEY`：`host`、`port`、`username`、`privateKey`（PEM / OpenSSH 私钥文本，可通过 `ssh-keygen -t ed25519` 生成并将 `.pub` 部署到目标机 `~/.ssh/authorized_keys`）、可选 `passphrase`。
- **安全与附加字段**：
  - `allowedCommandPrefixes`（**必填**，逗号分隔命令前缀白名单，例如 `ls,df,uname,uptime,docker ps`；采用默认拒绝策略，运行时若为空直接返回 `403`，禁止通配符与 `sh`/`bash`/`sudo`/`python`/`find`/`tar` 等高危解释器/提权命令，并拦截 `;`、`&`、`|`、`>`、`<`、`$`、`` ` ``、`\` 及控制字符）；
  - `allowedSftpRoots`（可选，逗号分隔绝对目录白名单，例如 `/var/log/app,/opt/muse/work`；**留空默认禁止全部 SFTP 读写**，禁止 `/`、`/etc`、`/root`、`.ssh` 等系统/敏感路径，且运行时通过远端 `realpath` 二次校验防御符号链接逃逸）；
  - `allowSftpWrite`（默认 `false` 关闭；仅在显式开启且配置了 `allowedSftpRoots` 时允许 SFTP 写入）；
  - `strictHostKeyChecking`（**默认 `true` 开启**，防中间人攻击）与 `knownHosts`（开启严格校验时**必填**，填入 `ssh-keyscan -p <端口> <主机>` 获取的目标机 OpenSSH 主机公钥行，例如 `192.168.1.10 ssh-ed25519 AAAA...`）；
  - `timeoutMs`。

---

## 5. Muse HTTP 中转接口规范 (`/api/relay/**`)

> 数据面接口（`/api/relay/**`、只读发现与 `/api/ai/**`）需附带控制台 `/api-keys` 签发的托管密钥请求头：`X-Muse-Key: <your-key>`；连接器写操作与明文导出仅限管理员会话访问。

### 5.1 连接器管理 (`/api/connectors`)
- `GET /api/connectors` — 获取所有连接器（敏感密钥已脱敏）
- `GET /api/connectors/{id}` — 获取单个连接器详情（脱敏）
- `POST /api/connectors` — 新增或更新连接器配置
- `DELETE /api/connectors/{id}` — 删除连接器
- `POST /api/connectors/{id}/test` — 执行连通性测试
- `GET /api/connectors/export` — 导出全部连接器 JSON
- `POST /api/connectors/import` — 批量导入连接器 JSON
- `GET /api/stats` — 查看运行状态、调用计数及 SQLite 存储统计

### 5.2 X 中转接口 (`/api/relay/x/{profileId}`)
- `POST /api/relay/x/{profileId}/request` — 通用 X API 转发
  ```json
  {
    "method": "GET",
    "path": "/2/tweets/search/recent",
    "queryParams": { "query": "spring boot", "max_results": "10" },
    "body": null
  }
  ```
- `POST /api/relay/x/{profileId}/media` — 上传图片到 X 并返回 `mediaId`（支持 JPEG/PNG/WEBP ≤ 5MB、GIF ≤ 15MB，按文件头魔数严格校验；支持 `COOKIE_AUTH`、`OAUTH1A` 与 `BEARER_TOKEN`）
  - **JSON Base64 方式**（`Content-Type: application/json`，兼容 `data:image/...;base64,...` 前缀）：
    ```json
    {
      "dataBase64": "data:image/png;base64,iVBORw0KGgo...",
      "mediaType": "image/png",
      "altText": "可选无障碍图片描述"
    }
    ```
  - **Multipart 文件上传方式**（`Content-Type: multipart/form-data`，同一路径）：
    ```bash
    curl -X POST http://localhost:8080/api/relay/x/x-main/media \
      -H "X-Muse-Key: <your-key>" \
      -F "file=@photo.jpg" \
      -F "altText=可选图片描述"
    ```
- `POST /api/relay/x/{profileId}/tweet` — 快捷发推（支持纯文本、已有 `mediaIds`、或单次请求内联 `media` Base64 图文一体发帖；最多 4 张静态图或 1 张动态 GIF，支持仅发图片无正文）
  ```json
  {
    "text": "Hello from MuseAnyConnect!",
    "replyToTweetId": null,
    "mediaIds": [],
    "media": [
      {
        "dataBase64": "data:image/png;base64,iVBORw0KGgo...",
        "mediaType": "image/png",
        "altText": "可选图片描述"
      }
    ]
  }
  ```
- `GET /api/relay/x/{profileId}/search?query=...&maxResults=10` — 快捷近期推文搜索
- `GET /api/relay/x/{profileId}/users/by/username/{username}` — 快捷用户信息查询

### 5.3 Telegram 中转接口 (`/api/relay/telegram/{profileId}`)
- `POST /api/relay/telegram/{profileId}/send` — 快捷发送或回复文本消息（**`BOT_TOKEN` 与 `USER_SESSION` 通用**）
  ```json
  {
    "chatId": "-1001234567890",
    "text": "Muse notification",
    "parseMode": "HTML",
    "disableNotification": false,
    "replyToMessageId": 1024
  }
  ```
- **Bot API 专属接口 (`BOT_TOKEN`)**：
  - `GET /api/relay/telegram/{profileId}/updates?offset=0&limit=20&timeout=0` — 拉取机器人消息更新
  - `POST /api/relay/telegram/{profileId}/method/{method}` — 白名单内的 Bot API 业务方法调用（如 `getMe`、`sendPhoto`、`getChat`、`editMessageText`；默认拒绝 `setWebhook`/`logOut`/`deleteWebhook`/`setMyCommands` 等管理方法，且支持通过 `allowedBotMethods` 进一步收窄）
- **个人账号 MTProto 专属接口 (`USER_SESSION` / `gotd/td`)**：
  - `GET /api/relay/telegram/{profileId}/dialogs?limit=30&offsetDate=0&folderId=0` — 列举所有私聊/群组/超级群/频道并返回标准 `chatId`
  - `GET /api/relay/telegram/{profileId}/history?chatId=-1001234567890&limit=20&offsetId=0` — 读取群组、频道或私聊历史消息（`chatId` 支持 `-100...`、`-...`、用户 ID、`@username` 或 `me`）
  - `GET /api/relay/telegram/{profileId}/search?chatId=-1001234567890&query=keyword&limit=20` — 群内或全局（省略 `chatId`）搜索历史消息
  - `POST /api/relay/telegram/{profileId}/edit` — 编辑消息：`{"chatId":"me","messageId":123,"text":"updated","parseMode":"HTML"}`
  - `POST /api/relay/telegram/{profileId}/delete` — 删除消息：`{"chatId":"-1001234567890","messageIds":[123,124],"revoke":true}`
  - `POST /api/relay/telegram/{profileId}/forward` — 转发消息：`{"fromChatId":"-1001234567890","toChatId":"me","messageIds":[123],"dropAuthor":false,"silent":false}`
  - `POST /api/relay/telegram/{profileId}/read` — 标记已读：`{"chatId":"-1001234567890","maxId":1024}`
  - `GET /api/relay/telegram/{profileId}/resolve?chatId=@telegram` — 解析 `@username` 或会话实体信息
- **控制台交互式登录辅助接口**（管理员鉴权）：
  - `POST /api/connectors/telegram/auth/qr/start` — 发起二维码扫码登录，返回 `qrLoginId`、`qrUrl`（`tg://login?token=...`）与服务端纯 JDK 渲染的 `qrSvg`
  - `POST /api/connectors/telegram/auth/qr/poll` — 轮询扫码状态（或提交 2FA 云密码），确认后返回 `tg_sess_v1:...` 会话字符串
  - `POST /api/connectors/telegram/auth/start` — 发送手机号登录验证码
  - `POST /api/connectors/telegram/auth/verify` — 提交验证码（及可选 2FA 云密码）换取 `tg_sess_v1:...` 会话字符串

### 5.4 SSH 中转接口 (`/api/relay/ssh/{profileId}`)
- `POST /api/relay/ssh/{profileId}/exec` — 远程执行命令
  ```json
  {
    "command": "uname -a && uptime",
    "timeoutMs": 10000
  }
  ```
- `POST /api/relay/ssh/{profileId}/sftp/read` — 读取远程文本文件
  ```json
  {
    "remotePath": "/etc/hostname",
    "maxBytes": 65536
  }
  ```
- `POST /api/relay/ssh/{profileId}/sftp/write` — 写入远程文本文件
  ```json
  {
    "remotePath": "/tmp/muse-note.txt",
    "content": "hello from muse",
    "append": false
  }
  ```

### 5.5 AI 接口文档与注解扩展 (`/api/ai/**` & `/ai-docs`)

本项目内置面向注解编程的动态 AI 文档引擎（零外部依赖），自动扫描 Spring MVC 控制器上标注了 `@AiApiGroup` / `@AiEndpoint` / `@AiField` 的接口，并结合运行时已启用的连接器清单（严格脱敏、零密钥输出）生成 AI 可读文档：

- `GET /api/ai/llms.txt` — 动态生成 Markdown 格式 AI 调用指南（支持 `?onlyActive=true` 仅输出当前已启用连接器对应的接口分组）。
- `GET /api/ai/catalog` — 返回同源结构化 JSON 目录（含已启用连接器元信息与反射出的接口参数定义）。
- `GET /ai-docs` — 控制台可视化预览页，支持筛选与一键复制给 AI。

**后续新增接口只需在 `AiDocMeta` 枚举中登记条目并在控制器加注解，无需改动文档生成器**：
```java
@AiApiGroup(AiDocMeta.GROUP_X_RELAY)
@RestController
@RequestMapping("/api/relay/x/{profileId}")
public class MyController {

    @AiEndpoint(AiDocMeta.EP_X_POST_TWEET)
    @PostMapping("/custom")
    public RelayResponse custom(
            @PathVariable @AiField(AiDocMeta.FIELD_X_PROFILE_ID) String profileId,
            @RequestBody MyRequest req
    ) { ... }
}
```

---

## 6. 安全提示

1. 首次启动后请妥善保管挂载数据卷中的 `data/init/credentials.properties`（仅宿主机管理员可读），公网部署时配合 HTTPS / 内网网关（如 Tailscale、Nginx TLS + `MUSE_TRUSTED_PROXIES`）使用，并推荐在控制台 `/api-keys` 按业务签发最小权限托管密钥。
2. 建议为 SSH 连接配置最小权限专用系统账号，并利用 `allowedCommandPrefixes` 限制可执行命令范围。
3. 控制台界面与普通查询接口默认脱敏密钥（`****`），且明文导出默认关闭（`MUSE_ALLOW_RAW_EXPORT=false`）；仅在需要迁移备份时临时设为 `true`，完成后请及时关闭。请同时妥善备份 `data/init/master.key` 与 `data/sqlite/muse-connect.db`。
