# Campaign Link Platform

[![CI](https://github.com/alksv1/campaign-link-platform/actions/workflows/ci.yml/badge.svg)](https://github.com/alksv1/campaign-link-platform/actions/workflows/ci.yml)

面向营销活动投放场景的渠道短链与点击归因平台。支持按活动管理多渠道投放短链，基于 **L1 Caffeine + L2 Redis 多级路由缓存**、**单机 Singleflight** 与**原生 Redis 分布式锁**提供低延迟 HTTP 302 跳转，并记录点击事件以支持活动与渠道维度的点击统计。

---

## 核心能力

- **活动管理（Campaign）**：支持营销活动的创建、分页列表查询（支持按状态精确过滤）、详情查询、更新与 `DRAFT / ACTIVE / PAUSED / ENDED` 状态管理（暂不提供物理删除），并校验活动起止时间（`endAt > startAt`）。
- **渠道短链管理（TrackingLink）**：支持为活动创建多渠道短链，校验并规范化 `http/https` 目标地址；基于 SHA-256 + Base62 生成 8 位区分大小写的全局唯一短码并支持唯一索引冲突重试；支持按 ID、活动 ID（分页）、短码（区分大小写精确匹配）查询以及独立的状态切换（`DRAFT / ACTIVE / PAUSED / DISABLED`）。
- **短链 302 跳转（Redirect）**：访问 `GET /r/{shortCode}` 时区分大小写匹配短码，校验短链状态为 `ACTIVE`、所属活动状态为 `ACTIVE` 且处于有效时间窗口内；校验通过后记录点击事件并返回 `302 Found`、`Location`（ASCII 规范化 URI）与 `Cache-Control: no-store`。
  - 短码或所属活动不存在返回 `404 Not Found`（RFC 7807 `ProblemDetail` + 业务错误码 `code`）；
  - 短链或活动非 `ACTIVE`、活动未开始或已过期返回 `410 Gone`（附带 `Cache-Control: no-store`）；
  - 404 / 410 拒绝跳转场景以及 `HEAD` 探测请求不会写入点击记录；
  - 点击落库异常时仅记录告警日志与失败计数指标，降级保障 302 跳转主链路正常返回。
- **多级路由缓存与防击穿保护**：
  - **L1 本地缓存（Caffeine）**：`maximumSize`（默认 `10000`）+ 短 `expireAfterWrite` TTL（默认 `30s`），读热路径无锁，并通过单调递增失效代次（`invalidationGeneration`）防止并发读回填覆盖刚失效的条目；
  - **L2 分布式缓存（Redis）**：缓存 `cl:route:{shortCode}` 路由快照 JSON，默认 TTL `300s` 并叠加 `0–60s` 随机抖动；数据库回源采用单条 `INNER JOIN` SQL 原子加载短链与活动快照；Redis 异常时自动 fail-open 回源 MySQL；
  - **写后主动失效（`AFTER_COMMIT`）**：活动更新与短链状态变更在数据库事务提交后通过 `@TransactionalEventListener(phase = AFTER_COMMIT)` 严格按「先删 L2 Redis（按 500 条/批批量 `DEL`），再删 L1 Caffeine（推进失效代次）」顺序失效缓存；
  - **单机 Singleflight（`RouteSingleflight`）**：基于 `ConcurrentHashMap.putIfAbsent` + `CompletableFuture` 合并同一 JVM 内对同一短码的并发 L1 未命中回源；
  - **原生 Redis 分布式锁（`RouteDistributedLock`）**：基于 `StringRedisTemplate` 实现单条原子 `SET key token NX PX leaseMs` 加锁、持锁后 Double-Check L2、有界退避重试（默认最多 `5` 次 × `30ms`）与 Lua 脚本原子校验 token 释放锁；L2 关闭时自动旁路，Redis 故障或重试耗尽时立即 fail-open 回源保障 302 可用性。
- **点击统计（Stats）**：支持记录点击事件（含 `Referer`、`User-Agent`、客户端 IP（来自 `remoteAddr`，在可信代理后可通过 `FORWARD_HEADERS_STRATEGY` 解析转发头）及超长安全截断），并提供按活动查询总点击数及各渠道点击分布（按点击数降序、渠道名升序）。
- **可观测性与工程化**：Actuator 端点通过 `MANAGEMENT_ENDPOINTS_INCLUDE` 按环境变量配置暴露（默认仅 `health`，按需开启 `health,metrics` 暴露 Micrometer 缓存、Singleflight、分布式锁与点击落库指标）；Flyway 管理 MySQL 表结构迁移（`V1`~`V3`）；本地单测与集成测试基于 H2 `MODE=MySQL` + Flyway 并输出 JaCoCo 覆盖率报告；GitHub Actions CI 包含 `build-and-test` 与 `integration-smoke`（真实 MySQL 8.4 + Redis 7.4 全链路冒烟）。

---

## 架构与请求链路

```mermaid
flowchart LR
    Client["调用方 / 运营后台 / 终端用户"]

    subgraph App["Campaign Link Platform (Spring Boot 4.1)"]
        CC["CampaignController\n/api/campaigns"]
        TLC["TrackingLinkController\n/api/campaigns/{id}/tracking-links\n/api/tracking-links/**"]
        RC["RedirectController\nGET /r/{shortCode}"]
        SC["CampaignStatsController\nGET /api/campaigns/{id}/stats"]
        RS["RedirectService\nL1 Caffeine -> Singleflight\n-> L2 Redis -> Dist Lock"]
        INV["RouteCacheInvalidationListener\nAFTER_COMMIT 先删 L2 再删 L1"]
        REC["ClickEventRecorder\n同步落库 + 异常降级"]
    end

    Redis[("Redis 7.4\nL2 路由缓存 (cl:route:*)\n分布式锁 (cl:lock:route:*)")]
    MySQL[("MySQL 8.4\ncampaign / tracking_link / click_event\n(Flyway V1-V3)")]

    Client -->|"建活动 / 更新"| CC --> MySQL
    Client -->|"建渠道短链 / 切换状态"| TLC --> MySQL
    CC -.->|"CampaignUpdatedEvent"| INV
    TLC -.->|"TrackingLinkStatusUpdatedEvent"| INV
    INV -->|"1. 批量/单条 DEL L2\n2. 失效 L1 + 推进代次"| Redis

    Client -->|"GET /r/{shortCode}"| RC
    RC --> RS
    RS -->|"L1 Miss -> Singleflight\n读/写 L2 与分布式锁"| Redis
    RS -->|"L2 Miss -> 持锁 Double-Check\n单 SQL JOIN 回源"| MySQL
    RC -->|"GET 校验通过后记录点击\n(异常不阻塞 302)"| REC --> MySQL
    RC -.->|"302 Found + Location\nCache-Control: no-store"| Client
    Client -->|"查询总点击与渠道分布"| SC --> MySQL
```

---

## 技术栈

| 分类 | 技术选型 |
| --- | --- |
| 语言与运行时 | Java 21 |
| 应用框架 | Spring Boot 4.1（Spring Web MVC、Validation、Actuator、Micrometer） |
| 缓存与并发保护 | Caffeine（L1 本地缓存）、Spring Data Redis（L2 分布式缓存与原生 `SET NX PX` + Lua 分布式锁）、In-Process Singleflight |
| API 文档 | springdoc-openapi 3.3（OpenAPI 3）+ Scalar 交互式文档 |
| 数据访问与迁移 | MyBatis（Spring Boot Starter 4.1）、HikariCP、Flyway |
| 存储与基础设施 | MySQL 8.4、Redis 7.4、Docker Compose |
| 测试与 CI | JUnit 5、Mockito、MockMvc、H2（`MODE=MySQL`）、JaCoCo、GitHub Actions |

---

## API 列表

### 交互式 API 文档（OpenAPI 3 + Scalar）

服务启动后可直接访问交互式文档与 OpenAPI 规范：

- **Scalar 交互式文档**：`http://localhost:8080/scalar`
- **OpenAPI 3 JSON**：`http://localhost:8080/v3/api-docs`

> 提示：
> - 调试短链跳转接口 `GET /r/{shortCode}` 时，浏览器端调试器会自动跟随 302 跳转并可能受目标站 CORS 限制；如需查看原始 `302 Found` 状态码与 `Location` / `Cache-Control: no-store` 响应头，建议使用 `curl -i http://localhost:8080/r/{shortCode}`。
> - 生产环境可通过环境变量关闭文档入口：`SPRINGDOC_ENABLED=false`（对应 `springdoc.api-docs.enabled`）与 `SCALAR_ENABLED=false`（对应 `scalar.enabled`）。

### 健康检查与指标

| Method | Path | 说明 |
| --- | --- | --- |
| `GET` | `/actuator/health` | 返回服务健康状态及 `db`、`redis` 组件状态（默认暴露） |
| `GET` | `/actuator/metrics/{name}` | 当配置 `MANAGEMENT_ENDPOINTS_INCLUDE=health,metrics` 时暴露 Micrometer 指标（含 `campaignlink.cache.l1.*`、`campaignlink.cache.l2.*`、`campaignlink.cache.singleflight.*`、`campaignlink.cache.lock.*`、`campaignlink.click.record.failed` 等） |

### 活动管理（Campaign）

| Method | Path | 说明 |
| --- | --- | --- |
| `POST` | `/api/campaigns` | 创建活动（`name` 必填；`status` 可选，默认 `DRAFT`，支持 `DRAFT/ACTIVE/PAUSED/ENDED`；`startAt/endAt` 可选），返回 `201 Created` 与 `Location` |
| `GET` | `/api/campaigns` | 分页查询活动列表（按 `id DESC` 排序，支持 `page`、`size`（1–100）及可选 `status` 精确过滤） |
| `GET` | `/api/campaigns/{id}` | 按 ID 查询活动详情 |
| `PUT` | `/api/campaigns/{id}` | 更新活动名称、状态与时间窗口，事务提交后自动失效该活动名下短链的 L2/L1 路由缓存 |

### 渠道短链管理（TrackingLink）

| Method | Path | 说明 |
| --- | --- | --- |
| `POST` | `/api/campaigns/{campaignId}/tracking-links` | 为指定活动创建渠道短链（`channel`、`targetUrl` 必填；`status` 可选，默认 `DRAFT`，支持 `DRAFT/ACTIVE/PAUSED/DISABLED`），返回 `201 Created` 与生成的 8 位短码 |
| `GET` | `/api/campaigns/{campaignId}/tracking-links` | 分页查询指定活动下的短链（按 `id DESC` 排序，支持 `page`、`size`（1–100）） |
| `GET` | `/api/tracking-links/{id}` | 按短链 ID 查询详情 |
| `GET` | `/api/tracking-links/code/{shortCode}` | 按短码精确查询详情（区分大小写） |
| `PATCH` | `/api/tracking-links/{id}/status` | 更新短链状态（`DRAFT/ACTIVE/PAUSED/DISABLED`），事务提交后自动失效对应短码的 L2/L1 路由缓存 |

### 短链跳转（Redirect）

| Method | Path | 说明 |
| --- | --- | --- |
| `GET` | `/r/{shortCode}` | 经 L1 → Singleflight → L2 → 分布式锁 → MySQL 解析路由，校验通过返回 `302 Found`、`Location: <targetUrl>`、`Cache-Control: no-store` 并记录点击事件（`HEAD` 请求不记点击）；不存在返回 `404`；状态不可用或不在有效期内返回 `410`（附带 `Cache-Control: no-store`） |

### 点击统计（Stats）

| Method | Path | 说明 |
| --- | --- | --- |
| `GET` | `/api/campaigns/{campaignId}/stats` | 查询活动总点击数 `totalClicks` 与各渠道点击分布 `channelStats` |

---

## 核心配置项（环境变量）

常用缓存、防击穿、连接池与监控开关均支持通过环境变量覆盖（默认值定义见 [`src/main/resources/application.yaml`](src/main/resources/application.yaml) 与 [`docker-compose.yaml`](docker-compose.yaml)）：

| 环境变量 | 默认值 | 说明 |
| --- | --- | --- |
| `CACHE_L1_ENABLED` / `CACHE_L1_MAX_SIZE` / `CACHE_L1_TTL_SECONDS` | `true` / `10000` / `30` | L1 Caffeine 本地路由缓存开关、最大条目数与写入后过期时间（秒） |
| `CACHE_L2_ENABLED` / `CACHE_L2_TTL_SECONDS` / `CACHE_L2_JITTER_SECONDS` | `true` / `300` / `60` | L2 Redis 路由缓存开关、基础 TTL（秒）与随机抖动上限（秒） |
| `SINGLEFLIGHT_ENABLED` | `true` | 单机 Singleflight 并发回源合并开关 |
| `CACHE_LOCK_ENABLED` / `CACHE_LOCK_LEASE_MS` | `true` / `3000` | 跨实例原生 Redis 分布式锁开关与租约时长（毫秒） |
| `CACHE_LOCK_RETRY_MAX_ATTEMPTS` / `CACHE_LOCK_RETRY_WAIT_MS` | `5` / `30` | 分布式锁竞争时的最大退避重试次数与单次退避等待时长（毫秒） |
| `MANAGEMENT_ENDPOINTS_INCLUDE` | `health` | Actuator 暴露端点列表（如按需开启 `health,metrics`） |
| `HIKARI_MAX_POOL_SIZE` / `HIKARI_MIN_IDLE` | `20` / `10` | HikariCP 数据库连接池最大连接数与最小空闲连接数 |
| `SPRINGDOC_ENABLED` / `SCALAR_ENABLED` | `true` / `true` | OpenAPI JSON 与 Scalar 交互式文档开关 |
| `FORWARD_HEADERS_STRATEGY` | `none` | 反向代理转发头解析策略（仅在可信代理后按需开启，如 `framework` / `native`） |

---

## 本地快速启动与测试指南

### 1. 运行测试与构建（无需外部 MySQL / Redis）

单元测试与端到端集成测试使用内存数据库 H2（`MODE=MySQL`）与 Flyway 自动建表，可直接执行：

```bash
# Linux / macOS
./mvnw clean verify

# Windows (PowerShell / CMD)
mvnw.cmd clean verify
```

### 2. 启动应用（两种方式）

#### 方式一：Docker Compose 一键完整启动（含 App + MySQL + Redis）

无需本机预装 JDK、MySQL 或 Redis，`docker-compose.yaml` 通过原生 `include` 自动引入 `docker-compose.infra.yaml`，一条命令即可构建并拉起完整服务栈：

```bash
# 可选：复制环境变量模板以自定义数据库名称与密码（不复制将使用本地开发默认值）
cp .env.example .env

# 构建应用镜像并后台启动 App、MySQL 8.4 与 Redis 7.4
docker compose up --build -d
```

服务就绪后可直接访问：

- **Scalar 交互式 API 文档**：`http://localhost:8080/scalar`
- **健康检查**：`http://localhost:8080/actuator/health`（确认 `status`、`components.db.status`、`components.redis.status` 均为 `UP`）

查看日志或停止服务：

```bash
docker compose logs -f app
docker compose down
```

#### 方式二：仅启动基础中间件供本地 IDE / Maven 开发

1. 将 `.env.example` 复制为项目根目录下的 `.env`（`src/main/resources/application.yaml` 会自动读取其中的 `MYSQL_PASSWORD`）：

```bash
cp .env.example .env
```

2. 若仅需通过 Docker 启动基础中间件（MySQL 8.4 映射宿主机 **`3306`** 端口，Redis 7.4 映射 **`6379`** 端口），使用基础设施编排文件 `docker-compose.infra.yaml`：

```bash
docker compose -f docker-compose.infra.yaml up -d
```

然后在本地 IDE 或命令行通过环境变量覆盖数据源地址启动应用：

```bash
# Linux / macOS（连接 docker-compose.infra.yaml 暴露的 3306 端口）
SPRING_DATASOURCE_URL="jdbc:mysql://localhost:3306/campaign_link?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true" \
  ./mvnw spring-boot:run
```

```powershell
# Windows PowerShell（连接 docker-compose.infra.yaml 暴露的 3306 端口）
$env:SPRING_DATASOURCE_URL="jdbc:mysql://localhost:3306/campaign_link?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true"
.\mvnw.cmd spring-boot:run
```

3. 如果本机已有监听在 **`3307`** 端口的 MySQL（及 `6379` 端口的 Redis），无需启动 Docker 容器，可直接运行应用：

```bash
# Linux / macOS
./mvnw spring-boot:run

# Windows (PowerShell / CMD)
.\mvnw.cmd spring-boot:run
```

启动后同样可访问 `http://localhost:8080/actuator/health` 与 `http://localhost:8080/scalar` 验证服务状态；停止仅基础设施容器可执行 `docker compose -f docker-compose.infra.yaml down`。

---

## 端到端演示（curl）

以下演示在本地 `http://localhost:8080` 上完整走通「创建活动 → 激活活动 → 创建渠道短链 → 激活短链 → 302 跳转 → 查询统计」闭环：

```bash
# 1. 创建活动（默认 DRAFT 状态）
curl -sS -X POST http://localhost:8080/api/campaigns \
  -H "Content-Type: application/json" \
  -d '{"name":"春季大促活动"}'
# 假设返回活动 id 为 1

# 2. 激活活动为 ACTIVE
curl -sS -X PUT http://localhost:8080/api/campaigns/1 \
  -H "Content-Type: application/json" \
  -d '{"name":"春季大促活动","status":"ACTIVE"}'

# 3. 为活动创建 douyin 渠道短链（默认 DRAFT 状态）
curl -sS -X POST http://localhost:8080/api/campaigns/1/tracking-links \
  -H "Content-Type: application/json" \
  -d '{"channel":"douyin","targetUrl":"https://example.com/landing?utm_source=douyin"}'
# 假设返回短链 id 为 1、shortCode 为 AbCd1234

# 4. 激活短链为 ACTIVE
curl -sS -X PATCH http://localhost:8080/api/tracking-links/1/status \
  -H "Content-Type: application/json" \
  -d '{"status":"ACTIVE"}'

# 5. 访问短链验证 302 跳转（不跟随重定向）
curl -i \
  -H "Referer: https://www.douyin.com/video/1001" \
  -H "User-Agent: DemoClient/1.0" \
  http://localhost:8080/r/AbCd1234
# 预期返回:
# HTTP/1.1 302
# Location: https://example.com/landing?utm_source=douyin
# Cache-Control: no-store

# 6. 查询活动点击统计
curl -sS http://localhost:8080/api/campaigns/1/stats
# 预期返回:
# {"campaignId":1,"totalClicks":1,"channelStats":[{"channel":"douyin","clicks":1}]}
```

---

## 性能基准

所有基准测试均在固定单机 GitHub Actions `ubuntu-latest`（4 vCPU / 16 GB RAM、JVM `-Xms512m -Xmx512m`、MySQL 8.4、Redis 7.4 `0.5 CPU / 256MB`、1,000 条短码、`HOT_COUNT=2`）下采集，仅用于跨版本相对性能对比，不代表生产集群绝对容量上限。

### `v0.1.0` vs `v0.2.0`（`default`）实测摘要

| 并发档位 | 场景 | `v0.1.0` QPS | `v0.2.0` QPS（变化） | `v0.1.0` P50 → `v0.2.0` P50 | `v0.1.0` MySQL QPS → `v0.2.0` MySQL QPS |
| --- | --- | ---: | ---: | ---: | ---: |
| `-c 100 -d 30s` | `uniform` | 4041.45 | 4622.46（`+14.38%`） | `23.32ms` → `19.69ms` | `16187.53` → `9256.93`（`-42.81%`） |
| `-c 100 -d 30s` | `hotkey` | 4353.87 | 5554.34（`+27.57%`） | `21.83ms` → `17.86ms` | `17436.33` → `11122.97`（`-36.21%`） |
| `-c 100 -d 30s` | `penetration` | 4535.79 | 5192.12（`+14.47%`） | `21.30ms` → `19.15ms` | `16790.97` → `9874.30`（`-41.19%`） |
| `-c 100 -d 30s` | `breakdown` | - | 5548.18（`14` 失效波次） | `17.72ms`（P99 `58.15ms`） | `11116.37`（仅 `28` 次分布式锁回源） |
| `-c 300 -d 60s` | `uniform` | 2956.52 | 3504.67（`+18.54%`） | `96.34ms` → `73.12ms` | `11856.45` → `7030.27`（`-40.71%`） |
| `-c 300 -d 60s` | `hotkey` | 3198.58 | 4197.15（`+31.22%`） | `89.32ms` → `50.06ms`（`-43.95%`） | `12823.60` → `8413.20`（`-34.39%`） |
| `-c 300 -d 60s` | `penetration` | 3252.01 | 3980.21（`+22.39%`） | `87.50ms` → `55.44ms` | `12073.88` → `7579.43`（`-37.22%`） |
| `-c 300 -d 60s` | `breakdown` | - | 4213.44（`26` 失效波次） | `50.50ms`（P99 `249.87ms`） | `8450.77`（仅 `53` 次分布式锁回源） |

- **多级缓存收益**：`uniform` / `hotkey` 场景 L1 命中率达 `99.02%–99.39%`，L2 100% 承接 L1 刷新，MySQL 查询放大由 `4.00x` 降至 `2.00x`，MySQL 总 QPS 整体下降 `34%–43%`；相较纯 L2 Redis（`l2-only`），叠加 L1 Caffeine 将常态档 `hotkey` / `uniform` QPS 分别提升 `+36.89%` / `+79.52%`，Redis OPS 由 `2581–4065` 降至 `33.77`。
- **防击穿实测**：在每 `2s` 主动失效 Top-2 热点 L2+L1 缓存的 `breakdown` 场景下，Singleflight 合并了 `97.48%`（`-c 100`）与 `98.74%`（`-c 300`）的并发未命中，分布式锁回源压低至约每热点每波次 `1` 次，吞吐几乎等同于稳态 `hotkey`。

完整压测方法、消融实验与瓶颈分析详见：

- 压测方案与跨版本对照总表：[docs/benchmarks/README.md](docs/benchmarks/README.md)
- `v0.1.0` 实测基线报告：[docs/benchmarks/v0.1.0-baseline.md](docs/benchmarks/v0.1.0-baseline.md)
- `v0.2.0` 多级缓存与防击穿压测报告：[docs/benchmarks/v0.2.0-cache.md](docs/benchmarks/v0.2.0-cache.md)

---

## 部署与安全边界

当前仓库内置的默认 Compose 凭据、免鉴权管理接口与默认开放的 Scalar 文档仅用于本地开发和基准压测演练。生产环境部署时请注意以下边界与加固项：

- **默认本地回环监听**：仓库内默认 Compose 文件仅将宿主机端口绑定至 `127.0.0.1` 回环地址，避免本地服务无意暴露到局域网或公网。
- **管理接口认证授权**：在网关层为管理类接口（`/api/**`）接入认证与授权，避免管理面直接暴露公网。
- **监控端点访问控制**：默认仅暴露 `/actuator/health`（`MANAGEMENT_ENDPOINTS_INCLUDE=health`）；若按需启用 `metrics` 等监控端点，务必将 `/actuator/**` 限制在内网或独立运维端口访问。
- **外部 Secret 注入**：通过外部 Secret 管理系统注入数据库凭据，避免使用默认 Compose 凭据或明文配置。
- **关闭文档端点**：通过 `SPRINGDOC_ENABLED=false` 与 `SCALAR_ENABLED=false` 关闭 OpenAPI 与 Scalar 文档端点。
- **转发头解析边界**：仅在可信反向代理之后启用转发头解析（`FORWARD_HEADERS_STRATEGY`），防止不可信来源伪造转发头信息。
