# CampaignLink Platform 性能压测指南

本目录记录 `campaign-link-platform` 的可复现性能压测方案、固定控制变量、触发方式及历史版本性能演进对照表。

---

## 一、固定控制变量（Control Variables）

为确保各版本及不同策略预设（`cache_profile`）之间的压测结果具备可比性，GitHub Actions 压测工作流（[`.github/workflows/benchmark.yml`](../../.github/workflows/benchmark.yml)）与编排文件（[`scripts/bench/docker-compose.bench.yaml`](../../scripts/bench/docker-compose.bench.yaml)）固定了以下实验条件：

| 控制项 | 固定配置 | 说明 |
| --- | --- | --- |
| 执行环境 | GitHub Actions `ubuntu-latest`（4 vCPU / 16 GB RAM） | 避免本机环境差异影响横向对比 |
| 应用 JVM | `JAVA_TOOL_OPTIONS="-Xms512m -Xmx512m"` | 固定堆内存大小，消除动态扩容抖动 |
| 文档与监控端点 | `SPRINGDOC_ENABLED=false`、`SCALAR_ENABLED=false`、`MANAGEMENT_ENDPOINTS_INCLUDE=health,metrics` | 关闭文档端点，仅按需暴露健康与 Micrometer 指标（旧镜像忽略未知变量并优雅降级为 `N/A`） |
| 数据库 | `mysql:8.4`（`SPRING_FLYWAY_ENABLED=true`） | 每次压测全新初始化并自动执行 Flyway 迁移（`V1`–`V5`） |
| Redis | `redis:7.4-alpine`，限制 `cpus: "0.5"`、`mem_limit: 256m` | 固定单机热点瓶颈，便于对比多级缓存与韧性保护收益 |
| RocketMQ（可选 `--profile rocketmq`） | `apache/rocketmq:5.3.2`：`rocketmq-namesrv`（`0.5 CPU / 256MB`，JVM `128m`）+ `rocketmq-broker`（`1.0 CPU / 768MB`，JVM `256m`） | 仅在 `STATS_ROCKETMQ_ENABLED=true` 预设（如 `default`、`mq-fault-drill`）下启动并预创建 `campaign-link-click-stats` Topic |
| 数据集规模 | 1 个 `ACTIVE` 活动 + 1,000 条 `ACTIVE` 渠道短链（轮换 `douyin` / `wechat` / `weibo` / `xiaohongshu`） | 由 `scripts/bench/seed.py` 自动造数，并在 `seed_meta.json` 的 `hotLinks` 默认记录前 100 条热点短链 ID 与短码（可通过 `--hot-meta-count` 调整，上限为 `--count`） |
| 热点定义 | 前 `HOT_COUNT=2` 条短码作为爆款热点 | 固定热点集中度 |
| 压测客户端 | `wrk`，默认 `-t4 -c100`，预热 `10s`，正式采样 `30s` | 带 `--latency` 采集 P50 / P75 / P90 / P99 |
| 存储与缓存指标 | MySQL `Questions` / `Com_select` / `Com_insert` 增量 ÷ 时长；Redis `total_commands_processed` 增量 ÷ 时长；Actuator Micrometer 缓存、韧性防护与异步统计/MQ 管线计数器增量；`GET /api/campaigns/{id}/stats` 增量 | 区分 MySQL 读/写负载并量化 L1/L2 命中率、Singleflight 合并、布隆过滤器、Resilience4j 熔断、二态过载保护与 RocketMQ 削峰效果 |

---

## 二、压测场景说明

压测目标接口均为核心跳转路径 `GET /r/{shortCode}`（携带模拟 `User-Agent` 与 `Referer` 请求头）：

1. **`uniform`（均匀分布，[`scripts/bench/uniform.lua`](../../scripts/bench/uniform.lua)）**
   - 在全部 1,000 条合法短码中等概率随机请求，预期状态码全部为 `302`。
2. **`hotkey`（热点倾斜，[`scripts/bench/hotkey.lua`](../../scripts/bench/hotkey.lua)）**
   - 80% 请求集中命中前 `HOT_COUNT`（默认 2）个爆款短码，20% 均匀请求其余长尾短码，预期状态码全部为 `302`。
3. **`penetration`（缓存穿透混合，[`scripts/bench/penetration.lua`](../../scripts/bench/penetration.lua)）**
   - 70% 请求命中前 `HOT_COUNT`（默认 2）个爆款短码，20% 命中合法长尾短码，10% 请求确定不存在的合成短码（`v0.6.0` 起改为严格合法的 8 位 Base62 短码 `zz` + 6 位随机 Base62 字符并排除已造短码碰撞，绕过本地格式预校验以直接度量布隆过滤器拦截效果，预期返回 `404`）；`run_bench.sh` 自动将 `wrk` 线程数设为与连接数相等（如 `-c 100` 使用 `100` 线程）以精确归因合法/不存在请求的响应状态码。
4. **`breakdown`（缓存击穿，[`scripts/bench/breakdown.lua`](../../scripts/bench/breakdown.lua)）**
   - 100% 请求集中打向前 `HOT_COUNT`（默认 2）个热点短码，预期状态码全部为 `302`。
   - **预热阶段**：不触发失效，确保热点短码先在 L1/L2 中充分预热。
   - **正式采样阶段**：后台失效协程每隔 `--breakdown-interval` 秒（默认 `2s`，先休眠再触发波次）周期性击穿热点缓存：
     - **主模式**（提供 `--meta-file bench-results/seed_meta.json` 时）：严格校验 `hotLinks` 必须完整覆盖 `codes.txt` 前 `HOT_COUNT` 条短码（不完整或不匹配时立即快速失败，避免静默部分失效），随后对前 `HOT_COUNT` 条热点短链发送 `PATCH /api/tracking-links/{id}/status`（请求体 `{"status":"ACTIVE"}`），利用写事务 `AFTER_COMMIT` 监听器同时精确清除 L2 Redis 与本机 L1 Caffeine，且保持短链 `ACTIVE` 状态不引入 `410` 错误；
     - **兜底模式**（未传 `--meta-file` 时）：通过 `redis-cli DEL cl:route:{code...}` 直接删除 L2 Redis 热点键。

5. **`redis-outage`（Redis 故障演练 / 熔断与陈旧兜底，[`scripts/bench/redis_outage.lua`](../../scripts/bench/redis_outage.lua)）**
   - **混合冷热流量拆分**：默认将前 `HOT_COUNT=50` 条合法短码划为预热热集（占 `HOT_RATIO=80%` 流量），其余长尾合法短码占 `15%` 流量，合成不存在随机短码（`v0.6.0` 起改为严格合法的 8 位 Base62 短码 `zz` + 6 位随机 Base62 字符并排除碰撞）占 `MISS_RATIO=5%` 流量；与 `penetration` 相同，自动以每连接 1 线程（`-t` 等于 `-c`）运行 `wrk` 精确归因状态码。
   - **定向预热阶段**：正式采样前在 Redis 健康时，**仅**对前 `HOT_COUNT` 条热点短码发送预热请求，确保热集进入 L1 Caffeine 而长尾冷链在 L1 中保持真正未命中状态。
   - **三阶段故障注入窗口**（仅在正式采样期间注入，推荐 `--duration >= 35`s，若 `--duration` 较短则自动优雅缩放，并注册 `EXIT/INT/TERM` 安全 `trap` 保证异常退出时必然执行 `docker unpause`）：
     1. **Phase 1（健康基线，前 `--fault-delay` 秒，默认 `5s`）**：Redis 正常，熔断器处于 `CLOSED` 态，热链直接 `FRESH_HIT` 返回 `302`；
     2. **Phase 2（Redis 冻结故障期，`docker pause redis` 持续 `--fault-duration` 秒，默认 `15s`）**：冷链与不存在短码触发 Lettuce `100ms` 命令超时并达到连续失败阈值，推动 `RedisCircuitBreaker` 由 `CLOSED -> OPEN`，后续 Redis 访问直接短路（`short_circuited` / `circuit_open`）；预热热链跨过逻辑 TTL 后以 L1 `STALE_HIT` 继续返回 `302` 且后台刷新因熔断打开被跳过（`skipped_circuit_open`）；L1 未命中的冷链与不存在短码进入 `RouteDbBacksourceLimiter` 有界回源（许可内返回 `302`/`404`，超限时返回受控 `503` 快速降级，与非预期 `5xx`/socket 错误独立统计）；
     3. **Phase 3（故障恢复窗口，`docker unpause redis` 后至采样结束）**：熔断冷却期（`openDuration`）到期后进入 `HALF_OPEN` 有界探测，探测成功后自动恢复 `CLOSED` 态自愈。

