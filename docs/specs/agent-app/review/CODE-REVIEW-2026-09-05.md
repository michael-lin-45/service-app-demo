# 代码重构及审核报告

> **审查范围**：`D:\GitHub\mobile-ai-bank-demo`（后端 Spring Boot，175 个主源码文件 + `src/main/resources`）与 `D:\GitHub\mobile-ai-bank-ui`（前端 Vite+React18+TS，31 个源文件）
> **审查日期**：2026-09-05
> **纪律**：**只列问题与修改方案，未修改任何代码**
> **方法**：全量 `git ls-files` → 分目录精读 → Grep 交叉验证（排除注释/字符串误命中）→ 关键结论由主审逐条读源码复核

---

## 〇、结论总览

| 级别 | 后端 | 前端 | 合计 | 定义 |
|---|---|---|---|---|
| **P0** | 4 | 3 | **7** | 会导致功能错误 / 崩溃 / 安全漏洞 / 数据不一致，必须立即修 |
| **P1** | 10 | 11 | **21** | 高风险，特定路径下必触发，应排入本迭代 |
| **P2** | 12 | 24 | **36** | 规范、可维护性、架构债，可分批清理 |
| 硬编码 mock | 12 处 | 30+ 处 | **42+** | 主人明确要求列举，见第四章 |
| 死代码 | 20 处 | 12 处 | **32** | 见第五章 |

**最严重的三件事**（如果只做三件事，做这三件）：
1. 后端 `ExecuteScriptTool` / `ExecuteScriptStatefulTool` / `ScriptExecutor` 把 **LLM 可控字符串**交给 `cmd /c` 执行 → **完整 RCE 链路**（用户自然语言 → 大模型 → 工具 → shell）。
2. 后端 `routing.UNSUPPORTED` 领域**完全失效**（yml 缩进错位 + 属性类缺字段 + `normalizeDomain` 降级三处叠加），"我要贷款"会走闲聊模型自由作答。
3. 前端 `api.ts:160` 的 `payload.includes('DONE')` 是**子串匹配兜底**，一旦命中就终止整个 SSE 流并静默丢弃后续所有事件。

---

## 一、P0 必修缺陷

### P0-1【后端 / 安全】脚本执行工具命令注入 → RCE

**两条独立链路，同一模式。**

**链路 A** — `src/main/java/com/mobileagent/app/tools/ExecuteScriptTool.java:74-88`
```java
String trimmed = command.trim();                                   // ← 来自 LLM 工具入参
if (!trimmed.startsWith("python ") && !trimmed.startsWith("python3 ")) { ... }   // 76：只校验前缀
String[] parts = trimmed.split("\\s+", 3);
String scriptPath = parts.length > 1 ? parts[1] : "";
if (!scriptPath.replace('\\','/').contains("scripts/")) { ... }     // 83：只校验第二个 token
ProcessBuilder pb = new ProcessBuilder("cmd", "/c", trimmed);       // 88：整串交给 cmd 重新解析
```
注册点：`orchestration/OrchAgentConfig.java:308` — `allTools.add(new ExecuteScriptTool(...))`，**所有 SKILL 类 agent 都带**。

**链路 B** — `tools/ExecuteScriptStatefulTool.java:90-110` 完全相同的前缀校验，然后 `:110` 委托给 `workflow/ScriptExecutor.java:39-42`：
```java
ProcessBuilder pb = new ProcessBuilder("cmd", "/c", "python", scriptPath);
for (String arg : args) { pb.command().add(arg); }   // ← args 含 LLM 从用户输入抽取的 fundName
```
注册点：`workflow/WealthPurchaseGraphConfig.java:168`。调用点 `WealthPurchaseGraphConfig.java:465-467` 传入 `--fund-name <用户自由文本>`。

**为什么防不住**：两道"安全检查"只校验前缀和路径子串，而 `cmd.exe` 会**重新解析整条命令行**。以下全部通过校验：
- `python scripts/a.py & whoami`
- `python scripts/a.py && type config\application-local.yml`（读本地凭据）
- `python scripts/../../../../Windows/System32/calc.exe`
- 链路 B：`--fund-name "x & calc"`（参数位置注入）

**完整攻击链**：用户自然语言 → ReactAgent → `execute_script` 工具 → `cmd /c` → 任意命令。**中间无任何人工确认。**

**建议修改方案**（推荐方案 1）：
1. **去掉 shell，改用 argv 白名单**：
   ```java
   private static final Set<String> ALLOWED = Set.of("scripts/market_insight.py",
       "scripts/wealth/FUND_PURCHASE/fund_purchase.py");
   if (!ALLOWED.contains(normalize(scriptPath))) return "错误：脚本不在白名单";
   ProcessBuilder pb = new ProcessBuilder(List.of(PYTHON_EXE, resolveUnder(projectRoot, scriptPath),
                                                  "--action", action, ...));  // List 构造不经 shell
   ```
2. 若必须保留 `cmd`：对 `trimmed` 做**全量正则白名单** `^python3?\s+[A-Za-z0-9_/.\-]+\.py(\s+--[a-z\-]+\s+[\w\u4e00-\u9fa5]+)*$`，并显式拒绝含 `&|^|;<>()"'`。
3. 若 SKILL 目录里没有任何 SKILL.md 要求调用 `execute_script`，**直接下线这两个工具**（最小风险）。

**附带问题**：两个类功能高度重叠（`ExecuteScriptTool` 自建进程 + `ExecuteScriptStatefulTool` 委托 `ScriptExecutor`），属复制粘贴变体，应合并为一个。

---

### P0-2【后端 / 资源】脚本执行超时形同虚设，线程可永久挂死

**证据 A** — `workflow/ScriptExecutor.java:52-66`
```java
try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), UTF_8))) {
    String line;
    while ((line = reader.readLine()) != null) {     // 56：阻塞到进程关闭 stdout，无超时
        output.append(line).append("\n");
    }
}
boolean finished = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);   // 61：此时进程已退出，恒为 true
if (!finished) { process.destroyForcibly(); ... }                        // 62-66：死代码
```
**证据 B** — `tools/ExecuteScriptTool.java:95-108` 同一模式的复制品。

**后果**：只要子进程不关闭 stdout（Python 死循环、`input()` 阻塞、脚本 hang 在外部 HTTP），`readLine()` **永久阻塞**。`TIMEOUT_SECONDS=30` 与 `destroyForcibly()` 永远不会执行。一个请求吃掉一个线程直到 JVM 重启。

**建议修改方案**（最小改动）：
```java
boolean finished = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);   // ① 先等
if (!finished) { process.destroyForcibly(); return ScriptResult.error("TIMEOUT", "脚本执行超时"); }
String rawOutput;
try (BufferedReader r = ...) { rawOutput = r.lines().collect(joining("\n")); }  // ② 再读（流已 EOF）
```
更稳妥：读流放独立线程 + `ExecutorService` + `Future.get(30, SECONDS)`，`cancel(true)` 后 `destroyForcibly()`（避免管道缓冲区打满死锁）。

---

### P0-3【后端 / 逻辑 + 配置】`UNSUPPORTED` 领域完全失效（三处叠加）

**证据 1 — yml 缩进错位** `src/main/resources/application.yml:250-261`
```yaml
  domains:                       # 250（2 空格）
    TRANSFER:                    # 251（4 空格）
      ...
    WEALTH:
      ...
  UNSUPPORTED:                   # 260（2 空格 — 与 domains 同级，不是它的子键！）
    keywords: ["贷款", "信用卡", "活动", "积分", "开户", "挂失", "存款", "理赔", "退保"]
```

**证据 2 — 属性类无对应字段** `data/SubGraphProperties.java:22-37`
```java
@ConfigurationProperties(prefix = "routing")
public class SubGraphProperties {
    private List<SubGraphConfigProps> intents = new ArrayList<>();
    private List<SubGraphGroupProps> intentGroups = new ArrayList<>();
    private Map<String, DomainProps> domains = new LinkedHashMap<>();
    private DeterministicProps deterministic = new DeterministicProps();
    // ← 没有 unsupported 字段
}
```

**证据 3 — 关键词表恒不含 UNSUPPORTED** `router/domain/DomainRouter.java:75-79`
```java
for (var entry : routingProperties.getDomains().entrySet()) {   // 只有 TRANSFER/BILL/WEALTH
    keywords.put(entry.getKey(), new HashSet<>(entry.getValue().getKeywords()));
}
```

