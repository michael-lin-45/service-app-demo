# P05 最小字段契约（1105 增补）

> 本文是 P05 主设计的**增补**，不是替代，也不改写已定稿判据。它只回答一件事：真实采集一接就缺键时，**需要别人补什么**。
> 本文不修改 gateway / Root / controller / UI 生产代码；本单元只描述契约、写入点和文件归属。

## 0. 与 P05 主设计的章节对应

| 本文 | P05 主设计《Jiuwen-Java高码-P05完整响应时间线与辅助完成信号-开发设计-1104》 | P05 测试方案 |
| --- | --- | --- |
| §2 身份键 | §4 同轮绑定键 | §3 判定、§4 P05 时间线用例 |
| §3 三处证据写入点 | §3 时间线的层与时间戳来源、§6 取消与 fallback 不串轮、§8 辅助完成信号 | §4、§5、§6 证据 |
| §4 DOM 定位属性 | §9 UI 到达与渲染口径 | §4、§6 |
| §5 缺失判定 | §5 缺源与时钟误差口径 | §3 判定 |
| §6 边界与归属 | §1 独立单元、§10 原生准出与停止点 | §7 原生准出与状态 |

本文的字段名与已落地组件 `test/observability/p05_timeline.py` 的证据文件字段一致；后续真实采集按本文写入，组件不再改判据。

## 1. 现有实现事实（只读核对）

- `WorkflowBankChatController.chat` 目前只接收 `sessionId`（缺省生成 `wfsession-<uuid>`），SSE 事件由 `event(...)` 组装，**事件体没有 `session_id`、`turn_id`、`request_id`、`trace_id`、`attempt_id`**。
- `WorkflowInputBoundary.open` 通过 `InputTurnBoundaryFactory.currentTurnId(serve)` 得到 `inputTurnId`；`WorkflowRequestContext` 只持有 `systemKey`、`producer`、`sessionId`、`inputTurnId`、`observationContext`。
- `WorkflowRunScope` 已有 `runId` 与 `traceId`，但属于 run 层，未进入 chat SSE，也未进入 P05 的五层证据。
- 本地 controller 没有 attempt/fallback 重试循环；attempt 语义属于上游 agent host / business-result 的重试边界。
- UI `ChatMessage` 已有 `turnId`，但没有 `requestId`、`traceId`、`attemptId`；`MessageBubble` 根节点没有 `data-turn-id`。

结论：**当前真实采集必然缺 `request_id` / `trace_id` / `attempt_id`，且 UI 无法按 turn 定位 DOM。** 这不是测试组件的问题，是上游身份没有暴露。

## 2. 需要暴露的身份键

所有键在每一层证据记录中都必须非空；缺任一键按 `missing_key` 判 `UNDECIDED`，不得用邻近时间、数组下标或 session 拼接来补。

| 身份键 | 服务端在哪一层产生 | 在哪写出 | UI 从哪个字段拿 | 缺失判定 |
| --- | --- | --- | --- | --- |
| `session_id` | `WorkflowBankChatController.chat` 的 admitted 请求边界（query `sessionId`，缺省生成） | 每个 SSE 事件与三处证据文件 | SSE 事件 `session_id`，再落到 `ChatMessage` | `missing_key` → `UNDECIDED` |
| `turn_id` | `WorkflowInputBoundary.open` 的 `InputTurnBoundaryFactory.currentTurnId` | 每个 SSE 事件与三处证据文件 | SSE 事件 `turn_id`，复用 `ChatMessage.turnId` | `missing_key` → `UNDECIDED` |
| `request_id` | **新增**：`chat` admitted 边界生成，一次外部 POST 一个；fallback 不换 | 每个 SSE 事件与三处证据文件 | SSE 事件 `request_id`，存入 `ChatMessage.requestId` | `missing_key` → `UNDECIDED` |
| `trace_id` | OpenTelemetry 观测边界（`root` span context） | 每个 SSE 事件与三处证据文件 | SSE 事件 `trace_id`，存入 `ChatMessage.traceId` | `missing_key` → `UNDECIDED` |
| `attempt_id` | **新增**：模型/agent attempt 边界生成的稳定 attempt 标识，首次为 `a1`，fallback 递增；同一 attempt 内不变 | 每个 SSE 事件与三处证据文件 | SSE 事件 `attempt_id`，存入 `ChatMessage.attemptId` | `missing_key` → `UNDECIDED` |
| `trace_sampled` | 观测边界（随 `trace_id`） | 每个 SSE 事件与三处证据文件 | SSE 事件 `trace_sampled` | 缺失按 `missing_source`；不得用 `trace_id` 非空推断已采样 |
| `event_seq` | gateway 写出边界生成，**按请求**单调递增（一次请求一份计数器，fallback 不重置） | 每个 SSE 事件体与 `gateway_write` | SSE 事件 `event_seq`；UI **去重前**核验并原样记录 | 缺失按 `missing_source`；有值按请求作用域校验，重复/倒序记 `event_seq_duplicate` / `event_seq_regressed`（`UNDECIDED`） |

