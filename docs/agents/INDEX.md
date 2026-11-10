# 规则发布索引

本轮版本2026-11-05.r2，统计来自当前manifest。本次收口提交规则基线，实际commit以Git日志及接收回执为准；旧授权与备份质疑的核对见REVIEW-R2.md。

## 单元与读取条件

单元注册的唯一机器源是rules.json；本表为本次发布快照。条款何时适用与文件何时注入是两回事；物理注入组合见下表及manifest.target_dependencies。

| 单元 | 职责范围 | 适用/主动读取条件（非注入状态） | 唯一正文主题 |
|---|---|---|---|
| `src/00-core.md` | common | 常驻 | 授权与并行边界 |
| `src/01-tier.md` | common | 按需 | 分档与复用 |
| `src/02-report.md` | common | 按需 | 报告真实性 |
| `src/03-terminal.md` | common | 环境触发 | 入口与环境，复杂命令转05 |
| `src/04-context7.md` | common | 文档任务/能力触发 | 文档能力与各工具映射 |
| `src/05-shell-escaping.md` | common | 复杂命令触发 | 12条引号与转义规则 |
| `src/06-obs-project.md` | obs | 专项触发 | 项目目录、载体与正式准出 |
| `src/07-signoff-hardstop.md` | obs | 专项路径触发 | 正式签收硬停摘要 |
| `src/08-skill-routing.md` | common | 常驻 | 显式Skill选择与路由 |
| `src/09-efficiency.md` | common | 按需 | 执行、fixture与恢复语义 |
| `src/10-bank-i18n.md` | bank | 项目入口 | i18n职责与既有产品方向 |
| `src/11-ui-entry.md` | ui | 项目入口 | UI授权与验证触发 |
| `src/12-workspace-entry.md` | workspace | 项目入口 | 旧主仓通用边界 |
| `src/13-transition.md` | common | 常驻 | 版本与在途过渡 |
| `src/14-obs-entry.md` | obs | 项目入口 | 专项读取入口 |
| `src/15-common-entry.md` | common | 常驻 | 最小触发摘要与读取路径 |

## 部署统计与实测边界

| 目录 | profile | manifest记录数 | 加自身后检查数 | 文件一致性 | 实际加载 | 行为验证 |
|---|---|---|---|---|---|---|
| D:/GitHub/worktrees/mobile-ai-bank-demo-observation-1102 | obs | 48 | 49 | PASS | NOT_RUN | NOT_RUN |
| D:/GitHub/worktrees/mobile-ai-bank-demo-integration-1101 | obs | 31 | 32 | PASS | NOT_RUN | NOT_RUN |
| D:/GitHub/worktrees/bank-i18n | bank | 25 | 26 | PASS | NOT_RUN | NOT_RUN |
| D:/GitHub/worktrees/mobile-ai-bank-ui-observation-1102 | ui | 25 | 26 | PASS | NOT_RUN | NOT_RUN |
| D:/GitHub/worktrees/ui-i18n | ui | 25 | 26 | PASS | NOT_RUN | NOT_RUN |
| D:/GitHub/mobile-ai-bank-demo | workspace | 25 | 26 | PASS | NOT_RUN | NOT_RUN |
| C:/Users/Administrator | global | 29 | 30 | PASS | Codex本会话PASS；Trae用户会话已加载；其余NOT_RUN | NOT_RUN |

根AGENTS.md为项目通用正文；各工具原生核心文件只保留兼容指针，不复制五个源单元。04/05在Cursor按需加载，其他实现按根入口读本地源。Codex全局当前入口头source-sha256为8d56f9345aaaeeb6af088c554cb8e355be79886b9206d5c07980d7d4c377857b，与总manifest身份不是同一个概念。

## 实际入口内联组合（观察树与个人全局）

物理常驻成本按实际组合列出。项目正文与同工具全局层不再内联相同整份单元；global缺省只在无项目入口时引导读取个人00/15/13。Codex全局仍内联02/03/04/09/08；05只按需读取。