**证据 4 — 连锁降级** `DomainRouter.java:220-222 / 368-374`
```java
Set<String> unsupportedKw = domainKeywords.get(UNSUPPORTED_DOMAIN);          // 221：恒为 null
if (unsupportedKw != null && containsAny(input, unsupportedKw)) return ...;  // 永不命中
...
private String normalizeDomain(String domain) {
    String upper = domain.toUpperCase();                 // 370：无 Locale.ROOT
    if (domainKeywords.containsKey(upper)) return upper; // 371：不含 UNSUPPORTED
    if (ORCHESTRATION_DOMAIN.equals(upper)) return upper;
    return "CHAT";                                       // 373：LLM 返回 UNSUPPORTED 也被降级为 CHAT
}
```

**实际后果**：提示词（`prompts/l0-domain.st:121`、`l0-domain-rules.st:110`）明确要求 LLM 对「贷款/信用卡/挂失/存款」输出 `domain=UNSUPPORTED`，但 373 行把它降级成 `CHAT`。用户问「我要贷款」→ 走闲聊模型自由作答，而不是"该功能暂不支持"。
下游 `BankController.java:254-258` 的 `domainResult.isUnsupported()` 分支、`DomainRouter.extractUnsupportedFeature()`（268-276）**整条链路从未被触发**，是死分支。

**同源扩散**：`application - Copy.yml:242`、`application--讯飞.yml:262` 同样错位（复制粘贴扩散，非笔误）。

**建议修改方案**：
1. `application.yml`：把 260-261 行缩进改为 **4 空格**，移到 `domains:` 之下与 `TRANSFER/BILL/WEALTH` 同级。
2. `DomainRouter.normalizeDomain` 在 `:371` 之前插入一行（这样即使 yml 再出问题，LLM 路径也不受影响）：
   ```java
   if (UNSUPPORTED_DOMAIN.equals(upper)) return UNSUPPORTED_DOMAIN;
   ```
3. `DomainRouter.java:370` 改为 `domain.toUpperCase(Locale.ROOT)`（土耳其语 locale 下 `i` 会变 `İ`）。
4. 顺手修 `application - Copy.yml` / `application--讯飞.yml` 两处副本，或按清理清单把这两个副本下线。

---

### P0-4【前端 / 逻辑】`includes('DONE')` 子串兜底会提前终止流并静默丢弃后续事件

**证据** `mobile-ai-bank-ui/src/lib/api.ts:155-164`
```ts
try {
  const event = JSON.parse(payload) as BankEvent
  ...
  return
} catch { /* 不是 JSON */ }

// 3. 退路：如果内容含 DONE 关键字，当作流结束
if (payload.includes('DONE')) {          // 160：子串匹配，不是相等匹配！
  console.log('[SSE] → onDone (fallback DONE)')
  callbacks.onDone()                     // 161
  return
}
```
配合 `api.ts:29-45` 的守卫：
```ts
let terminated = false
onEvent: (event) => { if (!terminated) callbacks.onEvent(event) },
onDone:  () => { if (terminated) return; terminated = true; callbacks.onDone() },
```

**后果**：任何未通过 `JSON.parse` 的片段里出现大写 `DONE` 子串——后端日志行、错误堆栈、跨 chunk 截断的 JSON、甚至 Markdown 正文里的「状态：DONE」——都会立刻把 `terminated` 置 true。**之后所有 CHUNK / COMPLETE 全部被静默丢弃**，用户看到一段被截断且**无任何报错**的回答。

**建议修改方案**：
1. **删除 `:159-164` 整段**。
2. 结束判定收敛为唯一条件 `DONE_PATTERN.test(payload)`（`config.ts:12` 的 `/^\[\s*DONE\s*\]$/` 已能匹配 `[DONE]` 与 `[\n    DONE\n]`）。
3. 既然 `DONE_PATTERN` 已覆盖，`:143` 里 `payload === '[DONE]' || payload === '[\n    DONE\n]'` 两个子句也可一并删除。
4. 补一条回归测试：喂 `data: {"content":"状态 DONE"}`（畸形 JSON），断言 **不** 触发 `onDone`。

---

### P0-5【前端 / 逻辑】切换 sessionId 既不重置会话，也不取消在途 SSE

**证据** `mobile-ai-bank-ui/src/App.tsx:118-121`
```tsx
onConfirm={(id) => {
  setSessionId(id)
  setShowSessionDialog(false)
}}
```
`useChat` 的 `messages` / `turns` 完全保留，`abortRef.current` 未 abort。

**后果**：用户在流式回答过程中切换 sessionId 时——旧会话的 CHUNK 继续写入 `messages`，而后续请求带的是新 `sessionId`；调试面板 `turns` 混入两个会话的轮次，并被 `useChat.ts:62` 持久化到同一个 `mb_debug_logs` key，事后无法区分。

**建议修改方案**：
```tsx
onConfirm={(id) => {
  chat.abort()   // 先取消在途请求
  chat.reset()   // 再清空 messages/turns（reset 内已含 abort，见 useChat.ts:78-89）
  setSessionId(id)
  setShowSessionDialog(false)
}}
```
若主人期望的是"多会话并存"而非"清空"，则需要改为 `Map<sessionId, ChatMessage[]>` 的会话仓库 —— 见第九章开放问题 Q1。

---

### P0-6【前端 / 并发】`answerQuestion` 闭包捕获过期的 `sendMessageInternal`

**证据** `mobile-ai-bank-ui/src/hooks/useChat.ts:479-492`
```ts
const answerQuestion = useCallback(
  (answer: string, sessionId: string) => { ...; sendMessageInternal(answer, sessionId) },
  [pendingQuestion],              // ← 依赖数组未包含 sendMessageInternal
)
```
而 `sendMessageInternal` 的依赖是 `[isStreaming, handleEvent, handleDone, handleError, finishClientTurn]`（`useChat.ts:565`），会随 `isStreaming` 变化重建。

**后果**：`answerQuestion` 只在 `pendingQuestion` 变化时重建，手里握的是**某一个旧渲染的 `sendMessageInternal`**，其 `isStreaming` 是快照值，导致 `useChat.ts:503-506` 的 abort 分支时灵时不灵：
```ts
if (isStreaming) { abortRef.current?.abort(); finishClientTurn('cancelled') }
```
一旦未生效，旧流的 `reader` 仍在跑 → **两条流同时向 `setMessages` 追加** → 消息错序、占位气泡残留。

**建议修改方案**：用 ref 固定最新引用，彻底消除过期闭包：
```ts
const sendRef = useRef(sendMessageInternal)
useEffect(() => { sendRef.current = sendMessageInternal })
const answerQuestion = useCallback((answer, sessionId) => {
  ...; sendRef.current(answer, sessionId)
}, [pendingQuestion])
```

---

### P0-7【后端 / 并发】`AgentSpanContext` ThreadLocal 泄漏 → 跨请求串标 + span 悬挂

**证据** `controller/BankController.java:122-128`
```java
Flux<StreamChunk> source = isForceErrorTurn(userInput)
        ? Flux.just(StreamChunk.error(...))
        : Flux.defer(() -> {
            AgentSpanContext.set("L0", "BankController", null, sessionId, userId);   // 125：set
            return buildChatPipeline(sessionId, userInput, userId);
        })                                                                            // ← 无 doFinally(clear)
        .subscribeOn(Schedulers.boundedElastic());
```

**交叉验证**（Grep 全量 `AgentSpanContext`）：
| 位置 | 操作 |
|---|---|
| `BankController.java:125` | `set` — **无配对 clear** |
| `router/domain/DomainRouter.java:126` | `setWithHeldSpan` — **无配对 clear** |
| `router/subgraph/SubGraphRouter.java:75` | `setWithHeldSpan` — **无配对 clear** |
| `router/subgraph/ContextRouter.java:87` | `setWithHeldSpan` — **无配对 clear** |
| `domain/ChatService.java:71` | `set` |
| `domain/ChatService.java:76` | `clear` ✅ **唯一一处** |

**后果链**：
1. `set()` 在 `boundedElastic` 线程写入 ThreadLocal，请求结束不 `remove()`；
2. 该线程被下一请求复用时，`ObsChatModel.resolve()`（`ObsChatModel.java:591`）读到**上一个请求的**上下文；
3. `rc.spanCtx.isHoldSpan()` 为 `true` → `ObsChatModel.java:154` `held=true` → 新 span 挂到旧 ctx 且**不自动 end**；
4. 新请求大多不走 `commitIntent` → **span 永久不 end**，同时被打上旧请求的 `sessionId`/`intent`/`userId`。