6. **`mq-outage`（RocketMQ Broker 故障演练 / 二态过载保护与自动自愈，复用 [`scripts/bench/uniform.lua`](../../scripts/bench/uniform.lua)）**
   - **均匀持续流量**：在全部 1,000 条合法短码上持续发送 `GET /r/{shortCode}` 请求，预期状态码全部为 `302`（任何 `404 / 410 / 503 / 5xx / socket` 错误均计入 `Unexpected Errors`）。
   - **三阶段 Broker 故障注入窗口**（要求 `STATS_ROCKETMQ_ENABLED=true`，推荐使用 `mq-fault-drill` 预设与 `--duration 40`、`--fault-delay 5`、`--fault-duration 15`，并注册 `EXIT/INT/TERM` 安全 `trap` 保证异常退出时必然执行 `docker unpause`）：
     1. **Phase 1（健康基线，前 `--fault-delay` 秒，默认 `5s`）**：RocketMQ Broker 正常，统计链路运行在 `NORMAL (0)`，批次正常发送并消费落库；
     2. **Phase 2（Broker 冻结故障期，`docker pause rocketmq-broker` 持续 `--fault-duration` 秒，默认 `15s`）**：异步生产者发送超时失败达到 `consecutiveFailuresToShed`（默认 `3` 次）后触发 `StatsDegradationController` 切入 `SHEDDING (1)` 过载保护，在入口丢弃统计事件以保护 302 跳转延迟；
     3. **Phase 3（故障恢复窗口，`docker unpause rocketmq-broker` 后至采样结束，外加最长 10s 追平窗）**：Broker 解冻且冷却到期后探测发送成功，连续失败清零，控制器自动恢复 `NORMAL (0)`，消费者恢复正常幂等落库。

7. **`zipf`（Zipf 长尾偏斜分布，[`scripts/bench/zipf.lua`](../../scripts/bench/zipf.lua)）**
   - 对全部 1,000 条合法短码预计算精确离散 Zipf（默认 $s=1.2$）累积分布函数（CDF），头部热点高度集中而长尾短码持续被采样，预期状态码全部为 `302`，用于模拟真实营销活动的长尾流量分布。

8. **`ban-purge`（在线活动封禁与缓存失效演练，[`scripts/bench/ban_purge.lua`](../../scripts/bench/ban_purge.lua)）**
   - 持续高频压测活动 `1` 的前 `HOT_COUNT=2` 条热点短码；预热期将其载入 L1/L2 路由缓存；
   - 正式采样第 `--fault-delay` 秒（推荐 `10s`）在线高并发冲击下实时调用 `POST /api/campaigns/{id}/block`，随后立即发起 100 次串行探针校验；
   - 校验封禁前 `302` 与封禁后 `410` 均正常计数且 `Unexpected Errors == 0`，100 次封禁后探针全部返回 `410 Gone`（`0` 次 `302` 泄漏），并校验实时 `wrk` 流量在封禁完成截止时间戳（`cutoff = ban_completed_epoch + 2`）之后不再出现 `302` 响应（`last_302 < cutoff` 且 `last_410 >= cutoff`）。

工作流内置场景预设（`scenario` 输入项）：
- `baseline`：依次运行 `uniform,hotkey,penetration`
- `all`：依次运行 `uniform,hotkey,penetration,breakdown`
- `zipf`：运行 Zipf（$s=1.2$）偏斜负载压测
- `redis-outage`：运行 Redis 故障演练（支持可选输入 `fault_delay_seconds` 默认 `5`、`fault_duration_seconds` 默认 `15`）
- `ban-purge`：运行在线活动封禁与缓存失效演练（支持可选输入 `fault_delay_seconds`，推荐 `10`）
- `mq-outage`：运行 RocketMQ Broker 故障演练（需配合 `mq-fault-drill` 或 `default` 预设，支持 `fault_delay_seconds` / `fault_duration_seconds`）
- 也可单独选择 `uniform`、`hotkey`、`penetration` 或 `breakdown`

---

## 三、缓存策略预设（`cache_profile`）与观测指标

### 1. `cache_profile` 预设矩阵

[`benchmark.yml`](../../.github/workflows/benchmark.yml) 提供 `cache_profile` 选项，用于在同一镜像上对比多级缓存、韧性保护与异步统计管线的不同组合（历史旧版本镜像会忽略未知环境变量）：

| `cache_profile` | 关键覆盖变量（其余沿用 `docker-compose.bench.yaml` 默认值） | 实验对照目的 |
| --- | --- | --- |
| `default` | `L1=true`、`L2=true`、`SF=true`、`BLOOM=true`、`L1_LOGICAL_EXPIRE=true`、`REDIS_CB=true`、`DB_LIMITER=true`、`STATS_ASYNC=true`、`STATS_ROCKETMQ=true`、`STATS_DEGRADATION=true`、`CACHE_INVALIDATION_PUBSUB_ENABLED=true` | 完整默认配置（L1/L2 + Singleflight + 布隆过滤器 + Resilience4j 熔断 + DB 信号量 + RocketMQ 异步统计 + 二态过载保护 + Pub/Sub 失效） |
| `sync-stats` | 缓存/韧性全开，覆盖 `STATS_ASYNC_ENABLED=false`、`STATS_ROCKETMQ_ENABLED=false` | 同镜像同步基线：关闭异步统计与 RocketMQ，退回同步 `click_event INSERT` |
| `async-direct` | 缓存/韧性全开，覆盖 `STATS_ASYNC_ENABLED=true`、`STATS_ROCKETMQ_ENABLED=false` | 同镜像对照：开启 JVM 异步聚合与二态过载保护，但关闭 RocketMQ 直连 MySQL 批量 UPSERT |
| `mq-fault-drill` | `default` 基础上覆盖 `STATS_ASYNC_FLUSH_INTERVAL=500ms`、`STATS_ROCKETMQ_SEND_TIMEOUT=1000ms`、`STATS_DEGRADATION_CONSECUTIVE_FAILURES_TO_SHED=3`、`STATS_DEGRADATION_FAILURE_COOLDOWN=5s`、`STATS_DEGRADATION_RECOVERY_COOLDOWN=3s` | `mq-outage` 故障演练调优：确保单次 40s 压测完整观测 `NORMAL (0) -> SHEDDING (1) -> NORMAL (0)` 自愈闭环 |
| `l2-only` | `CACHE_L1_ENABLED=false`、`CACHE_L2_ENABLED=true`、`SINGLEFLIGHT_ENABLED=false` | 纯 L2 Redis 缓存（无 L1、无 Singleflight），衡量单层 Redis 缓存收益与击穿风险 |
| `l2-protected` | `CACHE_L1_ENABLED=false`、`CACHE_L2_ENABLED=true`、`SINGLEFLIGHT_ENABLED=true` | L2 Redis + Singleflight（关闭 L1），隔离量化防击穿保护效果 |
| `l1-l2-unprotected` | `CACHE_L1_ENABLED=true`、`CACHE_L2_ENABLED=true`、`SINGLEFLIGHT_ENABLED=false` | L1 + L2 多级缓存但关闭 Singleflight，对比击穿波次下的并发回源放大 |
| `mysql-only` | `CACHE_L1_ENABLED=false`、`CACHE_L2_ENABLED=false`、`SINGLEFLIGHT_ENABLED=false`、`CACHE_BLOOM_ENABLED=false`、`CACHE_DB_BACKSOURCE_LIMITER_ENABLED=false` | 关闭全部缓存、布隆过滤器、Singleflight 与 DB 回源限流开关，复现纯 MySQL 回源基线 |
| `bloom-off` | 默认全开，仅覆盖 `CACHE_BLOOM_ENABLED=false` | A/B 对照：在 `penetration` 场景下隔离量化 Redis BitMap 布隆过滤器防穿透收益 |
| `logical-expire-off` | 默认全开，仅覆盖 `CACHE_L1_LOGICAL_EXPIRE_ENABLED=false` | A/B 对照：在 `uniform -c 300` 场景下隔离量化 L1 逻辑过期与异步刷新对 P99 尾延迟毛刺的平滑效果 |
| `fault-drill` | 默认全开，叠加 `CACHE_L1_TTL_SECONDS=5`、`CACHE_L1_LOGICAL_TTL_JITTER_SECONDS=0`、`CACHE_L1_STALE_TTL_SECONDS=300`、`CACHE_REDIS_CB_OPEN_DURATION=5s`、`CACHE_DB_BACKSOURCE_LIMITER_MAX_CONCURRENT=10`、`CACHE_DB_BACKSOURCE_LIMITER_ACQUIRE_TIMEOUT=20ms` | `redis-outage` 故障演练调优：确保单次 35s–40s 压测完整观测 `CLOSED -> OPEN -> HALF_OPEN -> CLOSED`、L1 `STALE_HIT` 兜底与回源限流受控 `503` |

