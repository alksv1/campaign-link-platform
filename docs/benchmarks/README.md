# CampaignLink Platform 性能压测指南

本目录记录 `campaign-link-platform` 的可复现性能压测方案、固定控制变量、触发方式及跨版本性能演进对照表。

---

## 一、固定控制变量（Control Variables）

为确保不同版本（`v0.1.0` → `v0.4.0`）之间的压测结果具备严格可比性，GitHub Actions 压测工作流（[`.github/workflows/benchmark.yml`](../../.github/workflows/benchmark.yml)）与编排文件（[`scripts/bench/docker-compose.bench.yaml`](../../scripts/bench/docker-compose.bench.yaml)）固定了以下实验条件：

| 控制项 | 固定配置 | 说明 |
| --- | --- | --- |
| 执行环境 | GitHub Actions `ubuntu-latest`（4 vCPU / 16 GB RAM） | 避免本机环境差异影响横向对比 |
| 应用 JVM | `JAVA_TOOL_OPTIONS="-Xms512m -Xmx512m"` | 固定堆内存大小，消除动态扩容抖动 |
| 文档接口 | `SPRINGDOC_ENABLED=false`、`SCALAR_ENABLED=false` | 关闭 OpenAPI 与 Scalar 文档端点，减少额外开销 |
| 数据库 | `mysql:8.4`（`SPRING_FLYWAY_ENABLED=true`） | 每次压测全新初始化并自动执行 Flyway 迁移 |
| Redis | `redis:7.4-alpine`，限制 `cpus: "0.5"`、`mem_limit: 256m` | 固定单机热点瓶颈，便于对比多级缓存与热点保护收益 |
| 数据集规模 | 1 个 `ACTIVE` 活动 + 1,000 条 `ACTIVE` 渠道短链（轮换 `douyin` / `wechat` / `weibo` / `xiaohongshu`） | 由 `scripts/bench/seed.py` 自动造数 |
| 热点定义 | 前 `HOT_COUNT=2` 条短码作为爆款热点 | 固定热点集中度 |
| 压测客户端 | `wrk`，默认 `-t4 -c100`，预热 `10s`，正式采样 `30s` | 带 `--latency` 采集 P50 / P75 / P90 / P99 |
| 存储指标 | MySQL `Questions` 增量 ÷ 时长、Redis `total_commands_processed` 增量 ÷ 时长 | 量化穿透到 MySQL 与 Redis 的实际负载 |

---

## 二、压测场景说明

压测目标接口均为核心跳转路径 `GET /r/{shortCode}`（携带模拟 `User-Agent` 与 `Referer` 请求头）：

1. **`uniform`（均匀分布，[`scripts/bench/uniform.lua`](../../scripts/bench/uniform.lua)）**
   - 在全部 1,000 条合法短码中等概率随机请求，预期状态码全部为 `302`。
2. **`hotkey`（热点倾斜，[`scripts/bench/hotkey.lua`](../../scripts/bench/hotkey.lua)）**
   - 80% 请求集中命中前 `HOT_COUNT`（默认 2）个爆款短码，20% 均匀请求其余长尾短码，预期状态码全部为 `302`。
3. **`penetration`（缓存穿透混合，[`scripts/bench/penetration.lua`](../../scripts/bench/penetration.lua)）**
   - 70% 请求命中前 `HOT_COUNT`（默认 2）个爆款短码，20% 命中合法长尾短码，10% 请求确定不存在的合成短码（`zzMiss` + 6 位随机字符，长度 12 位，不与 8 位真实短码冲突，预期返回 `404`）。

工作流内置场景预设（`scenario` 输入项）：
- `baseline`：依次运行 `uniform,hotkey`
- `all`：依次运行 `uniform,hotkey,penetration`
- 也可单独选择 `uniform`、`hotkey` 或 `penetration`

---

## 三、触发方式

### 1. GitHub Actions 页面手动触发

