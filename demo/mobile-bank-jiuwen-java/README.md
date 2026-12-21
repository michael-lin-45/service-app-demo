# demo/mobile-bank-jiuwen-java —— Jiuwen 高码银行业务验收载体

**现役 Workflow Bank** 按 [WP-7 源码构建说明](adapter/owned-sdk/wp7/README.md) 从正式版本源码、受控补丁和本仓扩展构建。下文的历史多服务快照、开发机 Maven 缓存和手工加载扩展方式只用于复现原载体，不能用于现役 Workflow Bank。

**1018 快照记录**：快照已整体升级到VENDOR登记的c2b801fac；下方68f历史目录文字不是当前版本。平台原生protobuf接收器已按79 P-130～143在owned库验收，Collector仍是默认业务通道；旧“protobuf未实现”作废，RAG/HITL/真实业务图不因此完成。原手机UI及真实模型链可运行，完整银行94案仍以当前测试台账为准。

**业务参照实现与可观测验收载体，不是临时样例**（`AGENTS.md` §2.1）。目录名即身份：
本载体的 `system_key` 就是 `mobile-bank-jiuwen-java`，两者不允许出现第二种写法。

设计依据：`docs/specs/observability/design/79-Jiuwen高码银行业务验收载体-开发详细设计-1014.md`
场景归属与判据只在 `79 §10` 那张表里，本文件不复述行集。

## 1. 这个目录是什么

| 子目录 | 归属 | 规矩 |
|---|---|---|
| `upstream/` | 上游快照（`agent-solution@common 68fcb1c31` 的两枚银行业务 demo） | **只读**。任何行为差异一律写在 `adapter/`，升级 = 整目录替换 |
| `adapter/` | 我方代码 | 事件契约适配、图定义导出、cards 直发、会话事件投递 |
| `scenarios/` | 场景脚本与期望清单 | 高码两栈（Java/Python）共用的唯一一份 |
| `upstream-waivers.tsv` | 入库前扫描的逐条豁免台账 | 路径 + 规则 + 理由 + 预期命中数 + 命中行组指纹；数量或内容变化即阻断 |
| `VENDOR.md` | 快照登记 | 机械字段由脚本实测渲染，人只补判定理由 |

## 2. 边界（先说清楚不做什么）

- 不做真实资金交易。转账类场景的终态是"说明不办理"或演示回执，绝不接真实账户。
- 不移植 Spring AI 的 13 意图与 15 个 `GraphConfig`（60-120 人日，解除条件见 `79 §13-Q3`）。
- 不改观测平台的查询语义与授权口径：读侧沿用 `00 §3` I-14 二分口径，
  列表/聚合空值等于授权全集并逐行带 `systemKey`、回显 `applied_systems`；
  详情/深链走对象级授权，越权与不存在同形 404，服务端没有"默认系统"兜底。
- 不把上游代码 fork 成第二真相源。
- protobuf 原生接收器、RAG/HITL 全链路、图定义导出属阶段②③，当前**未实现**；
  未实现一律呈现 `NOT_IMPLEMENTED`，不以 `WAITING_*` 或 0 冒充（I-4）。

## 3. 运行模式分档（I-7：调试态不计生产）

| 档 | 模型 | 用途 | 计入验收的口径 |
|---|---|---|---|
| A | 测试态注入的确定性模型 | 链路形状、契约回归、CI 复跑 | 只证"链路通与身份对"，不得写成"真实模型效果验收通过" |
| B | 真实模型（端点与模型名走环境变量，见 `.env.example`） | 工具调用、多轮澄清、HITL 的真实效果 | 阶段① 第 3/4/5/6 行的判据以这档为准 |

两档证据分开登记，不得互代签。真凭据只放 gitignore 的 `tmp/`（权限 600），
本文件与 `VENDOR.md` 内 0 处可用凭据、0 处真实 IP。

档A运行件为`adapter/testing/deterministic_model.py`；runner显式`-ModelMode A`，默认仍B。
A只起本机回环模型依赖，**不读真实模型凭据**，固定标签bank-fixture-a；当前只支持只读余额场景，
仅调用已有intent_match/query_balance并以真实工具返回值回答，不模拟Java运行时、工具、业务UI或平台。
其run-summary必须显示modelInjected=true及realModelQualityEligible=false，不能用它签真实模型效果。
注入端点不产usage真值，Token缺数不得造数；A不等于关闭上游推理/规划源钩子，不能代签EVT-07。

