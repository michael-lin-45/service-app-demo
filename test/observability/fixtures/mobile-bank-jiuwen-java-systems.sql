-- Idempotent registration for the Jiuwen high-code Java bank acceptance carrier.
-- system_key 与 demo 目录同名（AGENTS.md §2.1），主人 2026-10-14 批复取值（详设 79 §14-Q2）。
--
-- 为什么要两条：OTLP 归属走 obs_system.resource_service_names 的成员判定
-- （SystemResolver 次序：producer 映射 -> upstream_system_code -> service.name 属于
--  resource_service_names），而会话事件归属走 obs_system_producer.producer。
-- 只登一条就会有一半证据落 UNKNOWN（实测未登记时 span-stats 里能看到 span，
-- 但所有业务读路径按 system_key IN (授权集) 过滤后一行都不返回）。
--
-- resource_service_names 里的三个名字是实测口径：载体 runner 用
-- --openjiuwen.service.otel.service-name=<agent-id> 逐个显式设定，agent-id 抄自
-- 各服务 src/main/resources/application.yml（intent-bank-router / balance-agent / transfer-agent）。
-- 第四个名字 mobile-bank-jiuwen-java-workflow 也是实测：本方 adapter（adapter/workflow-bank）
-- 的 OTLP 资源属性 service.name 取自 `WorkflowBankApplication.PRODUCER`，不登记则其全部
-- span 入库即落 UNKNOWN（平台 Trace 列表恒空）。依据 p05-platform-layer-r6-20261108。
-- 其余三个服务（18203-18205）未实跑，**不预先登记**（I-1 宁缺不造）。
INSERT INTO obs_system (system_key, display_name, status, mapping_profile, resource_service_names, deployment_environment, created_at, updated_at)
SELECT 'mobile-bank-jiuwen-java', 'Jiuwen Java 高码银行载体', 'ACTIVE', 'openjiuwen-v1', '["balance-agent","intent-bank-router","transfer-agent","mobile-bank-jiuwen-java-workflow"]', 'local-acceptance', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM obs_system WHERE system_key = 'mobile-bank-jiuwen-java');

-- 已有库的升级：只把「仍是基线三名字」的行补成四名字（值相等才更新，CAS 语义），
-- 管理者改过的数组不被覆盖（1022 §5.1）。幂等：第二次执行时条件不再成立。
UPDATE obs_system
SET resource_service_names = '["balance-agent","intent-bank-router","transfer-agent","mobile-bank-jiuwen-java-workflow"]',
    updated_at = CURRENT_TIMESTAMP
WHERE system_key = 'mobile-bank-jiuwen-java'
  AND resource_service_names = '["balance-agent","intent-bank-router","transfer-agent"]';

INSERT INTO obs_system_producer (producer, system_key, created_at)
SELECT 'mobile-bank-jiuwen-java-e2e', 'mobile-bank-jiuwen-java', CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM obs_system_producer WHERE producer = 'mobile-bank-jiuwen-java-e2e');

-- The workflow adapter also uses this stable producer for system ownership resolution.
INSERT INTO obs_system_producer (producer, system_key, created_at)
SELECT 'mobile-bank-jiuwen-java-workflow', 'mobile-bank-jiuwen-java', CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM obs_system_producer WHERE producer = 'mobile-bank-jiuwen-java-workflow');
