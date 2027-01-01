# Campaign Link Platform

[![CI](https://github.com/alksv1/campaign-link-platform/actions/workflows/ci.yml/badge.svg)](https://github.com/alksv1/campaign-link-platform/actions/workflows/ci.yml)

面向营销活动投放场景的渠道短链与点击归因服务。提供营销活动与多渠道短链管理、基于多级缓存与韧性保护的 HTTP 302 跳转，以及基于有界内存预聚合和 Apache RocketMQ 5.3.2 的异步点击统计归因。

---

## 核心功能与架构

- **活动管理与封禁控制（Campaign）**：
  - 支持活动创建、按 ID 查询、分页过滤（`DRAFT / ACTIVE / PAUSED / ENDED / BLOCKED / BANNED`）与更新，校验有效时间窗口（`endAt > startAt`），应用与数据库会话统一使用 `Asia/Shanghai` 时区；
  - 支持 `POST /api/campaigns/{id}/block` 与 `POST /api/campaigns/{id}/unblock` 更新活动封禁状态及 `block_reason` / `blocked_at`；已处于 `BLOCKED` 状态的活动拒绝常规 `PUT /api/campaigns/{id}` 编辑（返回 `409 Conflict`）；
  - 写操作在事务 `AFTER_COMMIT` 后经 `RouteCacheInvalidationListener` 依次删除 Redis L2、驱逐本机 Caffeine L1，并可选通过 Redis Pub/Sub（`cl:route:invalidate`）通知对等实例清理本机 L1 缓存。
- **渠道短链管理（TrackingLink）**：
  - 为活动生成 8 位区分大小写的 Base62 短码（SHA-256 + 唯一索引冲突重试），校验并规范化 `http/https` 目标地址；
  - 支持按 ID、活动分页与短码查询，以及独立状态切换（`DRAFT / ACTIVE / PAUSED / DISABLED`）；新建短链提交后同步增量写入 Redis BitMap 布隆过滤器。
- **HTTP 302 短链跳转与保护链路（Redirect）**：
  - **L1 本地缓存（`LocalRouteCache`）**：有界 Caffeine 缓存（默认 `max-size=10000`），支持逻辑过期（默认 `30s` + `0–5s` 抖动）、物理保留期（默认 `330s`）与 256 分片失效代数回填保护。逻辑过期后返回现有快照并提交有界后台线程池异步刷新；在 Redis 故障熔断期间直接复用未物理过期的陈旧条目兜底；
  - **防缓存穿透（`RouteBloomFilter`）**：基于共享 Redis BitMap + Lua 脚本（默认 `expected-insertions=1000000`、`fpp=0.01`，使用 `ThreadLocal<MessageDigest>` 计算 SHA-256 双重哈希）。不存在的短码按概率边界（约 `1 - fpp`）在过滤器层直接返回 `404`；过滤器未就绪、位图缺失、熔断打开或 Redis 异常时一律 fail-open 放行至下游查询，并在后台按周期尝试重新预热恢复；
  - **并发合并与 L2 缓存（`RouteSingleflight` + `RedisRouteCache`）**：同 JVM 内对同一短码的并发未命中通过 `RouteSingleflight` 合并回源；L2 Redis 使用同槽位 `{shortCode}` Hash-Tag 键（`cl:route:{shortCode}` 与失效计数器 `cl:route:inv:{shortCode}`），正常读走单次 `GET`，写失效通过 Lua 原子删除快照并递增失效版本，冷回源回填通过 Lua 校验版本未变化后带随机抖动 TTL（默认 `300s + 0–60s`）写入；
  - **Redis 熔断器（`RedisCircuitBreaker`）**：基于 `resilience4j-circuitbreaker` 封装，配合 Lettuce 短命令超时（默认 `100ms`），在连续失败达阈值（默认 `5` 次）后打开熔断器（默认冷却 `10s`），冷却期内短路 Redis 访问并在窗口到期后执行有界半开探测（默认 `2` 次，全部成功恢复 `CLOSED`，任意探测失败立即重开 `OPEN`）；
  - **MySQL 回源并发限流（`RouteDbBacksourceLimiter`）**：基于非公平 `Semaphore` 仅包裹真实 MySQL 查询（默认最大并发 `20`、等待超时 `20ms`），超限时快速返回 `503 Service Unavailable`（`Retry-After` + `Cache-Control: no-store`）；
  - **状态校验与响应头**：校验通过后对 `GET` 请求同步调用非阻塞异步点击入队，再返回 `302 Found`、`Location`（ASCII URI）与 `Cache-Control: no-store`；不存在返回 `404`；短链/活动非 `ACTIVE`、活动已封禁（`CAMPAIGN_BLOCKED`）或不在有效时间窗内返回 `410 Gone`（`Cache-Control: no-store`）；404 / 410 / 503 与 `HEAD` 请求不记点击。
- **异步点击聚合与统计查询（Stats）**：
  - **有界异步预聚合（`AsyncAggregatingClickEventRecorder`）**：`RedirectController` 在返回 `302` 响应前通过无锁 `AtomicInteger` 近似队列计数评估二态过载保护并执行 O(1) 非阻塞 `ArrayBlockingQueue.offer`（任何异常均捕获隔离，不影响 302 返回）；单后台守护线程按分钟与低基数设备/浏览器维度内存聚合，按时间窗（`1000ms`）、事件数（`10000`）或桶数（`500`）触发批量派发；实现 `SmartLifecycle` 优雅停机排空；也支持 `STATS_ASYNC_ENABLED=false` 回退同步写 `click_event`；
  - **二态过载保护（`StatsDegradationController`）**：仅保留 `NORMAL` / `SHEDDING` 两种状态。队列占用率达上限（默认 `0.85`）或连续派发失败达阈值（默认 `3` 次）时切入 `SHEDDING` 在入口丢弃统计事件以保护 302 跳转延迟；故障冷却到期或队列水位回落至滞回阈值（默认 `0.50`）以下且满足恢复冷却后自动恢复 `NORMAL`；
  - **RocketMQ 5.3.2 削峰与幂等落库**：启用 `STATS_ROCKETMQ_ENABLED=true` 时由 `RocketMqClickBatchDispatcher` 发送批次消息至 `campaign-link-click-stats`，`ClickStatsRocketMqConsumer` 消费并调用 `ClickStatsBatchServiceImpl` 在单事务内执行 `click_batch_dedup` 去重与按 `utf8mb4_0900_ai_ci` 一致的大小写不敏感顺序分块 `UPSERT`（首条消息失败返回 `RECONSUME_LATER` 整批重投，批次中间失败时按 RocketMQ 协议设置 `ackIndex = index - 1` 并返回 `CONSUME_SUCCESS` 仅重投未成功消息）；关闭时通过 `DirectClickBatchDispatcher` 直连入库；
  - **统计查询**：`GET /api/campaigns/{campaignId}/stats` 合并查询历史 `click_event` 与分钟聚合表 `click_stats_minute`。

---

## 请求链路图

```mermaid
flowchart LR
    Client["调用方 / 运营后台 / 终端用户"]

    subgraph App["Campaign Link Platform (Spring Boot 4.1)"]
        CC["CampaignController\n/api/campaigns\nPOST /{id}/block & /unblock"]
        TLC["TrackingLinkController\n/api/campaigns/{id}/tracking-links\n/api/tracking-links/**"]
        RC["RedirectController\nGET /r/{shortCode}"]
        SC["CampaignStatsController\nGET /api/campaigns/{id}/stats"]
        RS["RedirectService\nL1 Caffeine -> Bloom -> Singleflight\n-> L2 Redis (Resilience4j CB)\n-> DB Semaphore -> MySQL"]
        INV["AFTER_COMMIT Listeners\n删 L2 -> 删 L1 -> Redis Pub/Sub 广播\n建链写 Bloom"]
        AGG["AsyncAggregatingClickEventRecorder\n有界队列 + 单线程分钟聚合\n+ 二态过载保护 (NORMAL / SHEDDING)"]
        MQC["ClickStatsRocketMqConsumer\n+ ClickStatsBatchService\n(click_batch_dedup 事务幂等 UPSERT)"]
    end

    Redis[("Redis 7.4\nBitMap 布隆 (cl:bloom:route)\nL2 缓存 (cl:route:*)\nPub/Sub (cl:route:invalidate)")]
    RocketMQ[("Apache RocketMQ 5.3.2\nTopic: campaign-link-click-stats")]
    MySQL[("MySQL 8.4\ncampaign / tracking_link\nclick_event / click_stats_minute\nclick_batch_dedup (Flyway V1-V5)")]

    Client -->|"活动管理 / 封禁 / 解封"| CC --> MySQL
    Client -->|"短链创建 / 状态更新"| TLC --> MySQL
    CC -.->|"AFTER_COMMIT"| INV
    TLC -.->|"AFTER_COMMIT"| INV
    INV -->|"DEL L2 + Pub/Sub / SETBIT Bloom"| Redis

    Client -->|"GET /r/{shortCode}"| RC --> RS
    RS -->|"L1 Miss -> Bloom / L2\n(经 Resilience4j CB 保护)"| Redis
    RS -->|"L2 Miss -> Semaphore\n单 SQL JOIN 回源 (超限 503)"| MySQL
    RC -->|"GET 返回 302 前非阻塞入队"| AGG
    AGG -->|"RocketMQ 模式"| RocketMQ --> MQC --> MySQL
    AGG -.->|"直连模式"| MySQL
    RC -->|"302 Found / 404 / 410 / 503"| Client
    Client -->|"统计查询"| SC --> MySQL
```

---

## 技术栈

| 分类 | 技术选型 |
| --- | --- |
| 语言与框架 | Java 21、Spring Boot 4.1（Web MVC、Validation、Actuator、Micrometer） |
| 缓存与保护 | Caffeine（L1）、Spring Data Redis（L2、BitMap 布隆过滤器、Pub/Sub）、Singleflight、`resilience4j-circuitbreaker`、MySQL 回源 `Semaphore` |
| 异步统计与队列 | 有界 `ArrayBlockingQueue` 内存分钟聚合、二态 `NORMAL/SHEDDING` 过载保护、Apache RocketMQ 5.3.2 |
| 数据访问与迁移 | MyBatis Spring Boot Starter 4.1、HikariCP、Flyway（`V1`–`V5`）、MySQL 8.4、Redis 7.4 |
| API 文档与测试 | springdoc-openapi 3.3 + Scalar、JUnit 6、Mockito、MockMvc、H2（`MODE=MySQL`）、JaCoCo |

---

## API 概览

服务启动后可访问：

- **Scalar 文档**：`http://localhost:8080/scalar`
- **OpenAPI 3 JSON**：`http://localhost:8080/v3/api-docs`
- **健康检查**：`http://localhost:8080/actuator/health`（配置 `MANAGEMENT_ENDPOINTS_INCLUDE=health,metrics` 时暴露 `/actuator/metrics`）

| Method | Path | 说明 |
| --- | --- | --- |
| `POST` | `/api/campaigns` | 创建活动（默认 `DRAFT`） |
| `GET` | `/api/campaigns` | 分页查询活动列表，支持按 `status` 过滤 |
| `GET` | `/api/campaigns/{id}` | 查询活动详情 |
| `PUT` | `/api/campaigns/{id}` | 更新活动（`BLOCKED` 状态拒绝修改，返回 `409`） |
| `POST` | `/api/campaigns/{id}/block` | 封禁活动为 `BLOCKED`，提交后失效 L2/L1 并广播 L1 失效 |
| `POST` | `/api/campaigns/{id}/unblock` | 解除封禁并恢复为 `PAUSED`（默认）或 `ACTIVE` |
| `POST` | `/api/campaigns/{campaignId}/tracking-links` | 创建渠道短链并生成 8 位 Base62 短码 |
| `GET` | `/api/campaigns/{campaignId}/tracking-links` | 分页查询活动下短链 |
| `GET` | `/api/tracking-links/{id}` | 按 ID 查询短链 |
| `GET` | `/api/tracking-links/code/{shortCode}` | 按短码精确查询（区分大小写） |
| `PATCH` | `/api/tracking-links/{id}/status` | 更新短链状态并失效对应缓存 |
| `GET` | `/r/{shortCode}` | 校验路由并返回 `302 Found`（`Location` + `Cache-Control: no-store`）；错误返回 RFC 7807 `ProblemDetail`（`404 / 410 / 503`） |
| `GET` | `/api/campaigns/{campaignId}/stats` | 查询活动总点击数与各渠道点击分布 |

---

## 核心环境变量

完整默认值见 [`src/main/resources/application.yaml`](src/main/resources/application.yaml) 与 [`.env.example`](.env.example)：

| 环境变量 | 默认值 | 说明 |
| --- | --- | --- |
| `CACHE_BLOOM_ENABLED` / `CACHE_BLOOM_EXPECTED_INSERTIONS` / `CACHE_BLOOM_FPP` | `true` / `1000000` / `0.01` | Redis BitMap 布隆过滤器开关、预期容量与误判率目标 |
| `CACHE_L1_ENABLED` / `CACHE_L1_MAX_SIZE` / `CACHE_L1_TTL_SECONDS` | `true` / `10000` / `30` | L1 Caffeine 开关、最大条目数与逻辑过期秒数 |
| `CACHE_L1_LOGICAL_EXPIRE_ENABLED` / `CACHE_L1_STALE_TTL_SECONDS` / `CACHE_L1_LOGICAL_TTL_JITTER_SECONDS` | `true` / `300` / `5` | L1 逻辑过期开关、陈旧宽限期（秒）与随机抖动上限（秒） |
| `CACHE_L1_REFRESH_THREADS` / `CACHE_L1_REFRESH_QUEUE_CAPACITY` | `4` / `256` | L1 后台异步刷新线程池大小与有界队列容量 |
| `CACHE_L2_ENABLED` / `CACHE_L2_TTL_SECONDS` / `CACHE_L2_JITTER_SECONDS` | `true` / `300` / `60` | L2 Redis 路由缓存开关、基础 TTL（秒）与抖动上限（秒） |
| `CACHE_INVALIDATION_PUBSUB_ENABLED` / `CACHE_INVALIDATION_PUBSUB_CHANNEL` | `false`（Compose 为 `true`） / `cl:route:invalidate` | 跨实例 Redis Pub/Sub L1 失效广播开关与频道名 |
| `SINGLEFLIGHT_ENABLED` | `true` | 单机 Singleflight 并发回源合并开关 |
| `REDIS_COMMAND_TIMEOUT` / `REDIS_CONNECT_TIMEOUT` | `100ms` / `500ms` | Lettuce 命令超时与建连超时 |
| `CACHE_REDIS_CB_ENABLED` / `CACHE_REDIS_CB_FAILURE_THRESHOLD` / `CACHE_REDIS_CB_OPEN_DURATION` / `CACHE_REDIS_CB_HALF_OPEN_PROBES` | `true` / `5` / `10s` / `2` | Resilience4j Redis 熔断器开关、失败窗口阈值、熔断冷却时长与半开探测次数 |
| `CACHE_DB_BACKSOURCE_LIMITER_ENABLED` / `CACHE_DB_BACKSOURCE_LIMITER_MAX_CONCURRENT` / `CACHE_DB_BACKSOURCE_LIMITER_ACQUIRE_TIMEOUT` | `true` / `20` / `20ms` | MySQL 回源并发信号量开关、并发上限与等待超时 |
| `STATS_ASYNC_ENABLED` / `STATS_ASYNC_QUEUE_CAPACITY` / `STATS_ASYNC_FLUSH_INTERVAL` | `true` / `65536` / `1000ms` | 异步聚合器开关、有界队列容量与刷盘周期 |
| `STATS_DEGRADATION_ENABLED` / `STATS_DEGRADATION_FORCED_LEVEL` | `true` / 空 | 二态过载保护开关与手动覆盖（`NORMAL` / `SHEDDING`） |
| `STATS_DEGRADATION_SHED_ENTER_RATIO` / `STATS_DEGRADATION_SHED_EXIT_RATIO` / `STATS_DEGRADATION_CONSECUTIVE_FAILURES_TO_SHED` | `0.85` / `0.50` / `3` | 队列进入/退出 `SHEDDING` 水位与连续分发失败阈值 |
| `STATS_DEGRADATION_FAILURE_COOLDOWN` / `STATS_DEGRADATION_RECOVERY_COOLDOWN` | `15s` / `5s` | 故障保护冷却时长与水位恢复防抖时长 |
| `STATS_ROCKETMQ_ENABLED` / `STATS_ROCKETMQ_NAMESRV_ADDR` / `STATS_ROCKETMQ_TOPIC` | `false`（Compose 为 `true`） / `127.0.0.1:9876` / `campaign-link-click-stats` | RocketMQ 统计管线开关、NameServer 地址与 Topic |
| `MANAGEMENT_ENDPOINTS_INCLUDE` / `MANAGEMENT_HEALTH_SHOW_DETAILS` | `health` / `never` | Actuator 暴露端点与健康检查详情策略 |
| `SPRINGDOC_ENABLED` / `SCALAR_ENABLED` / `FORWARD_HEADERS_STRATEGY` | `true` / `true` / `none` | 文档端点开关与反向代理转发头策略 |

---

## 本地运行与测试

### 1. 构建与测试（使用内存 H2，无需外部依赖）

```bash
./mvnw clean verify
```

### 2. Docker Compose 一键启动（App + MySQL 8.4 + Redis 7.4 + RocketMQ 5.3.2）

```bash
cp .env.example .env
docker compose up --build -d
```

服务就绪后可访问 `http://localhost:8080/actuator/health` 与 `http://localhost:8080/scalar`。

### 3. 本地 IDE 开发仅启动基础设施

```bash
# MySQL (3306) + Redis (6379)
docker compose -f docker-compose.infra.yaml up -d

# 如需宿主机联调 RocketMQ，追加宿主机编排文件：
docker compose -f docker-compose.infra.yaml -f docker-compose.rocketmq-host.yaml up -d

# 宿主机启动应用（默认连接 localhost:3306 与 localhost:6379）
MYSQL_PASSWORD=campaign_pass ./mvnw spring-boot:run
```

---

## 基准测试与故障演练（`v0.6.0`）

`v0.6.0` 精简核心版本已通过 CI `432` 项自动化测试（JaCoCo `95.13%` 行覆盖 / `95.64%` 指令覆盖 / `86.71%` 分支覆盖，可执行代码行约 `2,956` 行，较 `v0.5.x` 净缩减约 `31.6%`），并在 GitHub Actions `ubuntu-latest`（4 vCPU）环境完成全量负载与三项故障/封禁演练（详细遥测见 [`docs/benchmarks/v0.6.0-lean-core.md`](docs/benchmarks/v0.6.0-lean-core.md)，压测方法与跨版本演进对照见 [`docs/benchmarks/README.md`](docs/benchmarks/README.md)）：

| 场景 / 档位 | QPS (req/s) | P50 / P99 | 异常错误数 | 关键行为验证 | Actions Run |
| --- | ---: | ---: | ---: | --- | --- |
| `uniform`（`-c 100 -d 30s`） | `7,465.81` | `12.14ms / 200.09ms` | `0` | L1 Hit `100.00%`；Clicks Persisted `224,415` = Stats Delta | [#53102168827](https://github.com/alksv1/campaign-link-platform/actions/runs/53102168827) |
| `hotkey`（`-c 100 -d 30s`） | `15,065.63` | `6.22ms / 30.71ms` | `0` | L1 Hit `100.00%`；Clicks Persisted `452,673` = Stats Delta | [#53102168827](https://github.com/alksv1/campaign-link-platform/actions/runs/53102168827) |
| `penetration`（`-c 100 -d 30s`，100 线程） | `12,633.20` | `7.70ms / 38.92ms` | `0` | 合法 8 位 Base62 不存在短码，Bloom 样本 `37,905 / 37,905` 拦截（仍适用 `fpp=0.01` 理论边界），DB 回源 `0` | [#53102168827](https://github.com/alksv1/campaign-link-platform/actions/runs/53102168827) |
| `breakdown`（`-c 100 -d 30s`，14 波） | `18,001.09` | `5.36ms / 24.28ms` | `0` | Singleflight `75 leader / 819 coalesced`，DB 回源 `28`（`0` rejected） | [#53102168827](https://github.com/alksv1/campaign-link-platform/actions/runs/53102168827) |
| `hotkey`（`-c 300 -d 60s`） | `19,998.15` | `13.81ms / 211.95ms` | `0` | L1 Hit `100.00%`；1 次短暂 Runner 抖动触发 Redis CB 自愈至 `CLOSED` | [#53102178518](https://github.com/alksv1/campaign-link-platform/actions/runs/53102178518) |
| `redis-outage`（`fault-drill`，100 线程） | `15,933.72` | `5.52ms / 130.00ms` | `0` | **PASSED**：Resilience4j CB 自愈至 `CLOSED`；L1 Stale `43,686`；`31,793` 次短路 | [#53102189221](https://github.com/alksv1/campaign-link-platform/actions/runs/53102189221) |
| `mq-outage`（`mq-fault-drill`） | `38,047.59` | `2.29ms / 74.43ms` | `0` | **PASSED**：二态 `NORMAL -> SHEDDING -> NORMAL` 自愈；丢弃 `678,749` 保护 302 延迟 | [#53102198196](https://github.com/alksv1/campaign-link-platform/actions/runs/53102198196) |
| `ban-purge`（`default`） | `34,368.20` | `2.66ms / 15.80ms` | `0` | **PASSED**：探针 `100/100` `410`；cutoff 后 `0` 次 `302`；统一 `BLOCKED` 缓存全周期 DB 回源仅 `3` 次 | [#53102207214](https://github.com/alksv1/campaign-link-platform/actions/runs/53102207214) |

> **测试口径说明**：共享 GitHub Actions Runner 上的绝对 QPS 会随宿主机 CPU 争抢明显波动（同一 `0.6.0` 镜像在 `ban-purge` / `mq-outage` 中达到 `34.4k–38.0k req/s`，而在 `all` / `hotkey -c 300` 中为 `15.1k–20.0k req/s`，期间应用容器 CPU 受限于 `207%–227%` 且出现一次短暂 Redis 抖动）。上述数据用于功能验证、故障自愈闭环与相对行为对照，不作为生产环境的绝对容量声明。

---

## 架构边界与运行约束

- **布隆过滤器概率与容量边界**：`RouteBloomFilter` 按配置 `expected-insertions` 与 `fpp=0.01` 分配 Redis BitMap，存在约 1% 的假阳性率（假阳性会放行至下游缓存与数据库核验，不会误杀合法短链）；标准布隆过滤器不支持按键删除，且在未完成预热、位图缺失或 Redis 熔断期间以 fail-open 模式放行。
- **跨实例缓存失效与并发回填保护边界**：写事务提交后按「删 L2 并原子递增失效版本 -> 删本机 L1 并推进分片代数 -> Redis Pub/Sub（`cl:route:invalidate`）广播」清理缓存；读回源路径通过 `LocalRouteCache` 256 分片失效代数与 `RedisRouteCache` 同槽位 `{shortCode}` 失效计数器（`cl:route:inv:{shortCode}`）+ Lua 条件回填，防止并发读回源将失效前的旧快照写回 L1/L2。Pub/Sub 监听容器启动采用 fail-open 策略，Redis 不可达时不阻断应用启动并在后台重连；当 Redis 故障/熔断期间无法读取或推进共享失效版本，或网络分区导致跨实例 Pub/Sub 广播丢失时，缓存条目按 L1（默认 30s 逻辑 TTL）与 L2 TTL 最终收敛。
- **异步点击统计生产者与消费者可靠性边界**：
  - **生产者侧（Best-Effort）**：302 热路径优先保障跳转延迟，当进程遭遇 `SIGKILL`/断电、内存队列满载或进入 `SHEDDING` 过载保护态时，未落盘的点击事件会被主动丢弃；`STATS_ROCKETMQ_ENABLED=false`（直连模式）下遇到瞬时 DB 故障也会丢弃当前批次以维持后台线程运行；
  - **消费者侧（At-Least-Once + 幂等去重）**：RocketMQ 模式下已成功投递至 Broker 的批次由消费者按 `click_batch_dedup` 单事务去重落库；首条消息落库失败返回 `RECONSUME_LATER` 整批重投，批次中间失败时设置 `ackIndex = index - 1` 并返回 `CONSUME_SUCCESS` 仅重投失败位置及后续消息，避免重复累加。
- **安全配置提醒**：默认 Compose 凭据、免鉴权 `/api/**` 与开启的 Scalar 文档仅适用于本地开发与测试；生产部署请在网关层接入管理面认证授权、通过外部 Secret 注入数据库凭据，并按需关闭 `SPRINGDOC_ENABLED` / `SCALAR_ENABLED` 与限制 `/actuator/**` 内网访问。