## 4. 启动顺序

FAST 可靠事件与 SSE 验收请先按[私有副本说明](adapter/fast-intent/README.md)注入适配器。下文直接构建 upstream 的步骤用于示例调试。

前置：共用观测栈已 READY（只读检查，不清库、不 restart 共享栈）

```powershell
pwsh -NoProfile -File scripts/observability/restart-jiuwen-manual-stack.ps1 -Action status
```

1. 取/换快照（含入库前闸门，全部通过才写 `VENDOR.md`）：

```powershell
pwsh -NoProfile -File scripts/observability/snapshot-jiuwen-java-carrier.ps1 -WriteVendor
```

2. 构建上游 demo（JDK17；离线 m2 需已具备 core 0.1.16 / runtime 0.1.3 / ext 0.1.2 / intent-suite 0.1.2）：

```powershell
cd demo/mobile-bank-jiuwen-java/upstream/fast-intent-versatile-routing-demo
mvn -DskipTests package
```

3. **遥测开关一律走程序参数，不走环境变量**（这是 BL-6 的正解，别改回去）：
   `main()` 只把 args 交给父上下文，而三个 L2 子上下文用 `.properties(map).run()` 不带 args。
   若把 `OPENJIUWEN_SERVICE_OTEL_ENABLED=true` 放进环境，L2 会一起继承并在启动期失败
   （ext 的 `otelAgentHandler` 要求 `ExternalSvcAdapterRegistrar`，其唯一提供方被 L2 显式排除），
   而 `HttpServer.create()` 已先绑好端口 ⇒ 表现是"连得上、永不应答"。详见 `79 §13-P-22`。
   另外两条静默坑：`session-events` 必须显式 `enabled=true`；outbox 的键是 `outbox-path`
   （字段 `outboxPath`），写成 `..._OUTBOX` 会静默落回 `~/observability-session-events.db`；
   `service.name` 不设则默认 `edp-agent`，会把载体身份写成别人的服务名（`79 §13-P-23`）。
4. 跑场景（脚本自带就绪判据：**日志出现 `Started FastIntentVersatileDemoApplication` + 端口在听 + 首轮真实应答**，三件齐才算起来；缺一即退出码 1）：

```powershell
pwsh -NoProfile -File scripts/observability/run-jiuwen-java-carrier.ps1 -Scenario balance
```

   实测形态（档 B，当次模型 `qwen3.8-27b`，**10-16 起现行基线换成 `qwen3.7-flash`**，见详设 79 §9 与 §13-P-89）：turn1 返回 `state=input_required`（"尾号 1234 还是 5678"），
   turn2 返回"尾号为5678的卡余额为200元（模拟）"，同 `conversation_id`，11-19s/轮。
5. 平台侧对账（**这一步才决定能不能签收**）：

```powershell
python -X utf8 test/observability/jiuwen_java_carrier_reconciliation.py --base http://127.0.0.1:9090 --session <run-summary 里的 sessionId>
```

6. 平台侧按 `system = mobile-bank-jiuwen-java` 核会话回放、Trace 树/瀑布、日志 `session.id` 与指标卡。
   当前状态：**`balance-agent` 单服务已闭环**（2026-10-14 实测对账 4/4 PASS，证据
   `tmp/test/otel-sink/recon-123732.json`）；`obs_system` 与 producer 已登记
   （`test/observability/fixtures/mobile-bank-jiuwen-java-systems.sql`，由栈脚本在 READY 后幂等导入）。
   **入口 `intent-bank-router` 与 transfer 续接场景仍未起**，故仍不签收 EVT/GRF 与 SCT 多数行。

### Workflow-bank 接入令牌

