> 历史r1部署记录。当前r2核对与回执见REVIEW-R2.md及audit/20261105-r2/DEPLOYMENT.json；以下内容保留，不作为当前文件状态。

# Agent规则落地结果（2026-11-05.r1）

已按用户“直接修改所有文件”的授权实施，未commit、未push。主要改动是按任务风险触发验证、工具独立生成、保留正式签收证据纪律。

## 部署范围

- D:/GitHub/worktrees/mobile-ai-bank-demo-observation-1102：obs，托管文件47份，源内容身份e0f4f19e7de8b9c8439aea1f3ae19dd00750441e4050580be3ea57f1b73fec65。
- D:/GitHub/worktrees/mobile-ai-bank-demo-integration-1101：obs，托管文件30份，源内容身份68aede9a6d9880eff253bb6654fad5b942ca413e343e8fb665dbe2769a03afe4。
- D:/GitHub/worktrees/bank-i18n：bank，托管文件24份，源内容身份c4caa16771b579dbd0f01ec52be817babd5240eb8b2cbbcbf537d1b7036345c8。
- D:/GitHub/worktrees/mobile-ai-bank-ui-observation-1102：ui，托管文件24份，源内容身份974221b902f4893046677cd7106c08fccf4904e8aa58ff7a0aaddea7c1e5d5f6。
- D:/GitHub/worktrees/ui-i18n：ui，托管文件24份，源内容身份974221b902f4893046677cd7106c08fccf4904e8aa58ff7a0aaddea7c1e5d5f6。
- D:/GitHub/mobile-ai-bank-demo：workspace，托管文件24份，源内容身份8ca1d139ec5f8c5f779d031e56643661019738853334aee18b742c5628715ddb。
- C:/Users/Administrator：global，托管文件19份，源内容身份4acebea9b5aa36cbc3ed7e21a4dfb99d70138d0f2a5115e52c89535118dbe3cd。

合计192份托管文件（包含源镜像、生成器、配置、预览和manifest，不是192条常驻规则）。观察树有16个源单元、14份预览；其他树只接收适用单元。D:/GitHub/AGENTS.md原终端块无旧设计门，保留不重复加专项。

## 规则修改

- 分档表只在01-tier.md维护；设计、再次确认、新测试、E2E、fresh与原生门分别按缺信息、影响与既定准出触发。局部修复不套完整签收流程，既定签收范围不能缩。
- 设计/用例定义可经影响分析复用；历史执行结果另核对象、依赖、配置、输入和范围。
- 报告真实性适用于所有任务；三栏只用于可观测专项验收报告。PASS、FAIL、NOT_RUN、SKIP、BLOCKED、WAITING_SOURCE保留。
- 原项目目录、产品方向、POM集合与本轮服务集合区别、冻结副本、私有依赖、运行来源、磁盘治理及幂等/fixture判据均保留在适用源中。观察/集成两棵00索引的§1/§2/§3/§6已追加迁移记录。
- 全局终端U1~U8、Context7和Skill路由原正文已逐段核对保留；Shell完整示例迁入仓内参考和个人参考副本；效率条款按场景收窄。Superpowers继续仅显式按需使用。
- WorkBuddy用CLI兼容的平铺.codebuddy/rules/*.md，条件规则使用paths；不套IDE的RULE.mdc目录。Cursor原工作流文件直接改写，未留下旧无条件设计门；专项mdc按路径附加。Trae旧用户规则已修，项目规则另落原生目录；Qoder按原生项目规则及AGENTS入口分离。
- 自动记忆索引和数据库未手改。WorkBuddy人工CODEBUDDY.md与Qoder人工AGENTS入口已同步；Codex更新便笺位于C:/Users/Administrator/.codex/memories/extensions/ad_hoc/notes/2026-11-04T16-21-43-999Z-agent-rules-r1.md。自动MEMORY.md的历史事实保留，规则明确取代其中旧无条件流程；不声称后台已完成记忆重建。

## 四类任务静态走查

| 任务 | 档位 | 合理流程 | 不自动触发 |
|---|---|---|---|
| 文案修正 | 2 | 受影响文件内容、链接、格式 | 设计/新增用例/构建/冻结 |
| 局部修复 | 3 | 四项简记、目标与直接回归；覆盖不足才补 | 再次审批、强制TDD、整栈E2E |
| 打包问题 | 3/4 | 验证相关真实打包产物与实际依赖/装载 | 重建所有服务、无依据冻结 |
| 正式运行制品签收 | 5 | 七要素可注明不适用；既定完整范围、冻结来源与原生门 | 复用旧执行结果签新版本 |

以上是条款适用走查，不冒称各工具行为实测。

## 已完成验证

- 8项生成器测试PASS：确定性与职责隔离、未审查/并发改动阻止写入、手改不回滚、缺失和源变更检测、清单外文件保留、路径越界保护、个人源引用落点。
- 7组独立本地生成器检查全部PASS，192份托管文件与当前源重新渲染逐字节相符。47份原生frontmatter结构检查PASS，引用检查与旧强制句扫描PASS。
- 6个仓库受影响路径git diff --check均退出0。4轮表格体检（观察树默认、agents Markdown、agents mdc、集成树00索引）均真缺陷0、退出0。
- 只读漂移检查不覆盖文件；显式部署先核预期基线并逐文件复核。未执行构建、启停服务或业务正式验收，未改业务状态、未提交或推送。

## 加载与实际效果

Codex个人全局规则已在当前会话收到完整r1注入，内容身份4acebea9b5aa36cbc3ed7e21a4dfb99d70138d0f2a5115e52c89535118dbe3cd。其他工具的当前安装版本、其他会话是否已加载均NOT_RUN；五个工具的实际行为验证均NOT_RUN。账号云User Rules与自动记忆数据库未直接写入；打开新会话或用工具原生重载后再核加载，不能仅凭目录存在宣称生效。

观察树AGENTS.md从236行/25,496bytes降到49行/5,524bytes（字节减少78.3%），完整专项细则按需读。全局191→116行，但14,441→14,662bytes，增加221bytes；行数不等于token数。本轮未重测TPOT，不承诺固定速度提升。

## 后续维护

在观察树根运行：

    python -X utf8 scripts/agents/rules_gen.py --profile obs --drafts --check

修改源后将--check改成--deploy。其他树使用其README中的profile，不带--drafts。手改生成物会停止更新；先合并合理改动到源，不自动回滚。首次部署需提供--snapshot得到的预期基线；无force入口。

完整文件哈希清单：C:\Users\Administrator\Documents\Codex\2026-11-04\new-chat/outputs/agent-rules-change-manifest.json。初始快照与每轮部署回执：C:\Users\Administrator\Documents\Codex\2026-11-04\new-chat/work/rules-deployment-20261105。版本ID以源哈希为准；所列各仓HEAD仅为现有基线，不声称本规则已有提交。

生成路径已在各仓.gitattributes限定LF，避免Git自动CRLF转换使逐字节漂移检查出现伪差异；原属性内容保留，仅追加本次规则路径。
