# P09 C-11 边界内先行方案（1105）

状态：**三项只读核查已完成（2026-11-05）；实现未执行**。本文件记录 C-11 在自有 bank/gateway 边界内三件事的**实测结论**；**不实现**主线独占的 R/S 原结算、恢复、确认并发，**不启服务、不跑运行态**（实现步骤仍 **NOT_RUN**）。A 系列继续 BLOCKED，解除项数 0。

依据：主线 1105 接收裁决 `mobile-ai-bank-demo-integration-1101/docs/reviews/Jiuwen-Java高码-外包阶段审核与主线接收裁决-1105.md` §3；`docs/plans/Jiuwen-Java高码-P09执行侧工单-C11C12C13-1105.md` §2/§2.1；`docs/plans/Jiuwen-Java高码-P09确认与取消入口最小契约-1104.md` v3.2 §1 X-2、§4.6。

## 0. 结论

C-11 不是「等主线」的空项：三项已在自有边界内完成只读核查；但**两项结论卡在主线独占边界**。

| # | 事项 | 核查结论 | 边界判定 |
| --- | --- | --- | --- |
| 1 | 落点定位 | 可插入点 = bank 自有接收层（`WorkflowBankChatController` 前置或 `WorkflowInputBoundary.open` 之前）；**不需要改 gateway** | **自有边界可完成接线**（改代码须另行授权，本轮 NOT_RUN） |
| 2 | 凭据复用方案 | 自有边界**没有**可承载「调用者身份」的现成凭据或验证器（仅有服务级 ingest token 与只观测、不验签的 Authorization filter） | **凭据形态/验证器须交主线**；外包只做「读头 → 调验证器 → 注入归属」的接线 |
| 3 | 会话归属来源 | demo 侧 `session_id` 客户端可自报或服务端缺省生成，且**无 owner/caller 字段**；归属数据源不在自有边界 | **交主线**（扩展主线持久域或新立项），不做第二权威写者 |

实现（自有边界内）**NOT_RUN**；三项核查均不代表已实施，也不解除任何 BLOCKED。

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

- **落点**：bank 自有接收层（`WorkflowBankChatController` 前置 filter 或 `WorkflowInputBoundary.open` 之前），**不改 gateway**、不触碰主线独占接收边界。
- **自有边界可完成**：读取调用者凭据 → 调用验证器 → 把 `caller_id`/`session_owner` 注入 `WorkflowRequestContext`；失败即 `401`/`403` 且不进入工具体。
- **不可在自有边界完成**：凭据形态与验证器（§2）、归属数据源（§3）。
- 本轮**只完成定位**，未写任何鉴权代码（NOT_RUN）。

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

- 自有边界**没有可复用的调用者凭据或验证器**；只有「`Authorization` 头」这一**载体约定**可沿用（与 A2A 侧一致），凭据本体与验证逻辑均须主线给出。
- 若凭据需由主线签发或新增信任域 → **命中停止点，交主线**（按《主线接收请求》§4）。
- 外包可做（待凭据定案后，本轮 NOT_RUN）：接收层读取头 → 调验证器 → 注入归属；失败一律 `401`/`403`，不得以 ingest token 或观测 token 代替。
- 风险：复用 ingest token 会把「服务→观测」密钥扩散到「调用者→入口」；复用 deny-all SPI 会把测试策略带上生产。两者均**禁止**。

## 3. 会话归属来源

### 3.1 实测证据（只读）

| # | 事实 | 位置 |
| --- | --- | --- |
| 1 | `sessionId` 由客户端查询串提供，可为空 | `gateway.py` L515 |
| 2 | bank 侧缺省生成 `wfsession-<uuid>`，即会话 id 非客户端权威 | `WorkflowBankChatController.java` L157-158 |
| 3 | 检索 `sessionOwner`、`owner_user`、`userId`、`user_id`、`principal` 于 `demo/mobile-bank-jiuwen-java`：**0 命中** | 全树 grep |
| 4 | leaf 持久域能核 `conversationId`/`parentTaskId` 绑定，但**无 owner/caller 字段** | `adapter/business-result/src/main/java/com/bankdemo/jiuwen/result/BankPendingTransferReader.java` L39-57 |

