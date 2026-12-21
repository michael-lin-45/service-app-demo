# adapter/ —— 我方代码唯一落点

现役 Workflow Bank 按 [WP-7 源码构建说明](owned-sdk/wp7/README.md) 操作。聚合入口为本目录 pom.xml。bank-tools 只读取上游 BankTools.java，genai-metrics、business-result、workflow-bank 在同次 Maven 构建中打包。不要单独构建 workflow-bank/pom.xml 或向缓存安装旧的 business-result。

[早期 Root 服务](../../../docs/source-reference.md)（原仓 `demo/mobile-bank-jiuwen-java/adapter/legacy-root/README.md`） 与下文的历史兼容载体不属于 WP-7 现役入口。旧交付清单只用于追溯。现役双栈不能混用旧版 SDK、旧银行 JAR 或手工补入的 class。

## 历史兼容载体

1018兼容线已选完整c2b801fac，Core0.1.16/Runtime0.1.3不变；构建及来源详施工报告§9。上游只读，不在`upstream/`跑会生成日志/target的验收构建；测试判据补正在`testing/`，仅应用owned构建副本，原版失败证据保留。不是原生业务已全过：当前模型配额不足，成功业务仍待。

本机新兼容制品启动必须显式传`-BankBuildProof`与匹配的`-RerankerSnapshotReport`，否则脚本保留旧target语义，不会自动替你选最新jar。指纹冻结在`docs/tests/observability/evidence/jiuwen-bank-compatible-1018/expected-ext-manifest.json`；旧四枚未覆盖，新组合3旧+1新。当前隔离构建目录仍是本轮本机证据目录，不是可随仓分发的二进制交付。

```powershell
pwsh -NoProfile -File scripts/observability/run-jiuwen-java-carrier-bank.ps1 -Only balance-agent -PortOffset 400 -RerankerPort 18199 -M2Repo D:/GitHub/mobile-ai-bank-demo/tmp/test/jiuwen-bank-closure-20261017150503/q12-intent-closure/repository -BankBuildProof docs/tests/observability/evidence/jiuwen-bank-compatible-1018/build-proof.json -RerankerSnapshotReport tmp/test/jiuwen-carrier-snapshot/20261018-085206/snapshot-report.json -Keep
```

本轮临时18601/18199以及手机UI5174/网关18302已回收，统一观测平台9090/8765和旧服务未改。上述直连只证明兼容最小链，不能用于多进程委托：既有`-PortOffset`只偏移监听口，remote-agents目标未同步，后续扩展credit/debit/入口前必须补端口映射并做旧服务不被命中的反向测试。配额恢复后再按新闭包批验，不把ERROR腿记成余额成功。网关现已按上游结构化`result_type=error`发唯一ERROR/UPSTREAM_ERROR，不从文案推断。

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

1018运行身份补充：启动`chat-gateway/gateway.py`时显式加`--system-key mobile-bank-jiuwen-java`
（或服务端`OBS_SYSTEM_KEY`）。`GET /api/bank/runtime-info`仅回部署配置，响应`Cache-Control: no-store`，
不接受请求头或query覆盖。手机UI只读显示该值；配置缺失、UNKNOWN、非法或请求失败时显示“归属未确认”，
不假设mbank-demo，不赋予权限，不往原业务POST添加systemKey或traceId。
现有已启动的旧网关不会自动热更新，须重新部署；18302/5174是本次自有测试入口，不是新增产品端口。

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
