# MySQL 数据库迁移

应用启动时，Flyway 按版本号执行此目录下尚未应用的 SQL，并将执行记录写入 `flyway_schema_history`。普通的 `contextLoads` 测试已禁用迁移。

- 第一份脚本可以命名为 `V1__create_campaign.sql`。版本号和描述之间是两个下划线。
- 后续变更新建脚本，例如 `V2__add_campaign_index.sql`。已执行的脚本应保持原样，修改内容会导致校验和不一致。
- 首次接入已有表的数据库时，先确认目标库和现有表结构。当前配置会给没有 Flyway 历史表的非空库自动标记基线 `0`，随后仍会执行 `V1` 及以上版本。已有表不会自动跳过。

启动后可以在目标库查询执行记录：

```sql
SELECT installed_rank, version, description, success
FROM flyway_schema_history
ORDER BY installed_rank;
```
