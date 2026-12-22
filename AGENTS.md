<!-- managed-rules: 2026-12-23.r2; source-sha256: 6bcdb419242a06e59e3fe8986456c6b0970dc1d66105d3f9ec4231e266c69652; generator: 2.0
units: 00-core.md, 13-transition.md, 15-common-entry.md, 10-bank-i18n.md
Edit source units and regenerate. A path reference is a read instruction, not an automatic include. -->

# 协作边界

- 按授权执行，已批准事项不重复确认。缺必要信息、重大选型未定或超出授权时先确认。只读任务不改文件或共享资源。删除源文件须明确授权，发布、启停服务、变更数据按授权范围执行，不自动合并。
- 接续核对目录、分支、HEAD、未提交改动和停止点。并行任务明确文件和资源归属，隔离工作树、输出、缓存、端口和数据库。共享配置或全仓操作先核并发写入，发现来源不明的改动先保留并核对，不停未知进程。
- 凭据不进报告或记忆，不手改自动记忆索引。

已批准的设计和验收范围继续有效。范围或依赖变化时重核受影响的证据。

# 验证与按需阅读

- 文档自检，局部修改做定向回归，跨模块验证相关契约。打包、装载或启动问题要验证真实制品。
- 复杂变更见 `docs/agents/src/01-tier.md`。同目录中，正式报告看 `02-report.md`，故障注入、幂等与交接看 `09-efficiency.md`。
- Windows、技术文档、复杂命令和技能选择按需看 `03-terminal.md`、`04-context7.md`、`05-shell-escaping.md`、`08-skill-routing.md`。已加载的内容跳过。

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
