# service-app-demo 应用与国际化入口

- 正式开发以本仓 develop 为基线，功能分支向本仓 develop 提交 PR。main 保留稳定版本。原 mobile-ai-bank-demo 和 mobile-ai-bank-ui 仅用于历史查证与回退。
- 配套仓为 ../ai-observability。先判断任务是否影响另一仓。涉及采集、指标、Trace、协议、依赖或联合部署时，核对两仓 AGENTS.md、实际路径、分支、HEAD 和未提交改动，分别说明影响与验证结果。目录不在同级时使用显式路径。不可访问时说明缺口，不假定两仓已同步。
- 独立构建保持单仓可用。联合检查从 ai-observability 执行 python test/split/suite.py check --app ../service-app-demo。仅在授权范围内修改各仓，按仓独立提交，避免带入他人改动。

- 应用验证入口见 README.md。UI 规则源见 docs/agents/src/11-ui-entry.md。银行独立构建仅消费本仓固定合同。跨仓设计和联合测试由 ai-observability 的 86 §8.7 与 test/split 维护。

- 本工作树按语言功能、业务接口及实际部署影响选择验证；不因缺少可观测Java专项章节而否定已有证据，也不复制整套Java制品规则。
- 涉及可观测平台或Java载体时读取各自本地实际设计与验收合同；涉及正式运行制品验收，保留适用来源、候选、输入与原生门。
- 以下既有文档目录与产品方向保留；不以本次规则变更重判历史案。

## 2. 文档存放

| 类型 | 目录 | 说明 |
|---|---|---|
| 项目规划 / 实施计划 | `docs/plans/` | 分阶段任务、范围、依赖 |
| 总体方案、开发设计 | `docs/specs/` | 可施工的设计 |
| 审查 / 整理 / 卫生过程记录 | `docs/reviews/` | 代码审查、仓库整理清单、综合整改方案 |
| 测试方案、用例、报告 | `docs/tests/` | 统一用复数 `tests`（不用 `docs/test`） |
| 运维/种子/重启脚本 | `scripts/` | 可重复执行、可入库 |
| 可复跑的自动化测试 | `test/` | Playwright / e2e / fixtures / 生成器；要入库、能重跑 |
| 测试当次产物 | `tmp/test/` | **gitignore**：跑测日志、原始响应、失败截图、一次性探活用脚本 |
| 编码调试草稿 | `tmp/debug/` | **gitignore**：实现时的 curl/SQL dump，与测试战役分开 |
| 报告引用的精选证据 | `docs/tests/.../evidence/` | 只有报告需要点名的截图/矩阵才提升入库 |

`test/` 只放「下次还要跑」的脚本和夹具，不放当次输出。当次输出一律 `tmp/test/`；报告定稿后再把少量证据拷进 `docs/tests/`。一次性调试不要放进 `scripts/` 或 `test/`。

## 3. 本仓已锁定的产品方向（v3）

- L0 双路径保留（单意图 L1+L2，多意图 React）。
- 指标真值：目录 ID + `metric_fact`；Redis 只做热缓存。
- Demo 权威库保留 H2（MySQL 模式）。Kafka/三年冷归档不进 Demo。
- 查询只走 `MetricQueryPort`；WAITING_* 不算、不造假。