### 3.2 结论

- 「会话 → 调用者」的**归属数据源不存在于自有边界**：demo 侧既无 owner 字段，也无调用者身份源。
- 可选来源只有：① 主线会话/回执持久域扩展（主线执行侧）；② 新增归属存储（新信任域/新立项）。两者均**不在外包可写边界** → **整体交主线**。
- 外包侧新建归属表会形成**第二个权威写者**并与主线会话域分裂，**不做**。
- 保留约束与负控（不因缺数据源放宽）：归属必须由服务端在会话创建时写入、客户端不可覆盖；`N-11-03`（他人会话 → 403）、`N-11-04`（只带 `session_id` → 401/403）继续有效；不得用「知道 `session_id`」替代归属校验。

## 4. 边界内 vs 交主线

| 事项 | 归属 | 本轮动作 |
| --- | --- | --- |
| 落点定位、凭据清点、归属来源核查 | 外包70（自有边界） | **已完成只读核查**（2026-11-05），结论见 §1–§3 |
| 自有接收层加鉴权/归属校验（落点结论支持） | 外包70 | 只出接线方案，**NOT_RUN**；依赖 §2/§3 定案 |
| 凭据形态、签发与验证器 | 主线（独占信任域） | **交主线**，本仓不做 |
| 会话归属数据源（owner/caller 字段） | 主线执行侧 | **交主线**，本仓不建第二权威写者 |
| gateway 签名/验签、主线接收边界改造 | 主线（独占） | 标「交主线」，本仓不做 |
| R/S 原结算、恢复、确认并发 | 主线（独占） | 本仓不做，只消费稳定接口 |

## 5. 停止点与不做

出现任一即停：① 落点结论指向主线独占接收边界；② 需新增主线密钥/信任域；③ 归属数据源不在自有边界；④ 需实现 R/S 结算/恢复/确认并发；⑤ 需启服务或跑运行态才能继续（本轮不授权）。

**本轮已命中 ② 与 ③**（凭据需主线信任域、归属数据源不在自有边界），故 C-11 实现不启动，按《主线接收请求》§4 移交这两项；落点与接线方案留在本仓备查。

不做：不改主线文件、不私扩密钥、不以观测 token 承担准入、不以 ingest token 冒充调用者凭据、不以「知道 `session_id`」替代归属、不在归属未定前写鉴权代码。

## 6. 执行状态

| 步骤 | 状态 | 说明 |
| --- | --- | --- |
| §1 落点定位 | **已完成（只读核查）** | 落点=bank 自有接收层（controller 前置或 `WorkflowInputBoundary.open` 前）；不改 gateway |
| §2 凭据复用方案 | **已完成（清点）** | 无可复用调用者凭据/验证器；须主线给形态 |
| §3 会话归属来源 | **已完成（定位）** | 自有边界无 owner/caller 字段；数据源交主线 |
| 实现（自有边界内） | NOT_RUN | 依赖凭据与归属定案，未写代码、未启服务 |
| 交主线部分 | 待移交（§2 凭据、§3 归属） | 按《主线接收请求》§4 同格式补页 |

## 7. 与其他文档的关系

- 工单：`docs/plans/Jiuwen-Java高码-P09执行侧工单-C11C12C13-1105.md`（§2/§2.1 引用本文件）。
- 主线：`docs/plans/Jiuwen-Java高码-P09主线接收请求-C12C13与Root裁定出口-1105.md`（C-11 超出边界时按其 §4 移交）。
- 合同：`docs/plans/Jiuwen-Java高码-P09确认与取消入口最小契约-1104.md` v3.2 §4.6、§6.1、§7 C-11′/C-14′。