| profile | 入口 | 实际内联单元 | 物理加载配置 |
|---|---|---|---|
| obs | `.codebuddy/rules/core.md` | 纯指针，无内联单元 | 常驻入口 |
| obs | `.codebuddy/rules/project-obs.md` | `07-signoff-hardstop.md` | 按需请求 |
| obs | `.cursor/rules/core.mdc` | 纯指针，无内联单元 | 常驻入口 |
| obs | `.cursor/rules/dev-lifecycle.mdc` | 纯指针，无内联单元 | 按需请求 |
| obs | `.cursor/rules/pwsh-coreutils.mdc` | 纯指针，无内联单元 | 按需请求 |
| obs | `.cursor/rules/shell-escaping.mdc` | `05-shell-escaping.md` | 按需请求 |
| obs | `.cursor/rules/signoff-evidence-gates.mdc` | `07-signoff-hardstop.md` | 按路径附加 |
| obs | `.cursor/rules/tools.mdc` | `04-context7.md` | 按需请求 |
| obs | `.qoder/rules/core.md` | 纯指针，无内联单元 | 常驻入口 |
| obs | `.qoder/rules/project-obs.md` | `07-signoff-hardstop.md` | 按路径附加 |
| obs | `.trae/rules/obs-signoff.md` | `07-signoff-hardstop.md` | 按路径附加 |
| obs | `.trae/rules/project_rules.md` | 纯指针，无内联单元 | 常驻入口 |
| obs | `AGENTS.md` | `00-core.md`、`15-common-entry.md`、`14-obs-entry.md`、`13-transition.md` | 常驻入口 |
| global | `.codebuddy/rules/core.md` | `08-skill-routing.md`、`03-terminal.md` | 常驻入口 |
| global | `.codex/AGENTS.md` | `03-terminal.md`、`04-context7.md`、`02-report.md`、`09-efficiency.md`、`08-skill-routing.md` | 常驻入口 |
| global | `.cursor/rules/dev-lifecycle.mdc` | `08-skill-routing.md` | 常驻入口 |
| global | `.cursor/rules/pwsh-coreutils.mdc` | `03-terminal.md` | 常驻入口 |
| global | `.qoder/AGENTS.md` | `08-skill-routing.md`、`03-terminal.md` | 常驻入口 |
| global | `.trae-cn/user_rules.md` | `03-terminal.md`、`02-report.md`、`08-skill-routing.md`、`09-efficiency.md` | 常驻入口 |

## 维护与审计入口

- [现行迁移账](MIGRATION.md)：项目42条及全局44条，后续变动在此维护；[机器数据](MIGRATION.json)。
- [审核裁决与修订](REVIEW-R2.md)：采纳项、纠正项、实际验证与未覆盖范围。
- [授权原文](audit/20261105-r2/AUTHORIZATION.md)、[执行回执](audit/20261105-r2/DEPLOYMENT.json)、[原件与V4快照清单](audit/20261105-r2/BASELINES.json)。
- [原章节保持对比](audit/20261105-r2/PRESERVATION.json)、[旧Trae原件](audit/20261105-r2/recovered/trae-user_rules.before-r1.txt)。
- [维护与回退方法](README.md)。历史V4索引与提案保留为历史，不作为当前实施授权或现行计数。

## 官方出处

- [OpenAI指令发现](https://developers.openai.com/codex/guides/agents-md/)、[Cursor规则](https://prod.cursor.com/help/customization/rules)。
- [WorkBuddy项目配置兼容](https://www.codebuddy.cn/docs/workbuddy/From-Beginner-to-Expert-Guide/Function-Description/Project)与[CodeBuddy CLI的paths、alwaysApply字段](https://www.codebuddy.ai/docs/zh/cli/memory)分别核对，不以IDE的RULE.mdc结构代替CLI。
- [Trae规则入口](https://docs.trae.ai/ide/rules)、[Qoder规则](https://docs.qoder.com/user-guide/rules)。它们的安装版本行为未在本轮实测。

## 本轮收口状态

项目处置分类为29/8/3/2=42，详见MIGRATION.md的处置列；global44.status已逐条填SOURCE_LOCATED并附源SHA与锚文本，不当作行为通过。Trae的r2用户规则、项目bridge及根入口加载由用户提供的会话上下文佐证，行为仍NOT_RUN。授权原始消息与重读参数见audit/20261105-r2/AUTHORIZATION-APP-EVIDENCE.json。