### 2. 遥测指标与演练诊断表

`run_bench.sh` 在 `summary.md` 中输出四类诊断信息（旧镜像未暴露 `/actuator/metrics` 或缺少部分指标时优雅降级为 `N/A`，不中断压测）：

1. **吞吐、延迟与 MySQL 读/写拆解（`HTTP 503` 与 `MySQL SELECT/s` vs `MySQL INSERT/s`）**
   - 吞吐主表在 `HTTP 302` / `HTTP 404` 旁独立拆出 **`HTTP 503`**（受控回源限流降级计数），将受控 `503` 与非预期 `5xx`/socket 异常清晰分离；在 `penetration` 与 `redis-outage` 混合场景下，按请求类别拆分 `VALID_302` / `VALID_404` / `VALID_503` 与 `MISSING_404` / `MISSING_302` / `MISSING_503`，任何命中合法短链却返回 `404`（`VALID_404`）或不存在短码返回 `302`（`MISSING_302`）均计入 `Unexpected Errors`。
   - 除总 `Questions`（`MySQL QPS`）外，同时采集 `Com_select` 与 `Com_insert` 增量速率，识别路由读库放大与同步写库瓶颈。
2. **Cache & Coalescing Telemetry**
   - **L1（Caffeine）**：`campaignlink.cache.l1.requests`（`result:hit` / `stale_hit` / `miss` / `bypass`）及 `L1 Hit Rate`（按 `(fresh + stale) / (fresh + stale + miss)` 计算）；
   - **L2（Redis）**：`campaignlink.cache.l2.requests`（`result:hit` / `miss` / `bypass` / `error`）及 `L2 Hit Rate`；
   - **Singleflight**：`campaignlink.cache.singleflight.requests`（`result:leader` / `coalesced` / `bypass`）；
   - **Invalidation Waves**：`breakdown` 场景在测量窗口内完成的热点失效波次（`full / partial`，存在失败波次时附加 `/ failed`；其他场景显示 `-`）。
3. **Resilience & Protection Telemetry**
   - **L1 逻辑过期与后台异步刷新**：`campaignlink.cache.l1.requests`（`hit` / `stale_hit` / `miss` / `bypass`）与 `campaignlink.cache.l1.refresh.requests`（`success` / `evicted` / `coalesced` / `skipped_circuit_open` / `rejected_queue_full` / `failed`）；
   - **布隆过滤器**：`campaignlink.cache.bloom.requests`（`passed` / `rejected` / `bypass` / `not_ready` / `circuit_open` / `error`）；
   - **Resilience4j Redis 熔断器**：
     - 许可决策计数 `campaignlink.cache.redis.circuit_breaker.calls`（`outcome:permitted` / `probe_permitted` / `short_circuited` / `bypass`）；
     - 状态转换计数 `campaignlink.cache.redis.circuit_breaker.transitions`（`from:closed&to:open`、`from:open&to:half_open`、`from:half_open&to:closed`、`from:half_open&to:open`）；
     - 场景结束瞬时状态 Gauge `campaignlink.cache.redis.circuit_breaker.state`（`0=CLOSED`、`1=HALF_OPEN`、`2=OPEN`）；
   - **MySQL 回源并发限流器**：`campaignlink.cache.db_backsource.requests`（`result:acquired` / `rejected` / `interrupted` / `bypass`）；
   - **Fault Injection Timeline (`redis-outage`)**：运行 `redis-outage` 时记录 Redis 容器 ID、暂停/恢复精确 UTC 时间戳及 `State.Paused` 状态校验结果（`PASSED` / `FAILED`）。
4. **Async Stats & RocketMQ Pipeline Telemetry（含 `mq-outage` 与 `ban-purge` 演练时间线）**
   - **有界异步聚合与刷盘**：`campaignlink.stats.async.events`（`enqueued` / `dropped_queue_full` / `dropped_degraded` / `dropped_shutdown` / `dropped_malformed`）、`campaignlink.stats.async.flushes`（`success` / `failed`）与 `campaignlink.stats.async.queue.size`；
   - **二态过载保护**：`campaignlink.stats.degradation.transitions`（`to:shedding` / `to:normal`）与场景结束瞬时状态 Gauge `campaignlink.stats.degradation.level`（`0=NORMAL`、`1=SHEDDING`）；
   - **RocketMQ 生产与消费**：`campaignlink.stats.mq.produce`（`success` / `failed`）与 `campaignlink.stats.mq.consume`（`applied` / `duplicate` / `empty` / `retry` / `malformed`）；
   - **批次幂等落库与统计接口核对**：`campaignlink.stats.batch.persist`（`applied` / `duplicate` / `empty`）、`campaignlink.stats.batch.clicks.persisted` 与采样前后 `GET /api/campaigns/{id}/stats` 增量（`Campaign Stats Delta`）；
   - **Fault Injection Timeline (`mq-outage`)**：记录 Broker 容器 ID、暂停/解冻精确 UTC 时间戳及自动化 `Drill Validation` 校验（`Unexpected Errors == 0`、`mq_produce_failed >= 3`、`degradation_to_shedding >= 1`、`dropped_degraded > 0`、`degradation_level_end == NORMAL`、`mq_consume_applied > 0`、`campaign_stats_delta > 0`）；
   - **Campaign Block & Purge Timeline (`ban-purge`)**：记录在线 `POST /api/campaigns/{id}/block` 耗时、100 次封禁后串行探针结果及自动化校验（`ban_http_status == 200`、`ban_version >= 1`、`post_ban_probe == 100/100` `410` 且 `0` `302` 泄漏、`wrk_302 > 0`、`wrk_410 > 0`、`Unexpected Errors == 0`）。

---

## 四、触发方式

### 1. GitHub Actions 页面手动触发

1. 打开仓库的 **Actions** → 选择左侧 **Benchmark** 工作流；
2. 点击 **Run workflow**，按需选择分支与参数：
   - `image_tag`：填写 GHCR 已发布标签（如 `0.1.0`、`0.2.0`、`0.3.0`、`0.4.0`、`0.5.0`、`0.6.0`），或填 `local` 基于当前分支 `Dockerfile` 本地构建；
   - `scenario`：`baseline` / `uniform` / `hotkey` / `zipf` / `penetration` / `breakdown` / `all` / `redis-outage` / `mq-outage` / `ban-purge`；
   - `cache_profile`：`default` / `sync-stats` / `async-direct` / `mq-fault-drill` / `l2-only` / `l2-protected` / `l1-l2-unprotected` / `mysql-only` / `bloom-off` / `logical-expire-off` / `fault-drill`（默认 `default`）；
   - `connections`（默认 `100`）、`threads`（默认 `4`）、`warmup_seconds`（默认 `10`）、`duration_seconds`（默认 `30`；`redis-outage` / `mq-outage` 推荐 `35`–`40`，`zipf` 长窗档推荐 `60`）、`link_count`（默认 `1000`）；
   - `fault_delay_seconds`（默认 `5`，`redis-outage` / `mq-outage` / `ban-purge` 生效；`ban-purge` 推荐 `10`）、`fault_duration_seconds`（默认 `15`，仅 `redis-outage` / `mq-outage` 生效）；
