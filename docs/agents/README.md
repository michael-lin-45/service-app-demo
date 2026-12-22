# 本工作树规则维护

本次发布2026-11-05.r2，当前版本以rules-manifest.json为准，适用配置bank。入口为仓根AGENTS.md；本地源在docs/agents/src/，专项按入口触发读取，不依赖个人目录。

检查（在本工作树根目录执行）：

    python -X utf8 scripts/agents/rules_gen.py --profile bank --check

修改适用源单元后用同一命令将--check换成--deploy。手改生成物会停止部署；检查只读，不自动回滚。不覆盖其他工作树改动，不为同步规则要求先提交。

银行与可观测合流后，共同规则源由本工作树的 `docs/agents/src/` 维护。各消费工作树同步各自适用的单元，并保留本树职责及在途改动。各工具的实际加载与行为按独立实测登记。

人工CODEBUDDY.md与AGENTS.md作为原生记忆入口；自动MEMORY.md和数据库不手改。

根AGENTS.md是通用正文，原生core仅兼容指针，不重复五单元正文。source-sha256逐目标计算；COMMON不再表示常驻组合。部署前原件、授权出处与回退记录保存在仓内 [2026-11-05.r2 审计目录](audit/20261105-r2/)。回执中的原工作树路径保留作历史记录。
