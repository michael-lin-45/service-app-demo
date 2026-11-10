# P09 C-11 边界内先行方案（1105）

状态：**三项只读核查已完成（2026-11-05）**。**身份方案 A 已获批**。**2026-11-06 状态同步**：主线已交付 `BankDemoCallerVerifier`、`BankDemoSessionOwnership`、`BankDemoSessionAccess`（起点 `W3d7b353`），本侧已落 gateway 受控透传与 bank 入口鉴权/归属接线代码；**联调未开窗，运行态仍 NOT_RUN**；**A 系列继续 BLOCKED，解除项数 0**。本文件记录 C-11 在自有 bank/gateway 边界内三件事的**实测结论**；**不实现**主线独占的 R/S 原结算、恢复、确认并发，**不启服务、不跑运行态**。

依据：主线 1105 接收裁决 `mobile-ai-bank-demo-integration-1101/docs/reviews/Jiuwen-Java高码-外包阶段审核与主线接收裁决-1105.md` §3；`docs/plans/Jiuwen-Java高码-P09执行侧工单-C11C12C13-1105.md` §2/§2.1；`docs/plans/Jiuwen-Java高码-P09确认与取消入口最小契约-1104.md` v3.2.2 §1 X-1、§4.6。

## 0. 结论

C-11 不是「等主线」的空项：三项已在自有边界内完成只读核查；**身份方案 A 已获批**，两项主线交付**已于 1106 到位**（实际验证器、归属接口），本侧接线代码已落地，**运行态仍 NOT_RUN**。

| # | 事项 | 核查结论 | 边界判定 |
| --- | --- | --- | --- |
| 1 | 落点定位 | 校验落点 = bank 自有接收层（`WorkflowBankChatController` 前置或 `WorkflowInputBoundary.open` 之前）；**gateway 必须改一处**：受控透传合法调用者凭据（当前只透传 `Content-Type`，凭据到不了 bank）；透传**不签名、不验签、不改写 token**，不违反纯转发不变式 | **gateway 受控透传 + bank 接收层校验均在自有边界**；实现须另行授权，本轮 **NOT_RUN** |
| 2 | 凭据复用方案 | 自有边界**没有**可承载「调用者身份」的现成凭据或验证器（仅有服务级 ingest token 与只观测、不验签的 Authorization filter）；**1106 主线已交付 `BankDemoCallerVerifier`** | **身份方案 A 已获批**；实际验证器**已交付**；本侧接线代码**已落地**，联调 **NOT_RUN** |
| 3 | 会话归属来源 | demo 侧 `session_id` 客户端可自报或服务端缺省生成，且**无 owner/caller 字段**；归属数据源不在自有边界；**1106 主线已交付 `BankDemoSessionOwnership` / `BankDemoSessionAccess`** | **身份方案 A 已获批**；归属接口**已交付**；须**唯一建立者 + 持久数据源 + 消费接口**；**旧无 owner 会话不得按首次访问追认归属**；外包不做第二写者，接线代码已落地、联调 **NOT_RUN** |

1105 轮实现 **NOT_RUN**；1106 轮接线代码已落地但**未联调**；三项核查与代码落地均**不解除任何 BLOCKED**。

## 1. 落点定位（鉴权 + 归属落在哪一层）

### 1.1 实测证据（只读，2026-11-05）

