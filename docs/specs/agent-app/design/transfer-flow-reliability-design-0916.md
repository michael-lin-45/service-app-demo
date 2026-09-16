# 转账收款人识别与预置收款人设计（2026-09-16）

## 1. 目标与边界

本次目标是修复演示中的两类连锁问题：

1. 用户在“请问您要转给谁？”之后输入短名或不常见人名时，不能稳定写入 `transfer.receiver`。
2. 收款人没有写入时，下一轮金额/备注提交会再次追问收款人；前端金额卡已经显示“已提交”，造成“转账最后一步报错”的错觉。
3. 在收款人追问卡中提供三个演示预置项：`李小白`、`张小黑`、`宋小江`；点击即作为原名文本回答。
4. 保留现有自由输入路径和金额/备注表单，不选择预置项时仍可手动输入。
5. 在金额表单中提供 `500`、`1000`、`5000`、`10000` 四个常用档位；档位只回填金额，仍保留自定义金额和备注填写。

本次不改真实支付能力、账户扣款、RAG、理财流程和无关观测代码；`MockBankingService.executeTransfer` 继续作为当前 Demo 的转账执行边界。

## 2. 现状与已确认根因

5173 页面来自同级仓库 `D:\GitHub\mobile-ai-bank-ui`，8080 转账 Graph 来自本仓库。

- `TransferGraphConfig.askReceiverLogic` 目前只在 LLM 提取结果含非空 `transfer.receiver` 时写入收款人，没有“用户正在直接回答收款人问题”这一确定性兜底。
- 运行态复现：`小白` 在收款人追问后会继续返回“请问您要转给谁？”，而 `王五`、`李小白`、`张小黑`、`宋小江` 等样本在同一窗口可以进入金额追问。
- 当 `小白` 未写入时，提交 `转账111元，备注：22` 只能让 Graph 继续发现 receiver 缺失；前端 `InputFormCard` 会在点击提交时立即进入 `已提交` 状态，于是 UI 看起来像最后一步失败。
- `richParse.buildQuestionCards` 对收款人开放问题当前返回空数组，因此没有预置项；全局输入框仍是手动回答通道。

## 3. 推荐方案

采用“前端降低演示输入成本 + 后端在确定语境下做确定性兜底”的双边方案：

### 3.1 前端预置收款人卡

在 `mobile-ai-bank-ui/src/lib/richParse.ts` 的收款人追问识别分支中，为以下稳定文案及等价收款人问题返回一个 `option` 卡：

- `李小白`
- `张小黑`
- `宋小江`

选项的 `value` 与 `label` 使用同一份完整人名；复用现有 `OptionPickerCard → QuestionCard.onAnswer → useChat.answerQuestion` 链路，不增加新的后端 API，也不把预置名伪装成账户数据。

收款人卡片底部额外保留一个“输入其他收款人姓名”的自定义输入框，点击预置名和提交自定义姓名都复用同一 `onAnswer` 链路；页面最底部的全局输入框也继续保留。金额追问仍使用现有 `InputFormCard`，金额和“备注（选填）”字段不变；金额输入项下方增加 `¥500`、`¥1,000`、`¥5,000`、`¥10,000` 四个快捷回填按钮。点击档位只修改金额输入值，不直接提交整张表单，因此用户仍可改成任意自定义金额并补充备注后再确认转账。

卡片展示建议：标题“选择收款人”，副标题“可直接选择，也可以在下方输入其他名字”，三个按钮按用户给定顺序展示。

### 3.2 后端收款人直接回答兜底

在转账活跃且最后一个问题明确是“转给谁”时，先由 `SingleSubAgentDomainService` 将安全的短文本直接路由回当前 transfer checkpoint，避免 L1 上下文模型把 `小白` 误判成新意图。进入 `TransferGraphConfig.askReceiverLogic` 后保持“LLM 优先”，但仅当 LLM 未返回非空 receiver 或调用抛异常时，使用当前用户回答做最小规范化兜底：

1. 去除首尾空白及成对引号/句末标点。
2. 空字符串、含数字/金额/备注/查询等命令文本、取消/放弃类短语不作为收款人。
3. 其余短文本直接写入 `transfer.receiver`，保留用户原始语义，不改写为猜测姓名。

该兜底只挂在 `askReceiverLogic`（已经处于“等待收款人回答”的明确状态）上，不挂在首次 `extractParamsNode` 上，避免把“我要转账”误存成收款人。L1 的直接回答路由同样要求当前活跃意图为 `TRANSFER` 且问题包含“转给谁”，所以不会把普通新需求强行塞进转账流程。LLM 已返回有效 receiver 时保持现有结果，避免覆盖更丰富的“转给某机构/产品”抽取。