这正是 `ObsChatModel.java:236` 注释里已识别过的「traceId 跨请求泄漏」的同类问题，只是换了个入口。

**建议修改方案**：
```java
: Flux.defer(() -> {
    AgentSpanContext.set("L0", "BankController", null, sessionId, userId);
    return buildChatPipeline(sessionId, userInput, userId)
        .doFinally(signal -> AgentSpanContext.clear());   // ← 增加此行
})
```
并把 `DomainRouter:126`、`SubGraphRouter:75`、`ContextRouter:87` 三处的 `catch` 分支与正常出口也补上 `clear()`。

---

## 二、P1 高风险

### 后端部分

| # | 问题 | 位置 | 建议 |
|---|---|---|---|
| P1-1 | **耗时类指标在观测后端恒为 0**。`ObsChatModel.java:337-342` 自己写明"必须用 `publishPercentileHistogram(true)` 而非 `publishPercentiles(...)`，否则导出为 OTLP Summary，后端 OtlpParser 只解析 Histogram/Sum/Gauge，TTFT 永远为 0"，但 `ObservabilityMetrics.java` **8 处**全部只有 `publishPercentiles`（行 104/147/187/203/210/250/269/314/616）。正确示范在 `MetricsRegistry.java:87`、`ObsChatModel.java:469`、`MicrometerMetricRecorder.java:116/131` | `observability/ObservabilityMetrics.java` | 新增私有工厂 `private Timer timer(name, tags)`，统一改用 `.publishPercentileHistogram(true).publishPercentiles(0.5,0.75,0.9,0.95,0.99)`，8 处全部替换。受影响：`agent.workflow.execution.duration`、`agent.tool.call.duration`、所有 `stopTimer(...)` |
| P1-2 | **`SseOutputAdapter.toJson` 空流 500**。`pipeline.filter(...).last().map(...).block()`，空流时 `.last()` 抛 `NoSuchElementException("Source was empty")`，无 `onErrorResume`/`defaultIfEmpty` | `infrastructure/SseOutputAdapter.java:180-188` | 改为 `.last(StreamChunk.complete("ORCHESTRATION",""))` 或 `.switchIfEmpty(Mono.just(StreamChunk.error("无有效响应")))`，并在 `.block()` 前加 `.onErrorResume(...)` |
| P1-3 | **`GraphRunner` 在 WAITING_USER 时不产生终结 chunk**。`extractFinalResult` 在检测到 `waitingQuestion` 时 `return null`（`:251`），导致整条 Flux 无 COMPLETE/INTERRUPTED。SSE 模式只发 `[DONE]` → `BankController.AssistantAccumulator` 从未收到 terminal → 误记为 `recordSessionAbandoned()`、对话历史不落库；JSON 模式直接触发 P1-2 的 500 | `orchestration/GraphRunner.java:238-252` | `:251` 改为 `return StreamChunk.interrupted("ORCHESTRATION", waitingQuestion);`；并修正 `:247` 注释（真正的 INTERRUPTED 由 `StepLifecycleEventEmitter.emitStepInterrupted` 发出，不是 `OrchestrationLifecycleListener`——后者只有 log） |
| P1-4 | **`ensureSession` 返回 null，调用方不判空直接解引用** | `memory/MemorySessionStateStoreAdapter.java:433-441` / `70-79` | 改为 `if (!(state instanceof MemorySessionState mss)) throw new IllegalStateException("Unsupported session state type: " + ...)`，快速失败优于 NPE |
| P1-5 | **会话状态全局锁 + 非原子 RMW**。`updateDomainState` 用实例级 `synchronized`（Facade 单例 → 所有 sessionId 串行），而 `getDomainState` 不加锁；调用方 `MultiSubAgentDomainService:166-179 / 217` 先无锁读、直接 `removeIf` 改共享对象、再上锁写 → RMW 仍非原子 | `MemorySessionStateStoreAdapter.java:181-184`、`MultiSubAgentDomainService.java:166-179/217` | ① 删掉 `synchronized`；② 改为按 session 粒度锁，或把整个 RMW 收进 store（新增 `<T> T updateDomainState(sid, key, Function<DomainState,T>)`）；③ `getAllOwnSuspended` 的 `removeIf` 移进一次 `updateDomainState` 内完成 |
| P1-6 | **`StepResultSinkRegistry` sink 泄漏**。`register()` 在**装配期**执行（不在 `Flux.defer` 内），`unregister()` 只在流正常 concat 到末尾时执行；未订阅 / 中途 cancel 时 entry 永不移除，每个泄漏的编排保留 1024 个 `StreamChunk` 强引用。且 `register()` 覆盖旧 sink 时不 complete | `orchestration/StepResultSinkRegistry.java:33-50`、`GraphRunner.java:119/132` | `register()` 里 `Sinks.Many prev = sinks.put(...); if (prev != null) prev.tryEmitComplete();`；把 `GraphRunner` 的注册/注销都移进 `Flux.defer`，用 `.doFinally(sig -> unregister(threadId))` 覆盖 cancel/error/complete |
| P1-7 | **「无终结 chunk」被误判为超时并触发误取消**。`resultFlux.filter(isTerminal).last().block(timeout)` 空流抛异常，`catch (Exception e)` 一律 `return BridgeResult.timeout(...)`，随后 `L2GraphTool:143` 调 `cancelGraph` **强制终止本已完成的子图**并清空 WAITING 状态，用户收到"操作超时，请稍后重试" | `orchestration/tool/L2GraphTool.java:263-273`、`138-152` | `.last()` 改为 `.last(null)`，判空后返回 `BridgeResult.success(WorkflowOutput.completed(...))`；`catch` 收窄为只捕获 `TimeoutException` / `IllegalStateException("Timeout on blocking read")` |
| P1-8 | **`StreamingModelInterceptor.hasSeenToolCallInCurrentLoop` 是 ReactAgent 单例上的可变字段**，跨所有会话共享；写入 2 处（`:137`/`:249`）、**读取 0 处**，且永不复位 → 死状态 + 潜在数据竞争 | `orchestration/interceptor/StreamingModelInterceptor.java:67/137/249` | 直接删除字段与两处赋值；将来确需按 ReactAgent 循环跟踪时改用 `ModelRequest.getContext()` per-run 容器或 ThreadLocal |
| P1-9 | **OTel 属性脱敏口径不一致**。`ObsChatModel.java:549-550` 写 `session.id`/`user.id` **原文**（高基数 + PII），`:551-552` 又写 `session.id.token`/`user.id.token` 脱敏值；而同项目 `DomainRouter.java:348` 只写 token 版本，`SessionBridge.java:151` 只写 `user_id_token` | `observability/ObsChatModel.java:546-552` | 删除 `:549-550` 两行，只保留 token 版本；若后端确需原文，改为显式开关（复用 `observability.trace.include-prompt` 的治理模式），默认关闭 |
| P1-10 | **日志打印敏感原文（INFO 级）**。注：`RedactingLogFilter` 只能 DENY 命中策略的整条日志，**无法脱敏** | `MultiSubAgentDomainService.java:249`（用户输入原文）、`OrchestrationGraphConfig.java:204`（Planner 原文 2000 字）、`StepLifecycleManager.java:214`（步骤摘要全文）、`L2GraphTool.java:447`、`AbstractGraphConfig.java:203/293` | 统一改为 `content.length()` 或 `SAFE_ATTRIBUTES.token(...)` 摘要；确需原文的走 `log.debug` + 独立开关 |

### 前端部分