3. 运行完成后，在工作流 **Summary** 页面直接查看吞吐延迟表（含 `HTTP 503` 与 MySQL 读写拆解）、**Cache & Coalescing Telemetry**、**Resilience & Protection Telemetry**、**Async Stats & RocketMQ Pipeline Telemetry** 与故障/封禁演练时间线，并可在 **Artifacts** 中下载 `benchmark-results-<image_tag>-<cache_profile>-<scenario>`（保留 30 天）。

### 2. 使用 `gh` CLI 触发 `v0.2.0` A/B 对照矩阵

示例 1：使用 `v0.2.0`（或 `image_tag=local`）运行完整默认配置全量 4 场景：

```bash
gh workflow run benchmark.yml \
  -f image_tag=0.2.0 \
  -f scenario=all \
  -f cache_profile=default \
  -f connections=100 \
  -f threads=4 \
  -f warmup_seconds=10 \
  -f duration_seconds=30 \
  -f link_count=1000
```

示例 2：`v0.2.0` 缓存击穿（`breakdown`）专项 A/B 对比（无保护 vs 有保护）：

```bash
# 对照组 A：L1 + L2 开启，但关闭 Singleflight 与分布式锁
gh workflow run benchmark.yml \
  -f image_tag=0.2.0 \
  -f scenario=breakdown \
  -f cache_profile=l1-l2-unprotected \
  -f connections=100

# 对照组 B：纯 L2 缓存，关闭 L1、Singleflight 与分布式锁
gh workflow run benchmark.yml \
  -f image_tag=0.2.0 \
  -f scenario=breakdown \
  -f cache_profile=l2-only \
  -f connections=100

# 实验组 C：L2 + Singleflight + 分布式锁（隔离验证防击穿保护）
gh workflow run benchmark.yml \
  -f image_tag=0.2.0 \
  -f scenario=breakdown \
  -f cache_profile=l2-protected \
  -f connections=100

# 实验组 D：完整默认配置（L1 + L2 + Singleflight + 分布式锁）
gh workflow run benchmark.yml \
  -f image_tag=0.2.0 \
  -f scenario=breakdown \
  -f cache_profile=default \
  -f connections=100
```

示例 3：在 `v0.2.0` 镜像上运行纯 MySQL 基线对照（`mysql-only`），或回归对比已发布的 `v0.1.0` 镜像：

```bash
gh workflow run benchmark.yml \
  -f image_tag=0.2.0 \
  -f scenario=baseline \
  -f cache_profile=mysql-only

gh workflow run benchmark.yml \
  -f image_tag=0.1.0 \
  -f scenario=baseline \
  -f cache_profile=default
```

示例 4：测试当前分支未发布代码（`image_tag=local`）：

```bash
gh workflow run benchmark.yml \
  --ref <your-branch> \
  -f image_tag=local \
  -f scenario=all \
  -f cache_profile=default
```

### 3. 使用 `gh` CLI 触发 `v0.3.0` 比较与故障演练矩阵

> 以下命令用于发布或预演 `v0.3.0` 时采集对比数据（在正式打标 `0.3.0` 前可将 `-f image_tag=0.3.0` 替换为 `-f image_tag=local --ref main`）：

```bash
# 实验 1（防穿透 A/B 对照）：penetration 场景关闭 vs 开启 Redis BitMap 布隆过滤器
gh workflow run benchmark.yml \
  -f image_tag=0.3.0 \
  -f scenario=penetration \
  -f cache_profile=bloom-off \
  -f connections=100 \
  -f duration_seconds=30

gh workflow run benchmark.yml \
  -f image_tag=0.3.0 \
  -f scenario=penetration \
  -f cache_profile=default \
  -f connections=100 \
  -f duration_seconds=30

# 实验 2（L1 逻辑过期 P99 平滑 A/B 对照）：uniform 高压拐点档（-c 300, 60s）关闭 vs 开启逻辑过期
gh workflow run benchmark.yml \
  -f image_tag=0.3.0 \
  -f scenario=uniform \
  -f cache_profile=logical-expire-off \
  -f connections=300 \
  -f duration_seconds=60

gh workflow run benchmark.yml \
  -f image_tag=0.3.0 \
  -f scenario=uniform \
  -f cache_profile=default \
  -f connections=300 \
  -f duration_seconds=60

# 实验 3（v0.3.0 全量回归）：常态档 -c 100 与高压拐点档 -c 300
gh workflow run benchmark.yml \
  -f image_tag=0.3.0 \
  -f scenario=all \
  -f cache_profile=default \
  -f connections=100 \
  -f duration_seconds=30

gh workflow run benchmark.yml \
  -f image_tag=0.3.0 \
  -f scenario=all \
  -f cache_profile=default \
  -f connections=300 \
  -f duration_seconds=60

# 实验 4（Redis 故障演练）：确定性 fault-drill 预设 + 5s 基线 / 15s Redis 冻结 / 20s 恢复自愈
gh workflow run benchmark.yml \
  -f image_tag=0.3.0 \
  -f scenario=redis-outage \
  -f cache_profile=fault-drill \
  -f connections=100 \
  -f threads=4 \
  -f warmup_seconds=10 \
  -f duration_seconds=40 \
  -f fault_delay_seconds=5 \
  -f fault_duration_seconds=15 \
  -f link_count=1000
```

### 4. 使用 `gh` CLI 触发 `v0.4.0` 三组 A/B 与 MQ 故障演练矩阵

```bash
# 1. 同镜像三组 A/B 对比（-c 100 -d 30s，all）：sync-stats / async-direct / default (RocketMQ)
gh workflow run benchmark.yml -f image_tag=0.4.0 -f scenario=all -f cache_profile=sync-stats -f connections=100 -f duration_seconds=30
gh workflow run benchmark.yml -f image_tag=0.4.0 -f scenario=all -f cache_profile=async-direct -f connections=100 -f duration_seconds=30
gh workflow run benchmark.yml -f image_tag=0.4.0 -f scenario=all -f cache_profile=default -f connections=100 -f duration_seconds=30

# 2. RocketMQ 异步统计高压拐点档（-c 300 -d 60s，all）
gh workflow run benchmark.yml -f image_tag=0.4.0 -f scenario=all -f cache_profile=default -f connections=300 -f duration_seconds=60

# 3. Experiment 6（RocketMQ Broker 15s 冻结故障演练）：mq-fault-drill + mq-outage
gh workflow run benchmark.yml \
  -f image_tag=0.4.0 \
  -f scenario=mq-outage \
  -f cache_profile=mq-fault-drill \
  -f connections=100 \
  -f threads=4 \
  -f warmup_seconds=10 \
  -f duration_seconds=40 \
  -f fault_delay_seconds=5 \
  -f fault_duration_seconds=15 \
  -f link_count=1000
```

### 5. 使用 `gh` CLI 触发 `v0.5.0` Zipf 热点探测、回归与 Experiment 5 风控演练矩阵

```bash
# 1. Zipf (s=1.2) 偏斜负载：常态档 (-c 100 -d 30s) 与高压长窗档 (-c 300 -d 60s)
gh workflow run benchmark.yml -f image_tag=0.5.0 -f scenario=zipf -f cache_profile=default -f connections=100 -f duration_seconds=30
gh workflow run benchmark.yml -f image_tag=0.5.0 -f scenario=zipf -f cache_profile=default -f connections=300 -f duration_seconds=60

# 2. 全量 4 场景回归校验（vs v0.4.0 default）
gh workflow run benchmark.yml -f image_tag=0.5.0 -f scenario=all -f cache_profile=default -f connections=100 -f duration_seconds=30

# 3. Experiment 5（在线风控紧急封禁与零泄漏强制清理演练）：ban-purge
gh workflow run benchmark.yml \
  -f image_tag=0.5.0 \
  -f scenario=ban-purge \
  -f cache_profile=default \
  -f connections=100 \
  -f threads=4 \
  -f warmup_seconds=10 \
  -f duration_seconds=30 \
  -f fault_delay_seconds=10 \
  -f link_count=1000
```

### 6. 使用 `gh` CLI 触发 `v0.6.0` 精简核心全量回归与三项演练矩阵

