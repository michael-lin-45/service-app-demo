-- 导出器专用只读账号（74 §A0 / DFY-Q1 追加约束）。
--
-- 三重收紧：
--   ① 默认只读事务：default_transaction_read_only = on ⇒ 即便代码有写语句也失败。
--   ② 只给 SELECT，不给 INSERT/UPDATE/DELETE/DDL。
--   ③ 默认权限覆盖 Dify 后续迁移新建的表（initdb 阶段表还不存在）。
--
-- 数据面最小列收紧（revoke + 按列 grant）在 D1 拿到确切列名后补，见
-- docs/specs/observability/design/74-Dify业务系统适配-开发详细设计-1003.md §A1.1。

-- Set its independent password interactively before connecting the exporter.
CREATE ROLE dify_readonly LOGIN PASSWORD NULL;
ALTER ROLE dify_readonly SET default_transaction_read_only = on;

GRANT CONNECT ON DATABASE dify TO dify_readonly;
GRANT USAGE ON SCHEMA public TO dify_readonly;

-- 已存在的表（initdb 阶段通常为空表集合，此句为兜底）
GRANT SELECT ON ALL TABLES IN SCHEMA public TO dify_readonly;

-- 之后由 Dify 迁移新建的表，自动获得 SELECT
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT ON TABLES TO dify_readonly;