| # | 问题 | 位置 | 建议 |
|---|---|---|---|
| P1-11 | **SSE 多 `data:` 行用空串拼接，违反 SSE 规范**。`dataLines.join('')` — 规范（WHATWG EventSource）要求以 `\n` 连接。当前若后端把一段 JSON 拆成多行 `data:`，跨行字符串字面量会被静默破坏 | `src/lib/api.ts:136` | 改为 `dataLines.join('\n').trim()` |
| P1-12 | **事件类型白名单缺失，`TOOL`/`REROUTE`/`ANSWER`/`ORCHESTRATION` 被静默吞掉**。`StreamType` 只声明了 6 种，这些类型在 `useChat.ts:363` 的 `return prev` 处被完全忽略，气泡不更新、调试面板也不更新。注意 `MessageBubble.tsx:49` 的注释已出现 `ORCHESTRATION`，说明**前后端契约已漂移** | `src/types/chat.ts:4-10`、`useChat.ts:363` | 改为 `type StreamType = KnownStreamType \| (string & {})`，并加兜底分支：未知类型仍追加 `event.content` 并在调试面板标灰显示 |
| P1-13 | **`submitFeedback` 给所有已完成的 AI 消息打标**。`prev.map(m => m.role==='ai' && m.status==='complete' ? {...m, feedback: rating} : m)` — 点一次 👍，历史所有 AI 气泡都变"已赞" | `src/hooks/useChat.ts:98-102` | 增加 `messageId` 参数，条件改为 `m.id === messageId`；`MessageBubble.tsx:219/229` 的 `onFeedback('up')` 改为 `onFeedback(message.id, 'up')` |
| P1-14 | **19 处 `console.log` 生产残留**。其中 `api.ts:140` 对**每个 SSE 事件**打印一次，长回答下 DevTools 会明显卡死 | `useChat.ts:140,199,213,252,290,311,379,382,384,399,404,410,522`；`api.ts:140,144,152,161,167`；`track.ts:130` | 建 `src/lib/logger.ts` 受控 logger（`DEV && VITE_LOG_LEVEL==='debug'`），全量替换 |
| P1-15 | **`TransferView` 四个按钮绑定同一行为**。`['转账','手机号','银行卡','撤回'].map(...)` 的 `onClick` 全部是 `onQuickSend('我要转账')` | `src/components/TransferView.tsx:21-31` | 数组每项加 `msg` 字段，`onClick={() => onQuickSend(item.msg)}`；`'🔁' 撤回` 用 `'查询可撤回的转账'` |
| P1-16 | **依赖版本需升级**。`dompurify ^3.1.6`：3.2.4 前存在嵌套标签 mXSS 绕过（GHSA-vhxf-7vqr-mrjg）；`marked ^12` 已是旧主线 | `package.json:15-16` | dompurify → `^3.2.4`（低风险）；marked → `^15`（需删掉 `markdown.ts:9` 的 `async: false`，v15 已移除该选项，需回归渲染效果） |
| P1-17 | **完全没有 ESLint**，`package.json:11` 的 `"lint"` 脚本只跑 `tsc --noEmit`，**不做任何 lint**。这是 P0-6（过期闭包）、P2-19（残缺 deps）、第五章死代码能长期存活的直接原因 | 仓库根无 `.eslintrc*` / `eslint.config.*` / `.prettierrc*` | 装 `eslint@^9 @eslint/js typescript-eslint eslint-plugin-react-hooks globals`，`eslint.config.js` 至少启用 `reactHooks.configs['recommended-latest']`（**必须开 `exhaustive-deps`**）；`"lint"` 改为 `eslint . && tsc -b --noEmit` |
| P1-18 | **三个 View 100% 是写死的静态数据，且结构高度重复**。`AccountView` / `WealthView` / `TransferView` 共 275 行，AI 入口按钮、右箭头 SVG、卡片容器、渐变头像胶囊四处**逐字相同** | 见第四章 D 节 | 抽 `src/mocks/bankData.ts` + `src/components/ListCard.tsx` + `AiEntryButton.tsx`，三个 View 各自缩到 40 行以内 |
| P1-19 | **测试覆盖的是非关键路径，关键路径全裸**。`api.test.ts` 只有 1 个用例，**未覆盖**：跨 chunk JSON 截断拼接（最核心）、`[DONE]` 后缓冲区残留、`JSON.parse` 失败兜底、`AbortError`、HTTP 非 2xx、`includes('DONE')` 误判（P0-4）、多 `data:` 行合并 | `src/lib/api.test.ts` 等 | 见第十章批次 3 |
| P1-20 | **`(event as any).terminal` 用 `as any` 掩盖已有类型**。`BankEvent.terminal?: boolean` 在 `types/chat.ts:24` 已声明 | `src/hooks/useChat.ts:286` | 改为 `const terminal = event.terminal === true` |
| P1-21 | **数据自相矛盾的破绽**。`AccountView` 三账户 `128560.86 + 45200.00 + 83129.64 = 256890.50` 与 `WealthView:18` 总资产一致，但 `WealthView:75-77` 三款持仓 `52000+120000+85000 = 257000`，**差 109.50** | `WealthView.tsx:18 / 75-77` | 抽到 `mocks/bankData.ts` 时用单一数据源推导，或修正持仓数字 |

---

## 三、硬编码 mock 值 / 假数据全清单（主人明确要求）

### A. 后端 — 业务数据全部由 `MockBankingService` 编造

| 方法 | 位置 | 写死内容 |
|---|---|---|
| `executeTransfer` | `mock/MockBankingService.java:19-26` | 交易号 `"TXN" + System.currentTimeMillis() % 1000000`，**恒返回 success=true**，无任何失败/余额不足分支 |
| `queryBill` | `:31-87` | 固定账单条目：餐饮 `356.50`、交通 `128.00`、购物 `899.00`、水电费 `245.30`；工资收入 `15000.00`；理财收益 `86.50`；未知类型兜底 `200.00` |
| `wealthFilter` | `:94-183` | **约 30 个硬编码理财产品**（名称/收益率/期限/起购/风险等级全写死） |
| `wealthInterpret` | `:197-253` | 4 段固定话术脚本，风险等级写死 `R2(中低风险)`（`:204`/`:241`） |
| `wealthPurchase` | `:258` | 订单号 `"WP" + System.currentTimeMillis() % 1000000`，恒成功 |
| `getUnitPrice` | `:271-280` | 稳利宝/天天利/安心宝 → `1.0000`，`default` 分支也返回 `1.0000`（**所有未知产品净值都是 1**） |
| `accountBalanceQuery` | `:293-348` | 总资产 `328650.00`、可用 `78650.00`、冻结 `250000.00`、理财市值 `120000.00`、月收入 `15000.00` |
| `riskAssessment` | `:353-397` | **自己发明的风险评分算法**，阈值 `>=10` 判激进、`>=7` 判稳健——与真实风测评卷无关 |
| `portfolioCompare` | `:402-443` | 8 个硬编码产品（`:434` 稳利宝 `R2/3.0%~3.8%/灵活申赎/0/1万`；`:440` 稳利宝稳健版）；`getOrDefault` 兜底 `new ProductInfo("R2","3.5%","灵活","0","1万","债券、货币")`（`:410-411`） |

> **作废标注（2026-11-08）**：上表 `accountBalanceQuery` 行的 328650.00 / 78650.00 / 250000.00 与 `frozenAmount` 旧语义已按账户口径裁定作废（认 DB `customer_account`，总资产暂不展示、`frozenAmount` 待拆分）；本条仅作历史代码事实记录，不代表现行业务口径。

### B. 后端 — 客户 / 环境 / 路径硬编码

| 位置 | 写死内容 | 风险 |
|---|---|---|
| `config/BankingCustomerProperties.java:28` | `private String name = "沈砚";` | 默认客户名 |
| `:31` | `private String customerId = "沈砚";` | **客户号默认值等于人名**，不是 ID 形态 |
| `:34` | `customerType = "NATURAL_RETAIL"` | 硬编码客户类型 |
| `:37` | `channel = "MOBILE_BANKING"` | 硬编码渠道 |
| `workflow/RiskAssessmentGraphConfig.java:276` | `if (customerId == null \|\| customerId.isEmpty()) customerId = "沈砚";` | **静默兜底**，掩盖上游取值失败 |
| `observability/config/ObservabilityProperties.java:146` | `private String backendUrl = "http://127.0.0.1:9090";` | 观测后端地址写死在 Java 默认值里 |
| `src/main/resources/application.yml:319` | `logging.file.name: D:/mobile-agent/mobile-ai-demo-enhanced-fix/app-debug.log` | **指向另一台机器上另一个老项目的绝对路径**，本机启动会尝试写 D 盘该路径 |
| `application.yml:96-97` | `name: ${BANKING_CUSTOMER_NAME:沈砚}` / `customer-id: ${BANKING_CUSTOMER_ID:沈砚}` | 默认值同上 |
| `application.yml:447` | `transfer.api.url: ${TRANSFER_API_URL:http://localhost:8080/api/transfer}` | 已废弃配置（`TransferGraphConfig` 全程走 `MockBankingService` 进程内调用，无 HTTP 客户端） |
| `application.yml:449` | `params.environment: "111-小红_积分转账通用账户.json"` | **来历不明的测试环境标识串**，"小红"疑似他人姓名 |
| `tools/ExecuteScriptStatefulTool.java:32/41/50` | 工具描述里写死示例 `--customer-id 沈砚 --fund-name 招商白酒` | **会进入 LLM 的提示词**，可能诱导模型照抄这个示例 |