需要平台地址、现役账号引用或新隔离实例的接收方式时，先看[平台接入与联调](../../observability/backend/README.md#本机平台接入与联调)。

使用 `adapter/workflow-bank` 运行当前 Java 高码载体时，平台写入凭据按[仓库启动说明](../../README.md#3-接入令牌启动前必须有)取用。先核目标平台地址及 `mobile-bank-jiuwen-java` 系统、`mobile-bank-jiuwen-java-workflow` 生产者已注册，再启用 `workflow.bank.owner-registered`。

- 会话 outbox 把 `WORKFLOW_BANK_INGEST_TOKEN`（`workflow.bank.ingest-token`）作为 Bearer 值，发送到 `workflow.bank.platform-base-url` 下的 `/api/v1/sessions/events`。平台端配对应的 `OBS_INGEST_TOKEN`。
- Trace 经 Collector 时，银行使用该轮 Collector 地址，Collector 向目标平台转发 OTLP 时取其进程的 `OBS_INGEST_TOKEN`。银行直接向同一平台发 OTLP 时，将对应值注入发射进程，并按实际协议配置出口。
- [WP-9 安装包](../../scripts/deploy/demo-mobile-bank/README.md) 启用 `workflow.bank.products.local=true`，推荐、向量检索和精排都在 Jiuwen 进程内执行。仅旧版显式绑定共享接口时使用 `WORKFLOW_BANK_SHARED_RAG_TOKEN`。模型凭据与平台采集凭据独立。

## 4.1 bank demo（多进程形态）的启动规矩 —— 必须"炸开 fat jar + 显式类路径"

```powershell
# 只起 balance-agent 一个进程（BL-7 最小闭环），trace + 会话事件两腿都开
pwsh -NoProfile -File scripts/observability/run-jiuwen-java-carrier-bank.ps1 -BalanceOnly
```

三条不可省规矩，全部是实测踩出来的（详设 §13-P-25/P-24/P-26）：

1. **不能 `java -jar`**。bank demo 的**五个叶子服务**（balance / transfer / wealth-advisor / wealth-purchase / general-assistant）的 fat jar 里**没有我方 ext**
   （`BOOT-INF/lib` 缺 `agent-service-adapters-agentcore-ext`），OTel 自动配置连候选都进不去，
   表现是"服务全对、一条遥测都不发"。脚本的做法是炸开 jar 后
   `-cp BOOT-INF/classes;BOOT-INF/lib/*;` **按服务只补缺失的** ext 件（agentcore-ext / spec-ext / tool-guardrail，入口 `intent-agent-runtime` 的 jar 内本来就有 agentcore-ext，不再追加第二份；
   取自本地 m2；构建：`cd D:/GitHub/agent-solution/common/agent-runtime-ext-java; mvn -o -B -DskipTests install`），
   主类取 manifest 的 `Start-Class`。`upstream/` 一个字节不改。
   **`-Dloader.path` 不是替代品**：Spring Boot 4.0.7 下实测系统属性设上了但堆里 0 个 ext 类、
   条件评估报告零 Otel 候选，别写进手册。
2. **应答后要留导出批窗口**（默认 `-FlushWaitSec 45`）。ext 用 `BatchSpanProcessor`，
   实测首批 `POST /v1/traces` 落在应答后约 5-7s；一拿到应答就停进程会把整批导出截掉
   （12:07 那轮就是这么白跑一次，别拿它当证据）。
3. **会话事件腿的 ingest token 是硬依赖**。缺 token 且 `session-events.enabled=true` 会让应用
   启动期直接炸（`JavaSessionEventProperties.validate`）。token 只从 gitignore 的
   `tmp/test/jiuwen-manual-durable/ingest.local.txt` 读、只经环境变量注入；
   脚本缺 token 就退出，不静默关掉这条腿（关了就是假绿）。确只要 trace 腿时显式传 `-NoSessionEvents`，
   此时 SCT/EVT 组不得据该轮签收。

到达判据分**两级**（未登记时业务读路径一行都查不到，"先证明到达再登记"因此不可执行）：

| 级 | 何时用 | 出口 | 能证明什么 |
|---|---|---|---|
| 预登记 | 登记 `obs_system` 之前 | ① `GET /api/v1/traces/debug/span-stats`（唯一不带 `system_key` 谓词的读路径，需 `OBS_ADMIN_DIAGNOSTICS`）；② 只读 SQL 打在 trace 存储上：`SELECT service_name, COUNT(*) FROM spans WHERE service_name IN ('balance-agent') AND start_time BETWEEN <起点> AND <终点> GROUP BY service_name` | span 确实落库（serviceName/opName/traceId 可见），归属仍为 `UNKNOWN`。★ 两条方向不对称：**样本/SQL 命中能证"有"，样本未命中不能证"无"**——span-stats 只取近 7 天根 span 前 100 条，本机有 15103 条在刷，载体的行会被挤出样本；否定性结论一律以 spans 表 SQL 为准 |
| 登记后 | fixture 导入之后 | `test/observability/jiuwen_java_carrier_reconciliation.py` 四条断言 | 可归属、可按 sessionId 查、详情有业务 span |

两级都过才算载体到达；单独一级绿不得签收。

另三条实测坑（都写进详设 §13-P-28/P-30/P-33，别再踩）：

- **`UNKNOWN` 不是谁登记的系统键**，是平台自己写的兜底值（`SystemResolution.UNKNOWN`；
  `MetricRejectionLedger:67` 把空 systemKey 落成 `UNKNOWN`）。载体侧从未生成过它。
- **不要用 `obs_metric_rejection` 的行数冒充 trace 到达证据**：那张表记的是**指标键被拒**
  （实测里面是 `openjiuwen.trace.id` / `openjiuwen.status` 这类属性键名），与 trace 是否落库是两件事。
- **`/api/v1/traces` 的会话收窄参数名是 `sessionId`**，写成 `sessionKeyword` 不报错但等于没收窄，
  在 43 万行的表上会把请求拖到超时（实测踩过）。

## 5. 身份契约（实测的服务名，登记前以 runtime 实测为准）

`producer` 映射按 demo 实际 `service.name` 登记，**宁缺不造**；未登记的生产者一律落 `UNKNOWN` 并进台账。

| 来源 | `spring.application.name` 实测值 |
|---|---|
| `bank-intent-acceptance-demo` 六服务 | `intent-bank-router`、`balance-agent`、`transfer-agent`、`wealth-advisor-agent`、`wealth-purchase-agent`、`general-assistant-agent` |
| `fast-intent-versatile-routing-demo` | 代码里按 `"fast-" + target` 生成，target 实测为 `balance` / `transfer` / `hotel` |
| 本方 adapter `adapter/workflow-bank` | `mobile-bank-jiuwen-java-workflow`（`WorkflowBankApplication.PRODUCER`，同时是 OTLP 资源属性 `service.name` 与会话 producer） |

上游 demo **默认不产业务遥测**：必须显式打开 `openjiuwen.service.otel.enabled=true` 并给出 OTLP 端点，
否则"跑通了"但没有可观测证据。版本配对与依赖实测值见 `VENDOR.md` §2。

## 6. 已知未完项

| 项 | 状态 | 出处 |
|---|---|---|
| **Java 载体遥测 0 条到达平台** | **已解（2026-10-14 三次实跑）**：真因是 bank demo 的 fat jar 不含我方 ext（依赖缺失），不是 ext 缺陷也不是 Collector/协议；改"炸开 + 显式类路径"后 `balance-agent` 单服务对账 4/4 PASS。未动 `upstream/` 与我方 ext 任何代码 | `79 §13-P-25/P-28/P-29`、测试方案 §8-BL-7 |
| 入口路由 `intent-bank-router` 与 transfer 续接场景 | **未跑**（评审门槛：balance 闭环后才单测入口；现已闭环，属下一步） | 阶段① 矩阵第 4-6 行，EVT/GRF/SCT 多数行仍 `NOT_RUN` |
| 18203-18205 三个财富/助理服务 | 未起、**未登记**（`resource_service_names` 只登实测名字：三个上游 agent-id + 本方 adapter 的 `mobile-bank-jiuwen-java-workflow`，I-1 宁缺不造） | `test/observability/fixtures/mobile-bank-jiuwen-java-systems.sql` 注释 |
| `QueryChunk → StreamChunk` 适配器 | 未做（阶段②） | `79 §4` |
| graph definition 导出 | 未做（阶段②），无定义时页面不得画业务路径 | `79 §5` |
| 前端只读 `system_key` 徽标与 cards 直发 | 未做（阶段②） | `79 §6` |
| protobuf OTLP 接收器 | 未做（阶段③），阈值已定 8 MiB / 2000 span / 10s/30s | `79 §7` |
| `upsertSession` 仍按裸 sessionId 写 | 遗留 L-9 残项，与本载体无关但会影响多系统同名会话并存 | `docs/tests/observability/openJiuwen七仓AI业务可观测整合-B1施工验证报告-0930.md` |
