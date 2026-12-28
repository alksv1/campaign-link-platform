# CampaignLink Platform 性能压测指南

本目录记录 `campaign-link-platform` 的可复现性能压测方案、固定控制变量、触发方式及跨版本性能演进对照表。

---

## 一、固定控制变量（Control Variables）

为确保不同版本（`v0.1.0` → `v0.4.0`）以及 `v0.2.0` 内部不同缓存策略（`cache_profile`）之间的压测结果具备严格可比性，GitHub Actions 压测工作流（[`.github/workflows/benchmark.yml`](../../.github/workflows/benchmark.yml)）与编排文件（[`scripts/bench/docker-compose.bench.yaml`](../../scripts/bench/docker-compose.bench.yaml)）固定了以下实验条件：

| 控制项 | 固定配置 | 说明 |
| --- | --- | --- |
| 执行环境 | GitHub Actions `ubuntu-latest`（4 vCPU / 16 GB RAM） | 避免本机环境差异影响横向对比 |
| 应用 JVM | `JAVA_TOOL_OPTIONS="-Xms512m -Xmx512m"` | 固定堆内存大小，消除动态扩容抖动 |
| 文档与监控端点 | `SPRINGDOC_ENABLED=false`、`SCALAR_ENABLED=false`、`MANAGEMENT_ENDPOINTS_INCLUDE=health,metrics` | 关闭文档端点，仅按需暴露健康与 Micrometer 指标（`v0.1.0` 忽略未知变量并优雅降级为 `N/A`） |
| 数据库 | `mysql:8.4`（`SPRING_FLYWAY_ENABLED=true`） | 每次压测全新初始化并自动执行 Flyway 迁移 |
| Redis | `redis:7.4-alpine`，限制 `cpus: "0.5"`、`mem_limit: 256m` | 固定单机热点瓶颈，便于对比多级缓存与热点保护收益 |
| 数据集规模 | 1 个 `ACTIVE` 活动 + 1,000 条 `ACTIVE` 渠道短链（轮换 `douyin` / `wechat` / `weibo` / `xiaohongshu`） | 由 `scripts/bench/seed.py` 自动造数，并在 `seed_meta.json` 的 `hotLinks` 记录前 10 条热点短链 ID 与短码 |
| 热点定义 | 前 `HOT_COUNT=2` 条短码作为爆款热点 | 固定热点集中度 |
| 压测客户端 | `wrk`，默认 `-t4 -c100`，预热 `10s`，正式采样 `30s` | 带 `--latency` 采集 P50 / P75 / P90 / P99 |
| 存储与缓存指标 | MySQL `Questions` / `Com_select` / `Com_insert` 增量 ÷ 时长；Redis `total_commands_processed` 增量 ÷ 时长；Actuator Micrometer 缓存与并发合并计数器增量 | 区分 MySQL 读/写负载并量化 L1/L2 命中率、Singleflight 合并与分布式锁效果 |

---

## 二、压测场景说明

压测目标接口均为核心跳转路径 `GET /r/{shortCode}`（携带模拟 `User-Agent` 与 `Referer` 请求头）：

1. **`uniform`（均匀分布，[`scripts/bench/uniform.lua`](../../scripts/bench/uniform.lua)）**
   - 在全部 1,000 条合法短码中等概率随机请求，预期状态码全部为 `302`。
2. **`hotkey`（热点倾斜，[`scripts/bench/hotkey.lua`](../../scripts/bench/hotkey.lua)）**
   - 80% 请求集中命中前 `HOT_COUNT`（默认 2）个爆款短码，20% 均匀请求其余长尾短码，预期状态码全部为 `302`。
3. **`penetration`（缓存穿透混合，[`scripts/bench/penetration.lua`](../../scripts/bench/penetration.lua)）**
   - 70% 请求命中前 `HOT_COUNT`（默认 2）个爆款短码，20% 命中合法长尾短码，10% 请求确定不存在的合成短码（`zzMiss` + 6 位随机字符，长度 12 位，不与 8 位真实短码冲突，预期返回 `404`）。
