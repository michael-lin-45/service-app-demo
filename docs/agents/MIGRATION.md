# 现行条款去向账（r2）

本账与MIGRATION.json同源。项目42条的V4处置分类为：保留29、迁移8、取代3、部分迁移2，合计42；这是处置分类，不是文件数。全局另有44条来源映射，分母独立。旧提案的四块迁入/指针估算未作为r2完成统计。

236行材料准确身份为r1部署前工作副本，未声称来自Git；191行Codex全局和27行Trae文件同样按部署前工作副本归档。

## 项目42条

| ID | 原条款 | 处置（V4口径） | 当前正文 | 核对方式 |
|---|---|---|---|---|
| D-01 | 开工前必读 §6 七要素的强制提示 | 取代 | `docs/agents/src/01-tier.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-02 | 任何任务先设计文档、再测试方案与用例、最后报告 | 取代 | `docs/agents/src/01-tier.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-03 | 小问题直接修，大功能或方案选型只记录先对齐 | 取代 | `docs/agents/src/00-core.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-04 | 开发自测完整、测试严格、发现问题要求返工 | 保留 | `docs/agents/src/01-tier.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-05 | 新问题与设计冲突回写设计文档，遗留问题进跟踪记录 | 保留 | `docs/agents/src/01-tier.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-06 | 改可观测口径前先读 00 索引 | 迁移 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-07 | 文档存放九类目录 | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-08 | test 只放可复跑脚本，当次产物进 tmp/test | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-09 | 代码与载体目录五条（demo、upstream、adapter、adapters、demos） | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-10 | 本仓已锁定产品方向 v3 四条 | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-11 | 口径索引入口、同批同步、过期文本加标记、数字实测 | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-12 | 冲突裁决顺序 | 迁移 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-13 | 表格单元不得出现裸竖线与三种改法 | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-14 | 每批跑列数体检，真缺陷与观感区分，历史件不逐行改 | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-15 | 四段点分形态样例不与网络关键词同句 | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-16 | 新增设计文档登记编号与预留位 | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-17 | 构建两场景、红线理由、栈启动增量、证伪参数 | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-18 | 阶段化运行五条与质量门不变 | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-19 | 模块集合不等于验收集合八条（八模块、六支、四件事、缺口、M2、SHA） | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-20 | 冻结八条（fat jar、一版一 ID、硬链接、清单命名、落点） | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-21 | 可信运行证据六条（启动前后核验、create-only、权限） | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-22 | 磁盘治理五条（分段核算、H2 备份、引用数字口径） | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-23 | 签收节定位：不放松已有门、不一刀切 | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-24 | 双载体同步：改本节须同批检查 signoff 硬停 mdc | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-25 | 已有批准继续有效，不重复请示 | 迁移 | `docs/agents/src/00-core.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-26 | 进度记录四项（允许文件、可复用证据、重跑理由、阻塞） | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-27 | 普通文档与小改动不新增流程 | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-28 | 推进顺序、纯文档不全量、扩测必须写理由 | 保留 | `docs/agents/src/01-tier.md`、`docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-29 | 首跑绿合法、fixture 三件事与禁令、只认生产入口 | 保留 | `docs/agents/src/09-efficiency.md`、`docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-30 | 幂等与恢复语义四条 | 保留 | `docs/agents/src/09-efficiency.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-31 | 分层六层不互证 | 迁移 | `docs/agents/src/02-report.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-32 | 三栏、状态原样、指标不混算 | 迁移 | `docs/agents/src/02-report.md`、`docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-33 | 收尾逐条对照矩阵给四种状态 | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-34 | 复用已闭子门与已合格制品三条 | 部分迁移 | `docs/agents/src/01-tier.md`、`docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-35 | 新增辅助门与缺口排序三条 | 保留 | `docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-36 | 耗时分段记录，墙钟与计费分开 | 保留 | `docs/agents/src/02-report.md`、`docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-37 | 命令卫生：连续失败两次先查入口、UTF-8 | 迁移 | `docs/agents/src/09-efficiency.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-38 | 大文档定点检索、交接五项 | 保留 | `docs/agents/src/09-efficiency.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-39 | 归因分层、快照需重核 | 保留 | `docs/agents/src/09-efficiency.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-40 | 并行边界三条 | 迁移 | `docs/agents/src/00-core.md`、`docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-41 | 新会话不等于新仓库、不灌旧对话、两套提示词 | 部分迁移 | `docs/agents/src/00-core.md`、`docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |
| D-42 | 长期规则与任务交接分离、权限以交接文件为准 | 迁移 | `docs/agents/src/00-core.md`、`docs/agents/src/06-obs-project.md` | 部署前工作副本已归档，语义去向核对；不宣称改写后逐字一致 |

## 全局44条

SOURCE_LOCATED表示本轮已核对目标源文件、SHA及锚文本；不等于实机行为通过。每条的源位置、SHA、锚文本和behavior_status见JSON。

| ID | 来源块 | 正文去向 | 处置说明 | status | 行为验证 |
|---|---|---|---|---|---|
| T-01 | pwsh7-coreutils | `src/03-terminal.md` | 保留U1 | SOURCE_LOCATED | NOT_RUN |
| T-02 | pwsh7-coreutils | `src/03-terminal.md` | 保留U2 | SOURCE_LOCATED | NOT_RUN |
| T-03 | pwsh7-coreutils | `src/03-terminal.md` | 保留U3 | SOURCE_LOCATED | NOT_RUN |
| T-04 | pwsh7-coreutils | `src/03-terminal.md` | 保留U4 | SOURCE_LOCATED | NOT_RUN |
| T-05 | pwsh7-coreutils | `src/03-terminal.md` | 保留U5 | SOURCE_LOCATED | NOT_RUN |
| T-06 | pwsh7-coreutils | `src/03-terminal.md` | 保留U6 | SOURCE_LOCATED | NOT_RUN |
| T-07 | pwsh7-coreutils | `src/03-terminal.md` | 保留U7 | SOURCE_LOCATED | NOT_RUN |
| T-08 | pwsh7-coreutils | `src/03-terminal.md` | 保留U8 | SOURCE_LOCATED | NOT_RUN |
| C-01 | context7 | `src/04-context7.md` | 按第1项改写迁移，工具实现由当前能力决定 | SOURCE_LOCATED | NOT_RUN |
| C-02 | context7 | `src/04-context7.md` | 按第2项改写迁移，工具实现由当前能力决定 | SOURCE_LOCATED | NOT_RUN |
| C-03 | context7 | `src/04-context7.md` | 按第3项改写迁移，工具实现由当前能力决定 | SOURCE_LOCATED | NOT_RUN |
| C-04 | context7 | `src/04-context7.md` | 按第4项改写迁移，工具实现由当前能力决定 | SOURCE_LOCATED | NOT_RUN |
| C-05 | context7 | `src/04-context7.md` | 按第5项改写迁移，工具实现由当前能力决定 | SOURCE_LOCATED | NOT_RUN |
| C-06 | context7 | `src/04-context7.md` | 按第6项改写迁移，工具实现由当前能力决定 | SOURCE_LOCATED | NOT_RUN |
| C-07 | context7 | `src/04-context7.md` | 按第7项改写迁移，工具实现由当前能力决定 | SOURCE_LOCATED | NOT_RUN |
| S-01 | shell-escaping | `src/05-shell-escaping.md` | 第1项；完整例子保留在references/shell-escaping.md | SOURCE_LOCATED | NOT_RUN |
| S-02 | shell-escaping | `src/05-shell-escaping.md` | 第2项；完整例子保留在references/shell-escaping.md | SOURCE_LOCATED | NOT_RUN |
| S-03 | shell-escaping | `src/05-shell-escaping.md` | 第3项；完整例子保留在references/shell-escaping.md | SOURCE_LOCATED | NOT_RUN |
| S-04 | shell-escaping | `src/05-shell-escaping.md` | 第4项；完整例子保留在references/shell-escaping.md | SOURCE_LOCATED | NOT_RUN |
| S-05 | shell-escaping | `src/05-shell-escaping.md` | 第5项；完整例子保留在references/shell-escaping.md | SOURCE_LOCATED | NOT_RUN |
| S-06 | shell-escaping | `src/05-shell-escaping.md` | 第6项；完整例子保留在references/shell-escaping.md | SOURCE_LOCATED | NOT_RUN |
| S-07 | shell-escaping | `src/05-shell-escaping.md` | 第7项；完整例子保留在references/shell-escaping.md | SOURCE_LOCATED | NOT_RUN |
| S-08 | shell-escaping | `src/05-shell-escaping.md` | 第8项；完整例子保留在references/shell-escaping.md | SOURCE_LOCATED | NOT_RUN |
| S-09 | shell-escaping | `src/05-shell-escaping.md` | 第9项；完整例子保留在references/shell-escaping.md | SOURCE_LOCATED | NOT_RUN |
| S-10 | shell-escaping | `src/05-shell-escaping.md` | 第10项；完整例子保留在references/shell-escaping.md | SOURCE_LOCATED | NOT_RUN |
| S-11 | shell-escaping | `src/05-shell-escaping.md` | 第11项；完整例子保留在references/shell-escaping.md | SOURCE_LOCATED | NOT_RUN |
| S-12 | shell-escaping | `src/05-shell-escaping.md` | 第12项；完整例子保留在references/shell-escaping.md | SOURCE_LOCATED | NOT_RUN |
| E-01 | execution-evidence-efficiency | `src/01-tier.md` | 归入已有主题的唯一正文，不再复写09的报告/分档/并行条款 | SOURCE_LOCATED | NOT_RUN |
| E-02 | execution-evidence-efficiency | `src/01-tier.md` | 归入已有主题的唯一正文，不再复写09的报告/分档/并行条款 | SOURCE_LOCATED | NOT_RUN |
| E-03 | execution-evidence-efficiency | `src/09-efficiency.md` | 归入已有主题的唯一正文，不再复写09的报告/分档/并行条款 | SOURCE_LOCATED | NOT_RUN |
| E-04 | execution-evidence-efficiency | `src/09-efficiency.md` | 归入已有主题的唯一正文，不再复写09的报告/分档/并行条款 | SOURCE_LOCATED | NOT_RUN |
| E-05 | execution-evidence-efficiency | `src/02-report.md` | 归入已有主题的唯一正文，不再复写09的报告/分档/并行条款 | SOURCE_LOCATED | NOT_RUN |
| E-06 | execution-evidence-efficiency | `src/02-report.md` | 报告真实性与日常格式在02，专项三栏仅在06适用 | SOURCE_LOCATED | NOT_RUN |
| E-07 | execution-evidence-efficiency | `src/01-tier.md` | 归入已有主题的唯一正文，不再复写09的报告/分档/并行条款 | SOURCE_LOCATED | NOT_RUN |
| E-08 | execution-evidence-efficiency | `src/09-efficiency.md` | 归入已有主题的唯一正文，不再复写09的报告/分档/并行条款 | SOURCE_LOCATED | NOT_RUN |
| E-09 | execution-evidence-efficiency | `src/09-efficiency.md` | 归入已有主题的唯一正文，不再复写09的报告/分档/并行条款 | SOURCE_LOCATED | NOT_RUN |
| E-10 | execution-evidence-efficiency | `src/00-core.md` | 归入已有主题的唯一正文，不再复写09的报告/分档/并行条款 | SOURCE_LOCATED | NOT_RUN |
| E-11 | execution-evidence-efficiency | `src/09-efficiency.md` | 归入已有主题的唯一正文，不再复写09的报告/分档/并行条款 | SOURCE_LOCATED | NOT_RUN |
| K-01 | skill-routing | `src/08-skill-routing.md` | 保留第1条；04只作读取索引 | SOURCE_LOCATED | NOT_RUN |
| K-02 | skill-routing | `src/08-skill-routing.md` | 保留第2条；04只作读取索引 | SOURCE_LOCATED | NOT_RUN |
| K-03 | skill-routing | `src/08-skill-routing.md` | 保留第3条；04只作读取索引 | SOURCE_LOCATED | NOT_RUN |
| K-04 | skill-routing | `src/08-skill-routing.md` | 保留第4条；04只作读取索引 | SOURCE_LOCATED | NOT_RUN |
| K-05 | skill-routing | `src/08-skill-routing.md` | 保留第5条；04只作读取索引 | SOURCE_LOCATED | NOT_RUN |
| K-06 | skill-routing | `src/08-skill-routing.md` | 保留第6条；04只作读取索引 | SOURCE_LOCATED | NOT_RUN |

十节完整章节的规范化文本对比见audit/20261105-r2/PRESERVATION.json。后续迁移须同步维护本账，不继续向历史索引追加现行去向。