| # | 位置 | 实测内容 | 对 C-11 的含义 |
| --- | --- | --- | --- |
| 1 | `demo/mobile-bank-jiuwen-java/adapter/chat-gateway/gateway.py` L510-521 | 仅接受 `POST /api/bank/chat`；`sessionId` 只从查询串 `parse_qs(parsed.query)` 取（缺省空串），正文只取 `message`/`agentId` | 调用者身份在 gateway 不可得（客户端可自报） |
| 2 | 同文件 L533-543 | 转发上游的 `Request` **只带 `Content-Type`**；不转发调用者任何凭据，不签名、不验签、不改写 token | 维持「gateway 纯转发」不变式；不能在此层承载鉴权 |
| 3 | `.../workflow-bank/src/main/java/com/bankdemo/jiuwen/workflow/WorkflowBankChatController.java` L147-159 | `POST /api/jiuwen/workflow-bank/chat`；`sessionId` 可选，缺失由服务端生成 `wfsession-<uuid>`；仅校验 owner 注册与入参长度，**无鉴权判断** | bank 自有接收层是可用插入点；当前无凭据输入 |
| 4 | `.../workflow-bank/pom.xml` L27-28 | 仅 `spring-boot-starter-webmvc`，**无 `spring-boot-starter-security`** | 无现成安全链可挂，需自行加 filter/interceptor 或在 boundary 前校验 |
| 5 | `.../workflow-bank/src/main/java/com/bankdemo/jiuwen/workflow/WorkflowRequestContext.java` L6-14 | 注释「Constructed by the admitted server input boundary; never deserialized from client metadata」，字段为 system/producer/session/turn/observation | 可作**会话身份/归属承载点**（服务端构造，不从请求体反序列化） |
| 6 | `WorkflowInputBoundary.java` L24-26 + Controller L175-176 | `open(factory, systemKey, producer, sid, message, observation)` 由 controller 传入 `SYSTEM_KEY`/`PRODUCER`/`sid` | 归属注入应在 `open` 之前/之内完成，不从客户端 metadata 取 |

补充：检索 `SecurityFilterChain|WebSecurityConfigurer|@EnableWebSecurity|OncePerRequestFilter|HandlerInterceptor` 于 `demo/mobile-bank-jiuwen-java`，只命中 upstream demo 的 `A2aAuthObservationFilter`（绑定 `/a2a`、只记日志，见 §2），**workflow-bank 接收层无任何过滤器/拦截器**。

### 1.2 结论

- **落点**：bank 自有接收层（`WorkflowBankChatController` 前置 filter 或 `WorkflowInputBoundary.open` 之前）做**鉴权与归属校验**；不触碰主线独占接收边界。
- **gateway 必须改一处（受控透传）**：当前 gateway 只转发 `Content-Type`，bank 接收层拿不到调用者凭据，鉴权不可能成立；**受控透传合法调用者凭据属纯转发语义**（不签名、不验签、不改写 token、不代生成），**不违反** §1 X-1 的 gateway 不变式。禁止把服务级 ingest token 或观测 `binding_token` 当调用者凭据透传。
- **自有边界可完成**：gateway 受控透传 → 接收层读取调用者凭据 → 调用验证器 → 会话归属校验；失败即 `401`/`403` 且不进入工具体。**接线代码已于 1106 落地，联调 NOT_RUN**。
- **不可在自有边界完成**：**实际验证器**（§2）与**归属接口**（§3）——**1106 已由主线交付**，本侧只消费。
- 1105 轮**只完成定位**；1106 轮已写 gateway 透传与 bank 入口接线代码，**未启服务、未跑运行态**。

## 2. 凭据复用方案

### 2.1 清点结果（只读）

| 候选 | 位置 | 实测用途 | 能否承载调用者身份 |
| --- | --- | --- | --- |
| `Authorization: Bearer <ingestToken>` | `GraphPublisher.java` L59-68 | **出站**到观测 ingest 的**服务级**凭据 | **否**：服务身份而非调用者；复用会把服务密钥降级为调用者凭据，造成扩散与语义混淆 |
| `Authorization` 头观测 | `A2aAuthObservationFilter.java` L36-43 | 只读取并记日志，**不验签、不放行/拒绝** | **否**：只是头载体约定，不是验证器 |
| `openjiuwen.service.security` SPI | `A2aSecurityObservationConfig.java` L44-48 | `feat043-auth` profile 下注册 **deny-all 测试授权器** | **否**：测试策略，不是真实调用者认证 |
| gateway 透传 | `gateway.py` L533-543 | 不转发任何凭据 | **否**：无凭据可透传 |
| workflow-bank 配置 | `WorkflowBankChatController.java` L56、L69、L78 | `workflow.bank.ingest-token` 仅用于 owner 注册与出站 | **否**：服务级 |