4. **`breakdown`（缓存击穿，[`scripts/bench/breakdown.lua`](../../scripts/bench/breakdown.lua)）**
   - 100% 请求集中打向前 `HOT_COUNT`（默认 2）个热点短码，预期状态码全部为 `302`。
   - **预热阶段**：不触发失效，确保热点短码先在 L1/L2 中充分预热。
   - **正式采样阶段**：后台失效协程每隔 `--breakdown-interval` 秒（默认 `2s`，先休眠再触发波次）周期性击穿热点缓存：
     - **主模式**（提供 `--meta-file bench-results/seed_meta.json` 且含 `hotLinks` 时）：对前 `HOT_COUNT` 条热点短链发送 `PATCH /api/tracking-links/{id}/status`（请求体 `{"status":"ACTIVE"}`），利用写事务 `AFTER_COMMIT` 监听器同时精确清除 L2 Redis 与本机 L1 Caffeine，且保持短链 `ACTIVE` 状态不引入 `410` 错误；
     - **兜底模式**（未传 `--meta-file` 或缺少 `hotLinks` 时）：通过 `redis-cli DEL cl:route:{code...}` 直接删除 L2 Redis 热点键。

工作流内置场景预设（`scenario` 输入项）：
- `baseline`：依次运行 `uniform,hotkey,penetration`
- `all`：依次运行 `uniform,hotkey,penetration,breakdown`
- 也可单独选择 `uniform`、`hotkey`、`penetration` 或 `breakdown`

---

## 三、缓存策略预设（`cache_profile`）与观测指标

### 1. `cache_profile` 预设矩阵

[`benchmark.yml`](../../.github/workflows/benchmark.yml) 提供 `cache_profile` 选项，用于在同一 `v0.2.0` 镜像上隔离验证 L1、L2、Singleflight 与分布式锁的增量收益（`v0.1.0` 镜像会忽略这些未知环境变量，保持向后兼容）：

| `cache_profile` | `CACHE_L1_ENABLED` | `CACHE_L2_ENABLED` | `SINGLEFLIGHT_ENABLED` | `CACHE_LOCK_ENABLED` | 实验对照目的 |
| --- | :---: | :---: | :---: | :---: | --- |
| `default` | `true` | `true` | `true` | `true` | `v0.2.0` 完整默认配置（L1 + L2 + Singleflight + 分布式锁） |
| `l2-only` | `false` | `true` | `false` | `false` | 纯 L2 Redis 缓存（无 L1、无并发保护），衡量单层 Redis 缓存收益与击穿风险 |
| `l2-protected` | `false` | `true` | `true` | `true` | L2 Redis + Singleflight + 分布式锁（关闭 L1），隔离量化防击穿保护效果 |
| `l1-l2-unprotected` | `true` | `true` | `false` | `false` | L1 + L2 多级缓存但关闭 Singleflight 与分布式锁，对比击穿波次下的并发回源放大 |
| `mysql-only` | `false` | `false` | `false` | `false` | 关闭全部缓存与保护开关，在 `v0.2.0` 代码基线上复现纯 MySQL 回源基线 |

### 2. MySQL 读/写拆解与 Micrometer 遥测表

`run_bench.sh` 在 `summary.md` 中新增了两类关键诊断信息：

1. **MySQL 读/写拆解（`MySQL SELECT/s` vs `MySQL INSERT/s`）**
   - 除总 `Questions`（`MySQL QPS`）外，同时采集 `Com_select` 与 `Com_insert` 增量速率。
   - 在 `v0.2.0` 开启多级缓存后，除去每次同步 `click_event` `INSERT` 伴随的 JDBC 会话状态探测外，路由业务读库在 `uniform`/`hotkey` 几乎降为 `0`（净业务读放大可由 `MySQL SELECT/s - MySQL INSERT/s` 直观识别，例如 `penetration` 中的无效短码穿透），而同步落库点击明细（`INSERT INTO click_event`）对应的 `MySQL INSERT/s` 会凸显为下一阶段（`v0.4.0` 异步统计）的主要写瓶颈。
