# service-app-demo 应用与国际化入口

- main 保留稳定版，功能分支从 develop 创建，PR 目标为 develop。旧仓 mobile-ai-bank-demo 和 mobile-ai-bank-ui 仅供查证与回退。
- 涉及采集、指标、Trace、协议、依赖或联合部署时，核对本仓与 ../ai-observability 的 AGENTS.md、实际路径、分支、HEAD 和未提交改动。按仓提交并说明验证结果，无法访问时注明缺口。
- 保持独立构建。联合检查在 ai-observability 执行 `python test/split/suite.py check --app ../service-app-demo`。
- 应用验证见 README.md，UI 见 docs/agents/src/11-ui-entry.md。银行独立构建只消费本仓固定合同，跨仓设计与联合测试由 ai-observability 的 86 §8.7 和 test/split 维护。
- 有上游快照的载体保持 `upstream/` 只读，行为差异放 `adapter/`。升级时先核授权、版权、凭据与内网地址，整体替换快照并复跑对应载体。新载体目录与 system_key 对齐。
- 按语言、业务接口和部署影响验证。正式制品验收核对适用的来源、候选、输入与原生门。

计划、设计、审查、测试文档分别放 docs/plans/、docs/specs/、docs/reviews/、docs/tests/。运维脚本放 scripts/，可复跑测试放 test/，当次输出和调试草稿放 tmp/test/、tmp/debug/。仅将报告引用的证据放入 docs/tests/.../evidence/。

## 产品约束

- L0 双路径保留（单意图 L1+L2，多意图 React）。
- 指标真值：目录 ID + `metric_fact`；Redis 只做热缓存。
- Demo 权威库保留 H2（MySQL 模式）。Kafka/三年冷归档不进 Demo。
- 查询只走 `MetricQueryPort`；WAITING_* 不算、不造假。