`trace_id` 若本轮没有采样，允许写 `null` 并同时写 `trace_sampled=false`；这会被判 `missing_key/UNDECIDED`，不得伪造 trace 字符串。

### 2.1 `event_seq` 的计数作用域与采集纪律

- **计数作用域是请求，不是全局序列，也不是 attempt**：分组键为四个父键 `session_id` + `turn_id` + `request_id` + `trace_id`；同一请求 fallback 换 attempt 后序号继续递增，不重置。
- **先分组后校验**：不得先按 `event_seq` 排序再宣称单调。同一份快照里两个独立请求各自 `1→2` 时，全局序列 `1→2→1→2` 是正常形态，不得判 `event_seq_regressed`。
- **UI 消费序号**：`bindP05Event` 在按身份签名去重**之前**读 `lastSeq` 核验；`event_seq <= 上一条` 时保留原始异常记录，不被 `arrivals` / `renders` 去重集合吞掉。采集记录原样带 `eventSeq`，由 `ui_snapshot_to_events()` 原样映射为 `event_seq`。
- **同事件跨层同号是正常形态**：一个 SSE 事件会同时产出 `ui_arrival` 与 `ui_render` 两条记录，二者 `event_seq` 相同；跨层校验只查倒序，不把同号判 `event_seq_duplicate`。`event_seq_duplicate` 只在**同层**重复时成立。
- **异常只记原始序列**：所有序号异常（同层重复/倒序、跨层倒序）都保留原始采集顺序与原始 `event_seq`，判 `UNDECIDED`，不重排、不去重后再判。

## 3. 三处证据写入点

三处都是**追加证据**，不改变 SSE 主流程的业务语义。写入文件建议由观测适配层统一落本轮 run 目录，不使用可复用 release 目录。

### 3.1 `gateway_write`

- 触发时机：终态事件对象已构造、`emitter.send` 调用前立即取时间；它表示“gateway 已交给写出”，**不代表客户端收到**。
- 必填字段：`layer=gateway_write`、`session_id`、`turn_id`、`request_id`、`trace_id`、`attempt_id`、`event_seq`、`event_type`、`role`、`at_ms`、`monotonic_ms`、`clock_domain=server`、`write_result`。
- 次数：每个 attempt 的**终态**记录恰好一条（`role="terminal"`）；非终态 chunk 可多条，`role="chunk"`，不参与五层判定。终态重复写出按 `terminal_conflict` 判红。
- 不得用这条记录反推 `ui_arrival`；客户端到达必须另有 `ui-arrival.json`。

### 3.2 `root_decision`

- 触发时机：消费 `WorkflowInputBoundary.complete/fail` 的 Root 原裁定后写（只读引用原裁定，不新增结算行）；取消路径在 Root 取消边界写。模型重试 attempt 不等于 Root 结算周期，缺结算不得当 Root 失败。
- 必填字段：`layer=root_decision`、五个身份键、`status`（`completed` / `failed` / `cancelled` / `rejected` / `missing`）、`at_ms`、`monotonic_ms`、`source=root_settlement`。
- 次数：每个 attempt 记录一次裁定消费；同轮出现多条 Root 终态仍按 `terminal_conflict` 判红。缺失且本轮已发起并等满期限按 `root_terminal_missing` 判 `FAIL`（未闭），不是 `NOT_RUN`。

### 3.3 `ctrl-signal`

- 触发时机：controller 与 scheduler 两腿结算后，或本轮等待期限到达后写**聚合记录**；不按每次动作逐条写。
- 必填字段：`layer=ctrl_signal`、五个身份键、`controller`（控制器腿完成次数）、`scheduler`（调度腿完成次数）、`status`（`completed` / `failed` / `unknown`）、`at_ms`、`monotonic_ms`、`leg=aggregate`。
- 次数：每个 turn 恰好一条聚合记录。重复记录按 `optional_signal_duplicated` 判观察项，不据此关闭根腿；两腿次数不一致按 `ctrl_signal_asymmetric` 判 `UNDECIDED`，根腿 PASS 不关闭 OPEN 问题。

## 4. DOM 侧定位属性