### 2.2 结论

- 自有边界**原有**边界内无调用者验证器；只有「`Authorization` 头」这一**载体约定**可沿用（与 A2A 侧一致）。**1106 主线已交付 `BankDemoCallerVerifier`**，本侧按受控 catalog 消费。
- **身份方案 A 已获批**；**实际验证器已交付**（1106）。⚠️ 方案获批不等于批准新建认证系统或新增信任域。**本侧接线已落地**：gateway 受控透传 → 接收层读头 → 调验证器 → 会话归属校验；**联调 NOT_RUN**。
- 接线约定：接收层读取头 → 调验证器 → 会话归属；失败一律 `401`/`403`，不得以 ingest token 或观测 token 代替。
- 风险：复用 ingest token 会把「服务→观测」密钥扩散到「调用者→入口」；复用 deny-all SPI 会把测试策略带上生产；gateway 代生成/改写凭据会破坏纯转发语义。三者均**禁止**。

## 3. 会话归属来源

### 3.1 实测证据（只读）

| # | 事实 | 位置 |
| --- | --- | --- |
| 1 | `sessionId` 由客户端查询串提供，可为空 | `gateway.py` L515 |
| 2 | bank 侧缺省生成 `wfsession-<uuid>`，即会话 id 非客户端权威 | `WorkflowBankChatController.java` L157-158 |
| 3 | 检索 `sessionOwner`、`owner_user`、`userId`、`user_id`、`principal` 于 `demo/mobile-bank-jiuwen-java`：**0 命中** | 全树 grep |
| 4 | leaf 持久域能核 `conversationId`/`parentTaskId` 绑定，但**无 owner/caller 字段** | `adapter/business-result/src/main/java/com/bankdemo/jiuwen/result/BankPendingTransferReader.java` L39-57 |

### 3.2 结论

- 「会话 → 调用者」的**归属数据源原本不存在于自有边界**：demo 侧既无 owner 字段，也无调用者身份源；**身份方案 A 已获批**，**1106 主线已交付 `BankDemoSessionOwnership` / `BankDemoSessionAccess`**。
- **判据不是「是否新增」**：新增归属索引**不等于**第二权威。关键在三点必须同时明确——① **唯一建立者**（谁在会话创建时写入，且只有一个写者）；② **持久数据源**（存于何处、重启后仍在、时序可核）；③ **消费接口**（外包按什么只读接口取得归属，版本/时效如何判）。三点明确后，即使新建索引也不构成第二权威；三点不明确才是分裂。
- **旧无 owner 会话不得按首次访问追认归属**：历史会话不得把「第一个来访问的调用者」回填为 owner，也不得批量猜测；必须标 `UNKNOWN` 或拒绝续跑，按合同判未确认。归因只能来自创建时写入的唯一建立者。
- 外包不做第二写者、不建归属表、不缓存归属为权威；外包只做**接线**：bank 入口在 `WorkflowInputBoundary.open` 之前调用归属校验，**代码已落地、联调 NOT_RUN**。
- 保留约束与负控（不因缺数据源放宽）：归属必须由服务端在会话创建时写入、客户端不可覆盖；`N-11-03`（他人会话 → 403）、`N-11-04`（只带 `session_id` → 401/403）、`N-11-07`（旧无 owner 会话首次访问 → 不得追认）继续有效；不得用「知道 `session_id`」替代归属校验。

## 4. 边界内 vs 交主线

