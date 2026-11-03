# 集成后剩余任务70/30重分配（1103）

状态：本轮接收后的任务合同；本轮未建新70包工作树，待用户启动新任务后按外包提示词准备。按用户要求重分完整模块；70/30是剩余工程容量的计划估算，不是正式案比例、缺陷数、完成率或已测工时。每个完整模块收官后复核余量；若新失败显著改变投入，先更新估算，不为凑比例拆紧密模块。

## 1. 来源、接收边界与已知差异

实际源和提交对应见《外包半量审查接收与重新分工-1103》及本轮integration-source-lock.json。W 0d3b5f9b1794386fe7473334a070e62187bd7d41；R63be299；S 0ce0e55ede8a63d61cc81be29a22b00f2145f107；U a62187c61de41743b73fe9dd460559f0af61ddb9；Core ac367478。W/S/R新分支包含本次接收与审查修复，U包含用户README及四外包提交。本轮没有push、目录发布、候选激活或资金执行。

P06/P07/P09/P10仅按组件及历史原件范围接收，不签整包。两个危险原生launcher未接收，旧外部树只读留存；新外包须先修create-only和PID+birth资源所有权后才能运行新窗口。原五轮两份原件分别为25条及18条、17份同名输入不同，不能拼成一轮。旧清单是事后文件库存，不签实际已从冻结目录启动。

本次A1生产输入新增卡边界/装配和model-observation绑定；S bank根装配变化；UI卡链变化。134六矩阵只绑定原输入，135必须核实际加载闭包差异，必要时用最终当前依赖完整重跑银行六矩阵；不能直接把134旧结果签新A1组合。R未因本包改生产，旧R限定478亦不替完整T6并集。

## 2. 完整模块与文件所有权

| 包 | 责任与预估容量 | 所有者 | 准出/停止点 |
| --- | --- | --- | --- |
| P06/P07、H-M9 | 18；SDK真实源四层对账、原GenAI owner、唯一入、Fact/查询/原UI完整链 | 外包70 | 工具门与真实源逐层有原件；缺原owner保持缺源，不另装观察meter冒充。AGT-020发布延期，状态不改 |
| P09完整可信卡片 | 18；bank边界、可信key域、gateway、原UI shown/clicked及办理链、长流token寿命 | 外包70 | 完整绑定/重放/篡改/撤权/缺步负控；余额刷新浏览器行为与token漏斗分开。办理/确认/成功/取消分别留真实原件 |
| P10完整双栈 | 14；共享只读fixture接入两真实栈、API/原UI DOM及负控 | 外包70 | 两栈同版本fixture真实消费与同字段对比；不是两个演示余额碰巧相同，不mock fetch或忽略差异 |
| P05/P05a完整响应协议 | 12；模型完成、Root已裁定结果、gateway、UI到达/渲染及CTRL辅助信号/取消fallback | 外包70 | 一个owner设计到UI全链，同turn/request/trace精确关联，时间源/时钟误差/缺源明示；EOF不代辅助完成 |
| 既有工具Minor | 8；下列逐ID工具/负控/证据整改，不扩大到执行语义 | 外包70 | 各ID直接负控、相关合同、必要fresh和来源齐即停，不因Minor无限插队阻主线 |
| P02完整T6及原生执行 | 16；135旧/新并集、S新闭包、当前银行矩阵、受限转账确认/取消及候选执行门 | 主线30 | 真body/钱/Core/Task/outbox/receipt，最终相关同源fresh及原规定native；未知副作用不盲重试 |
| P03完整BODY | 6；同线程嵌套、合法异线程capture、生命周期与真实身份 | 主线30 | 缺源UNKNOWN，原返回/异常/唯一执行不变；阶段组件不代完整native |
| P04剩余MF | 4；剩余故障点/时窗矩阵及实际执行不变量 | 主线30 | 故障fixture不替生产决策；按原判据保失败/缺源 |
| P11/P12 | 4；完整候选升级回退及最终正式94逐项签收 | 主线30 | 必要门齐后一次最终组合，不拼失败Full；正式账本单写 |

P08/P13仍由主线整理与裁决缺来源（真实拒办、原两500/eventId/JSON），不计作已可开发容量，不能补造来源。模型/端点权限独立归因；额度不足按既有候选轮换，仅改模型名，不输出密钥。

