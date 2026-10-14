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
