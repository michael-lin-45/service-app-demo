<!-- managed-rules: 2026-12-23.r1; source-sha256: a762b83da3999a27dbdb48bb264bbc4d61445517ed6b7031e0e869f4e4dbe713; generator: 2.0
units: 00-core.md, 15-common-entry.md, 10-bank-i18n.md, 13-transition.md
Edit source units and regenerate. A path reference is a read instruction, not an automatic include. -->

# 协作边界

- 按用户授权执行，已批准事项不重复确认。只读任务不改文件或共享资源。发布、启停服务、数据变更须在授权内，不自动合并。
- 接续先核目录、分支、HEAD、未提交改动和停止点。保护他人改动，不停未知进程。并行时隔离写入、缓存、端口和数据库。
- 凭据不进报告或记忆，不手改自动记忆索引。

# 验证与按需阅读

- 文档检查受影响内容和链接，局部改动做定向回归，跨模块验证相关契约。打包、依赖装载或启动问题要验证真实制品。按风险和既定要求做端到端测试。
- 已加载的内容跳过。复杂变更看 `docs/agents/src/01-tier.md`，同目录下，正式报告看 `02-report.md`，故障注入与幂等恢复看 `09-efficiency.md`。
- Windows 环境、复杂命令、技术文档和技能选择分别见 `03-terminal.md`、`05-shell-escaping.md`、`04-context7.md`、`08-skill-routing.md`。

# service-app-demo 应用与国际化入口

- main 保留稳定版，功能分支从 develop 创建，PR 目标为 develop。旧仓 mobile-ai-bank-demo 和 mobile-ai-bank-ui 仅供查证与回退。
- 涉及采集、指标、Trace、协议、依赖或联合部署时，核对本仓与 ../ai-observability 的 AGENTS.md、实际路径、分支、HEAD 和未提交改动。按仓提交并说明验证结果，无法访问时注明缺口。
- 保持独立构建。联合检查在 ai-observability 执行 `python test/split/suite.py check --app ../service-app-demo`。
- 应用验证见 README.md，UI 见 docs/agents/src/11-ui-entry.md。银行独立构建只消费本仓固定合同，跨仓设计与联合测试由 ai-observability 的 86 §8.7 和 test/split 维护。
- 按语言、业务接口和部署影响验证。正式制品验收核对适用的来源、候选、输入与原生门。

计划、设计、审查、测试文档分别放 docs/plans/、docs/specs/、docs/reviews/、docs/tests/。运维脚本放 scripts/，可复跑测试放 test/，当次输出和调试草稿放 tmp/test/、tmp/debug/。仅将报告引用的证据放入 docs/tests/.../evidence/。

## 产品约束

- L0 双路径保留（单意图 L1+L2，多意图 React）。
- 指标真值：目录 ID + `metric_fact`；Redis 只做热缓存。
- Demo 权威库保留 H2（MySQL 模式）。Kafka/三年冷归档不进 Demo。
- 查询只走 `MetricQueryPort`；WAITING_* 不算、不造假。

在途任务保留已批准的设计和签收合同， 不追补无关文档。范围或依赖变化时重核受影响的证据，不降低既定准出要求。