2. **Cache & Coalescing Telemetry（Micrometer 计数器增量）**
   - 每个场景正式采样前后分别采集 `/actuator/metrics/*` 计数器并计算窗口增量（若旧镜像未暴露 `/actuator/metrics` 返回 `404` 或指标不存在，优雅展示 `N/A` 且绝不中断压测）：
     - **L1（Caffeine）**：`campaignlink.cache.l1.requests`（`result:hit` / `miss` / `bypass`）及 `L1 Hit Rate`；
     - **L2（Redis）**：`campaignlink.cache.l2.requests`（`result:hit` / `miss` / `bypass` / `error`）及 `L2 Hit Rate`；
     - **Singleflight**：`campaignlink.cache.singleflight.requests`（`result:leader` / `coalesced` / `bypass`）；
     - **分布式锁**：`campaignlink.cache.lock.acquire.requests`（`result:acquired` / `contended` / `bypass` / `error`）与 `campaignlink.cache.lock.fallback`；
     - **Invalidation Waves**：`breakdown` 场景在测量窗口内成功完成的热点失效波次数（其他场景显示 `-`）。

---

## 四、触发方式

### 1. GitHub Actions 页面手动触发

1. 打开仓库的 **Actions** → 选择左侧 **Benchmark** 工作流；
2. 点击 **Run workflow**，按需选择分支与参数：
   - `image_tag`：填写 GHCR 已发布标签（如 `0.1.0`、`0.2.0`），或填 `local` 基于当前分支 `Dockerfile` 本地构建；
   - `scenario`：`baseline` / `uniform` / `hotkey` / `penetration` / `breakdown` / `all`；
   - `cache_profile`：`default` / `l2-only` / `l2-protected` / `l1-l2-unprotected` / `mysql-only`（默认 `default`）；
   - `connections`（默认 `100`）、`threads`（默认 `4`）、`warmup_seconds`（默认 `10`）、`duration_seconds`（默认 `30`）、`link_count`（默认 `1000`）；
3. 运行完成后，在工作流 **Summary** 页面直接查看吞吐延迟表、MySQL 读写拆解与 **Cache & Coalescing Telemetry** 汇总表，并可在 **Artifacts** 中下载 `benchmark-results-<image_tag>-<cache_profile>-<scenario>`（保留 30 天）。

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

### 3. 本地复现命令（Linux / macOS / WSL2）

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

