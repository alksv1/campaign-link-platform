# Campaign Link Platform

活动短链平台由两个业务服务和一个网关组成。活动服务管理营销活动与渠道，短链服务独立解析跳转，点击数据异步回传。

## 架构（2+1）

```mermaid
flowchart LR
    U[客户端] --> G[gateway]
    G -->|/r/*| S[short-link-service]
    G -->|/api/v1/*| C[campaign-service]
    C -->|内部 HTTP| S
    S --> SD[(short_link_db)]
    C --> CD[(campaign_db)]
    S -->|点击批次| Q[RocketMQ]
    Q -->|统计入库| C
    C -->|活动策略| Q
    Q -->|策略同步| S
    S -->|路由缓存与失效广播| R[(Redis)]
    G -->|检查令牌| R
    C -->|注销令牌| R
```

三个应用向 Nacos 注册。网关和活动服务通过 Spring Cloud LoadBalancer 选择下游实例。跳转请求只依赖短链侧的路由快照，无需同步查询活动服务。

| Maven 模块 | 职责 | MySQL 业务表 |
| --- | --- | --- |
| `campaign-link-common` | 共享接口契约、消息结构、错误码与 JWT 编解码 | 无 |
| `gateway` | 路由、JWT 校验、请求 ID 传递，拒绝 `/internal/**` | 无 |
| `short-link-service` | 短码生成、路由解析、策略应用与点击预聚合 | `short_link_db`（1 张）· `short_link` |
| `campaign-service` | 登录、活动与渠道管理、策略投递、统计查询 | `campaign_db`（6 张）· `admin_user`、`campaign`、`campaign_link`、`outbox_event`、`click_stats_minute`、`click_batch_dedup` |

两个业务服务使用独立的数据库账号和 Flyway 迁移。表数仅统计业务表。

## Docker Compose 快速启动

在仓库根目录使用支持 `include` 的 Docker Compose v2。首次启动前复制[环境变量示例](.env.example)，按需设置数据库密码、内部令牌、JWT 密钥和管理员账号。

```bash
cp .env.example .env
docker compose up --build --wait
curl -fsS http://127.0.0.1:8080/actuator/health
```

[主编排](docker-compose.yaml)启动 MySQL 8.4、Redis 7.4、RocketMQ 5.3.2、单机 Nacos v2.5.1 和三个应用。网关入口为 `127.0.0.1:8080`。两个业务服务仅在容器网络内监听，所有宿主机端口都绑定到回环地址。

```bash
# 增加一个短链实例
docker compose up --wait --scale short-link-service=2

# 可选监控，保留两个短链实例
docker compose --profile monitoring up --wait --scale short-link-service=2

# 停止服务，保留命名卷
docker compose --profile monitoring down
```

[Prometheus](docker/prometheus/prometheus.yml) 从三个应用的 `/actuator/prometheus` 采集指标，通过 DNS 发现短链副本。可在 `127.0.0.1:9090/targets` 查看采集状态，或用 `admin` 和 `GRAFANA_ADMIN_PASSWORD` 登录 `127.0.0.1:3000` 的 Grafana，使用已配置的 Prometheus 数据源。

## REST API

先向 `POST /api/v1/auth/login` 提交包含 `username` 和 `password` 的 JSON。除登录和公开跳转外，以下请求均需携带 `Authorization: Bearer <data.accessToken>`。网关和活动服务校验 JWT，并通过 Redis 黑名单拒绝已注销的令牌。

| 路径 | 操作 |
| --- | --- |
| `/r/{shortCode}` | `GET` 成功返回 302 和 `Cache-Control: no-store`，`HEAD` 跳转不计点击。短码不存在返回 404，停用或封禁返回 410 |
| `/api/v1/auth/**` | `POST login`、`GET me`、`POST logout` |
| `/api/v1/campaigns/**` | 创建、列表、详情、更新，`POST {id}/block` 和 `POST {id}/unblock` |
| `/api/v1/campaigns/{id}/links` | `POST` 创建渠道短链，`GET` 列出活动短链 |
| `/api/v1/links/**` | `PUT {shortCode}/target-url` 修改目标地址，`PATCH {shortCode}/status` 切换状态 |
| `/api/v1/campaigns/{id}/stats/**` | `GET` 查询汇总与渠道计数，子路径 `trend`、`links`、`breakdown` 分别返回趋势、逐链接计数、设备和浏览器分布 |

## 请求处理与一致性

- **跳转读路径**。先校验 8 位 Base62 短码，再查 Caffeine L1。未命中时，共享 Redis Bloom 过滤器排除确定不存在的短码。Singleflight 在单个实例内按短码和本地失效代次合并回源，依次查询 Redis L2 和 MySQL。本机处理失效后，新请求可以独立回源，已在等待的请求仍可能收到旧结果。关闭 L1 时也会跟踪失效代次。Resilience4j 熔断器限制异常时的 Redis 调用，信号量限制数据库回源并发。
- **缓存失效**。L1 用 256 个分片的失效代数校验回填，L2 用带 `{shortCode}` 哈希标签的同槽键和 Lua 原子校验失效版本。写入提交后通过 Redis Pub/Sub 通知其他实例清理 L1。广播尽力而为，漏收的实例依靠后台刷新与 L1 TTL 收敛，期间可能返回旧地址或旧策略。
- **短链创建**。客户端重试时复用 `Idempotency-Key`，活动服务将其作为 `requestId`。省略时每次生成新 ID。内部 RPC 在本地加锁事务之前执行，短链创建和活动绑定按请求 ID 幂等处理。
- **活动策略**。活动变更与 Outbox 事件在同一事务提交。投递采用至少一次语义，失败后退避重试，耗尽后进入 `DEAD`，需监控 `campaign.outbox.dead` 并人工处理。短链服务按单调递增的 `sync_version` 应用策略，跨库状态最终一致。活动解封后进入 `PAUSED`，短链仍返回 410。需通过 `PUT /api/v1/campaigns/{id}` 将 `status` 设为 `ACTIVE` 才能恢复跳转。独立的 `status` 和 `policy_status` 保证活动重新启用后，手动停用的短链仍然停用。
- **点击统计**。生产端在有界队列中预聚合点击，通过 RocketMQ 发送批次。过载时从 `NORMAL` 切换到 `SHEDDING`，丢弃新点击以维持跳转。内存队列和发送失败也可能造成漏计。消费端通过 `click_batch_dedup` 去重，遇到暂时性故障时只确认已处理的批次前缀，剩余消息重试。

## 部署边界与验证

Compose 采用单节点基础设施，Nacos 关闭鉴权。对外开放前，替换全部开发密码、`SHORT_LINK_INTERNAL_TOKEN` 和 `JWT_SECRET`（至少 32 字节），限制基础设施及 Actuator 访问。Compose 将 `JWT_SECRET` 传给网关和活动服务的 `CAMPAIGN_JWT_SECRET`。MySQL 仅在空数据卷上执行[建库脚本](docker/mysql/init/01-create-databases.sql)，管理员引导仅创建缺失账号，已有账号需单独轮换密码。

[CI](.github/workflows/ci.yml) 验证四个模块，并通过[多实例冒烟测试](scripts/smoke-gateway.sh)检查 Nacos 负载均衡、跨实例失效、点击统计、策略同步、注销和故障切换。

[v0.6.0 压测报告](docs/benchmarks/v0.6.0-lean-core.md)和[历史压测方法](docs/benchmarks/README.md)记录了单体版本在 GitHub Actions 共享运行器上的基线。这些数据仅适用于对应的单体镜像。