1. 打开仓库的 **Actions** → 选择左侧 **Benchmark** 工作流；
2. 点击 **Run workflow**，按需选择分支与参数：
   - `image_tag`：填写 GHCR 已发布标签（如 `0.1.0`），或填 `local` 基于当前分支 `Dockerfile` 本地构建；
   - `scenario`：`baseline` / `uniform` / `hotkey` / `penetration` / `all`；
   - `connections`（默认 `100`）、`threads`（默认 `4`）、`warmup_seconds`（默认 `10`）、`duration_seconds`（默认 `30`）、`link_count`（默认 `1000`）；
3. 运行完成后，在工作流 **Summary** 页面直接查看 Markdown 汇总表，并可在 **Artifacts** 中下载 `summary.md` 与原始 `wrk` 日志（保留 30 天）。

### 2. 使用 `gh` CLI 触发

测试已发布的 `v0.1.0` GHCR 镜像（默认基线场景 `uniform,hotkey`）：

```bash
gh workflow run benchmark.yml \
  -f image_tag=0.1.0 \
  -f scenario=baseline \
  -f connections=100 \
  -f threads=4 \
  -f warmup_seconds=10 \
  -f duration_seconds=30 \
  -f link_count=1000
```

测试当前分支代码（`image_tag=local` 本地构建镜像，运行全部 3 个场景）：

```bash
gh workflow run benchmark.yml \
  --ref <your-branch> \
  -f image_tag=local \
  -f scenario=all
```

### 3. 本地复现命令（Linux / macOS / WSL2）

```bash
# 1. 启动压测栈（默认拉取 ghcr.io/alksv1/campaign-link-platform:0.1.0，可覆盖 APP_IMAGE）
APP_IMAGE=ghcr.io/alksv1/campaign-link-platform:0.1.0 \
  docker compose -f scripts/bench/docker-compose.bench.yaml up -d

# 2. 造数（1 个 ACTIVE 活动 + 1000 条 ACTIVE 短链）
python3 scripts/bench/seed.py \
  --base-url http://127.0.0.1:8080 \
  --count 1000 \
  --output bench-results/short_codes.txt \
  --meta-output bench-results/seed_meta.json

# 3. 执行压测与指标采集
bash scripts/bench/run_bench.sh \
  --base-url http://127.0.0.1:8080 \
  --codes-file bench-results/short_codes.txt \
  --scenarios uniform,hotkey,penetration \
  --threads 4 \
  --connections 100 \
  --warmup 10 \
  --duration 30 \
  --compose-file scripts/bench/docker-compose.bench.yaml \
  --image-tag 0.1.0 \
  --output-dir bench-results

# 4. 清理容器与数据卷
docker compose -f scripts/bench/docker-compose.bench.yaml down -v
```

---

## 四、跨版本性能演进对照表