# 4. 清理容器与数据卷
docker compose -f scripts/bench/docker-compose.bench.yaml down -v
```

---

## 五、跨版本性能演进对照表

> 下表记录各里程碑版本在**相同固定控制变量**（GitHub Actions `ubuntu-latest` 4c16g、JVM `-Xms512m -Xmx512m`、MySQL 8.4、Redis 7.4 `0.5 CPU / 256MB`、`link_count=1000`、`HOT_COUNT=2`）下的实测结果，所有数据仅用于跨版本相对演进对比，不代表生产集群绝对容量。
>
> 已归档版本压测报告：
> - **`v0.1.0`**：[`v0.1.0-baseline.md`](./v0.1.0-baseline.md)（常态档 `-c 100`：[Run #51073928819](https://github.com/alksv1/campaign-link-platform/actions/runs/51073928819)；高压拐点档 `-c 300`：[Run #51076353271](https://github.com/alksv1/campaign-link-platform/actions/runs/51076353271)）
> - **`v0.2.0`**：[`v0.2.0-cache.md`](./v0.2.0-cache.md)（常态档 `default -c 100`：[Run #52307817739](https://github.com/alksv1/campaign-link-platform/actions/runs/52307817739)；消融对照 `l2-only -c 100`：[Run #52307823753](https://github.com/alksv1/campaign-link-platform/actions/runs/52307823753)；高压拐点档 `default -c 300`：[Run #52307831015](https://github.com/alksv1/campaign-link-platform/actions/runs/52307831015)）

### A. 常态档（`-t4 -c100`，`warmup=10s`，`duration=30s`）

#### 1. `uniform` 场景（1,000 短码均匀随机访问）

| 版本 | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | 异常错误数 | MySQL QPS | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.1.0` | 纯 MySQL 基线 | 4041.45 | 26.43ms | 23.32ms | 50.92ms | 86.98ms | 0 | 16187.53 | 0.43 | [报告](./v0.1.0-baseline.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/51073928819) |
| `v0.2.0` (`l2-only`) | 纯 L2 Redis 消融对照（无 L1/防击穿） | 2574.83 | 39.18ms | 37.34ms | 62.01ms | 92.14ms | 0 | 5161.67 | 2581.10 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307823753) |
| `v0.2.0` (`default`) | 多级缓存 + 防击穿（L1/L2/Singleflight/分布式锁） | 4622.46 | 23.83ms | 19.69ms | 48.80ms | 84.47ms | 0 | 9256.93 | 33.77 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307817739) |
| `v0.3.0` | 异常保护（防穿透 / 雪崩与容错） | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
| `v0.4.0` | 异步统计与热点晋升 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |

#### 2. `hotkey` 场景（80% 热点 Top-2 + 20% 长尾）

| 版本 | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | 异常错误数 | MySQL QPS | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.1.0` | 纯 MySQL 基线 | 4353.87 | 24.32ms | 21.83ms | 46.20ms | 77.49ms | 0 | 17436.33 | 0.43 | [报告](./v0.1.0-baseline.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/51073928819) |
| `v0.2.0` (`l2-only`) | 纯 L2 Redis 消融对照（无 L1/防击穿） | 4057.47 | 25.19ms | 24.05ms | 42.70ms | 66.64ms | 0 | 8129.27 | 4064.90 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307823753) |
| `v0.2.0` (`default`) | 多级缓存 + 防击穿（L1/L2/Singleflight/分布式锁） | 5554.34 | 18.85ms | 17.86ms | 35.14ms | 56.46ms | 0 | 11122.97 | 33.77 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307817739) |
| `v0.3.0` | 异常保护（防穿透 / 雪崩与容错） | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
| `v0.4.0` | 异步统计与热点晋升 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |

#### 3. `penetration` 场景（70% 热点 + 20% 长尾 + 10% 不存在短码）

| 版本 | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | HTTP 404 | 异常错误数 | MySQL QPS | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.1.0` | 纯 MySQL 基线 | 4535.79 | 23.89ms | 21.30ms | 47.00ms | 82.93ms | 13748 | 0 | 16790.97 | 0.43 | [报告](./v0.1.0-baseline.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/51073928819) |
| `v0.2.0` (`l2-only`) | 纯 L2 Redis 消融对照（无 L1/防击穿） | 4029.84 | 25.31ms | 23.95ms | 42.62ms | 66.23ms | 11994 | 0 | 7672.70 | 4036.60 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307823753) |
| `v0.2.0` (`default`) | 多级缓存 + 防击穿（L1/L2/Singleflight/分布式锁） | 5192.12 | 20.13ms | 19.15ms | 37.33ms | 60.19ms | 15677 | 0 | 9874.30 | 3171.10 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307817739) |
| `v0.3.0` | 异常保护（防穿透 / 雪崩与容错） | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
| `v0.4.0` | 异步统计与热点晋升 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |

#### 4. `breakdown` 场景（100% Top-2 热点 + 周期性热点失效，`breakdown_interval=2s`）