| 事项 | 归属 | 本轮动作 |
| --- | --- | --- |
| 落点定位、凭据清点、归属来源核查 | 外包70（自有边界） | **已完成只读核查**（2026-11-05），结论见 §1–§3 |
| gateway 受控透传合法调用者凭据 | 外包70（自有边界） | **1106 已实现**（只透传，不签名/不验签/不改 token/不代生成）；联调 **NOT_RUN** |
| 自有接收层加鉴权/归属校验（读头 → 调验证器 → 归属校验） | 外包70 | **1106 已实现**（`WorkflowBankIdentityAdmission`，controller 在 `WorkflowInputBoundary.open` 之前调用）；联调 **NOT_RUN** |
| 实际验证器（凭据验证） | 主线交付 | **已交付**（1106，`BankDemoCallerVerifier`）；不批准新建认证系统/信任域 |
| 归属接口（唯一建立者 + 持久源 + 消费接口） | 主线执行侧 | **已交付**（1106，`BankDemoSessionOwnership` / `BankDemoSessionAccess`）；外包只消费，不建第二写者；旧无 owner 会话不追认 |
| gateway 签名/验签、主线接收边界改造 | 主线（独占） | 标「交主线」，本仓不做 |
| R/S 原结算、恢复、确认并发 | 主线（独占） | 本仓不做，只消费稳定接口 |

## 5. 停止点与不做

出现任一即停：① 落点结论指向主线独占接收边界；② 需新增主线密钥/信任域；③ 需外包自建归属写者或第二权威；④ 需实现 R/S 结算/恢复/确认并发；⑤ 需启服务或跑运行态才能继续（本轮不授权）。

**本轮处置**：**身份方案 A 已获批**；**实际验证器与归属接口 1106 已由主线交付**。外包侧接线（gateway 受控透传 → 接收层读头 → 调验证器 → 归属校验）**代码已落地**，**运行态 NOT_RUN**。**不得**把「代码落地」写成「联调通过/准入已签」；A 系列仍 BLOCKED。

不做：不改主线文件、不私扩密钥、不新建认证系统/信任域、不以观测 token 承担准入、不以 ingest token 冒充调用者凭据、不以「知道 `session_id`」替代归属、不以首次访问追认旧会话归属、不在归属未定前写鉴权代码。

## 6. 执行状态

| 步骤 | 状态 | 说明 |
| --- | --- | --- |
| §1 落点定位 | **已完成（只读核查）** | 校验=bank 自有接收层（controller 前置或 `WorkflowInputBoundary.open` 前）；**gateway 需受控透传凭据**（不改 token 语义） |
| §2 凭据复用方案 | **已完成（清点）** | 边界内无可复用验证器；**1106 主线已交付 `BankDemoCallerVerifier`**；本侧接线已落地、联调 **NOT_RUN** |
| §3 会话归属来源 | **已完成（定位）** | 自有边界无 owner/caller 字段；**1106 主线已交付 `BankDemoSessionOwnership`/`BankDemoSessionAccess`**；本侧接线已落地、联调 **NOT_RUN** |
| gateway 受控透传 | **已实现（1106）** | 只透传 `Authorization`；不签名/不验签/不改写/不代生成；运行态 **NOT_RUN** |
| 实现（自有边界内） | **代码已落地（1106）** | `WorkflowBankIdentityAdmission` + controller 前置校验；未启服务、未占端口；联调 **NOT_RUN** |
| 交主线部分 | **1106 已交付** | 实际验证器 `BankDemoCallerVerifier`、归属接口 `BankDemoSessionOwnership`/`BankDemoSessionAccess`；按《主线接收请求》§4 记录 |

## 7. 与其他文档的关系

- 工单：`docs/plans/Jiuwen-Java高码-P09执行侧工单-C11C12C13-1105.md`（§2/§2.1 引用本文件）。
- 主线：`docs/plans/Jiuwen-Java高码-P09主线接收请求-C12C13与Root裁定出口-1105.md`（C-11 超出边界时按其 §4 移交）。
- 合同：`docs/plans/Jiuwen-Java高码-P09确认与取消入口最小契约-1104.md` v3.2.2 §4.6、§6.1、§7 C-11′/C-14′。