```bash
# 1. 全量 4 场景常态档 (-c 100 -d 30s) 与热点高压长窗档 (-c 300 -d 60s)
gh workflow run benchmark.yml -f image_tag=0.6.0 -f scenario=all -f cache_profile=default -f connections=100 -f duration_seconds=30
gh workflow run benchmark.yml -f image_tag=0.6.0 -f scenario=hotkey -f cache_profile=default -f connections=300 -f duration_seconds=60

# 2. Redis 故障演练（Resilience4j 熔断自愈 + L1 陈旧兜底）
gh workflow run benchmark.yml -f image_tag=0.6.0 -f scenario=redis-outage -f cache_profile=fault-drill -f connections=100 -f duration_seconds=30 -f fault_delay_seconds=5 -f fault_duration_seconds=15

# 3. RocketMQ Broker 故障演练（二态 NORMAL/SHEDDING 过载保护）
gh workflow run benchmark.yml -f image_tag=0.6.0 -f scenario=mq-outage -f cache_profile=mq-fault-drill -f connections=100 -f duration_seconds=30 -f fault_delay_seconds=5 -f fault_duration_seconds=15

# 4. 在线活动封禁与统一 BLOCKED 路由缓存失效演练
gh workflow run benchmark.yml -f image_tag=0.6.0 -f scenario=ban-purge -f cache_profile=default -f connections=100 -f duration_seconds=30 -f fault_delay_seconds=10
```

### 7. 本地复现命令（Linux / macOS / WSL2）

```bash
# 1. 启动压测栈（可按需设置 APP_IMAGE 及缓存开关变量）
APP_IMAGE=ghcr.io/alksv1/campaign-link-platform:0.2.0 \
CACHE_L1_ENABLED=true \
CACHE_L2_ENABLED=true \
SINGLEFLIGHT_ENABLED=true \
CACHE_LOCK_ENABLED=true \
  docker compose -f scripts/bench/docker-compose.bench.yaml up -d

# 2. 造数（1 个 ACTIVE 活动 + 1000 条 ACTIVE 短链，并在 seed_meta.json 输出 hotLinks）
python3 scripts/bench/seed.py \
  --base-url http://127.0.0.1:8080 \
  --count 1000 \
  --output bench-results/short_codes.txt \
  --meta-output bench-results/seed_meta.json

# 3. 执行压测与指标采集（包含 breakdown 场景、MySQL 读写拆解与 Micrometer 遥测）
bash scripts/bench/run_bench.sh \
  --base-url http://127.0.0.1:8080 \
  --codes-file bench-results/short_codes.txt \
  --meta-file bench-results/seed_meta.json \
  --cache-profile default \
  --scenarios uniform,hotkey,penetration,breakdown \
  --threads 4 \
  --connections 100 \
  --warmup 10 \
  --duration 30 \
  --breakdown-interval 2 \
  --compose-file scripts/bench/docker-compose.bench.yaml \
  --image-tag 0.2.0 \
  --output-dir bench-results

# 3b. 可选：在 v0.3.0 镜像上执行 Experiment 4 Redis 故障演练（需使用 fault-drill 环境变量启动栈）
APP_IMAGE=ghcr.io/alksv1/campaign-link-platform:0.3.0 \
CACHE_L1_TTL_SECONDS=5 CACHE_L1_LOGICAL_TTL_JITTER_SECONDS=0 CACHE_L1_STALE_TTL_SECONDS=300 \
CACHE_REDIS_CB_OPEN_DURATION=5s CACHE_DB_BACKSOURCE_LIMITER_MAX_CONCURRENT=10 \
CACHE_DB_BACKSOURCE_LIMITER_ACQUIRE_TIMEOUT=20ms \
  docker compose -f scripts/bench/docker-compose.bench.yaml up -d --wait
bash scripts/bench/run_bench.sh \
  --base-url http://127.0.0.1:8080 \
  --codes-file bench-results/short_codes.txt \
  --cache-profile fault-drill \
  --scenarios redis-outage \
  --threads 4 \
  --connections 100 \
  --warmup 10 \
  --duration 40 \
  --fault-delay 5 \
  --fault-duration 15 \
  --compose-file scripts/bench/docker-compose.bench.yaml \
  --image-tag 0.3.0 \
  --output-dir bench-results-outage

# 4. 清理容器与数据卷
docker compose -f scripts/bench/docker-compose.bench.yaml down -v
```

---

## 五、跨版本性能演进对照表