| 版本 / `cache_profile` | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | 异常错误数 | MySQL SELECT/s | MySQL INSERT/s | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.2.0` / `l2-only` | 纯 L2 缓存（无防击穿保护） | 3940.35 | 25.90ms | 24.36ms | 43.73ms | 68.40ms | 0 | 3961.20 | 3948.13 | 3960.67 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307823753) |
| `v0.2.0` / `l2-protected` | L2 + Singleflight + 分布式锁 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
| `v0.2.0` / `l1-l2-unprotected` | L1 + L2（无防击穿保护） | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
| `v0.2.0` / `default` | L1 + L2 + Singleflight + 分布式锁 | 5548.18 | 18.95ms | 17.72ms | 35.21ms | 58.15ms | 0 | 5557.60 | 5554.77 | 7.93 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307817739) |

### B. 高压拐点档（`-t4 -c300`，`duration=60s`，`warmup=15s`（`v0.1.0`）/ `10s`（`v0.2.0`））

#### 1. `uniform` 场景（1,000 短码均匀随机访问）

| 版本 | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | 异常错误数 | MySQL QPS | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.1.0` | 纯 MySQL 基线 | 2956.52 | 103.28ms | 96.34ms | 175.71ms | 264.67ms | 0 | 11856.45 | 0.40 | [报告](./v0.1.0-baseline.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/51076353271) |
| `v0.2.0` (`default`) | 多级缓存 + 防击穿（L1/L2/Singleflight/分布式锁） | 3504.67 | 99.23ms | 73.12ms | 203.86ms | 406.05ms | 0 | 7030.27 | 33.73 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307831015) |
| `v0.3.0` | 异常保护（防穿透 / 雪崩与容错） | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
| `v0.4.0` | 异步统计与热点晋升 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |

#### 2. `hotkey` 场景（80% 热点 Top-2 + 20% 长尾）

| 版本 | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | 异常错误数 | MySQL QPS | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.1.0` | 纯 MySQL 基线 | 3198.58 | 96.63ms | 89.32ms | 161.78ms | 250.27ms | 0 | 12823.60 | 0.38 | [报告](./v0.1.0-baseline.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/51076353271) |
| `v0.2.0` (`default`) | 多级缓存 + 防击穿（L1/L2/Singleflight/分布式锁） | 4197.15 | 76.96ms | 50.06ms | 158.31ms | 250.32ms | 0 | 8413.20 | 33.73 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307831015) |
| `v0.3.0` | 异常保护（防穿透 / 雪崩与容错） | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
| `v0.4.0` | 异步统计与热点晋升 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |

#### 3. `penetration` 场景（70% 热点 + 20% 长尾 + 10% 不存在短码）

| 版本 | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | HTTP 404 | 异常错误数 | MySQL QPS | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.1.0` | 纯 MySQL 基线 | 3252.01 | 94.21ms | 87.50ms | 163.52ms | 247.92ms | 19251 | 0 | 12073.88 | 0.42 | [报告](./v0.1.0-baseline.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/51076353271) |
| `v0.2.0` (`default`) | 多级缓存 + 防击穿（L1/L2/Singleflight/分布式锁） | 3980.21 | 81.23ms | 55.44ms | 164.91ms | 266.33ms | 23991 | 0 | 7579.43 | 2436.72 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307831015) |
| `v0.3.0` | 异常保护（防穿透 / 雪崩与容错） | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
| `v0.4.0` | 异步统计与热点晋升 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |

#### 4. `breakdown` 场景（100% Top-2 热点 + 周期性热点失效，`breakdown_interval=2s`）

| 版本 / `cache_profile` | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | 异常错误数 | MySQL SELECT/s | MySQL INSERT/s | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.2.0` / `default` | L1 + L2 + Singleflight + 分布式锁 | 4213.44 | 76.76ms | 50.50ms | 157.61ms | 249.87ms | 0 | 4224.82 | 4222.12 | 7.52 | [报告](./v0.2.0-cache.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/52307831015) |
