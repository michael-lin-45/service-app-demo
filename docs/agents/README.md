# 多工具规则维护

当前发布以rules-manifest.json为准；本轮为2026-11-05.r2。授权按实施会话与复核会话分别记录，见audit/20261105-r2/AUTHORIZATION.md，执行时间、目标与前后SHA见同目录DEPLOYMENT.json；审核裁决见REVIEW-R2.md。r1回执保留为历史，不再代表当前文件状态。

## 唯一来源与加载

- 人工维护src；rules.json是单元注册与职责配置，MIGRATION.json及MIGRATION.md是现行条款去向账。新增未注册单元会在包含预览的检查中判红。
- 根AGENTS.md是项目通用正文。个人全局不再内联00/15/13；项目不再内联08全文，保留显式Superpowers摘要与08读取条件。Cursor、Trae、Qoder、WorkBuddy的核心文件只是短兼容入口：已加载根正文则不重读，未加载才主动读。它们不再渲染同一组五单元。
- 03负责入口与环境；复杂命令按其触发条件先读05，05为12条规则，完整例子在references。04描述文档能力与工具映射，08单独负责显式Skill路由，不混成一个职责。
- Cursor的04/05是Agent Requested原生文件，不常驻。其他工具按根入口主动读取本地适用源，不假装路径是自动include。个人非Codex入口引用中立.agents/rules-src，Codex保留.codex/rules-src。
- 06仅按可观测、Java制品或专项验收任务读取，07按专项路径附加。bank/UI/workspace只镜像适用单元，不继承Java整套冻结细节。

## 检查与生成

在本观察树执行：

    python -X utf8 scripts/agents/rules_gen.py --profile obs --drafts --check

修改源后将--check换成--deploy。--check只读；部署先核上次manifest与实际文件，手改或并发变化时停止，不自动回滚、不提供force。首次接收需先用--snapshot取得可审查的目标哈希，再以--expected-before指定。

集成树使用obs、bank-i18n使用bank、两棵UI使用ui、旧主仓通用入口使用workspace；各自运行本地生成器且不带--drafts。个人全局检查：

    python -X utf8 scripts/agents/rules_gen.py --profile global --check

默认global目标为当前用户目录；--root可显式指定。共享源变更经所有者接收，不用其他树的SHA覆盖本树变更。

每个生成入口的source-sha256只反映它实际内联的单元、内容与元数据；manifest.source_sha256是整份配置/生成器/适用源的总身份，两者用途不同。改06不会改所有入口头；测试已断言只有06源镜像和manifest变化。生成器升级或真正影响入口的源变化仍需更新相关目标。

## 计数

以下Git计数固定指向`e97d7a8`的变更差分，不随分支后续文档提交变化：此次提交差分共 211 个文件＝195 个规则目录内文件＋16 个附属文件，差分不含并行业务代码与 P05/P06 文档。Git提交树本身含整仓文件是正常结构，不是自包含的195文件恢复包；长期记录使用固定SHA，不使用动态父提交表达式。

manifest的files不包含manifest自身；counts.records等于files长度，counts.checked等于records加1。源镜像、预览、原生目标、参考和生成器不是同一种数量。INDEX中的统计是本轮发布快照；当前值始终从manifest计算，人工文档和audit不混入生成物计数。

## 备份与回退

固定规则取证提交：`e97d7a8fc6cf83c8699e762ec64cf6a807304421`（简称`e97d7a8`）。

> 此分支仅作 r2 规则版本与取证来源，不作现行业务仓的整仓恢复点。禁止为恢复规则而整体切换或重置业务工作树到该提交。现有恢复脚本用于撤销 r2、回到回执记录的 r1，覆盖七个目标目录；执行前须确认授权范围并通过预检。恢复 r2 或部分目标须另按明确白名单处理。隔离工作树取证不受此限制。

当前脚本不恢复人工维护文档、`.gitattributes`与00索引注记；这些附属修改须另按明确白名单处理。部署回执的相同警示及范围说明见audit/20261105-r2/DEPLOYMENT-README.md。

用户提供的D:/GitHub/备份/agents.md是V4草案备份，共22份；本轮按该身份归档。27行Trae文件与236行项目文件均按“r1 部署前工作副本”归档恢复，不以191行全局工作副本替代Trae工作副本。SHA 一致只证明文件身份，不证明它曾进入 Git。审计blobs与recovered文本在.gitattributes设为-text，避免提交/检出改变原始CRLF字节。

先只读检查回退条件：

    python -X utf8 scripts/agents/restore_rules.py --receipt docs/agents/audit/20261105-r2/DEPLOYMENT.json --check

用户明确选择回退时才将--check换成--restore；本轮未执行实际回退。工具只恢复回执列出的受管文件到r1基线，保留审计资料；若文件已手改、原件哈希不对或路径越界则停止。人工维护说明及额外属性变更另见BASELINES.json、ATTRIBUTE-CHANGES.json，不冒称已在Git里有旧提交。

## 验证边界

文件一致性、静态去重、迁移账与源码保持检查不等于各产品实际加载。Codex r2全局已在本会话注入；Trae r2加载已有用户会话注入反馈，行为仍NOT_RUN；其他工具新会话加载与行为仍NOT_RUN。自动记忆索引/数据库、账号云规则未手改；本轮不构建业务、不启停服务、不改业务账本；部署阶段未提交，本次收口按用户要求在独立规则分支提交观察树取源的规则基线，不推送，不删除或移动index.lock。