### C. 前端 — 三个 View 的假数据

| 文件 | 行 | 写死内容 |
|---|---|---|
| `AccountView.tsx` | `:12` `:15` `:16` `:18` | 头像「王」、用户名「王\*」、`VIP 客户 · 138****6688`、`钻石会员` |
| | `:44-46` | 工商银行 `**** 6688` 余额 `128,560.86` 储蓄卡；招商银行 `**** 1234` 余额 `45,200.00` 信用卡；余额宝 `83,129.64` 货币基金 |
| `WealthView.tsx` | `:18` `:22` `:26` | 总资产 `256,890.50`；昨日收益 `+128.50`；累计收益 `+5,632.20` |
| | `:72` | `3 款产品` |
| | `:75-77` | 稳利宝稳健版 `3.20%` / `52,000`；汇添富稳健债券 `3.80%` / `120,000`；优选理财组合A `4.00%` / `85,000`（**合计 257,000，与总资产差 109.50**） |
| `TransferView.tsx` | `:15` `:16` | 我的账户 `¥ 128,560.86`；`**** 6688 · 工商银行` |
| | `:76-78` | 张\* `-200.00` 今天 14:23 微信好友；李\*\* `-1,500.00` 昨天 09:11 银行卡；王\* `-88.00` 07-15 手机号 |
| `StatusBar.tsx` | `:59` | `style={{ width: '75%' }}` — **假电量** |

### D. 前端 — 配置 / 端口 / 超时 / 魔数

| 位置 | 写死内容 |
|---|---|
| `vite.config.ts:7-9` | `env.VITE_BACKEND_HOST \|\| '127.0.0.1'` / `PORT \|\| '8080'` / `API_PATH \|\| '/api/bank/chat'` |
| **`vite.config.ts:27`** | `target: 'http://127.0.0.1:9090'` — **观测平台端口写死，未走 env** |
| `track.ts:3` | `import.meta.env.VITE_OBS_BASE \|\| '/obs-api'`，但 `.env` / `.env.example` / README **均未声明该变量** |
| `track.ts:5-7` | `HEARTBEAT_INTERVAL_MS = 30_000`、`HEARTBEAT_FOLLOWUP_MAX = 9`、`MAX_ATTEMPTS = 2` |
| `track.ts:101-124` | 重试**无退避、无抖动**，立即重试 |
| `track.ts:9` | `APP_VERSION = '0.1.0'` — 与 `package.json:3` 的 `version` 重复 |
| `config.ts:6` / `:9` | `TYPING_SPEED_MS = 30` / `LONG_CONTENT_THRESHOLD = 2000` |
| `StatusBar.tsx:17` | `setInterval(..., 30_000)` — 时钟 30s 对齐一次，**会与真实分钟边界错位最多 29s** |
| `PhoneFrame.tsx:16` | `style={{ width: 390, height: 844 }}` |
| `App.tsx:130` | `style={{ width: 420, height: 844 }}`（与 `config.ts:15` 的 `DEBUG_PANEL_WIDTH = 420` 重复，后者已成死代码） |
| `MessageBubble.tsx:43` | `setTimeout(..., 1500)` |
| `TypingText.tsx:29-30` | `setTimeout(..., 150)` / `(..., 160)` |
| `useChat.ts:62` | `turns.slice(-200)` |
| `useSession.ts:5` / `SessionDialog.tsx:48` | `DEFAULT_SESSION_ID = '100888'` — **假 sessionId，且两处重复定义** |
| `TabBar.tsx:17,34,48,62,67,69` 等 | **9 处**颜色字面量（`#0A59F7`、`#666666`…），与 `tailwind.config.js:13,24` 的 `harmony.primary` / `harmony.text-secondary` 重复 |

**统一建议**：
- 后端：把 `MockBankingService` 全部数据外置到 `src/main/resources/mock/banking-data.yml`（或 `.json`），类本身退化为"加载 + 查表"，并加 `@Profile("mock")`；真实接入时只换实现。所有金额/收益率/风险等级不得出现在 Java 源码里。
- 前端：抽 `src/mocks/bankData.ts` 单一数据源 + `src/config.ts` 常量表；`vite.config.ts` 增加 `VITE_OBS_HOST` / `VITE_OBS_PORT`；`track.ts:9` 改为读 `import.meta.env.VITE_APP_VERSION`；`StatusBar.tsx:17` 改为对齐下一个整分钟（`const delay = 60_000 - (Date.now() % 60_000)`，用 `setTimeout` 递归）。

---

## 四、死代码清单

### 后端（已 Grep 交叉验证，排除注释/字符串误命中）

**未被引用的方法**：

| 项 | 位置 |
|---|---|
| `MockBankingService.riskAssessment` | `:353` |
| `MockBankingService.wealthPurchase` | `:258` |
| `MemorySessionStateStoreAdapter.getFormattedChatHistory` | `:114` |
| `MemorySessionStateStoreAdapter.touchSession` | `:204` |
| `MemorySessionStateStoreAdapter.queryHistory` | `:257` |
| `MemorySessionStateStoreAdapter.loadArchivedRecordsByDomain` | `:375` |
| `MultiSubAgentDomainService.hasOwnSuspendedAgents`（private） | `:210` |
| `JdbcOutboxEventRepository.instant(Timestamp)`（private static） | `:230` |

**未使用的注入字段**：
- `RiskAssessmentGraphConfig.java:42` — `MockBankingService` 注入后未使用
- `WealthRecommendGraphConfig.java:58` — 同上

**未使用的常量**：`RagConstants.SPAN_QUERY_MAX_LENGTH`（`:76`）

**从未加载的提示词模板**（仅在 Javadoc/注释里被提及，实际代码加载的是 `-rules` 变体）：
- `prompts/l0-domain.st`
- `prompts/l1-context.st`
- `prompts/l1-context-simple.st`

**死写入**：`GraphExecutionEngine.java:157/187/215/255` 写 `_threadId` 共 4 处、**读 0 处**，且该 key 未注册 KeyStrategy

**全项目零调用点的方法族**：`AbstractGraphConfig.extractSubAgentDataSnapshot`（基类 `:779`）+ **8 个子类覆盖**
（`WealthPurchaseGraphConfig:917`、`WealthRecommendGraphConfig:299`、`BillQueryGraphConfig:234`、`WealthInterpretGraphConfig:253`、`RiskAssessmentGraphConfig:298`、`WealthFilterGraphConfig:242`、`TransferGraphConfig:260`、`PortfolioCompareGraphConfig:235`）

**恒无效代码**：`GraphRunner.java:121-126` 的 `mapNotNull` —— `handleGraphResponse`（`:215-236`）恒返回 `null`，过滤掉全部元素；每次响应还白跑一次 `getOutput().join()`

**死状态字段**：`StreamingModelInterceptor.hasSeenToolCallInCurrentLoop`（见 P1-8）

**从未被触发的功能分支**：`BankController.java:254-258` 的 `isUnsupported()` 分支 + `DomainRouter.extractUnsupportedFeature()`（`:268-276`）—— 因 P0-3 而永不生效

**已确认 NOT 死代码**（不要误删）：全部 9 个 `*GraphConfig`、全部 5 个 tool、整个 `observability` 包（框架通过 `@Configuration` 实例化）。

### 后端 — yml 中零引用的配置键（死配置）

| 配置键 | 位置 |
|---|---|
| `routing.history.max-stored-pairs` | `application.yml:113` |
| `routing.verification.max-retries` | `application.yml:116` |
| `session.pending-agents.*`（max-depth / expire-minutes / prompt-max-times / prompt-timeout-seconds） | `application.yml:266-270` |
| `session.last-agent.expire-minutes` | `application.yml:273` |
| `tool-timeout.read-seconds` / `write-seconds` | `application.yml:280-281` |
| `memory.conversation.recent-days` | `application.yml:289` |
| `memory.domain.top-k` | `application.yml:291` |
| `transfer.api.url` / `params` | `application.yml:446-450` |

**反向死配置**（Java 引用了 yml 没有的键，恒取默认值）：
- `BankController.java:54` → `routing.reroute.max-attempts`（yml 无此键，恒为默认 `2`）
- `BankController.java:61` → `observability.e2e.force-error-token`（yml 无此键，恒为 `""`，**整个"强制错误"注入开关失效**）

### 前端 — 12 项死代码

