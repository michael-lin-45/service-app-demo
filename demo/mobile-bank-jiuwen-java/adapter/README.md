# adapter/ —— 我方代码唯一落点

`upstream/` 只读（详设 79 §2 归属规则）：需要的任何行为差异都写在这里，以包装、子类、
配置或前置中间件实现，升级时整目录替换 `upstream/` 不会与本目录冲突。

阶段② 计划落此的内容（当前**未实现**，不得据此声称已具备）：

| 文件（拟） | 作用 | 设计出处 |
|---|---|---|
| `QueryChunkAdapter` | 上游 `QueryChunk` → 7 类观测事件 | `79 §4` |
| `GraphDefinitionExporter` | 导出 graph definition，缺定义时平台不得画业务路径 | `79 §5` |
| `CardsEmitter` | 前端 cards 直发，不再造 `richParse.ts` 的第二套解析 | `79 §6` |
| `SessionEventSink` | 会话事件投递（`producer=mobile-bank-jiuwen-java-e2e`） | `79 §8` |

## chat-gateway（阶段② 第一刀，进行中）

上游 `QueryChunk` → 前端 `BankEvent` 六类终结态与 cards 直发的适配层（纯标准库，`gateway.py`）。

- 已验证：合同测试 6 组绿（`test/observability/jiuwen_java_bank_chat_gateway_test.py`）；
  上游不可达时只发 `ERROR` + `outcomeReason=UPSTREAM_ERROR` + `[DONE]`，**不发 COMPLETE**（I-4 冒烟实测）。
- **未通过（已知缺陷，下一轮先修这个）**：真流式没做 —— `_read_sse` 用 `resp.read()` 整段读完再翻译，
  响应又带 `Content-Length` 一次性写出 ⇒ 前端拿不到逐字 CHUNK，长会话会挂住。
  改法：逐行迭代上游响应、`Transfer-Encoding: chunked`、每个事件立即 flush；
  并补一条"边到边发"的断言（首事件到达时间早于末事件），防止再退化成缓冲式。
- 边界（`79 §4` owner 规则）：本层只管**事件形状**，不产 span、不写会话事实。