> 下表记录各里程碑版本在**相同固定控制变量**（GitHub Actions `ubuntu-latest` 4c16g、JVM `-Xms512m -Xmx512m`、MySQL 8.4、Redis 7.4 `0.5 CPU / 256MB`、`link_count=1000`、`HOT_COUNT=2`）下的实测结果。共享 GitHub Actions Runner 上的绝对 QPS 受宿主机 CPU 争抢波动较大（例如同一 `0.6.0` 镜像在 `ban-purge`/`mq-outage` 中为 `34.4k–38.0k req/s`，而在 `all`/`hotkey -c 300` 中为 `15.1k–20.0k req/s`），所有数据仅用于功能验证与相对行为对照，不代表生产集群绝对容量。
>
> 已归档版本压测报告：
> - **`v0.1.0`**：[`v0.1.0-baseline.md`](./v0.1.0-baseline.md)（常态档 `-c 100`：[Run #51073928819](https://github.com/alksv1/campaign-link-platform/actions/runs/51073928819)；高压拐点档 `-c 300`：[Run #51076353271](https://github.com/alksv1/campaign-link-platform/actions/runs/51076353271)）
> - **`v0.2.0`**：[`v0.2.0-cache.md`](./v0.2.0-cache.md)（常态档 `default -c 100`：[Run #52307817739](https://github.com/alksv1/campaign-link-platform/actions/runs/52307817739)；消融对照 `l2-only -c 100`：[Run #52307823753](https://github.com/alksv1/campaign-link-platform/actions/runs/52307823753)；高压拐点档 `default -c 300`：[Run #52307831015](https://github.com/alksv1/campaign-link-platform/actions/runs/52307831015)）
> - **`v0.3.0`**：[`v0.3.0-resilience.md`](./v0.3.0-resilience.md)（常态档 `default -c 100`：[Run #52904685215](https://github.com/alksv1/campaign-link-platform/actions/runs/52904685215)；防穿透消融 `bloom-off -c 100`：[Run #52904691999](https://github.com/alksv1/campaign-link-platform/actions/runs/52904691999)；高压拐点档 `default -c 300`：[Run #52904688489](https://github.com/alksv1/campaign-link-platform/actions/runs/52904688489)；Experiment 4 故障演练 `fault-drill -c 100`：[Run #52904695959](https://github.com/alksv1/campaign-link-platform/actions/runs/52904695959)）
> - **`v0.4.0`**：[`v0.4.0-async-stats.md`](./v0.4.0-async-stats.md)（同镜像同步基线 `sync-stats -c 100`：[Run #52928430449](https://github.com/alksv1/campaign-link-platform/actions/runs/52928430449)；本地直连异步 `async-direct -c 100`：[Run #52928440066](https://github.com/alksv1/campaign-link-platform/actions/runs/52928440066)；RocketMQ 默认常态档 `default -c 100`：[Run #52928411071](https://github.com/alksv1/campaign-link-platform/actions/runs/52928411071)；RocketMQ 高压拐点档 `default -c 300`：[Run #52928421085](https://github.com/alksv1/campaign-link-platform/actions/runs/52928421085)；Experiment 6 MQ 故障演练 `mq-fault-drill -c 100`：[Run #52928451809](https://github.com/alksv1/campaign-link-platform/actions/runs/52928451809)）
> - **`v0.5.0`**：[`v0.5.0-hotkey-risk.md`](./v0.5.0-hotkey-risk.md)（Zipf 常态档 `zipf -c 100`：[Run #52949479649](https://github.com/alksv1/campaign-link-platform/actions/runs/52949479649)；Zipf 高压长窗档 `zipf -c 300`：[Run #52949491036](https://github.com/alksv1/campaign-link-platform/actions/runs/52949491036)；全量回归 `all -c 100`：[Run #52949500558](https://github.com/alksv1/campaign-link-platform/actions/runs/52949500558)；Experiment 5 风控封禁演练 `ban-purge -c 100`：[Run #52949509252](https://github.com/alksv1/campaign-link-platform/actions/runs/52949509252)）
> - **`v0.6.0`**：[`v0.6.0-lean-core.md`](./v0.6.0-lean-core.md)（全量常态档 `all -c 100`：[Run #53102168827](https://github.com/alksv1/campaign-link-platform/actions/runs/53102168827)；热点高压档 `hotkey -c 300`：[Run #53102178518](https://github.com/alksv1/campaign-link-platform/actions/runs/53102178518)；Redis 故障演练 `redis-outage`：[Run #53102189221](https://github.com/alksv1/campaign-link-platform/actions/runs/53102189221)；MQ 故障演练 `mq-outage`：[Run #53102198196](https://github.com/alksv1/campaign-link-platform/actions/runs/53102198196)；在线封禁演练 `ban-purge`：[Run #53102207214](https://github.com/alksv1/campaign-link-platform/actions/runs/53102207214)）

### A. 常态档（`-t4 -c100`，`warmup=10s`，`duration=30s`）

#### 1. `uniform` 场景（1,000 短码均匀随机访问）

| 版本 | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | 异常错误数 | MySQL QPS | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.1.0` | 纯 MySQL 基线 | 4041.45 | 26.43ms | 23.32ms | 50.92ms | 86.98ms | 0 | 16187.53 | 0.43 | [报告](./v0.1.0-baseline.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/51073928819) |
| `v0.2.0` (`l2-only`) | 纯 L2 Redis 消融对照（无 L1/防击穿） | 2574.83 | 39.18ms | 37.34ms | 62.01ms | 92.14ms | 0 | 5161.67 | 2581.10 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307823753) |
| `v0.2.0` (`default`) | 多级缓存 + 防击穿（L1/L2/Singleflight/分布式锁） | 4622.46 | 23.83ms | 19.69ms | 48.80ms | 84.47ms | 0 | 9256.93 | 33.77 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307817739) |
| `v0.3.0` (`default`) | 韧性防护（布隆过滤器 + L1 逻辑过期 + Redis 熔断 + DB 回源限流） | 4581.68 | 23.99ms | 20.24ms | 49.30ms | 84.36ms | 0 | 9175.13 | 33.77 | [报告](./v0.3.0-resilience.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52904685215) |
| `v0.4.0` (`sync-stats`) | 同镜像同步统计对照（关闭异步聚合与 RocketMQ） | 6485.23 | 17.83ms | 13.88ms | 38.33ms | 72.78ms | 0 | 12985.20 | 33.80 | [报告](./v0.4.0-async-stats.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52928430449) |
| `v0.4.0` (`async-direct`) | 异步内存聚合 + 直连批量 UPSERT（高基数触发 `LEVEL_2` 弃数 `348,375`） | 21532.41 | 5.76ms | 4.30ms | 9.42ms | 40.18ms | 0 | 109.50 | 33.80 | [报告](./v0.4.0-async-stats.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52928440066) |
| `v0.4.0` (`default`) | 异步统计 + 三级降级 + RocketMQ 削峰解耦（全程 `LEVEL_0` 零弃数） | 16313.59 | 8.77ms | 5.46ms | 15.35ms | 81.68ms | 0 | 155.17 | 33.80 | [报告](./v0.4.0-async-stats.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52928411071) |
| `v0.5.0` (`default`) | HeavyKeeper 热点探测/自动晋升 + 版本化风控封禁闸门（`+7.1%` vs `v0.4.0`） | 17469.88 | 7.97ms | 5.09ms | - | 69.79ms | 0 | INSERT `49.30/s` | - | [报告](./v0.5.0-hotkey-risk.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52949500558) |
| `v0.6.0` (`default`) | 精简核心架构（L1/L2 并发回填保护 + Resilience4j CB + 二态过载保护 + Pub/Sub 失效） | 7465.81 | 21.48ms | 12.14ms | - | 200.09ms | 0 | 77.13 | 33.80 | [报告](./v0.6.0-lean-core.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/53102168827) |

#### 2. `hotkey` 场景（80% 热点 Top-2 + 20% 长尾）

| 版本 | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | 异常错误数 | MySQL QPS | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.1.0` | 纯 MySQL 基线 | 4353.87 | 24.32ms | 21.83ms | 46.20ms | 77.49ms | 0 | 17436.33 | 0.43 | [报告](./v0.1.0-baseline.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/51073928819) |
| `v0.2.0` (`l2-only`) | 纯 L2 Redis 消融对照（无 L1/防击穿） | 4057.47 | 25.19ms | 24.05ms | 42.70ms | 66.64ms | 0 | 8129.27 | 4064.90 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307823753) |
| `v0.2.0` (`default`) | 多级缓存 + 防击穿（L1/L2/Singleflight/分布式锁） | 5554.34 | 18.85ms | 17.86ms | 35.14ms | 56.46ms | 0 | 11122.97 | 33.77 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307817739) |
| `v0.3.0` (`default`) | 韧性防护（布隆过滤器 + L1 逻辑过期 + Redis 熔断 + DB 回源限流） | 5416.53 | 19.31ms | 18.33ms | 35.82ms | 57.36ms | 0 | 10845.73 | 33.77 | [报告](./v0.3.0-resilience.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52904685215) |
| `v0.4.0` (`sync-stats`) | 同镜像同步统计对照（关闭异步聚合与 RocketMQ） | 7465.35 | 15.45ms | 12.55ms | 31.28ms | 68.28ms | 0 | 14945.20 | 33.77 | [报告](./v0.4.0-async-stats.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52928430449) |
| `v0.4.0` (`async-direct`) | 异步内存聚合 + 直连批量 UPSERT（全程 `LEVEL_0`） | 32650.66 | 3.12ms | 2.95ms | 4.94ms | 8.58ms | 0 | 67.40 | 33.80 | [报告](./v0.4.0-async-stats.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52928440066) |
| `v0.4.0` (`default`) | 异步统计 + 三级降级 + RocketMQ 削峰解耦（全程 `LEVEL_0`） | 38258.61 | 2.69ms | 2.48ms | 4.32ms | 8.00ms | 0 | 78.60 | 33.77 | [报告](./v0.4.0-async-stats.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52928411071) |
| `v0.5.0` (`default`) | HeavyKeeper 热点探测/自动晋升 + 风控封禁闸门（L1 Refresh `1000->881`, `-11.9%`） | 37577.06 | 2.84ms | 2.54ms | - | 10.97ms | 0 | INSERT `21.93/s` | - | [报告](./v0.5.0-hotkey-risk.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52949500558) |
| `v0.6.0` (`default`) | 精简核心架构（移除 HeavyKeeper/热点状态机，保留 L1 逻辑过期 + RocketMQ 异步统计） | 15065.63 | 7.21ms | 6.22ms | - | 30.71ms | 0 | 31.47 | 33.77 | [报告](./v0.6.0-lean-core.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/53102168827) |

#### 3. `penetration` 场景（70% 热点 + 20% 长尾 + 10% 不存在短码）

| 版本 | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | HTTP 404 | 异常错误数 | MySQL QPS | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.1.0` | 纯 MySQL 基线 | 4535.79 | 23.89ms | 21.30ms | 47.00ms | 82.93ms | 13748 | 0 | 16790.97 | 0.43 | [报告](./v0.1.0-baseline.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/51073928819) |
| `v0.2.0` (`l2-only`) | 纯 L2 Redis 消融对照（无 L1/防击穿） | 4029.84 | 25.31ms | 23.95ms | 42.62ms | 66.23ms | 11994 | 0 | 7672.70 | 4036.60 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307823753) |
| `v0.2.0` (`default`) | 多级缓存 + 防击穿（L1/L2/Singleflight/分布式锁） | 5192.12 | 20.13ms | 19.15ms | 37.33ms | 60.19ms | 15677 | 0 | 9874.30 | 3171.10 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307817739) |
| `v0.3.0` (`bloom-off`) | 韧性防护消融对照（关闭布隆过滤器） | 5883.46 | 19.88ms | 15.96ms | 42.53ms | 83.58ms | 17671 | `12 (503:12)` | 11189.23 | 3571.70 | [报告](./v0.3.0-resilience.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52904691999) |
| `v0.3.0` (`default`) | 韧性防护（布隆过滤器 + 熔断 + 限流 + L1 逻辑过期） | 5597.58 | 19.04ms | 18.78ms | 37.47ms | 60.32ms | 16746 | 0 | 10091.80 | 1708.47 | [报告](./v0.3.0-resilience.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52904685215) |
| `v0.4.0` (`sync-stats`) | 同镜像同步统计对照（关闭异步聚合与 RocketMQ） | 7485.60 | 16.01ms | 12.98ms | 34.09ms | 73.98ms | 22427 | 0 | 13489.87 | 2276.13 | [报告](./v0.4.0-async-stats.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52928430449) |
| `v0.4.0` (`async-direct`) | 异步内存聚合 + 直连批量 UPSERT（Bloom 100% 拦截） | 27340.82 | 3.96ms | 3.51ms | 6.53ms | 15.77ms | 82080 | 0 | 56.43 | 8242.67 | [报告](./v0.4.0-async-stats.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52928440066) |
| `v0.4.0` (`default`) | 异步统计 + 三级降级 + RocketMQ 削峰解耦（Bloom 100% 拦截） | 32104.29 | 3.27ms | 2.96ms | 5.46ms | 11.16ms | 96512 | 0 | 66.00 | 9686.93 | [报告](./v0.4.0-async-stats.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52928411071) |
| `v0.5.0` (`default`) | HeavyKeeper 抗扫描零污染 + 风控封禁闸门（Bloom 100% 拦截，`Active/Cooling=2/0`） | 33118.89 | 3.28ms | 2.86ms | - | 13.64ms | 99548 | 0 | - | - | [报告](./v0.5.0-hotkey-risk.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52949500558) |
| `v0.6.0` (`default`) | 精简核心架构（合法 8 位 Base62 不存在短码 + 100 线程，Bloom 样本 37,905/37,905 拦截） | 12633.20 | 8.84ms | 7.70ms | - | 38.92ms | 37885 | 0 | 26.57 | 5084.03 | [报告](./v0.6.0-lean-core.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/53102168827) |

#### 4. `breakdown` 场景（100% Top-2 热点 + 周期性热点失效，`breakdown_interval=2s`）

| 版本 / `cache_profile` | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | 异常错误数 | MySQL SELECT/s | MySQL INSERT/s | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.2.0` / `l2-only` | 纯 L2 缓存（无防击穿保护） | 3940.35 | 25.90ms | 24.36ms | 43.73ms | 68.40ms | 0 | 3961.20 | 3948.13 | 3960.67 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307823753) |
| `v0.2.0` / `default` | L1 + L2 + Singleflight + 分布式锁 | 5548.18 | 18.95ms | 17.72ms | 35.21ms | 58.15ms | 0 | 5557.60 | 5554.77 | 7.93 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307817739) |
| `v0.3.0` / `default` | 韧性防护（写失效硬删优先 + 布隆 + Singleflight + 分布式锁） | 5491.01 | 19.01ms | 18.04ms | 35.09ms | 56.40ms | 0 | 5499.93 | 5497.10 | 346.87 | [报告](./v0.3.0-resilience.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52904685215) |
| `v0.4.0` / `sync-stats` | 同镜像同步统计对照（关闭异步聚合与 RocketMQ） | 7816.91 | 14.15ms | 12.13ms | 28.99ms | 51.86ms | 0 | 7827.47 | 7824.47 | 398.13 | [报告](./v0.4.0-async-stats.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52928430449) |
| `v0.4.0` / `async-direct` | 异步内存聚合 + 直连批量 UPSERT | 36879.31 | 2.76ms | 2.65ms | 4.27ms | 7.55ms | 0 | 10.40 | 7.40 | 342.00 | [报告](./v0.4.0-async-stats.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52928440066) |
| `v0.4.0` / `default` | 异步统计 + 三级降级 + RocketMQ 削峰解耦 | 44691.52 | 2.28ms | 2.15ms | 3.56ms | 6.57ms | 0 | 11.93 | 8.93 | 364.60 | [报告](./v0.4.0-async-stats.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52928411071) |
| `v0.5.0` / `default` | HeavyKeeper 热点晋升（44 次重建即恢复 120s 热点 TTL）+ 风控闸门（14 完整波次） | 46225.35 | 2.28ms | 2.10ms | - | 8.29ms | 0 | - | 9.27 | - | [报告](./v0.5.0-hotkey-risk.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52949500558) |
| `v0.6.0` / `default` | 精简核心架构（移除 Redis 锁，Singleflight 75 leader / 819 coalesced，DB 回源 28 次 / 14 完整波次） | 18001.09 | 5.95ms | 5.36ms | - | 24.28ms | 0 | 6.67 | 3.67 | 309.37 | [报告](./v0.6.0-lean-core.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/53102168827) |

### B. 高压拐点档（`-t4 -c300`，`duration=60s`，`warmup=15s`（`v0.1.0`）/ `10s`（`v0.2.0` / `v0.3.0` / `v0.4.0`））

#### 1. `uniform` 场景（1,000 短码均匀随机访问）

| 版本 | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | 异常错误数 | MySQL QPS / INSERT/s | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.1.0` | 纯 MySQL 基线 | 2956.52 | 103.28ms | 96.34ms | 175.71ms | 264.67ms | 0 | 11856.45 | 0.40 | [报告](./v0.1.0-baseline.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/51076353271) |
| `v0.2.0` (`default`) | 多级缓存 + 防击穿（L1/L2/Singleflight/分布式锁） | 3504.67 | 99.23ms | 73.12ms | 203.86ms | 406.05ms | 0 | 7030.27 | 33.73 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307831015) |
| `v0.3.0` (`default`) | 韧性防护（开启 L1 逻辑过期与异步刷新） | 3328.40 | 102.18ms | 78.22ms | 213.52ms | 383.11ms | 0 | 6679.60 | 64.15 | [报告](./v0.3.0-resilience.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52904688489) |
| `v0.4.0` (`default`) | 异步统计 + 三级降级 + RocketMQ 削峰解耦（`7.29x` vs `v0.3.0`） | 24248.11 | 25.05ms | 10.98ms | - | 365.87ms | 0 | INSERT `48.28/s` | - | [报告](./v0.4.0-async-stats.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52928421085) |

#### 2. `hotkey` 场景（80% 热点 Top-2 + 20% 长尾）

| 版本 | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | 异常错误数 | MySQL QPS / INSERT/s | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.1.0` | 纯 MySQL 基线 | 3198.58 | 96.63ms | 89.32ms | 161.78ms | 250.27ms | 0 | 12823.60 | 0.38 | [报告](./v0.1.0-baseline.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/51076353271) |
| `v0.2.0` (`default`) | 多级缓存 + 防击穿（L1/L2/Singleflight/分布式锁） | 4197.15 | 76.96ms | 50.06ms | 158.31ms | 250.32ms | 0 | 8413.20 | 33.73 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307831015) |
| `v0.3.0` (`default`) | 韧性防护（布隆过滤器 + L1 逻辑过期 + Redis 熔断 + DB 回源限流） | 3832.90 | 87.84ms | 75.06ms | 176.37ms | 353.72ms | 0 | 7682.90 | 32.97 | [报告](./v0.3.0-resilience.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52904688489) |
| `v0.4.0` (`default`) | 异步统计 + 三级降级 + RocketMQ 削峰解耦（`10.44x` vs `v0.3.0`） | 40018.30 | 8.42ms | 7.28ms | - | 37.04ms | 0 | INSERT `36.13/s` | - | [报告](./v0.4.0-async-stats.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52928421085) |
| `v0.6.0` (`default`) | 精简核心架构（L1 Hit `100.00%`，期间 1 次 Runner 抖动触发 CB 自愈至 `CLOSED`） | 19998.15 | 20.87ms | 13.81ms | - | 211.95ms | 0 | 48.08 / INSERT `11.60/s` | 61.43 | [报告](./v0.6.0-lean-core.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/53102178518) |

#### 3. `penetration` 场景（70% 热点 + 20% 长尾 + 10% 不存在短码）

| 版本 | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | HTTP 404 | 异常错误数 | MySQL QPS / INSERT/s | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.1.0` | 纯 MySQL 基线 | 3252.01 | 94.21ms | 87.50ms | 163.52ms | 247.92ms | 19251 | 0 | 12073.88 | 0.42 | [报告](./v0.1.0-baseline.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/51076353271) |
| `v0.2.0` (`default`) | 多级缓存 + 防击穿（L1/L2/Singleflight/分布式锁） | 3980.21 | 81.23ms | 55.44ms | 164.91ms | 266.33ms | 23991 | 0 | 7579.43 | 2436.72 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307831015) |
| `v0.3.0` (`default`) | 韧性防护（布隆过滤器 100% 拦截 + L1 逻辑过期 + 熔断 + 限流） | 4112.07 | 80.91ms | 51.34ms | 171.85ms | 281.53ms | 24503 | 0 | 7427.62 | 1259.40 | [报告](./v0.3.0-resilience.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52904688489) |
| `v0.4.0` (`default`) | 异步统计 + 三级降级 + RocketMQ 削峰解耦（`8.30x` vs `v0.3.0`，Bloom 100% 拦截） | 34150.42 | 9.51ms | 8.70ms | - | 40.23ms | 204809 | 0 | INSERT `19.87/s` | - | [报告](./v0.4.0-async-stats.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52928421085) |

#### 4. `breakdown` 场景（100% Top-2 热点 + 周期性热点失效，`breakdown_interval=2s`）

| 版本 / `cache_profile` | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | 异常错误数 | MySQL SELECT/s | MySQL INSERT/s | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.2.0` / `default` | L1 + L2 + Singleflight + 分布式锁 | 4213.44 | 76.76ms | 50.50ms | 157.61ms | 249.87ms | 0 | 4224.82 | 4222.12 | 7.52 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307831015) |
| `v0.3.0` / `default` | 韧性防护（写失效硬删优先 + 布隆 + Singleflight + 分布式锁） | 4070.07 | 79.32ms | 56.67ms | 160.78ms | 258.07ms | 0 | 4081.47 | 4078.85 | 528.03 | [报告](./v0.3.0-resilience.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52904688489) |
| `v0.4.0` / `default` | 异步统计 + 三级降级 + RocketMQ 削峰解耦（`12.06x` vs `v0.3.0`，28 完整波次） | 49071.52 | 6.38ms | 6.05ms | - | 21.39ms | 0 | - | 9.83 | - | [报告](./v0.4.0-async-stats.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52928421085) |

