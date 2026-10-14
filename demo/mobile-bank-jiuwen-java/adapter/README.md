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

- 已验证：合同测试 **7 组**绿（`test/observability/jiuwen_java_bank_chat_gateway_test.py`）；
  上游不可达时只发 `ERROR` + `outcomeReason=UPSTREAM_ERROR` + `[DONE]`，**不发 COMPLETE**（I-4 冒烟实测）。
- ~~真流式没做~~ **已修并真机复验**：改为逐行消费上游 + 每帧 `write`+`flush` + HTTP/1.0 不带 `Content-Length`；
  合同测试第 7 组钉住时序（"第 2 块产出前第 1 块必须已发出"，先红 `cannot import name 'stream_events'` 后绿）。
  真机 E2E（只起 `balance-agent` 过网关）：3.40s 内依次 `CHUNK`（真实余额）→ `COMPLETE` → `[DONE]`。
  诚实边界：该轮上游只回了一块正文，真机未体现多帧间隔，逐帧时序靠第 7 组断言守住，不宣称"实测到多帧"。
- **对上游只带 `Content-Type`**。实测：多带 `Accept: text/event-stream` 会让叶子改走另一条要求
  `query` 字段的入口，回 `IllegalArgumentException: Input must contain 'query'`；
  去掉该头、与 `scripts/observability/run-jiuwen-java-carrier-bank.ps1` 的传法对齐后才通。
- 边界（`79 §4` owner 规则）：本层只管**事件形状**，不产 span、不写会话事实。