> 下表记录各里程碑版本在**相同固定控制变量**（GitHub Actions `ubuntu-latest` 4c16g、JVM `-Xms512m -Xmx512m`、MySQL 8.4、Redis 7.4 `0.5 CPU / 256MB`、`link_count=1000`、`HOT_COUNT=2`）下的实测结果，所有数据仅用于跨版本相对演进对比，不代表生产集群绝对容量。
>
> 已归档版本压测报告：
> - **`v0.1.0`**：[`v0.1.0-baseline.md`](./v0.1.0-baseline.md)（常态档 `-c 100`：[Run #51073928819](https://github.com/alksv1/campaign-link-platform/actions/runs/51073928819)；高压拐点档 `-c 300`：[Run #51076353271](https://github.com/alksv1/campaign-link-platform/actions/runs/51076353271)）

### A. 常态档（`-t4 -c100`，`warmup=10s`，`duration=30s`）

#### 1. `uniform` 场景（1,000 短码均匀随机访问）

| 版本 | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | 异常错误数 | MySQL QPS | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.1.0` | 纯 MySQL 基线 | 4041.45 | 26.43ms | 23.32ms | 50.92ms | 86.98ms | 0 | 16187.53 | 0.43 | [报告](./v0.1.0-baseline.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/51073928819) |
| `v0.2.0` | 多级缓存（Redis + Caffeine） | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
| `v0.3.0` | 异常保护（防穿透 / 击穿 / 雪崩） | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
| `v0.4.0` | 异步统计与热点晋升 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |

#### 2. `hotkey` 场景（80% 热点 Top-2 + 20% 长尾）

| 版本 | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | 异常错误数 | MySQL QPS | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.1.0` | 纯 MySQL 基线 | 4353.87 | 24.32ms | 21.83ms | 46.20ms | 77.49ms | 0 | 17436.33 | 0.43 | [报告](./v0.1.0-baseline.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/51073928819) |
| `v0.2.0` | 多级缓存（Redis + Caffeine） | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
| `v0.3.0` | 异常保护（防穿透 / 击穿 / 雪崩） | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
| `v0.4.0` | 异步统计与热点晋升 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |

#### 3. `penetration` 场景（70% 热点 + 20% 长尾 + 10% 不存在短码）

| 版本 | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | HTTP 404 | 异常错误数 | MySQL QPS | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.1.0` | 纯 MySQL 基线 | 4535.79 | 23.89ms | 21.30ms | 47.00ms | 82.93ms | 13748 | 0 | 16790.97 | 0.43 | [报告](./v0.1.0-baseline.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/51073928819) |
| `v0.2.0` | 多级缓存（Redis + Caffeine） | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
| `v0.3.0` | 异常保护（防穿透 / 击穿 / 雪崩） | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
| `v0.4.0` | 异步统计与热点晋升 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |

### B. 高压拐点档（`-t4 -c300`，`warmup=15s`，`duration=60s`）

#### 1. `uniform` 场景（1,000 短码均匀随机访问）

| 版本 | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | 异常错误数 | MySQL QPS | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.1.0` | 纯 MySQL 基线 | 2956.52 | 103.28ms | 96.34ms | 175.71ms | 264.67ms | 0 | 11856.45 | 0.40 | [报告](./v0.1.0-baseline.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/51076353271) |
| `v0.2.0` | 多级缓存（Redis + Caffeine） | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
| `v0.3.0` | 异常保护（防穿透 / 击穿 / 雪崩） | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
| `v0.4.0` | 异步统计与热点晋升 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |

#### 2. `hotkey` 场景（80% 热点 Top-2 + 20% 长尾）

| 版本 | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | 异常错误数 | MySQL QPS | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.1.0` | 纯 MySQL 基线 | 3198.58 | 96.63ms | 89.32ms | 161.78ms | 250.27ms | 0 | 12823.60 | 0.38 | [报告](./v0.1.0-baseline.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/51076353271) |
| `v0.2.0` | 多级缓存（Redis + Caffeine） | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
| `v0.3.0` | 异常保护（防穿透 / 击穿 / 雪崩） | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
| `v0.4.0` | 异步统计与热点晋升 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |

#### 3. `penetration` 场景（70% 热点 + 20% 长尾 + 10% 不存在短码）

| 版本 | 架构阶段 | QPS (req/s) | Avg Latency | P50 | P90 | P99 | HTTP 404 | 异常错误数 | MySQL QPS | Redis OPS | 报告 / Run 链接 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `v0.1.0` | 纯 MySQL 基线 | 3252.01 | 94.21ms | 87.50ms | 163.52ms | 247.92ms | 19251 | 0 | 12073.88 | 0.42 | [报告](./v0.1.0-baseline.md) / [Run](https://github.com/alksv1/campaign-link-platform/actions/runs/51076353271) |
| `v0.2.0` | 多级缓存（Redis + Caffeine） | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
| `v0.3.0` | 异常保护（防穿透 / 击穿 / 雪崩） | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
| `v0.4.0` | 异步统计与热点晋升 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 | 待补充 |
