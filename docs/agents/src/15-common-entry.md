# 工作方式与按需阅读

- 文案、链接、纯文档只做受影响文件自检；局部行为修改先定向回归，不默认新增独立设计、TDD、全量构建或E2E。
- 设计/用例覆盖不足才补；真实用户链路、跨服务或既定门需要时做E2E；装载、打包、依赖或启动方式问题验证相关真实产物。
- fresh及原生门由实际风险或既定准出触发。正式报告名称不触发构建；已有验收范围和必要门不能借分档缩减。
- 复杂改动、选择验证范围或需要完整分档矩阵时，先读取docs/agents/src/01-tier.md；报告或验收结论读取docs/agents/src/02-report.md。
- Windows显式使用pwsh7；需要Coreutils语义时先加载运行中pwsh的$PROFILE，核命令来源与包装函数。首次新环境或环境变化按docs/agents/src/03-terminal.md核验；不在每条命令重复完整环境验收。
- 技术文档查询与复杂Shell按docs/agents/src/04-context7.md和docs/agents/src/05-shell-escaping.md适用条件读取。
- 本会话已有对应单元正文时不重复读取；按需文件的路径是主动读取条件，不是自动include，也不据文件存在宣称已加载。
- 选择Skill时按docs/agents/src/08-skill-routing.md；同一任务选一个主工作流，Superpowers仅在用户显式要求时启用，不能由普通修改/审查自动触发整套流程。