### C. Experiment 4：Redis 故障演练（`redis-outage`，`cache_profile=fault-drill`，`-t4 -c100`，`duration=40s`，`fault_delay=5s`，`fault_duration=15s`）

| 版本 / `cache_profile` | QPS (req/s) | P99 | HTTP 302 | HTTP 404 | HTTP 503 (受控降级) | 异常错误数 | L1 Stale Hit | L1 Refresh `skipped_circuit_open` | Redis CB Transitions (`C->O / O->HO / HO->C / HO->O`) | Redis CB 终态 | DB Limiter (`acq / rej`) | 报告 / Run 链接 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.3.0` / `fault-drill` | 2845.21 | 156.85ms | 108169 | 5701 | 64 | 0 | 46680 | 36468 | `1 / 4 / 1 / 3` | `CLOSED (0)` | `4450 / 62` | [报告](./v0.3.0-resilience.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52904695959) |
| `v0.6.0` / `fault-drill`（`-d 30s`，100 线程） | 15933.72 | 130.00ms | 455664 | 23933 | 0 | 0 | 43686 | 38733 | `1 / 3 / 1 / 2` | `CLOSED (0)` | `11674 / 0` | [报告](./v0.6.0-lean-core.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/53102189221) |

### D. Experiment 6：RocketMQ Broker 故障演练（`mq-outage`，`cache_profile=mq-fault-drill`，`-t4 -c100`，`duration=40s`，`fault_delay=5s`，`fault_duration=15s`）

| 版本 / `cache_profile` | QPS (req/s) | P50 / P99 | HTTP 302 | 异常错误数 | Async (`enq / qfull / shed`) | MQ Produce (`ok / fail`) | Degradation (`toL1 / toL2 / toL0 / end`) | L1 Sampled (`samp / unsamp`) | MQ Consume (`app / dup / ret`) | Clicks Persisted / Stats Delta | Drill Validation | 报告 / Run 链接 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- | --- |
| `v0.4.0` / `mq-fault-drill` | 32113.68 | `2.76ms` / `12.63ms` | 1285842 | 0 | `840851 / 0 / 445071` | `1222 / 14` | `2 / 1 / 1 / LEVEL_0 (0)` | `16961 / 152644` (`10.000%`) | `1254 / 0 / 0` | `858937` / `859610` | **`PASSED`** | [报告](./v0.4.0-async-stats.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52928451809) |
| `v0.6.0` / `mq-fault-drill`（`-d 30s`） | 38047.59 | `2.29ms` / `74.43ms` | 1142213 | 0 | `463560 / 0 / 678749` | `657 / 14` | `- / toShed: 1 / toNorm: 1 / NORMAL (0)` | -（二态已移除采样） | `84 / 0 / 0` | `58220` / `58220` | **`PASSED`** | [报告](./v0.6.0-lean-core.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/53102198196) |

### E. Zipf 偏斜负载（`zipf`，Zipf $s=1.2$，`default`，HeavyKeeper 探测精度与四态滞回晋升）

| 版本 / 档位 | QPS (req/s) | Avg / P50 / P90 / P99 | HTTP 302 | 异常错误数 | L1 Hit Rate | MySQL QPS (`SELECT/s` / `INSERT/s`) | Redis OPS | Hotkey Samples（0 丢样） / Decays | Transitions (`C->H / H->Cool / Cool->H / Cool->C`) | Top-3 相对比值（理论 `1 : 0.435 : 0.268`） | 报告 / Run 链接 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- | --- |
| `v0.5.0` / `-c 100 -d 30s` | 10064.91 | `13.38ms / 9.12ms / 24.49ms / 98.84ms` | 302206 | 0 | `100.00%` | `29.13` (`15.83` / `5.13`) | 119.60 | `302298 / 0` / `4` | `25 / 4 / 2 / 0` | `1 : 0.431 : 0.269` | [报告](./v0.5.0-hotkey-risk.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52949479649) |
| `v0.5.0` / `-c 300 -d 60s` | 17515.21 | `22.24ms / 15.85ms / 32.26ms / 167.15ms` | 1052669 | 0 | `100.00%` | `42.82` (`20.07` / `8.97`) | 118.05 | `1052951 / 0` / `7` | `13 / 11 / 8 / 2` | **`1 : 0.435 : 0.267`** | [报告](./v0.5.0-hotkey-risk.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52949491036) |

### F. Experiment 5：在线风控紧急封禁与强制清理演练（`ban-purge`，`default`，`-t4 -c100 -d30s`，`fault_delay=10s`）

| 版本 / `cache_profile` | QPS (req/s) | P50 / P99 | Block API（HTTP / Version / Latency） | Post-Ban 探针（`410` / `302` 泄漏） | `wrk` 实时切分（`302` / `410`） | 异常错误数 | Risk Metrics（`block / blocked_410 / stale_rej / active_end`） | Hotkeys（`pre -> post / end`） | Redis OPS / MySQL QPS | 统计精准隔离（`enq / persisted / delta`） | Drill Validation | 报告 / Run 链接 |
| --- | ---: | ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- | --- |
| `v0.5.0` / `default` | 17606.85 | `5.14ms` / `51.41ms` | `HTTP 200` / `v1` / `295ms` | **`100/100`** / **`0`** | `186424` / `342053` | 0 | `1 / 342245 / 0 / 1` | **`2 -> 0 (end: 0)`** | `0.63` / `5.57` | `186424 / 186424 / 186424` | **`PASSED`** | [报告](./v0.5.0-hotkey-risk.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52949509252) |
| `v0.6.0` / `default` | 34368.20 | `2.66ms` / `15.80ms` | `HTTP 200` / `v1` / `802ms` | **`100/100`** / **`0`** | `417323` / `614193`（cutoff 后 `0` `302`） | 0 | 统一 `BLOCKED` 缓存（DB 回源 `3`） | -（HeavyKeeper 已移除） | `146.70` / `11.03` | `- / 417323 / 417323` | **`PASSED`** | [报告](./v0.6.0-lean-core.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/53102207214) |