外包Minor明确为H-M10-CLOSURE、H-M10-CLEANUP、H-M11-INDEX、H-M12-ORIGINS、H-M12-METADATA、H-M12-CLEANUP、H-M13-ERROR-MAP、M36-M01、H-M02-REVIEW-TRACE。M36只改独立R测试分支的typed正向type/精确conversation_id覆盖，R生产执行代码仍只读；H-M02先查原审查定位，不重开已修ISO offset。

外包W允许bank meter/interaction、backend观测/卡片/查询、gateway、P05展示协议与相关test；外包S允许bank专用meter/card组合配置及不改变执行语义的观测扩展；外包U完整卡片/双栈/响应呈现。主线独占R的input/claim/BODY/money/SDK恢复与唯一Root结算、W的P02 driver和P03观察身份；Core/upstream不改。00/79/总用例/正式账本由主线单写，外包交专项修订稿，不在自己分支更新总账制造合并覆盖。

P05/P05a本次整体移交外包，旧“P05留主线、等外包后再改共享UI”已被替代。外包消费Root的既有裁定接口，不授予执行；确需新增R/S执行侧出口时，提交最小接口与失败负控，由主线独占整文件实现并交稳定接口，再由外包接入。不同owner不同时修改同一R/S文件，不将一个响应模块横切两人各做半条。

## 3. 新工作区与资源

主线换新聊天即可，继续原integration工作树和codex/jiuwen-mainline-1101；不得因新聊天另起仓或退回旧HEAD。

外包使用新的70包工作树/分支，保留旧W/S/U和其报告/dirty不动：

| 树 | 目录 | 分支 |
| --- | --- | --- |
| W | D:/GitHub/worktrees/mobile-ai-bank-demo-closure70-1103 | codex/jiuwen-closure70-1103 |
| S | D:/GitHub/closures/r37-closure70-solution-1103 | codex/jiuwen-closure70-solution-1103 |
| U | D:/GitHub/worktrees/mobile-ai-bank-ui-closure70-1103 | codex/jiuwen-closure70-ui-1103 |
| R测试 | D:/GitHub/closures/r37-closure70-runtime-1103 | codex/jiuwen-closure70-runtime-1103 |

实际是否已创建、起点和状态以本轮preparation-receipt.json为准，不能凭目录名或本表猜。若已建不重复建；任何已有目录都拒绝覆盖。W编译pin为0d3b5f9b1794386fe7473334a070e62187bd7d41，准备文档提交可在其上，不将文档HEAD当另一次制品构建。

私有缓存/输出为D:/GitHub/closures/r37-closure70-1103-cache；主线本轮D:/GitHub/closures/r37-halfpack-integration-1103是只读依赖来源，外包不得写。缓存真实复制后逐SHA核对，是否完成看准备回执，不凭mkdir宣称依赖就绪。新U依赖未安装时先按本包私有npm cache/lock初始化，不复用共享可写node_modules。

端口/服务/PID不是永久分配，先只读核当前owner、birth、启动路径、DB/data/profile和输入；不根据旧“空闲”或ready=200认领。新run目录create-only；拒绝按端口kill、清旧证据或kill未知PID。窗口要列所需服务/依赖/辅助进程、launcher参数、完整冻结/实际启动集合；共享窗口顺序使用，主线P02资金native与外包观测/P10不并发占同库/端口。

## 4. 顺序、约定与停止点

外包第一单元：P06/P10工具门已接收修复的适用性核对、重写危险启动器的资源合同；列真实源/配置/完整候选差分和窗口表，组件即可先做，不等待目录发布。工具和资源门通过前不启栈；随后按P06/P07→P09→P10→P05/P05a顺序交完整模块，非阻断Minor固定排队。

主线第一单元：135。先展开实际存在的Runtime旧/新族并集和必要S清单，锁当前A1/R/S/Core私仓及加载来源，按真实变化决定银行六矩阵重跑；不再次重做本轮64/UI142等无关稳定门。135收官后才进受限执行候选/native，再P03/P04及最终P11/P12。

每单元先写七要素，按既有设计→用例→代码→负控/直接回归→稳定最终fresh→规定native。不得把测试次数当缺陷数；三栏固定，保留FAIL/BLOCKED/NOT_RUN/SKIP和真实exit。AGT-020延期不阻其它Java高码模块，也不许绕过其准入自动ACTIVE。

正式账本仍94=85 PASS/2 FAIL/6 NOT_RUN/1 SKIP，SCT05/06 FAIL、SCT07 SKIP、AGT020 WAITING_SOURCE。本轮源/组件接收不会翻正式案。
