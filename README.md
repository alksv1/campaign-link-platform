# Campaign Link Platform

[![CI](https://github.com/alksv1/campaign-link-platform/actions/workflows/ci.yml/badge.svg)](https://github.com/alksv1/campaign-link-platform/actions/workflows/ci.yml)

面向营销活动投放场景的渠道短链与点击归因平台。支持按活动管理多渠道投放短链，基于 **L1 Caffeine（含逻辑过期与后台异步刷新）+ L2 Redis 多级路由缓存**、**Redis BitMap 布隆过滤器**、**单机 Singleflight**、**原生 Redis 分布式锁**、**Redis 熔断器**与**MySQL 回源并发限流器**提供低延迟、高韧性的 HTTP 302 跳转，并通过 **有界 JVM 异步点击聚合器 + 三级动态背压降级 + Apache RocketMQ 5.3.2 削峰解耦 + 分钟级事务幂等批量 UPSERT** 实现高吞吐、低写放大的活动与渠道维度点击归因统计。

---

## 核心能力

- **活动管理（Campaign）**：支持营销活动的创建、分页列表查询（支持按状态精确过滤）、详情查询、更新与 `DRAFT / ACTIVE / PAUSED / ENDED` 状态管理（暂不提供物理删除），并校验活动起止时间（`endAt > startAt`）。
- **渠道短链管理（TrackingLink）**：支持为活动创建多渠道短链，校验并规范化 `http/https` 目标地址；基于 SHA-256 + Base62 生成 8 位区分大小写的全局唯一短码并支持唯一索引冲突重试；新建短链事务提交后自动增量写入 Redis BitMap 布隆过滤器；支持按 ID、活动 ID（分页）、短码（区分大小写精确匹配）查询以及独立的状态切换（`DRAFT / ACTIVE / PAUSED / DISABLED`）。
- **短链 302 跳转（Redirect）**：访问 `GET /r/{shortCode}` 时区分大小写匹配短码，校验短链状态为 `ACTIVE`、所属活动状态为 `ACTIVE` 且处于有效时间窗口内；校验通过后记录点击事件并返回 `302 Found`、`Location`（ASCII 规范化 URI）与 `Cache-Control: no-store`。
  - 短码或所属活动不存在返回 `404 Not Found`（RFC 7807 `ProblemDetail` + 业务错误码 `code`）；
  - 短链或活动非 `ACTIVE`、活动未开始或已过期返回 `410 Gone`（附带 `Cache-Control: no-store`）；
  - 缓存未命中回源触及 MySQL 回源并发限流上限时快速降级返回 `503 Service Unavailable`（附带 `Retry-After` 与 `Cache-Control: no-store`），避免数据库被雪崩流量打垮；
  - 404 / 410 / 503 拒绝跳转场景以及 `HEAD` 探测请求不会写入点击记录；
  - 默认以 O(1) 非阻塞异步入队方式记录点击（与 MySQL 写入彻底解耦）；点击队列满载、降级熔断或同步回退模式落库异常时均不会阻塞 302 跳转主链路返回。
- **多级路由缓存、防击穿与韧性容错保护**：
  - **L1 本地缓存与逻辑过期（`LocalRouteCache`）**：Caffeine 承载热路径无锁读（默认 `max-size=10000`），采用逻辑过期 TTL（默认 `30s` + `0–5s` 随机抖动）与物理兜底 TTL（`stale-ttl=300s`）。逻辑过期后立即以 `STALE_HIT` 零阻塞返回，并按短码去重提交有界后台线程池（默认 `4` 线程、`256` 队列）异步刷新；单调递增失效代次（`invalidationGeneration`）保证写失效发生后后台刷新绝不回填旧快照；
  - **Redis BitMap 布隆过滤器（`RouteBloomFilter`）**：L1 未命中后前置校验共享 Redis BitMap（默认 `cl:bloom:route`、`expected-insertions=1000000`、`fpp=0.01`），启动期分批预热（默认 `1000` 条/批）并由 Lua 脚本原子校验就绪哨兵，100% 拦截随机不存在短码穿透；未就绪、Redis 熔断打开或异常时自动 fail-open 放行，保障合法短码零误杀；
  - **L2 分布式缓存（`RedisRouteCache`）**：缓存 `cl:route:{shortCode}` 路由快照 JSON，默认 TTL `300s` 并叠加 `0–60s` 随机抖动；数据库回源采用单条 `INNER JOIN` SQL 原子加载短链与活动快照；Redis 异常时自动 fail-open 回源 MySQL；
  - **写后主动失效（`AFTER_COMMIT`）**：活动更新与短链状态变更在数据库事务提交后通过 `RouteCacheInvalidationListener` 严格按「先删 L2 Redis（按 500 条/批批量 `DEL`），再硬删 L1 Caffeine（推进失效代次）」顺序失效缓存；写失效严格优先于 L1 逻辑过期兜底，已暂停或禁用的短链不会被陈旧返回；
  - **单机 Singleflight（`RouteSingleflight`）与原生 Redis 分布式锁（`RouteDistributedLock`）**：同 JVM 内基于 `ConcurrentHashMap.putIfAbsent` + `CompletableFuture` 合并并发 L1 未命中回源；跨实例基于 `StringRedisTemplate` 实现原子 `SET key token NX PX leaseMs` 加锁、持锁后 Double-Check L2、有界退避重试（默认最多 `5` 次 × `30ms`）与 Lua 脚本原子校验 token 释放锁；L2 关闭、熔断打开或重试耗尽时立即 fail-open 回源；
  - **Redis 熔断器（`RedisCircuitBreaker`）**：配合 Lettuce `100ms` 命令超时实现三态熔断（`CLOSED` / `OPEN` / `HALF_OPEN`）；连续失败达阈值（默认 `5` 次）后进入冷却期（默认 `10s`）以 ~0ms 短路所有 Redis 访问（L2、布隆、分布式锁），并自动跳过 L1 后台刷新避免故障期冲击 MySQL；冷却到期后放行有界探测（默认 `2` 次）自动自愈恢复 `CLOSED`；
  - **MySQL 回源并发限流器（`RouteDbBacksourceLimiter`）**：基于有界信号量仅包裹真正的 MySQL 路由查询（默认最大并发 `20`、获取超时 `20ms`），查询返回即释放许可；超限时快速抛出受控 `503 Service Unavailable`（`Retry-After: 1`）保护数据库稳定。
- **异步点击统计、三级降级与 RocketMQ 削峰解耦（Stats）**：
  - **分钟级预聚合与事务幂等批次表（Flyway `V4`）**：新增 `click_stats_minute`（按 `(campaign_id, tracking_link_id, channel, stat_minute, device_type, browser_type)` 唯一键分钟桶预聚合）与 `click_batch_dedup`（批次幂等去重表）；`ClickStatsBatchServiceImpl` 在单事务内先执行 `INSERT IGNORE INTO click_batch_dedup` 判重，再按唯一键确定性升序（`TreeMap`）消除并发 InnoDB 死锁风险并按 `500` 条/块批量执行 `ON DUPLICATE KEY UPDATE` 累加；异常回滚时去重表同步回滚以保障重试可恢复；
  - **有界 JVM 异步聚合器与优雅停机（`AsyncAggregatingClickEventRecorder`）**：默认启用（`STATS_ASYNC_ENABLED=true`），热路径执行 O(1) 非阻塞 `ArrayBlockingQueue`（默认 `65,536`）入队；单守护线程 `click-stats-aggregator` 独占无锁 `HashMap` 聚合，按时间窗（`1000ms`）、事件数（`10,000`）或桶数（`500`）触发批量派发；内置零依赖低基数 `UserAgentParser`（仅在后台线程执行，无正则回溯，归类为有界 `deviceType` / `browserType`）；实现 `SmartLifecycle`（phase `0`，晚于 Web 容器停止、早于 RocketMQ Producer `-100` / Consumer `-200` 与 HikariCP 销毁）保障停机排空尾批不丢；同时保留 `STATS_ASYNC_ENABLED=false` 回退至同步 `click_event` 落库模式（含 `Referer`、`User-Agent`、客户端 IP 及超长安全截断）；
  - **三级动态背压降级与故障熔断（`StatsDegradationController`）**：热路径无锁读 + 立即升级 + 滞回防抖恢复 + 连续分发失败熔断（默认连续 `3` 次失败进 `LEVEL_2`，冷却 `15s` 后步降至 `LEVEL_1` 半开探测，成功后经恢复冷却逐级回归 `LEVEL_0`，支持 `STATS_DEGRADATION_FORCED_LEVEL` 手动覆盖）：
    - `LEVEL_0`（正常态）：100% 精确 PV + 全量渠道归因 + 低基数 UA 解析；
    - `LEVEL_1`（轻量化降级，默认队列占用 `≥60%` 进入、`≤40%` 退出）：跳过 UA 解析（记 `UNKNOWN`），保留 100% 精确 PV，按确定性定点步长（默认 `10%`）保留真实渠道归因，其余归入 `UNSAMPLED`；
    - `LEVEL_2`（熔断弃数，默认队列占用 `≥85%` 进入、`≤50%` 退出，或连续分发失败达阈值）：在入口直接短路丢弃事件、零对象分配，绝对保护 302 跳转延迟与 JVM 内存；
  - **Apache RocketMQ 5.3.2 削峰解耦管线（`STATS_ROCKETMQ_ENABLED`）**：启用时由 `RocketMqClickBatchDispatcher` 将内存预聚合批次发送至 Topic `campaign-link-click-stats`（Tag `batch`），由 `ClickStatsRocketMqConsumer`（默认 `2–4` 并发线程，At-Least-Once + `click_batch_dedup` 幂等去重、毒丸消息隔离、瞬态数据库异常返回 `RECONSUME_LATER` 重试）异步消费入库；关闭时无缝切换 `DirectClickBatchDispatcher` 直连批量落库；
  - **双源兼容统计查询**：`GET /api/campaigns/{id}/stats` 自动合并历史明细表 `click_event` 与分钟聚合表 `click_stats_minute`，返回活动总点击数及各渠道点击分布（按点击数降序、渠道名升序），对外接口契约完全兼容。
- **可观测性与工程化**：Actuator 端点通过 `MANAGEMENT_ENDPOINTS_INCLUDE` 按环境变量配置暴露（默认仅 `health`，按需开启 `health,metrics` 暴露 Micrometer L1/L2 缓存、L1 异步刷新、布隆过滤器、Singleflight、分布式锁、Redis 熔断器、DB 回源限流、异步统计聚合、三级降级、RocketMQ 生产/消费与批次幂等落库指标）；Flyway 管理 MySQL 表结构迁移（`V1`~`V4`）；本地单测与集成测试基于 H2 `MODE=MySQL` + Flyway 并输出 JaCoCo 覆盖率报告；GitHub Actions CI 包含 `build-and-test` 与 `integration-smoke`（真实 MySQL 8.4 + Redis 7.4 + RocketMQ 5.3.2 全链路冒烟）。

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
        AGG["AsyncAggregatingClickEventRecorder\n有界队列 + 单线程分钟聚合 + UA解析\n+ StatsDegradationController (L0/L1/L2)"]
        MQC["ClickStatsRocketMqConsumer\n+ ClickStatsBatchService\n(click_batch_dedup 事务幂等 UPSERT)"]
    end

    Redis[("Redis 7.4\nBitMap 布隆 (cl:bloom:route)\nL2 路由缓存 (cl:route:*)\n分布式锁 (cl:lock:route:*)")]
    RocketMQ[("Apache RocketMQ 5.3.2\nTopic: campaign-link-click-stats\n(STATS_ROCKETMQ_ENABLED=true)")]
    MySQL[("MySQL 8.4\ncampaign / tracking_link / click_event\nclick_stats_minute / click_batch_dedup\n(Flyway V1-V4)")]

    Client -->|"建活动 / 更新"| CC --> MySQL
    Client -->|"建渠道短链 / 切换状态"| TLC --> MySQL
    CC -.->|"CampaignUpdatedEvent"| INV
    TLC -.->|"Created / StatusUpdated"| INV
    INV -->|"1. 失效 L2+硬删 L1\n2. 增量写入 Bloom"| Redis

    Client -->|"GET /r/{shortCode}"| RC
    RC --> RS
    RS -->|"L1 Miss -> Bloom / L2 / Lock\n(经 RedisCircuitBreaker 保护)"| Redis
    RS -->|"L2 Miss -> DB Backsource Limiter\n单 SQL JOIN 回源 (超限快速 503)"| MySQL
    RC -->|"GET 校验通过后 O(1) 非阻塞入队\n(不阻塞 302)"| AGG
    AGG -->|"启用 RocketMQ: 批次生产"| RocketMQ -->|"并发消费"| MQC --> MySQL
    AGG -.->|"关闭 RocketMQ: DirectClickBatchDispatcher"| MySQL
    RC -.->|"302 Found + Location\nCache-Control: no-store"| Client
    Client -->|"查询总点击与渠道分布 (双源合并)"| SC --> MySQL
```

---

## 技术栈

| 分类 | 技术选型 |
| --- | --- |
| 语言与运行时 | Java 21 |
| 应用框架 | Spring Boot 4.1（Spring Web MVC、Validation、Actuator、Micrometer） |
| 缓存与韧性保护 | Caffeine（L1 逻辑过期与后台异步刷新）、Spring Data Redis（L2 缓存、Redis BitMap 布隆过滤器、`SET NX PX` + Lua 分布式锁）、In-Process Singleflight、三态 Redis 熔断器、MySQL 回源并发限流器 |
| 异步统计与消息队列 | 有界 JVM 异步分钟聚合器（`ArrayBlockingQueue` + 零依赖 `UserAgentParser` + `SmartLifecycle`）、三级动态背压降级控制器、Apache RocketMQ 5.3.2（`rocketmq-client 5.3.2`） |
| API 文档 | springdoc-openapi 3.3（OpenAPI 3）+ Scalar 交互式文档 |
| 数据访问与迁移 | MyBatis（Spring Boot Starter 4.1）、HikariCP、Flyway（`V1`–`V4`） |
| 存储与基础设施 | MySQL 8.4、Redis 7.4、Apache RocketMQ 5.3.2、Docker Compose |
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
| `GET` | `/actuator/metrics/{name}` | 当配置 `MANAGEMENT_ENDPOINTS_INCLUDE=health,metrics` 时暴露 Micrometer 指标（含 `campaignlink.cache.l1.*`、`campaignlink.cache.l1.refresh.requests`、`campaignlink.cache.bloom.requests`、`campaignlink.cache.l2.*`、`campaignlink.cache.singleflight.*`、`campaignlink.cache.lock.*`、`campaignlink.cache.redis.circuit_breaker.*`、`campaignlink.cache.db_backsource.requests`、`campaignlink.stats.async.*`、`campaignlink.stats.degradation.*`、`campaignlink.stats.mq.*`、`campaignlink.stats.batch.*`、`campaignlink.click.record.failed` 等） |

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
| `GET` | `/r/{shortCode}` | 经 L1（逻辑过期与陈旧兜底）→ Redis BitMap 布隆过滤器 → Singleflight → L2 → 分布式锁（受 Redis 熔断器保护）→ MySQL 回源并发限流器 → MySQL 解析路由，校验通过返回 `302 Found`、`Location: <targetUrl>`、`Cache-Control: no-store` 并异步入队记录点击（`HEAD` 请求不记点击）；不存在返回 `404`；状态不可用或不在有效期内返回 `410`（`Cache-Control: no-store`）；回源并发超限触发快速降级返回 `503`（`Retry-After` + `Cache-Control: no-store`） |

### 点击统计（Stats）

| Method | Path | 说明 |
| --- | --- | --- |
| `GET` | `/api/campaigns/{campaignId}/stats` | 双源合并查询活动总点击数 `totalClicks` 与各渠道点击分布 `channelStats`（`click_event` 历史明细 + `click_stats_minute` 分钟聚合；若处于 `LEVEL_1` 轻量化降级期间，未采样渠道归入 `UNSAMPLED`） |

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
| `STATS_ASYNC_ENABLED` / `STATS_ASYNC_QUEUE_CAPACITY` / `STATS_ASYNC_FLUSH_INTERVAL` | `true` / `65536` / `1000ms` | 异步点击聚合器开关、有界队列容量与定时刷盘间隔（`false` 时回退同步 `click_event INSERT`） |
| `STATS_ASYNC_MAX_BATCH_EVENTS` / `STATS_ASYNC_MAX_BATCH_BUCKETS` / `STATS_ASYNC_SHUTDOWN_TIMEOUT` | `10000` / `500` / `5s` | 单批触发派发的最大事件数、最大聚合桶数与优雅停机排空等待上限 |
| `STATS_DEGRADATION_ENABLED` / `STATS_DEGRADATION_FORCED_LEVEL` | `true` / 空 | 三级背压降级开关与手动强制降级覆盖（可选 `LEVEL_0` / `LEVEL_1` / `LEVEL_2`） |
| `STATS_DEGRADATION_LEVEL1_ENTER_RATIO` / `STATS_DEGRADATION_LEVEL1_EXIT_RATIO` / `STATS_DEGRADATION_LEVEL1_CHANNEL_SAMPLE_RATE` | `0.60` / `0.40` / `0.10` | `LEVEL_1` 轻量化降级滞回水位阈值与渠道采样率（`10%` 定点步长采样，PV 保持 100%） |
| `STATS_DEGRADATION_LEVEL2_ENTER_RATIO` / `STATS_DEGRADATION_LEVEL2_EXIT_RATIO` | `0.85` / `0.50` | `LEVEL_2` 入口短路弃数滞回水位阈值 |
| `STATS_DEGRADATION_CONSECUTIVE_FAILURES_TO_LEVEL2` / `STATS_DEGRADATION_FAILURE_COOLDOWN` / `STATS_DEGRADATION_RECOVERY_COOLDOWN` | `3` / `15s` / `5s` | 下游派发连续失败进 `LEVEL_2` 阈值、故障熔断冷却时长与逐级恢复防抖驻留时长 |
| `STATS_ROCKETMQ_ENABLED` / `STATS_ROCKETMQ_NAMESRV_ADDR` / `STATS_ROCKETMQ_TOPIC` / `STATS_ROCKETMQ_TAG` | `false`（Compose 默认 `true`） / `127.0.0.1:9876` / `campaign-link-click-stats` / `batch` | RocketMQ 异步统计管线开关、NameServer 地址、Topic 与 Tag（`docker-compose.yaml` 自动启用并指向 `rocketmq-namesrv:9876`） |
| `STATS_ROCKETMQ_SEND_TIMEOUT` / `STATS_ROCKETMQ_SEND_RETRY_TIMES` / `STATS_ROCKETMQ_CONSUME_THREAD_MIN` / `STATS_ROCKETMQ_CONSUME_THREAD_MAX` | `1500ms` / `0` / `2` / `4` | RocketMQ 生产者发送超时、失败重试次数与并发消费线程数范围 |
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

#### 方式一：Docker Compose 一键完整启动（含 App + MySQL + Redis + RocketMQ 5.3.2）

无需本机预装 JDK、MySQL、Redis 或 RocketMQ，`docker-compose.yaml` 通过原生 `include` 自动引入 `docker-compose.infra.yaml` 并拉起 `rocketmq-namesrv`（`127.0.0.1:9876`）与 `rocketmq-broker`（`127.0.0.1:10911`），且自动启用 `STATS_ROCKETMQ_ENABLED=true`，一条命令即可启动完整服务栈：

```bash
# 可选：复制环境变量模板以自定义数据库名称与密码（不复制将使用本地开发默认值）
cp .env.example .env

# 构建应用镜像并后台启动 App、MySQL 8.4、Redis 7.4 与 RocketMQ 5.3.2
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

启动后同样可访问 `http://localhost:8080/actuator/health` 与 `http://localhost:8080/scalar` 验证服务状态（本地 `application.yaml` 默认启用异步聚合直连批量落库 `STATS_ASYNC_ENABLED=true` / `STATS_ROCKETMQ_ENABLED=false`，无需本机额外启动 RocketMQ；如需在 IDE 中联调 RocketMQ，可先运行 `docker compose up -d rocketmq-namesrv rocketmq-broker` 并设置 `STATS_ROCKETMQ_ENABLED=true`）；停止仅基础设施容器可执行 `docker compose -f docker-compose.infra.yaml down`。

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

# 6. 查询活动点击统计（异步聚合默认每 1000ms 刷盘，可等待 1–2 秒后查询）
sleep 2
curl -sS http://localhost:8080/api/campaigns/1/stats
# 预期返回:
# {"campaignId":1,"totalClicks":1,"channelStats":[{"channel":"douyin","clicks":1}]}
```

---

## 性能基准与故障演练

所有基准测试与故障演练均在固定单机 GitHub Actions `ubuntu-latest`（4 vCPU / ~15.6 GiB RAM、JVM `-Xms512m -Xmx512m`、MySQL 8.4、Redis 7.4 `0.5 CPU / 256MB`、可选 Apache RocketMQ 5.3.2、1,000 条短码）下采集，仅用于跨版本相对性能与容错能力验证，不代表生产集群绝对容量上限。

### `v0.1.0` → `v0.2.0` → `v0.3.0` → `v0.4.0`（`default`）跨版本实测摘要

| 并发档位 | 场景 | `v0.1.0` QPS | `v0.2.0` QPS | `v0.3.0` QPS | `v0.4.0` QPS（vs `v0.3.0`） | `v0.4.0` P50 / P99 | `v0.4.0` MySQL INSERT/s |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| `-c 100 -d 30s` | `uniform` | 4041.45 | 4622.46 | 4581.68 | **16313.59 (`3.56x`)** | `5.46ms` / `81.68ms` | `44.17`（`-99.32%` vs 同步） |
| `-c 100 -d 30s` | `hotkey` | 4353.87 | 5554.34 | 5416.53 | **38258.61 (`7.06x`)** | `2.48ms` / `8.00ms` | `22.27`（`-99.70%` vs 同步） |
| `-c 100 -d 30s` | `penetration` | 4535.79 | 5192.12 | 5597.58 | **32104.29 (`5.74x`)** | `2.96ms` / `11.16ms` | `18.67`（`-99.72%` vs 同步） |
| `-c 100 -d 30s` | `breakdown` | - | 5548.18 | 5491.01 | **44691.52 (`8.14x`)** | `2.15ms` / `6.57ms` | `8.93`（`-99.89%` vs 同步） |
| `-c 300 -d 60s` | `uniform` | 2956.52 | 3504.67 | 3328.40 | **24248.11 (`7.29x`)** | `10.98ms` / `365.87ms` | `48.28`（全程 `LEVEL_0`） |
| `-c 300 -d 60s` | `hotkey` | 3198.58 | 4197.15 | 3832.90 | **40018.30 (`10.44x`)** | `7.28ms` / `37.04ms` | `36.13`（全程 `LEVEL_0`） |
| `-c 300 -d 60s` | `penetration` | 3252.01 | 3980.21 | 4112.07 | **34150.42 (`8.30x`)** | `8.70ms` / `40.23ms` | `19.87`（Bloom 100% 拦截） |
| `-c 300 -d 60s` | `breakdown` | - | 4213.44 | 4070.07 | **49071.52 (`12.06x`)** | `6.05ms` / `21.39ms` | `9.83`（MySQL CPU `1.65%`） |

### 核心实测亮点

- **彻底粉碎同步点击写库瓶颈（MySQL `INSERT/s` 降幅 `-99.32%` ~ `-99.89%`）**：同 `0.4.0` 镜像对比同步写库（`sync-stats`），开启异步分钟聚合与 RocketMQ 削峰（`default`）后，`-c 100` 下吞吐跃升 **`2.52x–5.72x`**（`16.3k–44.7k req/s`），`hotkey` / `penetration` / `breakdown` P99 延迟分别压降 **`-88.3%`**（`8.00ms`）、**`-84.9%`**（`11.16ms`）与 **`-87.3%`**（`6.57ms`），写入压缩比最高达 **`10,011x`**；`-c 300 -d 60s` 高压档较 `v0.3.0` 全面提速 **`7.29x–12.06x`**（峰值 **`49,071.52 req/s`**），MySQL CPU 从 `v0.3.0` 的 `210%+` 骤降至 `1.65%–49.37%`。
- **RocketMQ 削峰解耦保障高基数零降级保真**：在 1,000 短码均匀分布的高基数 `uniform` 场景下，本地直连批写（`async-direct`）因单聚合线程被 MySQL 批量 UPSERT 阻塞而触及队列水位降级至 `LEVEL_2`（弃数 `348,375` 条）；引入 RocketMQ 异步生产 + 并发消费（`default`）后全程稳居 **`LEVEL_0 (0)`** 零弃数全保真入库（`490,659` 条），且在 `hotkey` / `penetration` / `breakdown` 下较 `async-direct` 再净增 **`+17.2%` 至 `+21.2%`** 吞吐。
- **Experiment 6（RocketMQ Broker 15s 全冻结演练，`mq-fault-drill -c 100 -d 40s`）全链路通过**：`docker pause` 冻结 Broker 15 秒期间，302 跳转持续输出 **`32,113.68 req/s`**、P50 `2.76ms`、P99 **`12.63ms`**、`1,285,842` 次 `302` 且 **`Unexpected Errors = 0`**；统计链路自动完成 `LEVEL_0 -> LEVEL_2`（连续 3 次发送失败熔断，短路弃数 `445,071` 条且 `qfull=0`）→ `LEVEL_1`（冷却到期半开探测，精确 **`10.000%`** `16961/152644` 渠道采样 + 100% 精确 PV）→ `LEVEL_0 (0)` 自愈，恢复后零重复持续入库（`1,254` 批消费、`859,610` 统计增量），`Drill Validation: PASSED`。
- **缓存穿透 100% 拦截与 Experiment 4（Redis 15s 冻结演练）持续稳健**：布隆过滤器在 `v0.4.0` 高吞吐下仍保持 **100% 穿透拦截**（`-c 100` `96,521/96,521`、`-c 300` `204,854/204,854`，`0` 误杀 `404`）；`v0.3.0` Experiment 4 演练已验证 Redis 15 秒冻结期间熔断短路 `11,359` 次、L1 `STALE_HIT` 兜底 `46,680` 次、回源限流稳控 MySQL 并以 `Unexpected Errors = 0` 自动自愈至 `CLOSED (0)`。

完整压测方法、消融实验、故障演练时间线与瓶颈分析详见：

- 压测方案与跨版本对照总表：[docs/benchmarks/README.md](docs/benchmarks/README.md)
- `v0.1.0` 实测基线报告：[docs/benchmarks/v0.1.0-baseline.md](docs/benchmarks/v0.1.0-baseline.md)
- `v0.2.0` 多级缓存与防击穿压测报告：[docs/benchmarks/v0.2.0-cache.md](docs/benchmarks/v0.2.0-cache.md)
- `v0.3.0` 韧性防护与 Redis 故障演练报告：[docs/benchmarks/v0.3.0-resilience.md](docs/benchmarks/v0.3.0-resilience.md)
- `v0.4.0` 异步点击统计与 RocketMQ 削峰解耦压测报告：[docs/benchmarks/v0.4.0-async-stats.md](docs/benchmarks/v0.4.0-async-stats.md)

---

## 部署、一致性与安全边界

当前仓库内置的默认 Compose 凭据、免鉴权管理接口与默认开放的 Scalar 文档仅用于本地开发和基准压测演练。生产环境部署时请注意以下架构一致性、容量与安全边界：

- **异步点击统计最终一致性与降级弃数边界**：默认 `STATS_ASYNC_ENABLED=true` 下，点击统计为秒级最终一致（受 `STATS_ASYNC_FLUSH_INTERVAL` 与 RocketMQ 消费延迟影响）；进程收到正常停机信号（`SIGTERM`）时会通过 `SmartLifecycle` 按序排空在途队列，但遇宿主机断电或 `SIGKILL` 强杀时，内存中尚未刷盘的窗口事件可能丢失。触发 `LEVEL_1` 轻量化降级时，总 PV 保持 100% 精确，未采样渠道归入 `UNSAMPLED` 且设备/浏览器记为 `UNKNOWN`；触发 `LEVEL_2` 熔断或队列满载时，系统主动弃数以保障 302 跳转延迟与 JVM 内存安全。
- **单实例缓存失效、回源限流与单机容量边界**：当前 L1 Caffeine 写后硬删除（`AFTER_COMMIT` 本地失效）与进程内 MySQL 回源并发限流器（`RouteDbBacksourceLimiter`）均为单 JVM 作用域；多实例部署时，其他节点的 L1 条目未接入跨实例失效同步，将按 L1 逻辑/物理 TTL 自然收敛，且各节点的 DB 回源并发上限按实例独立生效。在 4 vCPU 单机基准测试中，MySQL 写瓶颈已消除，当前单机容量天花板位于 JVM 应用层 CPU（`~225%–243%`，峰值 `~44.7k–49.1k req/s`）。
- **布隆过滤器容量规划**：`RouteBloomFilter` 基于共享 Redis BitMap 实现，支持启动预热与建链增量写入，不支持按单条短码删除位图位；部署前需按预期短码总量合理配置 `CACHE_BLOOM_EXPECTED_INSERTIONS` 与 `CACHE_BLOOM_FPP`。
- **默认本地回环监听**：仓库内默认 Compose 文件仅将宿主机端口（含 App `8080`、MySQL `3306`、Redis `6379`、RocketMQ NameServer `9876` 与 Broker `10911`）绑定至 `127.0.0.1` 回环地址，避免本地服务无意暴露到局域网或公网。
- **管理接口认证授权**：在网关层为管理类接口（`/api/**`）接入认证与授权，避免管理面直接暴露公网。
- **监控端点访问控制**：默认仅暴露 `/actuator/health`（`MANAGEMENT_ENDPOINTS_INCLUDE=health`）；若按需启用 `metrics` 等监控端点，务必将 `/actuator/**` 限制在内网或独立运维端口访问。
- **外部 Secret 注入**：通过外部 Secret 管理系统注入数据库凭据，避免使用默认 Compose 凭据或明文配置。
- **关闭文档端点**：通过 `SPRINGDOC_ENABLED=false` 与 `SCALAR_ENABLED=false` 关闭 OpenAPI 与 Scalar 文档端点。
- **转发头解析边界**：仅在可信反向代理之后启用转发头解析（`FORWARD_HEADERS_STRATEGY`），防止不可信来源伪造转发头信息。