| 属性 | 加在哪一层 | 由谁加 | UI 如何关联到 turn | 缺失判定 |
| --- | --- | --- | --- | --- |
| `data-turn-id` | 助手消息气泡 `MessageBubble` 的最外层对话容器 | UI 消息组件 owner | `document.querySelector('[data-turn-id="<turn_id>"]')` 定位本轮渲染节点 | 找不到节点：`rendered=false`、无 `rendered_at`，判 `missing_render` 或 `missing_source` |
| `data-request-id` | 同上，与 `data-turn-id` 同一节点 | UI 消息组件 owner | 与 `ChatMessage.requestId` 比对，防跨轮串用 | 缺失按 `missing_key` |
| `data-trace-id` | 同上 | UI 消息组件 owner | 与 SSE `trace_id` 比对 | 缺失按 `missing_key` |
| `data-attempt-id` | 同上 | UI 消息组件 owner | 与终态 attempt 比对，fallback 时取成功 attempt | 缺失按 `missing_key` |

`data-turn-id` 只取服务端签发的 `ChatMessage.turnId`；缺它时只用 `data-message-id=<本地消息 id>` 作页面定位，并标记 `turnBinding='locator'`，**不得把本地 ID 写进 `data-turn-id`**。`data-request-id` / `data-trace-id` / `data-attempt-id` 取 SSE 落到 `ChatMessage` 的同名字段。渲染记录必须在**真实 DOM 节点存在且拿到绘制证据（rAF 双回调）后**写 `rendered_at`；`document.hidden` 期间不得计 `rendered`（`rendered=false`，`paintEvidence=false`，`unrenderedReason='no_paint_evidence'`；`page_hidden` 为预留码，当前实现未写出，原始 `visibilityState` 由采集记录另存），只有到达没有 DOM 节点不得写成完成。

UI 原生记录使用 camelCase 身份与 `sse_received_at` / `rendered_at`；求值器读 snake_case 身份与 `*_at_ms`。两者之间只有**一个转换入口**：`ui_snapshot_to_events()`（`test/observability/p05_timeline.py`），调用方通过 `evaluate_run(..., ui_snapshot=...)` 消费，禁止另写第二份映射。

## 5. 缺失与判定映射

| 缺失点 | 结果 | 原因 |
| --- | --- | --- |
| 任一身份键为空 | `UNDECIDED` | `missing_key` |
| 有 `gateway_write`、无 `ui-arrival` | `UNDECIDED` | `missing_source` / `missing_arrival`；不得用 gateway 时间补 |
| 有到达、无渲染台账 | `UNDECIDED` | `missing_source` |
| 有到达、渲染台账 `rendered=false` | `FAIL` | `missing_render` |
| Root 已发起且等满期限仍无终态 | `FAIL` | `root_terminal_missing`（未闭） |
| 客户断连、Root 无终态 | `FAIL` | `client_disconnect` + `root_terminal_missing` |
| 完成文案但 Root 非成功 | `RED` | `ui_text_conflict`，单列，不混 `terminal_conflict` |
| 跨机偏移区间跨零 | `UNDECIDED` | `clock_offset_undetermined`，保留原始乱序字段 |

## 6. 边界与文件归属

本文只描述**需要别人补什么**。本单元没有修改以下文件，也不代替其 owner 提交：

| 文件 | 需要补什么 | 归属 / 需要谁动 |
| --- | --- | --- |
| `demo/mobile-bank-jiuwen-java/adapter/workflow-bank/src/main/java/com/bankdemo/jiuwen/workflow/WorkflowBankChatController.java` | `request_id` 生成、SSE 事件身份字段、`gateway_write` 终态记录 | gateway owner；当前文件有在途改动，**不得由本单元改** |
| `.../WorkflowInputBoundary.java` | `root_decision` 写点、`ctrl-signal` 聚合写点 | workflow adapter owner；本单元不触碰 |
| `.../WorkflowRequestContext.java` / `WorkflowRunScope.java` | 如果身份键要从 run 层透传，只做**新增字段**，不得改既有构造语义 | workflow adapter / observation boundary owner |
| 上游 agent host / business-result 的重试边界 | `attempt_id` 生成与 fallback 递增，parent 仍绑定同一 `request_id` | agent host owner；不在本工作树 controller 内造 attempt |
| `upstream/` 或 Core 的 Root settlement 边界 | Root 终态来源；只读引用，不修改 | Root integration owner / Core owner |
| `src/types/chat.ts`、`src/lib/api.ts`、`src/hooks/useChat.ts` | SSE 身份字段落 `ChatMessage`；请求侧携带 `request_id` | UI 流式 owner |
| `src/components/MessageBubble.tsx`、`src/components/ChatView.tsx` | `data-turn-id` / `data-request-id` / `data-trace-id` / `data-attempt-id` | UI 消息组件 owner |
| `src/lib/p05Timeline.ts`（本单元已提交） | 不接生产调用，等上述字段到位后由 UI owner 接入 | 本单元保留组件；接线由 UI owner |

### 不在本契约范围

- 不改 gateway / Root / controller / upstream / Core 的任何生产代码。
- 不启服务、不占端口、不产生运行态证据。
- 不把本契约当正式签收；它只把“缺键”变成可施工的接口条件。
