# 规则维护

仓根 AGENTS.md 由 docs/agents/src/ 生成。共用单元在 ai-observability 维护，service-app-demo 同步适用部分。保留各仓专项规则。个人偏好在 `docs/agents/src/16-global-entry.md` 维护，由 global 配置生成。

在仓根运行 `python -X utf8 scripts/agents/rules_gen.py --profile bank --check`。修改源单元后用 `--deploy` 生成，再用 `--check` 验证。遇到手改先保留现场，核实差异与归属。版本和文件摘要见 rules-manifest.json。

全局规则由 ai-observability 的同一脚本以 global 配置维护，涉及多个客户端，仅在授权更新个人规则时部署。文件一致性检查不代表客户端已重新加载。