| # | 位置 | 内容 |
|---|---|---|
| 1 | `src/lib/api.ts:116-118` | `function splitSSEEvents` — 函数自带注释"已不再使用"，Grep 仅命中定义行 |
| 2 | `src/hooks/useChat.ts:15-23` | `function makePlaceholder()` — `:138`/`:521` 命中均为**注释**，无真实调用 |
| 3 | `src/types/chat.ts:30` | `export const DONE_MARKER = '[DONE]'` — 零引用；且类型模块里放运行时值 |
| 4 | `src/config.ts:15` | `DEBUG_PANEL_WIDTH = 420` — `App.tsx:130` 用的是字面量 `420` |
| 5 | `src/hooks/useChat.ts:596` | `export type UseChatReturn = ReturnType<typeof useChat>` — 零引用 |
| 6 | `src/hooks/useSession.ts:21-23` | `resetSession` — 无消费方 |
| 7 | `src/index.css:133-141` | `.debug-md` / `.debug-md p` / `.debug-md strong` — 无 className 引用 |
| 8 | `tailwind.config.js:83-86` | `keyframes.caret` — `index.css:40` 已定义同名全局 `@keyframes`，config 这份永不生效 |
| 9 | `tailwind.config.js:56-57` | `animation: { shimmer, 'text-flow' }` — `animate-shimmer` / `animate-text-flow` 零命中 |
| 10 | `tailwind.config.js:20-21` | `colors.harmony['bg-card']` / `['bg-elevated']` — `bg-card` / `bg-elevated` 零命中 |
| 11 | **`tsconfig.json:19-21`** | `paths: { "@/*": ["src/*"] }` — `src/` 下零命中，**且 `vite.config.ts` 未配 `resolve.alias`**，一旦使用会运行时报错 |
| 12 | `src/components/ChatView.tsx:101` | `{messages.length === 0 && null}` — 恒渲染 `null` 的死 JSX |

**未使用的 props**（5 个，其中 1 个是真 bug 的掩体）：

| 组件 | 未使用 prop | 位置 | 说明 |
|---|---|---|---|
| `MessageBubble` | `isLast` | `:14` `:17` | 解构但函数体内零引用（`ChatView.tsx:81` 传了）→ 删 |
| `QuestionCard` | `disabled` | `:9` `:17` `:42` | **未传 → 流式期间旧问题卡仍可点击（真 bug）** |
| `TabBar` | `disabled` | `:6` `:78` `:88` | 未传 → `App.tsx:112` 传 `disabled={chat.isStreaming}` |
| `TypingText` | `speed` | `:11` `:20` | 未传 → 删 |
| `TypingText` | `onSkip` | `:12` `:20` `:44` | 未传 → 删 |

---

## 五、架构重构建议（接口 / 类 / 依赖）

### A. 分层被穿透

| 问题 | 位置 | 建议 |
|---|---|---|
| Controller 通过 `instanceof` 下探 L1 抽象基类实现 | `BankController.java:309` `:320`（`handler instanceof AbstractDomainService ads`） | `DomainHandler` 接口增加 `String describeState(String sessionId)` / `void clear(String sessionId)`，Controller 只面向接口 |
| 基础设施层反向依赖编排层领域模型 | `InMemorySessionStateStore.java:7`（`import ...orchestration.model.OrchestrationStateKeys`） | 把 `readOrchStatus` 下沉到编排层的专用组件，或把该 key 提到公共常量模块 |
| L0 直接持有 L2/编排层产物并读其 checkpoint | `DomainRouter.java:57` `:97`（`CompiledGraph orchestrationGraph`） | 抽 `OrchestrationStatusReader` 接口，DomainRouter 只依赖接口 |

### B. 上帝类 / 过长文件

| 文件 | 行数 | 建议拆分 |
|---|---|---|
| `workflow/WealthPurchaseGraphConfig.java` | **1051** | 一个类同时承担：图定义（`:192-359`）+ 10 个确定性节点业务逻辑（`:406-900`）+ KeyStrategy 声明（`:110-160`）+ 状态快照（`:917`）。拆为 `WealthPurchaseGraphDefinition` + `WealthPurchaseNodes` + `WealthPurchaseStateMapper` |
| `workflow/AbstractGraphConfig.java` | 794 | 按「图装配 / 状态工具 / 生命周期」拆 |
| `observability/ObsChatModel.java` | 684 | 拆出 `SpanAttributeWriter`（`~:546-560` 的属性写入） |
| `observability/ObservabilityMetrics.java` | 668 | 拆出 `TimerFactory`（同时解决 P1-1） |
| `orchestration/tool/L2GraphTool.java` | 588 | 拆出 `BridgeResultResolver`（`:263-273` 的超时判定） |
| `orchestration/decompose/DecomposeOperationExecutor.java` | 569 | — |
| `orchestration/node/condition/ConditionEvaluator.java` | 552 | — |
| `hooks/useChat.ts`（前端） | 584 | 见下 |

### C. 前端架构

| 问题 | 建议 |
|---|---|
| **`useChat` 一个 hook 承担 8 种职责**：消息状态、调试轮次、当前 Tab（`:35`）、流式标志、SSE 调用、埋点（`:119`/`:507`）、计时（`:162`/`:541`）、localStorage 持久化（`:54-64`）、`window.__debug` 注入 | ① `activeTab` 移到 `App` 的 `useState<TabKey>('chat')`；② 埋点收拢到 `src/lib/track.ts` 语义函数，`App` 的 PV/心跳抽成 `src/hooks/useTelemetry(sessionId, page)`；③ 计时抽成 `src/hooks/useTurnTiming()` |
| **`sendMessage` 与 `sendMessageInternal` 是 70 行 copy-paste**（`useChat.ts:116-192` vs `:498-566`） | 抽取 `runTurn(text, sessionId, { force })` 单一实现；`sendMessage` 变为 `if (!text.trim() \|\| isStreaming) return; runTurn(...)` |
| **`ChatView.tsx` 单文件塞 3 个组件**（190 行，内嵌 `CurrentIntentBar` `:154-166`、`EmptyState` `:168-189`） | 拆为 `components/chat/ChatView.tsx` / `IntentBar.tsx` / `EmptyState.tsx` / `QuickPrompts.tsx` |
| **`interface` 与 `type` 混用无章法** | 当前代码实际已符合「对象用 interface、联合/别名用 type」的约定，只需写进 CONTRIBUTING |
| **`useSession` 过薄**（26 行，只做 `useState` + localStorage 同步） | 保留（作为 sessionId 单一数据源有价值），但 `DEFAULT_SESSION_ID` 移到 `config.ts` |

### D. 依赖与框架用法

| 问题 | 位置 | 建议 |
|---|---|---|
| `GraphDefinitionRegistry` 用反射读 `StateGraph` **私有字段**（`readField` `:101-105`），库升级易碎 | `GraphDefinitionRegistry.java:32` `:101-105` | 改为注入的 Spring Bean 注册表（`Map<String, StateGraph>` 由各 GraphConfig 注册） |
| 配置类**三种装配风格并存**：`ObservabilityProperties` 用 `@ConfigurationProperties`（靠 `ObservabilityConfiguration` 装配）、`SubGraphProperties`/`OrchestrationProperties` 用 `@Component`、`BankingCustomerProperties` 用 `@Configuration` | 多处 | 统一为 `@ConfigurationProperties` + `@EnableConfigurationProperties` 集中声明 |
| `ObservabilityProperties` 每个字段同时提供 `getXxx()` 与 `xxx()` **两套访问器**（`:65-335`，约 200 行样板） | `ObservabilityProperties.java` | 用 Lombok `@Data` 或只保留一种 |
| 两个功能重叠的脚本工具（`ExecuteScriptTool` / `ExecuteScriptStatefulTool`） | 见 P0-1 | 合并为一个 |
| **`plannerAgent.asNode(true, false)` 两个 boolean 语义不明** | `OrchestrationGraphConfig.java:110/124/155` | 见第八章推测项 |

---

## 六、命名与编码规范

### A. 已核实**正确**，无需修改

- **前端文件名规范全部正确**：组件 PascalCase（13 个）、hooks camelCase `useXxx`（`useChat.ts` / `useSession.ts` / `useTyping.ts`，**不是** `UseChat.ts` 写法）、lib camelCase、测试与被测文件同名。
- **StrictMode 双调用不会重复插入消息**：`useChat.ts:141` 的 `setMessages(prev => ...)` 是纯 updater；`:203-208` 已预生成 `completeNewPlaceholderId`（注释 `★ 关键` 已说明）；`App.tsx:28-48` 埋点有 `trackedPageRef`/`trackedSessionRef` 守卫。**这一块实现到位。**
- **前端依赖声明干净**：无"import 了但 package.json 未声明"的反向问题；`autoprefixer`/`postcss`/`tailwindcss`/`@types/node` 均为必要。

