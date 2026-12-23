# Campaign Link Platform

[![CI](https://github.com/alksv1/campaign-link-platform/actions/workflows/ci.yml/badge.svg)](https://github.com/alksv1/campaign-link-platform/actions/workflows/ci.yml)

面向营销活动投放场景的渠道短链与点击归因平台。支持按活动管理多渠道投放短链、提供状态与时间窗口校验的 HTTP 302 跳转，并记录点击事件以支持活动与渠道维度的点击统计。

> 本项目采用分阶段演进方式建设：当前仓库已完成 **MVP（v0.1.0 目标范围）核心业务闭环**并通过 GitHub Actions 真实 MySQL 8.4 + Redis 7.4 端到端冒烟验证；高并发缓存、防击穿/穿透保护、异步统计与热点治理能力均规划在后续版本中逐步落地，详见文末 [演进路线 Roadmap](#演进路线-roadmap)。

---

## 当前 MVP 核心能力

- **活动管理（Campaign）**：支持营销活动的创建、列表查询、详情查询与更新；支持 `DRAFT / ACTIVE / PAUSED / ENDED` 状态管理与活动起止时间校验（`endAt > startAt`）。
- **渠道短链管理（TrackingLink）**：支持为活动创建多渠道短链，校验 `http/https` 目标地址；基于 SHA-256 + Base62 生成 8 位区分大小写的全局唯一短码并支持唯一索引冲突重试；支持按 ID、活动 ID、短码查询以及独立的状态切换（`DRAFT / ACTIVE / PAUSED / DISABLED`）。
- **短链 302 跳转（Redirect）**：访问 `GET /r/{shortCode}` 时区分大小写匹配短码，校验短链状态为 `ACTIVE`、所属活动状态为 `ACTIVE` 且处于有效时间窗口内；校验通过后记录点击事件并返回 `302 Found`、`Location` 与 `Cache-Control: no-store`。
  - 短码或所属活动不存在返回 `404 Not Found`（RFC 7807 `ProblemDetail` + 业务错误码 `code`）；
  - 短链或活动非 `ACTIVE`、活动未开始或已过期返回 `410 Gone`；
  - 404 / 410 拒绝跳转场景不会写入点击记录；
  - 点击落库异常时仅记录告警日志，降级保障 302 跳转主链路正常返回。
- **点击统计（Stats）**：支持记录点击事件（含 `Referer`、`User-Agent`、客户端 IP（优先提取 `X-Forwarded-For` 首段，否则回退 `remoteAddr`）及超长安全截断），并提供按活动查询总点击数及各渠道点击分布（按点击数降序、渠道名升序）。
- **工程化与验证**：Flyway 管理 MySQL 表结构迁移（`V1`~`V3`）；本地单测与集成测试基于 H2 `MODE=MySQL` + Flyway；GitHub Actions CI 包含 `build-and-test` 与 `integration-smoke`（真实 MySQL 8.4 + Redis 7.4 全链路冒烟）。

---

## 当前架构与请求链路（MVP）

```mermaid
flowchart LR
    Client["调用方 / 运营后台 / 终端用户"]

    subgraph App["Campaign Link Platform (Spring Boot 4.1)"]
        CC["CampaignController\n/api/campaigns"]
        TLC["TrackingLinkController\n/api/campaigns/{id}/tracking-links\n/api/tracking-links/**"]
        RC["RedirectController\nGET /r/{shortCode}"]
        SC["CampaignStatsController\nGET /api/campaigns/{id}/stats"]
        RS["RedirectService\n短码/状态/时间窗口校验"]
        REC["ClickEventRecorder\n同步落库 + 异常降级"]
    end

    MySQL[("MySQL 8.4\ncampaign / tracking_link / click_event\n(Flyway V1-V3)")]
    Redis[("Redis 7.4\n当前接入 Actuator 健康检查\n(缓存链路规划于 v0.2.0)")]

    Client -->|"建活动 / 激活"| CC --> MySQL
    Client -->|"建渠道短链 / 切换状态"| TLC --> MySQL
    Client -->|"GET /r/{shortCode}"| RC
    RC --> RS --> MySQL
    RC -->|"校验通过后记录点击\n(异常不阻塞 302)"| REC --> MySQL
    RC -.->|"302 Found + Location\nCache-Control: no-store"| Client
    Client -->|"查询总点击与渠道分布"| SC --> MySQL
    App -.->|"/actuator/health"| Redis
```

> 说明：Redis 7.4 已纳入本地 `docker-compose.yaml`、CI 集成冒烟环境与 `/actuator/health` 健康检查，当前 MVP 阶段尚未启用缓存读写，缓存链路将在 `v0.2.0` 正式接入。

---

## 技术栈

| 分类 | 技术选型 |
| --- | --- |
| 语言与运行时 | Java 21 |
| 应用框架 | Spring Boot 4.1（Spring Web MVC、Validation、Actuator） |
| API 文档 | springdoc-openapi 3.3（OpenAPI 3）+ Scalar 交互式文档 |
| 数据访问与迁移 | MyBatis（Spring Boot Starter 4.1）、Flyway |
| 存储与基础设施 | MySQL 8.4、Redis 7.4、Docker Compose |
| 测试与 CI | JUnit 5、Mockito、MockMvc、H2（`MODE=MySQL`）、GitHub Actions |

---

## API 列表

### 交互式 API 文档（OpenAPI 3 + Scalar）

服务启动后可直接访问交互式文档与 OpenAPI 规范：

- **Scalar 交互式文档**：`http://localhost:8080/scalar`
- **OpenAPI 3 JSON**：`http://localhost:8080/v3/api-docs`

> 提示：
> - 调试短链跳转接口 `GET /r/{shortCode}` 时，浏览器端调试器会自动跟随 302 跳转并可能受目标站 CORS 限制；如需查看原始 `302 Found` 状态码与 `Location` / `Cache-Control: no-store` 响应头，建议使用 `curl -i http://localhost:8080/r/{shortCode}`。
> - 生产环境可通过环境变量关闭文档入口：`SPRINGDOC_ENABLED=false`（对应 `springdoc.api-docs.enabled`）与 `SCALAR_ENABLED=false`（对应 `scalar.enabled`）。

### 健康检查

| Method | Path | 说明 |
| --- | --- | --- |
| `GET` | `/actuator/health` | 返回服务健康状态及 `db`、`redis` 组件状态 |

### 活动管理（Campaign）

| Method | Path | 说明 |
| --- | --- | --- |
| `POST` | `/api/campaigns` | 创建活动（`name` 必填；`status` 可选，默认 `DRAFT`，支持 `DRAFT/ACTIVE/PAUSED/ENDED`；`startAt/endAt` 可选），返回 `201 Created` 与 `Location` |
| `GET` | `/api/campaigns` | 查询活动列表（按 `id DESC` 排序） |
| `GET` | `/api/campaigns/{id}` | 按 ID 查询活动详情 |
| `PUT` | `/api/campaigns/{id}` | 更新活动名称、状态与时间窗口 |

### 渠道短链管理（TrackingLink）

| Method | Path | 说明 |
| --- | --- | --- |
| `POST` | `/api/campaigns/{campaignId}/tracking-links` | 为指定活动创建渠道短链（`channel`、`targetUrl` 必填；`status` 可选，默认 `DRAFT`，支持 `DRAFT/ACTIVE/PAUSED/DISABLED`），返回 `201 Created` 与生成的 8 位短码 |
| `GET` | `/api/campaigns/{campaignId}/tracking-links` | 查询指定活动下的所有短链 |
| `GET` | `/api/tracking-links/{id}` | 按短链 ID 查询详情 |
| `GET` | `/api/tracking-links/code/{shortCode}` | 按短码查询详情（区分大小写） |
| `PATCH` | `/api/tracking-links/{id}/status` | 更新短链状态（`DRAFT/ACTIVE/PAUSED/DISABLED`） |

### 短链跳转（Redirect）

| Method | Path | 说明 |
| --- | --- | --- |
| `GET` | `/r/{shortCode}` | 校验通过返回 `302 Found`、`Location: <targetUrl>`、`Cache-Control: no-store` 并记录点击事件；不存在返回 `404`；状态不可用或不在有效期内返回 `410` |

### 点击统计（Stats）

| Method | Path | 说明 |
| --- | --- | --- |
| `GET` | `/api/campaigns/{campaignId}/stats` | 查询活动总点击数 `totalClicks` 与各渠道点击分布 `channelStats` |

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

## 部署与安全边界

当前仓库内置的默认 Compose 凭据、免鉴权管理接口与默认开放的 Scalar 文档仅用于本地开发和基准压测演练。生产环境部署时请注意以下边界与加固项：

- **管理接口认证授权**：在网关层为管理类接口（`/api/**`）接入认证与授权，避免管理面直接暴露公网。
- **外部 Secret 注入**：通过外部 Secret 管理系统注入数据库凭据，避免使用默认 Compose 凭据或明文配置。
- **关闭文档端点**：通过 `SPRINGDOC_ENABLED=false` 与 `SCALAR_ENABLED=false` 关闭 OpenAPI 与 Scalar 文档端点。
- **转发头解析边界**：仅在可信反向代理之后启用转发头解析（`FORWARD_HEADERS_STRATEGY`），防止不可信来源伪造转发头信息。

---

## 演进路线 Roadmap

- [x] **v0.1.0（MVP 基础闭环）**：活动创建、查询、更新与状态管理（暂不提供物理删除）、多渠道短链生成与状态控制、302 跳转与点击事件同步落库（含降级保护）、活动与渠道维度统计、Flyway 表结构迁移、H2 集成测试与 GitHub Actions MySQL+Redis 端到端冒烟。
- [ ] **v0.2.0（缓存链路）**：引入本地缓存（Caffeine）+ Redis 多级缓存加速短码解析，补齐缓存更新/失效一致性策略。
- [ ] **v0.3.0（异常保护）**：引入 Singleflight 请求合并防缓存击穿、布隆过滤器（Bloom Filter）防缓存穿透、Redis 异常熔断与降级回源。
- [ ] **v0.4.0（异步统计与热点治理）**：引入 RocketMQ 异步解耦点击事件上报与批量消费落库；引入 HeavyKeeper 实时热点短链发现与热点保护。
- [ ] **v0.5.0（平台化与边缘加速增强）**：引入 Coordinator 协调治理能力、Nginx 边缘缓存加速，并补齐可观测性指标与压测基准报告。

> 性能压测方案与跨版本演进数据详见 [docs/benchmarks/README.md](docs/benchmarks/README.md)（已归档 [v0.1.0 基线报告](docs/benchmarks/v0.1.0-baseline.md)）。
