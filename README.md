# Campaign Link Platform

[![CI](https://github.com/alksv1/campaign-link-platform/actions/workflows/ci.yml/badge.svg)](https://github.com/alksv1/campaign-link-platform/actions/workflows/ci.yml)

面向营销活动投放场景的渠道短链与点击归因平台。支持按活动管理多渠道投放短链，基于 **L1 Caffeine（含逻辑过期与后台异步刷新）+ L2 Redis 多级路由缓存**、**Redis BitMap 布隆过滤器**、**单机 Singleflight**、**原生 Redis 分布式锁**、**Redis 熔断器**与**MySQL 回源并发限流器**提供低延迟、高韧性的 HTTP 302 跳转，并记录点击事件以支持活动与渠道维度的点击统计。

---

## 核心能力

- **活动管理（Campaign）**：支持营销活动的创建、分页列表查询（支持按状态精确过滤）、详情查询、更新与 `DRAFT / ACTIVE / PAUSED / ENDED` 状态管理（暂不提供物理删除），并校验活动起止时间（`endAt > startAt`）。
- **渠道短链管理（TrackingLink）**：支持为活动创建多渠道短链，校验并规范化 `http/https` 目标地址；基于 SHA-256 + Base62 生成 8 位区分大小写的全局唯一短码并支持唯一索引冲突重试；新建短链事务提交后自动增量写入 Redis BitMap 布隆过滤器；支持按 ID、活动 ID（分页）、短码（区分大小写精确匹配）查询以及独立的状态切换（`DRAFT / ACTIVE / PAUSED / DISABLED`）。
- **短链 302 跳转（Redirect）**：访问 `GET /r/{shortCode}` 时区分大小写匹配短码，校验短链状态为 `ACTIVE`、所属活动状态为 `ACTIVE` 且处于有效时间窗口内；校验通过后记录点击事件并返回 `302 Found`、`Location`（ASCII 规范化 URI）与 `Cache-Control: no-store`。
  - 短码或所属活动不存在返回 `404 Not Found`（RFC 7807 `ProblemDetail` + 业务错误码 `code`）；
  - 短链或活动非 `ACTIVE`、活动未开始或已过期返回 `410 Gone`（附带 `Cache-Control: no-store`）；
  - 缓存未命中回源触及 MySQL 回源并发限流上限时快速降级返回 `503 Service Unavailable`（附带 `Retry-After` 与 `Cache-Control: no-store`），避免数据库被雪崩流量打垮；
  - 404 / 410 / 503 拒绝跳转场景以及 `HEAD` 探测请求不会写入点击记录；
  - 点击落库异常时仅记录告警日志与失败计数指标，降级保障 302 跳转主链路正常返回。
- **多级路由缓存、防击穿与韧性容错保护**：
  - **L1 本地缓存与逻辑过期（`LocalRouteCache`）**：Caffeine 承载热路径无锁读（默认 `max-size=10000`），采用逻辑过期 TTL（默认 `30s` + `0–5s` 随机抖动）与物理兜底 TTL（`stale-ttl=300s`）。逻辑过期后立即以 `STALE_HIT` 零阻塞返回，并按短码去重提交有界后台线程池（默认 `4` 线程、`256` 队列）异步刷新；单调递增失效代次（`invalidationGeneration`）保证写失效发生后后台刷新绝不回填旧快照；
  - **Redis BitMap 布隆过滤器（`RouteBloomFilter`）**：L1 未命中后前置校验共享 Redis BitMap（默认 `cl:bloom:route`、`expected-insertions=1000000`、`fpp=0.01`），启动期分批预热（默认 `1000` 条/批）并由 Lua 脚本原子校验就绪哨兵，100% 拦截随机不存在短码穿透；未就绪、Redis 熔断打开或异常时自动 fail-open 放行，保障合法短码零误杀；
  - **L2 分布式缓存（`RedisRouteCache`）**：缓存 `cl:route:{shortCode}` 路由快照 JSON，默认 TTL `300s` 并叠加 `0–60s` 随机抖动；数据库回源采用单条 `INNER JOIN` SQL 原子加载短链与活动快照；Redis 异常时自动 fail-open 回源 MySQL；
  - **写后主动失效（`AFTER_COMMIT`）**：活动更新与短链状态变更在数据库事务提交后通过 `RouteCacheInvalidationListener` 严格按「先删 L2 Redis（按 500 条/批批量 `DEL`），再硬删 L1 Caffeine（推进失效代次）」顺序失效缓存；写失效严格优先于 L1 逻辑过期兜底，已暂停或禁用的短链不会被陈旧返回；
  - **单机 Singleflight（`RouteSingleflight`）与原生 Redis 分布式锁（`RouteDistributedLock`）**：同 JVM 内基于 `ConcurrentHashMap.putIfAbsent` + `CompletableFuture` 合并并发 L1 未命中回源；跨实例基于 `StringRedisTemplate` 实现原子 `SET key token NX PX leaseMs` 加锁、持锁后 Double-Check L2、有界退避重试（默认最多 `5` 次 × `30ms`）与 Lua 脚本原子校验 token 释放锁；L2 关闭、熔断打开或重试耗尽时立即 fail-open 回源；
  - **Redis 熔断器（`RedisCircuitBreaker`）**：配合 Lettuce `100ms` 命令超时实现三态熔断（`CLOSED` / `OPEN` / `HALF_OPEN`）；连续失败达阈值（默认 `5` 次）后进入冷却期（默认 `10s`）以 ~0ms 短路所有 Redis 访问（L2、布隆、分布式锁），并自动跳过 L1 后台刷新避免故障期冲击 MySQL；冷却到期后放行有界探测（默认 `2` 次）自动自愈恢复 `CLOSED`；
  - **MySQL 回源并发限流器（`RouteDbBacksourceLimiter`）**：基于有界信号量仅包裹真正的 MySQL 路由查询（默认最大并发 `20`、获取超时 `20ms`），查询返回即释放许可；超限时快速抛出受控 `503 Service Unavailable`（`Retry-After: 1`）保护数据库稳定。
- **点击统计（Stats）**：支持记录点击事件（含 `Referer`、`User-Agent`、客户端 IP（来自 `remoteAddr`，在可信代理后可通过 `FORWARD_HEADERS_STRATEGY` 解析转发头）及超长安全截断），并提供按活动查询总点击数及各渠道点击分布（按点击数降序、渠道名升序）。
- **可观测性与工程化**：Actuator 端点通过 `MANAGEMENT_ENDPOINTS_INCLUDE` 按环境变量配置暴露（默认仅 `health`，按需开启 `health,metrics` 暴露 Micrometer L1/L2 缓存、L1 异步刷新、布隆过滤器、Singleflight、分布式锁、Redis 熔断器、DB 回源限流与点击落库指标）；Flyway 管理 MySQL 表结构迁移（`V1`~`V3`）；本地单测与集成测试基于 H2 `MODE=MySQL` + Flyway 并输出 JaCoCo 覆盖率报告；GitHub Actions CI 包含 `build-and-test` 与 `integration-smoke`（真实 MySQL 8.4 + Redis 7.4 全链路冒烟）。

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
        RS["RedirectService\nL1 (Fresh/Stale+Async Refresh)\n-> Bloom -> Singleflight\n-> L2 / Dist Lock (Redis CB)\n-> DB Backsource Limiter"]
        INV["AFTER_COMMIT Listeners\n写后失效 L2+L1 / 建链写 Bloom"]
        REC["ClickEventRecorder\n同步落库 + 异常降级"]
    end

    Redis[("Redis 7.4\nBitMap 布隆 (cl:bloom:route)\nL2 路由缓存 (cl:route:*)\n分布式锁 (cl:lock:route:*)")]
    MySQL[("MySQL 8.4\ncampaign / tracking_link / click_event\n(Flyway V1-V3)")]

    Client -->|"建活动 / 更新"| CC --> MySQL
    Client -->|"建渠道短链 / 切换状态"| TLC --> MySQL
    CC -.->|"CampaignUpdatedEvent"| INV
    TLC -.->|"Created / StatusUpdated"| INV
    INV -->|"1. 失效 L2+硬删 L1\n2. 增量写入 Bloom"| Redis

    Client -->|"GET /r/{shortCode}"| RC
    RC --> RS
    RS -->|"L1 Miss -> Bloom / L2 / Lock\n(经 RedisCircuitBreaker 保护)"| Redis
    RS -->|"L2 Miss -> DB Backsource Limiter\n单 SQL JOIN 回源 (超限快速 503)"| MySQL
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
| 缓存与韧性保护 | Caffeine（L1 逻辑过期与后台异步刷新）、Spring Data Redis（L2 缓存、Redis BitMap 布隆过滤器、`SET NX PX` + Lua 分布式锁）、In-Process Singleflight、三态 Redis 熔断器、MySQL 回源并发限流器 |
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
| `GET` | `/actuator/metrics/{name}` | 当配置 `MANAGEMENT_ENDPOINTS_INCLUDE=health,metrics` 时暴露 Micrometer 指标（含 `campaignlink.cache.l1.*`、`campaignlink.cache.l1.refresh.requests`、`campaignlink.cache.bloom.requests`、`campaignlink.cache.l2.*`、`campaignlink.cache.singleflight.*`、`campaignlink.cache.lock.*`、`campaignlink.cache.redis.circuit_breaker.*`、`campaignlink.cache.db_backsource.requests`、`campaignlink.click.record.failed` 等） |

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
| `GET` | `/r/{shortCode}` | 经 L1（逻辑过期与陈旧兜底）→ Redis BitMap 布隆过滤器 → Singleflight → L2 → 分布式锁（受 Redis 熔断器保护）→ MySQL 回源并发限流器 → MySQL 解析路由，校验通过返回 `302 Found`、`Location: <targetUrl>`、`Cache-Control: no-store` 并记录点击事件（`HEAD` 请求不记点击）；不存在返回 `404`；状态不可用或不在有效期内返回 `410`（`Cache-Control: no-store`）；回源并发超限触发快速降级返回 `503`（`Retry-After` + `Cache-Control: no-store`） |

### 点击统计（Stats）

| Method | Path | 说明 |
| --- | --- | --- |
| `GET` | `/api/campaigns/{campaignId}/stats` | 查询活动总点击数 `totalClicks` 与各渠道点击分布 `channelStats` |

---

## 核心配置项（环境变量）

常用缓存、布隆过滤器、逻辑过期、熔断限流、连接池与监控开关均支持通过环境变量覆盖（默认值定义见 [`src/main/resources/application.yaml`](src/main/resources/application.yaml) 与 [`docker-compose.yaml`](docker-compose.yaml)）：

| 环境变量 | 默认值 | 说明 |
| --- | --- | --- |
| `CACHE_BLOOM_ENABLED` / `CACHE_BLOOM_EXPECTED_INSERTIONS` / `CACHE_BLOOM_FPP` | `true` / `1000000` / `0.01` | Redis BitMap 布隆过滤器开关、预期容量与误判率上限 |
| `CACHE_L1_ENABLED` / `CACHE_L1_MAX_SIZE` / `CACHE_L1_TTL_SECONDS` | `true` / `10000` / `30` | L1 Caffeine 本地路由缓存开关、最大条目数与逻辑/基础过期时间（秒） |
| `CACHE_L1_LOGICAL_EXPIRE_ENABLED` / `CACHE_L1_STALE_TTL_SECONDS` / `CACHE_L1_LOGICAL_TTL_JITTER_SECONDS` | `true` / `300` / `5` | L1 逻辑过期开关、物理兜底 TTL（秒）与逻辑过期随机抖动上限（秒） |
| `CACHE_L1_REFRESH_THREADS` / `CACHE_L1_REFRESH_QUEUE_CAPACITY` | `4` / `256` | L1 后台异步刷新线程池大小与有界队列容量 |
| `CACHE_L2_ENABLED` / `CACHE_L2_TTL_SECONDS` / `CACHE_L2_JITTER_SECONDS` | `true` / `300` / `60` | L2 Redis 路由缓存开关、基础 TTL（秒）与随机抖动上限（秒） |
| `SINGLEFLIGHT_ENABLED` | `true` | 单机 Singleflight 并发回源合并开关 |
| `CACHE_LOCK_ENABLED` / `CACHE_LOCK_LEASE_MS` | `true` / `3000` | 跨实例原生 Redis 分布式锁开关与租约时长（毫秒） |
| `CACHE_LOCK_RETRY_MAX_ATTEMPTS` / `CACHE_LOCK_RETRY_WAIT_MS` | `5` / `30` | 分布式锁竞争时的最大退避重试次数与单次退避等待时长（毫秒） |
| `CACHE_REDIS_CB_ENABLED` / `CACHE_REDIS_CB_FAILURE_THRESHOLD` / `CACHE_REDIS_CB_OPEN_DURATION` / `CACHE_REDIS_CB_HALF_OPEN_PROBES` | `true` / `5` / `10s` / `2` | Redis 三态熔断器开关、连续失败阈值、熔断冷却时长与半开探测次数 |
| `CACHE_DB_BACKSOURCE_LIMITER_ENABLED` / `CACHE_DB_BACKSOURCE_LIMITER_MAX_CONCURRENT` / `CACHE_DB_BACKSOURCE_LIMITER_ACQUIRE_TIMEOUT` / `CACHE_DB_BACKSOURCE_LIMITER_RETRY_AFTER_SECONDS` | `true` / `20` / `20ms` / `1` | MySQL 回源并发限流器开关、最大并发许可数、等待超时与 `503` `Retry-After` 秒数 |
| `REDIS_COMMAND_TIMEOUT` / `REDIS_CONNECT_TIMEOUT` | `100ms` / `500ms` | Lettuce 命令超时与建连超时（配合 Redis 熔断器快速感知故障） |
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

## 性能基准与故障演练

所有基准测试与故障演练均在固定单机 GitHub Actions `ubuntu-latest`（4 vCPU / 16 GB RAM、JVM `-Xms512m -Xmx512m`、MySQL 8.4、Redis 7.4 `0.5 CPU / 256MB`、1,000 条短码）下采集，仅用于跨版本相对性能与容错能力验证，不代表生产集群绝对容量上限。

### `v0.1.0` → `v0.2.0` → `v0.3.0`（`default`）跨版本实测摘要

| 并发档位 | 场景 | `v0.1.0` QPS | `v0.2.0` QPS | `v0.3.0` QPS | `v0.3.0` P50 / P99 | `v0.3.0` MySQL QPS | `v0.2.0` → `v0.3.0` Redis OPS |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| `-c 100 -d 30s` | `uniform` | 4041.45 | 4622.46 | 4581.68 | `20.24ms` / `84.36ms` | 9175.13 | `33.77` → `33.77` |
| `-c 100 -d 30s` | `hotkey` | 4353.87 | 5554.34 | 5416.53 | `18.33ms` / `57.36ms` | 10845.73 | `33.77` → `33.77` |
| `-c 100 -d 30s` | `penetration` | 4535.79 | 5192.12 | **5597.58** | `18.78ms` / `60.32ms` | 10091.80（净穿透读库 `0`） | **`3171.10` → `1708.47`（`-46.12%`）** |
| `-c 100 -d 30s` | `breakdown` | - | 5548.18 | 5491.01 | `18.04ms` / `56.40ms` | 11001.07（`28` 次锁回源） | `7.93` → `346.87` |
| `-c 300 -d 60s` | `uniform` | 2956.52 | 3504.67 | 3328.40 | `78.22ms` / `383.11ms` | 6679.60 | `33.73` → `64.15` |
| `-c 300 -d 60s` | `hotkey` | 3198.58 | 4197.15 | 3832.90 | `75.06ms` / `353.72ms` | 7682.90 | `33.73` → `32.97` |
| `-c 300 -d 60s` | `penetration` | 3252.01 | 3980.21 | **4112.07** | `51.34ms` / `281.53ms` | 7427.62（净穿透读库 `0`） | **`2436.72` → `1259.40`（`-48.32%`）** |
| `-c 300 -d 60s` | `breakdown` | - | 4213.44 | 4070.07 | `56.67ms` / `258.07ms` | 8164.02（`52` 次锁回源） | `7.52` → `528.03` |

### `v0.3.0` 核心实测亮点

- **布隆过滤器彻底消除穿透打库（`-100%`）**：`penetration` 场景下 100% 拦截全部不存在短码（`-c 100` `16,746/16,746`、`-c 300` `24,515/24,515`），`0` 次分布式锁、`0` 次无效读库、`0` 误杀 `404`；相较关闭布隆过滤器的 `bloom-off` 消融对照，削减 `-75.27%` Redis 调用（`-52.17%` Redis OPS）与 `-27.83%` P99 延迟（`83.58ms` → `60.32ms`）。
- **L1 逻辑过期稳态 `100.00%` 命中且严守写失效硬删**：`uniform` 与 `hotkey` 场景 L1 命中率达 `100.00%`（`miss = 0`，逻辑过期走 `STALE_HIT` + 后台异步刷新）；每 `2s` 主动 `PATCH` 失效热点的 `breakdown` 场景下 `stale` 严格为 `0`，写后硬删优先于陈旧兜底，Singleflight 合并 `96.81%`（`-c 100`）与 `97.66%`（`-c 300`）并发未命中。
- **Experiment 4（Redis 15s 全冻结故障演练，`fault-drill -c 100 -d 40s`）全链路通过**：`docker pause` 冻结 Redis 15 秒期间实现 **`Unexpected Errors = 0`**，交付 `108,169` 次 `302`（QPS `2845.21`、P50 `29.99ms`、P99 `156.85ms`）；`RedisCircuitBreaker` 完成 `CLOSED -> OPEN -> HALF_OPEN（3 次重开）-> CLOSED (0)` 完整自愈并短路 `11,359` 次 Redis 访问；L1 提供 `46,680` 次 `STALE_HIT` 且跳过 `36,468` 次熔断期后台刷新；`RouteDbBacksourceLimiter` 仅受控拒绝 `62` 次并发超限请求（`64` 次 HTTP `503`，占总请求 `0.056%`），将故障期 MySQL CPU 稳控在 `99.28%`。

完整压测方法、消融实验、故障演练时间线与瓶颈分析详见：

- 压测方案与跨版本对照总表：[docs/benchmarks/README.md](docs/benchmarks/README.md)
- `v0.1.0` 实测基线报告：[docs/benchmarks/v0.1.0-baseline.md](docs/benchmarks/v0.1.0-baseline.md)
- `v0.2.0` 多级缓存与防击穿压测报告：[docs/benchmarks/v0.2.0-cache.md](docs/benchmarks/v0.2.0-cache.md)
- `v0.3.0` 韧性防护与 Redis 故障演练报告：[docs/benchmarks/v0.3.0-resilience.md](docs/benchmarks/v0.3.0-resilience.md)

---

## 部署、一致性与安全边界

当前仓库内置的默认 Compose 凭据、免鉴权管理接口与默认开放的 Scalar 文档仅用于本地开发和基准压测演练。生产环境部署时请注意以下架构一致性、容量与安全边界：

- **单实例缓存失效与回源限流边界**：当前 `v0.3.0` 的 L1 Caffeine 写后硬删除（`AFTER_COMMIT` 本地失效）与进程内 MySQL 回源并发限流器（`RouteDbBacksourceLimiter`）均为单 JVM 作用域，适用于单实例部署；若进行多实例部署，其他节点的 L1 条目未接入跨实例失效同步，将按 L1 逻辑/物理 TTL 自然收敛，且各节点的 DB 回源并发上限按实例独立生效。
- **同步点击写库吞吐边界**：`GET /r/{shortCode}` 在校验通过后同步执行单条 `click_event` `INSERT`（异常时降级记录日志与指标而不阻塞 302 返回）；在 4 vCPU 单机压测中，路由读库已基本清零，但同步 `INSERT` 在 `-c 100` 下使 MySQL CPU 达到 `210%+`，构成当前单机吞吐上限（约 `~5,500–5,600 req/s`）。
- **布隆过滤器容量规划**：`RouteBloomFilter` 基于共享 Redis BitMap 实现，支持启动预热与建链增量写入，不支持按单条短码删除位图位；部署前需按预期短码总量合理配置 `CACHE_BLOOM_EXPECTED_INSERTIONS` 与 `CACHE_BLOOM_FPP`。
- **默认本地回环监听**：仓库内默认 Compose 文件仅将宿主机端口绑定至 `127.0.0.1` 回环地址，避免本地服务无意暴露到局域网或公网。
- **管理接口认证授权**：在网关层为管理类接口（`/api/**`）接入认证与授权，避免管理面直接暴露公网。
- **监控端点访问控制**：默认仅暴露 `/actuator/health`（`MANAGEMENT_ENDPOINTS_INCLUDE=health`）；若按需启用 `metrics` 等监控端点，务必将 `/actuator/**` 限制在内网或独立运维端口访问。
- **外部 Secret 注入**：通过外部 Secret 管理系统注入数据库凭据，避免使用默认 Compose 凭据或明文配置。
- **关闭文档端点**：通过 `SPRINGDOC_ENABLED=false` 与 `SCALAR_ENABLED=false` 关闭 OpenAPI 与 Scalar 文档端点。
- **转发头解析边界**：仅在可信反向代理之后启用转发头解析（`FORWARD_HEADERS_STRATEGY`），防止不可信来源伪造转发头信息。