### B. 需修正

| 问题 | 位置 | 建议 |
|---|---|---|
| `toUpperCase()` / `toLowerCase()` 未指定 `Locale.ROOT` | `DomainRouter.java:370`、`BankController.java:310` | 改为 `toUpperCase(Locale.ROOT)`；土耳其语 locale 下 `i`→`İ` 会静默破坏领域匹配 |
| **`Collectors.toMap` 值可能为 null → NPE**，且 stream+collect 完全等价于直接遍历 | `BankController.java:306-307` | 改为普通 for 循环，或加 `merge` 函数与 null 过滤 |
| **`Set<String> excludedDomains = new HashSet<>()` 在 `flatMap` 内被跨递归 `add`**（`:164` 创建、`:238` 添加） | `BankController.java:164/238` | 改为 `ConcurrentHashMap.newKeySet()`，或重构为显式栈避免副作用共享 |
| 日志占位符与参数不符 / 循环内打大对象 | 见 P1-10 | — |
| **中文硬编码文案散落**（前端约 80+ 处直接写在 JSX 里） | `ChatView.tsx:16-19`、`SessionDialog.tsx:28-30`、`WealthView.tsx:15` 等 | 建 `src/i18n/zh-CN.ts`，按页面分 namespace（`chat.*`/`transfer.*`/`wealth.*`/`account.*`/`debug.*`），至少抽可复用/需一致的文案 |
| `tsconfig.json` 宽松选项：`noUnusedLocals: false`、`noUnusedParameters: false`，未开 `noUncheckedIndexedAccess` | `tsconfig.json:15-16` | 三项全置 `true`（`noUncheckedIndexedAccess` 会暴露约 10 处报错，建议单独一个 PR） |
| `vite.config.ts` 缺 `test` 段与 `resolve.alias` | `vite.config.ts` | 加 `resolve.alias`（与 `tsconfig` 的 `@/*` 对齐，或删掉 tsconfig 那段别名）；加 `test: { environment: 'node', include: [...] }`，组件测试时改 `jsdom` |
| 非空断言 `!` 掩盖空值风险 | `useChat.ts:310` `:388`；`MessageBubble.tsx:89` `:114` `:164`；`useTyping.ts:48`；`main.tsx:6` | 逐处改为显式判空或类型收窄（详见第八章 P2 非阻塞项汇总） |
| `key={i}` 索引作 key | `QuestionCard.tsx:41`、`DebugPanel.tsx:200`、三个 View 共 6 处 | `QuestionCard`/`DebugPanel` 改为内容相关 key（`key={opt}` / `key={e.ts + '-' + i}`）；三个 View 的静态数据抽常量后用 `name`/`label` |
| `setTimeout` 无 cleanup | `MessageBubble.tsx:43` | 用 ref 存 timer id + `useEffect` cleanup，或改用 CSS animation |
| `revokeObjectURL` 紧跟 `click()`（部分浏览器会取消下载） | `DebugPanel.tsx:26-30` | `setTimeout(() => URL.revokeObjectURL(url), 0)`，并在 click 前后 `appendChild`/`remove`（Safari 要求元素在 DOM 中） |
| 剪贴板 Promise 未处理拒绝（与 `MessageBubble.tsx:41` 的 try/catch 不一致） | `DebugPanel.tsx:240` | `void navigator.clipboard.writeText(...).catch(() => {})`，或抽 `src/lib/clipboard.ts` 共用 |
| 调试面板默认开启 | `App.tsx:25` `useState(true)` | 改为 `useState(() => import.meta.env.DEV)` |
| `window.__debug` / `__mbankTrackDiagnostics` 泄漏到生产 | `useChat.ts:67-75`、`track.ts:72` | 包一层 `if (import.meta.env.DEV)` |
| 根目录残留 `tsconfig.tsbuildinfo` / `tsconfig.node.tsbuildinfo`（已被 gitignore，无害） | 前端根 | 本地清理即可 |
| README 图片链断裂（`docs/session-id-capsule.png`，但 `docs/` 目录不存在）+ 配置表遗漏 `VITE_OBS_BASE` | `README.md:55` `:41-45` | 补图或删该行；配置表补 `VITE_OBS_BASE` 与 `/obs-api` → 9090 代理说明 |

### C. 注释与实现不符（文档漂移）

| 位置 | 问题 |
|---|---|
| `OrchestrationGraphConfig.java:476` | 注释「必须注册否则 output 写入丢失」**与框架实现相反**。已反编译核验 `spring-ai-alibaba-graph-core-1.1.2.0` 的 `OverAllState`：未注册的 key 在 `updateState(Map)` 与 `updatePartialStateFromSchema` 两条路径上都**回退为 `KeyStrategy.REPLACE`**，不会丢失。KeyStrategy 决定的是 append vs replace 的合并语义，不是"是否允许写入"→ 注释应改为「否则回退为 ReplaceStrategy（全量覆盖）而非 AppendStrategy」 |
| `MemoryQueryTool.java:22` | Javadoc 写 `queryHistory`，但 `:139` 实际调用 `queryLongTermHistory` |
| `WealthProductQueryTool.java:10` | Javadoc 声称「获取真实产品数据」，实际委托给 `MockBankingService` |
| `api.ts:12-20`（前端） | Javadoc 声称兼容 4 种格式，其中"紧凑 SSE"与"标准 SSE"描述完全相同，属复制粘贴痕迹 |
| `api.ts:112-118` | 注释自认"已不再使用"却仍保留函数体 |
| `MessageBubble.tsx:49` | 注释提到 `ORCHESTRATION` 类型，但 `StreamType` 中不存在（前后端契约漂移的证据） |
| `useChat.ts:14` | `makePlaceholder` 有完整 JSDoc，但 `:138` 的注释明确禁止使用它 |

---

## 七、其他优化项（P2，非阻塞）

**后端**
- `application.yml` 里 `UNSUPPORTED` 的三份同源副本（主文件 + `application - Copy.yml:242` + `application--讯飞.yml:262`）同步修复，或按清理清单下线两个副本。
- `logging.level.com.mobileagent: DEBUG`（`application.yml:317`）在默认 profile 下会输出海量日志，建议改为 `INFO` + 按包细分。
- `ScriptExecutor` 的 `PYTHONUTF8=1`（`:46`）与 `ExecuteScriptTool` 的 `PYTHONIOENCODING=utf-8`（`:91`）设置不一致，应统一。
- `JdbcOutboxEventRepository.nextSequence` 的 UPDATE-then-SELECT 非原子（是否产生重复 sequence 取决于 SQLite 隔离级别，未实测）。

**前端**
- `ChatView.tsx:57` 用 `find` 取第一条 `awaiting_user`，应改为取最后一条（与 `:155` 的 `lastAi` 取法一致）。
- `clientTurnTiming.ts:13-19` 的 `requestAnimationFrame` 在后台标签页永不触发 → 该轮计时永久丢失。加 `setTimeout(run, 1000)` 兜底。
- 一轮中先收到 `ERROR` 后恢复，最终会上报成 `error`（`useChat.ts:174`/`:549` + `clientTurnTiming.ts:33-35` 的 `finished` 守卫）→ 删除 `onEvent` 里的这两行，只在 `onDone`/`onError` 终态回调里 `finishClientTurn`。
- `storage.ts:12-18` 无 schema 版本、容量溢出静默失败（`useChat.ts:62` 每轮写 `turns.slice(-200)`，每 turn 携带全部原始事件，长对话可达几百 KB）→ 加 `{ version, migrate }`，`DEBUG_LOGS` key 加 `_v1` 后缀，持久化前裁剪 `events` 到最近 100 条，`set` 失败时返回 boolean 并 warn。
- `api.ts:79` 全程 `decoder.decode(value, { stream: true })`，循环结束后**未调用 `decoder.decode()` 冲刷残留字节**（见第八章推测项 4）。
- `track.ts:101-124` 重试加指数退避 `await new Promise(r => setTimeout(r, 300 * 2 ** attempt))`。
- `useTyping.ts:21-37` effect 依赖只有 `[fullText]` 但内部读了 `displayed`/`startTyping`；`:18` 的 `speedRef.current = speed` 是渲染期赋值 → 改用 `consumedRef` 计数消除 deps 争议，`speedRef` 移到 effect 内。