### 3.3 最后一步语义

修复后，手动输入 `小白` 或点击任一预置名后，金额/备注提交会沿同一 session checkpoint 进入 `executeTransfer`，返回 `COMPLETED` 和真实 Demo 回执。若候选文本被安全规则拒绝，仍追问收款人；不造成功回执。

本轮不改变表单的即时提交视觉状态；因为确认的根因在 receiver slot 缺失，修复后该状态不会再与“重新追问收款人”并存。若验收中仍能在 receiver 已存在时复现后端错误，再单独扩展错误态/重试设计，不把未复现的问题混入本轮。

## 4. 影响文件与接口

### 前端仓库：`D:\GitHub\mobile-ai-bank-ui`

- 修改 `src/lib/richParse.ts`：增加收款人追问识别、三项 preset option 数据和自定义输入配置。
- 修改 `src/lib/richParse.test.ts`：把开放问题“返回空卡”契约改为三项预置卡，并验证 value、顺序、自定义输入配置及金额/备注卡不变。
- 修改 `src/types/chat.ts`、`src/components/cards/RichCardRenderer.tsx`、`src/components/cards/OptionPickerCard.tsx`：在收款人选项卡底部渲染可提交的自定义姓名输入框。
- 修改 `src/components/cards/InputFormCard.tsx`：渲染金额字段的快捷回填按钮，保持自定义输入和备注提交路径。

### 后端仓库：`D:\GitHub\mobile-ai-bank-demo`

- 修改 `src/main/java/com/mobileagent/app/workflow/TransferGraphConfig.java`：增加 receiver direct-answer fallback；不改 `MockBankingService`。
- 修改 `src/main/java/com/mobileagent/app/domain/SingleSubAgentDomainService.java`：收款人追问下将安全短名确定性路由为当前 transfer follow-up。
- 新增 `src/main/java/com/mobileagent/app/workflow/TransferReceiverParser.java` 及 `src/test/java/com/mobileagent/app/workflow/TransferReceiverParserTest.java`：覆盖短名、标点清洗、异常边界文本和无效输入。
- 新增真实转账回归脚本或复用现有 `test/agent` 入口，使用唯一 session 验证手动短名、预置名对应文本、金额/备注最终完成。

所有现有未提交改动（尤其 `src/main/resources/application.yml`）保持原样。

## 5. 问题处理及跟踪记录

| 日期 | 问题/现象 | 处理结论 | 状态 |
|---|---|---|---|
| 2026-09-16 | 任意人名并非都能识别；`小白` 可稳定复现重新追问 | 确认为 receiver 追问节点完全依赖 LLM，无直接回答兜底 | 已定位，待获准施工 |
| 2026-09-16 | 金额卡提交后显示“已提交”，又问收款人 | 确认为上一轮 receiver 未落 state 的连锁现象，不是 MockBankingService 执行失败 | 已定位，待 E2E 验证 |
| 2026-09-16 | 需要演示时少输入 | 在 receiver 追问卡新增三项 preset，保留全局手动输入 | 设计完成 |
| 2026-09-16 | 预置值是否应新增账户/联系人后端数据 | 不新增数据模型；只发送稳定人名文本，沿现有 transfer receiver 字段 | 已决策 |
| 2026-09-16 | 纯手输 `小白` 在 L1 被识别为 `SWITCH`，没有进入 receiver ask 节点 | 在活跃 TRANSFER 且最后问题为“转给谁”时，安全短文本直接走 follow-up；不改变无活跃会话的通用路由 | 已修复并通过真实 API/浏览器复测 |
| 2026-09-16 | 初版兜底会把“转账111元，备注：22”当作 receiver | 兜底拒绝含数字、金额/备注/查询命令的文本；补充单测并复测最终回执不会错绑收款人 | 已修复并通过真实 API 复测 |
| 2026-09-16 | 预置卡片只显示三个姓名，自定义姓名入口不够醒目 | 在三个预置项正下方增加独立的“输入其他收款人姓名”输入框，提交仍复用原追问回答链路 | 已修复并通过真实浏览器闭环复测 |
| 2026-09-16 | 转账演示仍需手动输入金额，常用金额录入成本高 | 在同一金额表单内增加 `500/1000/5000/10000` 快捷回填；点击不提交，保留自定义金额、备注和原确认按钮 | 已修复并通过真实页面复测 |

## 6. 开发门禁

用户已明确确认“可以改代码/开始开发”；后续按 RED → GREEN → REFACTOR 实施，并在最终报告中区分单测、构建、真实 API 和 5173 浏览器证据。