---

## 八、推测项（未验证，不作为结论）

以下条目**缺乏直接证据**，需要实测或主人确认：

1. **后端**：`memory.level-policies` / `memory.sqlite.url` / `memory.conversation.recent-days` / `memory.domain.top-k` / `banking.customer.customer-type` / `channel` 这些键在 `src/main/java` 中零引用，但很可能被**仓库外**的 `com.mobilebank.memory` 库消费。需确认该库源码是否在别处，否则会误删在用配置。
2. **后端**：`plannerAgent.asNode(true, false)`（`OrchestrationGraphConfig.java:110/124/155`）两个 boolean 的语义未找到 javadoc/源码，无法判断参数是否传反。
3. **后端**：`ObservabilityProperties.payload.keyBase64` 未配置时，`EncryptedPayloadStore` 是生成随机密钥还是抛异常？若为前者，重启后历史 payload 不可解密。
4. **前端**：`decoder.decode` 未做最终 flush，推断「流在 UTF-8 多字节字符中间断开时末尾字符会丢失」，但未构造用例验证。
5. **前端**：`marked` 12 升级到 15 的具体破坏点——`marked.setOptions({ async: false })`（`markdown.ts:9`）在 v15 下是静默忽略还是抛错，需实测。
6. **前端**：`npm audit` 的实际输出需联网执行；本报告中的 CVE 编号（GHSA-vhxf-7vqr-mrjg）来自公开情报，**未经本仓库 lockfile 验证**。
7. **后端**：`SubGraphRegistry.fuzzyMatchIntent` 的双向 `contains`（`:240`）会让短 token 塌陷到任意注册意图（如 `upper="WEALTH"` 命中 `WEALTH_FILTER`）。当前 `SubGraphResolver.java:109` 先判 `isGroupName`，组消歧路径可达，暂未观察到线上触发，属潜在隐患。
8. **P0-4 的实际触发概率**：取决于后端是否会把含 `DONE` 的文本作为非 JSON 片段下发。若后端严格遵守"每行一个 JSON"，该分支极难触发；但它是**无条件兜底**，一旦触发后果严重，故仍判 P0。

---

## 九、需要主人确认的开放问题

1. **`UNSUPPORTED` 领域的预期行为是什么？** 提示词要求 LLM 输出 `UNSUPPORTED`，但用户问"贷款"时，期望是**确定性关键词拦截**（0ms，yml 已配 9 个关键词）还是**LLM 判断**？这决定 P0-3 是「改 yml 缩进 + 补 `normalizeDomain`」两条都做，还是只做 `normalizeDomain`。
2. **`ExecuteScriptTool` / `ExecuteScriptStatefulTool` 是否还在使用？** 若 skills 目录里没有任何 SKILL.md 要求调用 `execute_script`，建议直接下线（最小风险处置）。若必须使用，是否接受"白名单脚本 + 无 shell 的 `ProcessBuilder`"这一限制？
3. **`ScriptExecutor` 的 Python 脚本是否在仓库内？** `git ls-files` 未见 `scripts/` 目录。若不在版本库，整个理财购买链路在本地是断的，需要确认部署方式。
4. **切换 sessionId 的期望行为是什么？**（a）清空当前对话 + 调试日志（对应 P0-5 建议），还是（b）保留消息仅切换 ID（多会话并存雏形）？若是 (b)，需引入 `Map<sessionId, ChatMessage[]>`，`useChat` 要重构。
5. **观测后端是否真的只解析 Histogram/Sum/Gauge？** P1-1 的定级完全依赖 `ObsChatModel.java:339-342` 的注释。若后端已支持 OTLP Summary，该项可降为 P3。
6. **`session.id` / `user.id` 原文写进 span 是有意为之吗？** 若观测后端依赖这两个属性做会话检索（而非 token 版本），删除会破坏现有看板，需先改后端。
7. **`routing.reroute.max-attempts` 期望值是多少？** 当前恒为默认 `2`（yml 无此键）。同理 `observability.e2e.force-error-token` 这个"强制错误"注入开关是否还有人用（测试是否依赖）？
8. **`transfer.api.*` 是预留的 HTTP 代理模式还是 roadmap？** 目前 `TransferGraphConfig` 全程走 `MockBankingService` 进程内调用。若已废弃，建议删除该 yml 段落。
9. **`extractSubAgentDataSnapshot` 8 个覆盖是无意遗留，还是为未完成的"L2 业务数据回写 Memory"功能预留？** 若是后者，预期调用方是谁（看上去应是 `AbstractDomainService.handleActiveAgentState`，但那里现在走 `StreamChunk.getSummary()`）？
10. **`window.__debug` / `__mbankTrackDiagnostics` 是有意保留的现场排障手段吗？** 是则加 `DEV` 守卫保留，否则直接删。
11. **观测平台 9090 是固定部署还是随环境变？** `VITE_OBS_BASE` 这个变量是否真的在用（`.env` 与 `.env.example` 里都没有）？
12. **三个 View（Account/Wealth/Transfer）的假数据是"永久演示壳"还是"待接后端的占位"？** 若是后者，建议直接删掉这三个 Tab 只留 Chat——README 开头写明本项目是"只负责渲染后端返回事件流"的调试前端，与三个假数据 Tab 的定位有冲突。
13. **是否接受引入 ESLint + `exhaustive-deps`？** 一旦开启，P0-6、P2 的 deps 问题会从"警告"变成"构建失败"，需先修完再开，或先设 `warn` 逐步收敛。
14. **`tsconfig.json` 的 `@/*` alias 要不要启用？** 目前是"声明了但没人用、vite 也没配"的危险状态，要么补 vite alias 并迁移，要么删掉。
15. **`marked` / `dompurify` 是否允许升级？** dompurify 到 3.2.4 风险很低；marked 到 15 需改 `markdown.ts:9` 并回归渲染效果，需要升级窗口。
16. **`GraphDefinitionRegistry` 是未提交的新文件**（`git status` 中为 `??`），其反射读取 `StateGraph` 私有字段的做法在 graph-core 升级时的兜底策略是否已确认？

---

## 十、建议的修复批次

| 批次 | 内容 | 理由 |
|---|---|---|
| **批次 1（安全 + 致命）** | P0-1（脚本注入 RCE）、P0-2（超时失效）、P0-4（前端 DONE 误判） | 安全漏洞与静默数据丢失，风险最高、改动最小 |
| **批次 2（功能正确性）** | P0-3（UNSUPPORTED）、P0-5 / P0-6（前端会话与闭包）、P0-7（ThreadLocal 泄漏）、P1-1 ~ P1-3 | 直接导致用户可见错误行为 |
| **批次 3（测试网 + 工程化）** | 前端装 ESLint（`exhaustive-deps`）、`api.test.ts` 补分块流 + DONE 误判回归、新建 `markdown.test.ts` 的 XSS 回归、`useChat.test.ts` 锁 P0-5/P1-13 | 先建网再改，防止回归 |
| **批次 4（可观测性）** | P1-1（Timer 工厂）、P1-9（脱敏口径）、P1-10（敏感日志） | 依赖批次 3 的测试网 |
| **批次 5（清理）** | 全量死代码（32 处）、死配置、硬编码外置（`MockBankingService` 数据 yml 化 + 前端 `mocks/bankData.ts`） | 纯删除/外置，低风险，但需先确认第九章 Q1/Q2/Q12 |
| **批次 6（架构重构）** | 上帝类拆分、分层解耦（`DomainHandler` 接口化）、`GraphDefinitionRegistry` 去反射 | 改动面大，需独立分支与完整回归 |

**测试补齐优先级建议**（若时间有限）：
1. `api.test.ts` 补**分块喂流**用例（用 `ReadableStream` 按单字节 enqueue，断言 `onEvent` 收到完整对象）+ `data: {"content":"状态 DONE"}` 畸形片段断言**不**触发 `onDone`（锁死 P0-4 回归）
2. 新建 `src/lib/markdown.test.ts`：断言 `<img src=x onerror=alert(1)>`、`[a](javascript:alert(1))`、`<script>` 全部被清洗（**XSS 面的回归网**）
3. 新建 `src/hooks/useChat.test.ts`（`@testing-library/react` + jsdom）：断言切换 sessionId 后 `messages` 清空（锁 P0-5）、点赞只影响目标消息（锁 P1-13）

---

*报告完 — 未修改任何代码，所有结论均附 `文件:行号` 证据；标记为「推测项」的条目缺乏直接证据，需实测确认后再动手。*
