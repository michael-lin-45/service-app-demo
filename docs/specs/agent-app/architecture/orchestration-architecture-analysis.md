# 编排动态规划模块架构分析与优化设计

> **文档定位**：基于源码验证的架构分析文档，所有结论均引用 `[File:line]` 证据
> **分析范围**：`src/main/java/com/mobileagent/app/orchestration/` 全部 Java 文件
> **风险等级**：**MEDIUM**（P1-P8 重构完成，3 个并发 bug 待修，详见 §11）
> **文档版本**：v2.0（2026-07-20：P1-P8 完成 + Oracle 全面审计 + 死代码清理）

---

## 目录

- [1. 概述](#1-概述)
- [1.5 架构图与流程图](#15-架构图与流程图)
  - [1.5.1 当前架构总览图](#151-当前架构总览图)
  - [1.5.2 当前类图](#152-当前类图)
  - [1.5.3 意图分解与执行流程图](#153-意图分解与执行流程图)
  - [1.5.4 优化后架构总览图](#154-优化后架构总览图)
  - [1.5.5 优化后类图](#155-优化后类图)
  - [1.5.6 Step 生命周期：输入改写与结果传播](#156-step-生命周期输入改写与结果传播)
- [2. 架构现状分析（10 个维度）](#2-架构现状分析10-个维度)
  - [2.1 God Class 问题](#21-god-class-问题)
  - [2.2 状态不一致](#22-状态不一致)
  - [2.3 字段误命名](#23-字段误命名)
  - [2.4 条件评估风险](#24-条件评估风险)
  - [2.5 死代码](#25-死代码)
  - [2.6 L2/SKILL 隐式区分](#26-l2skill-隐式区分)
  - [2.7 SSE 事件模型](#27-sse-事件模型)
  - [2.8 Replan 逻辑冲突](#28-replan-逻辑冲突)
  - [2.9 图中断机制](#29-图中断机制)
  - [2.10 关键不变量](#210-关键不变量)
- [3. 优化设计（8 个方向）](#3-优化设计8-个方向)
- [4. 实施优先级与依赖](#4-实施优先级与依赖)
- [5. 影响估算](#5-影响估算)
- [6. 交叉风险与注意事项](#6-交叉风险与注意事项)
- [7. 源码验证与优先级排序](#7-源码验证与优先级排序)
- [8. Memory 集成设计](#8-memory-集成设计)
  - [8.1 Memory 框架概览](#81-memory-框架概览)
  - [8.2 编排状态存储现状与缺口](#82-编排状态存储现状与缺口)
  - [8.3 多并发/生产级要求](#83-多并发生产级要求)
  - [8.4 集成设计](#84-集成设计)
  - [8.5 增量实施步骤](#85-增量实施步骤)
  - [8.6 关键风险与注意事项](#86-关键风险与注意事项)
- [9. 可执行重构计划](#9-可执行重构计划)
- [10. 批量重构评审](#10-批量重构评审)

---

## 1. 概述

### 1.1 模块定位

编排动态规划模块是基于 **Spring AI Alibaba StateGraph** 构建的多意图编排引擎，承担以下核心职责：

- **动态规划**：PlannerAgent 将用户输入拆解为有序步骤列表，支持运行时重新规划
- **中断/恢复**：步骤执行中可向用户提问，暂停图执行，用户回答后恢复
- **条件性回答**：支持"如果超过 1 万就转 5000"这类复合条件语句
- **L2 子图委派**：将具体意图（TRANSFER、BILL_QUERY 等）委派给 L2 CompiledGraph 执行
- **SKILL 步骤**：通过 ReactAgent + SkillsAgentHook 执行方法论类任务

模块实现 `DomainHandler` 接口，作为"编排"域注册到 `DomainRouter`，对外暴露 `handle(sessionId, userInput)` 入口 `[OrchestrationAgent.java:103-129]`。

### 1.2 代码规模

| 维度 | 数值 | 证据 |
|------|------|------|
| Java 文件数 | ~39 | `glob **/orchestration/**/*.java`（P7 拆解后增加） |
| 总行数 | ~6300 | 文件累计（P1-P8 重构后） |
| 最大文件 | ~1084 行 | `[StepPreparator.java]`（God Class 已消除） |
| 最大方法 | ~380 行 | `[StepPreparator.prepareStep()]`（原 582 行 `applyDecomposeOperations` 已拆解为策略模式） |
| 依赖注入字段 | 4 | `[OrchestrationAgent.java]`（原 12 个，8 个单方法依赖已迁移） |
| 状态键定义 | 21 | `[OrchestrationStateKeys.java]`（原 23，清理 STEP_L2_STATUS + WAITING_STEP_INDEX） |
| 步骤状态枚举 | 6 | `[StepStatus.java]` PENDING/RUNNING/COMPLETED/INTERRUPTED/SKIPPED/CANCELLED |
| 编排状态枚举 | 5 | `[OrchestrationStatus.java]` PLANNING/EXECUTING/REPLANNING/WAITING_USER/DONE（清理 CANCELLED + SUSPENDED） |

### 1.3 核心能力

```mermaid
graph TB
    subgraph "编排模块核心能力"
        A[动态规划<br/>PlannerAgent]
        B[中断/恢复<br/>4层中断栈]
        C[条件性回答<br/>ConditionalAnswer]
        D[L2子图委派<br/>L2GraphTool]
        E[SKILL步骤<br/>ReactAgent + Skills]
        F[多意图拆解<br/>decomposeByIntent]
        G[Replan<br/>运行时重新规划]
    end

    A --> F
    A --> G
    F --> D
    F --> E
    D --> B
    E --> B
    B --> C
```

### 1.4 风险等级评估

**MEDIUM** — P1-P8 重构完成，结构显著改善，但 3 个并发 bug 待修。风险点更新：

1. ~~**God Class**~~：✅ 已修复（P7），`OrchestrationAgent.java` 从 1525→~50 行，8 个单方法依赖已迁移
2. **状态多源**：⚠️ 部分修复（OrchestrationStatus 字符串→枚举统一已做），`waitingQuestion` 三重写入仍存在，但死字段 `OrchestrationState.waitingQuestion` 已清理
3. ~~**隐式区分**~~：✅ 已修复（P2），StepType 枚举 + StepTypeResolver 替代 `l2ThreadId != null`
4. ~~**SSE 多出口**~~：✅ 已修复（P3），StepLifecycleEventEmitter 统一 COMPLETE/INTERRUPTED 生命周期事件，CHUNK 流式按设计保留在源
5. ~~**Replan 语义不一致**~~：✅ 已修复（P5），ReplanMergeStrategy 实现 Intent Merge 替代 SKIPPED Replan Cleanup
6. **🔴 跨会话 Sink 泄漏**：`getAnyActiveSink()` 返回任意会话 sink → 并发时 SKILL chunk 可能推到错误会话（Oracle Issue 1）
7. **🔴 共享 `currentStreamableIntent`**：全局 `AtomicReference<String>` 跨所有会话共享 → 并发 SSE intent 错乱（Oracle Issue 2）
8. **🔴 `latch.await()` 无超时**：L2 子图挂死时编排线程永久阻塞（Oracle Issue 3）
9. **条件评估正则误匹配**：`compareStepResults` 匹配作用域内任何数字，流水号/日期可能误判（Oracle Issue 6，§2.4 已记录）
10. **LLM 失败无恢复**：PlannerAgent 空→静默 END，域 Agent 失败→步骤永远不完成（Oracle Issue 9）

> 详细分析见 `docs/orchestration-optimization-report.md`

---

## 1.5 架构图与流程图

本节用 5 张 Mermaid 图可视化当前架构与目标架构。所有图均基于前文 `[File:line]` 证据绘制，不引入未在源码中出现的关系。前两张图展示当前运行时与类结构，第三张图展示意图分解的 4 种流程，后两张图展示优化后的目标架构与类结构。

### 1.5.1 当前架构总览图

下图展示当前运行时的组件交互关系。这不是类图，而是数据流图，展示用户输入如何穿过各层组件最终回到用户。6 个子图对应 6 个逻辑层，中断机制子图展开 4 层中断栈的层级关系。

```mermaid
flowchart TB
    User([用户])

    subgraph EntryLayer["编排入口层"]
        Router[DomainRouter<br/>L0 路由]
        Agent["OrchestrationAgent<br/>1525 LOC God Class<br/>implements DomainHandler"]
        StateSvc["OrchestrationStateService<br/>ConcurrentHashMap 外部状态"]
        StateBridge["OrchestrationStateBridge<br/>OverAllState → 外部视图"]
        DecomposeClient["decomposeChatClient<br/>LLM 拆解调用"]
    end

    subgraph GraphLayer["StateGraph 控制层"]
        Graph["CompiledGraph<br/>orchestrationGraph"]
        PlanNode["planNode<br/>PlannerAgent → orch_plan"]
        ExecNode["executeStepNode<br/>StepPreparator"]
        CondNode["conditionCheckNode<br/>OrchestrationCondition"]
        WaitNode["waitUserNode<br/>interruptBefore 暂停点"]
        PrepSummary["prepareSummary"]
        SumNode["summarizeNode<br/>SummaryAgent"]
        DynAgents["N 个 domain_agent 节点<br/>从 yml 派生"]
    end

    subgraph DomainLayer["域执行层"]
        DomainAgents["Domain Agents<br/>ReactAgent 实例"]
        L2Tool["L2GraphTool<br/>L2 步骤执行器"]
        AskTool["AskUserTool<br/>SKILL 提问工具"]
        WaitHook["WaitingUserHook<br/>BEFORE_MODEL 钩子"]
        SkillInterceptor["SkillStepToolInterceptor<br/>ask_user 门控"]
        StreamInterceptor["StreamingModelInterceptor<br/>THINK/SKILL chunk 推送"]
    end

    subgraph L2Layer["L2 子图层"]
        L2Graph["L2 CompiledGraph<br/>子图"]
        GraphEngine["GraphExecutionEngine<br/>执行 L2 子图"]
    end

    subgraph SSELayer["SSE 推送层"]
        SinkRegistry["StepResultSinkRegistry<br/>session → Sinks.Many"]
        SSE["SSE → 前端"]
    end

    subgraph InterruptStack["中断机制（4 层栈）"]
        direction TB
        IL1["Layer 1: Tool 层<br/>AskUserTool / L2GraphTool<br/>写 WAITING_QUESTION"]
        IL2["Layer 2: Interceptor 层<br/>SkillStepToolInterceptor<br/>INTERRUPTED 时阻塞 ask_user"]
        IL3["Layer 3: Hook 层<br/>WaitingUserHook (BEFORE_MODEL)<br/>检测 WAITING_USER → jump_to=end"]
        IL4["Layer 4: Graph 层<br/>interruptBefore(waitUserNode)<br/>暂停 StateGraph"]
        IL1 --> IL2 --> IL3 --> IL4
    end

    subgraph LifecycleLayer["生命周期观察者"]
        LifecycleListener["OrchestrationLifecycleListener<br/>当前仅日志，不推 SSE"]
    end

    User -->|userInput| Router
    Router -->|"route to 编排 domain"| Agent
    Agent <-->|"读写外部状态"| StateSvc
    Agent <-->|"同步状态"| StateBridge
    Agent -->|"LLM 拆解"| DecomposeClient
    Agent -->|"启动/恢复"| Graph

    Graph --- PlanNode
    Graph --- ExecNode
    Graph --- CondNode
    Graph --- WaitNode
    Graph --- PrepSummary
    Graph --- SumNode
    Graph --- DynAgents

    PlanNode --> ExecNode --> CondNode
    CondNode -->|"next/replan"| ExecNode
    CondNode -->|"WAITING_USER"| WaitNode
    CondNode -->|"all done"| PrepSummary
    PrepSummary --> SumNode

    ExecNode -->|"routeByIntent"| DomainAgents
    DomainAgents -->|"L2 步骤"| L2Tool
    DomainAgents -->|"SKILL 步骤"| AskTool
    DomainAgents -.->|"BEFORE_MODEL"| WaitHook
    DomainAgents -.->|"tool intercept"| SkillInterceptor
    DomainAgents -.->|"model intercept"| StreamInterceptor

    L2Tool <-->|"读父状态 via orchestrationGraphRef"| Graph
    L2Tool -->|"执行"| GraphEngine
    GraphEngine --> L2Graph

    L2Tool -->|"emit COMPLETE/CHUNK"| SinkRegistry
    CondNode -->|"emit SKILL COMPLETE"| SinkRegistry
    StreamInterceptor -->|"emit THINK/SKILL CHUNK"| SinkRegistry
    SinkRegistry --> SSE
    SSE --> User

    Graph -.->|"lifecycle events"| LifecycleListener

    L2Tool -.->|"Layer 1"| IL1
    SkillInterceptor -.->|"Layer 2"| IL2
    WaitHook -.->|"Layer 3"| IL3
    Graph -.->|"Layer 4"| IL4

    classDef godClass fill:#ffcccc,stroke:#cc0000,stroke-width:3px,color:#000
    classDef loggingOnly fill:#ffebcc,stroke:#cc8800,stroke-width:2px,color:#000
    classDef sseEmitter fill:#cce5ff,stroke:#0066cc,stroke-width:2px,color:#000
    class Agent godClass
    class LifecycleListener loggingOnly
    class L2Tool,CondNode,StreamInterceptor sseEmitter
```

**关键观察**：

- `OrchestrationAgent`（红色）是 God Class，承担入口路由、拆解、图执行、状态同步、L1 扫描 5 类职责
- SSE 事件有 4 个发射点（蓝色），生命周期监听器（橙色）仅做日志，违反单一出口原则
- 4 层中断栈跨 Tool、Interceptor、Hook、Graph 四种机制，任何一层失效都会破坏中断语义
- `L2GraphTool` 通过 `orchestrationGraphRef` 反向读父图状态，形成图与子图的双向耦合

### 1.5.2 当前类图

下图展示编排包内全部 Java 类的结构关系。红色标注 God Class 与超长方法，橙色标注死代码类。

```mermaid
classDiagram
    class DomainHandler {
        <<interface>>
        +handle(sessionId, userInput) Flux
        +getDomainName() String
    }

    class OrchestrationAgent {
        -orchestrationGraph: CompiledGraph
        -stateService: OrchestrationStateService
        -stateBridge: OrchestrationStateBridge
        -sinkRegistry: StepResultSinkRegistry
        -domainRouter: DomainRouter
        -decomposeChatClient: ChatClient
        -subGraphProperties: SubGraphProperties
        -subGraphRegistry: SubGraphRegistry
        -objectMapper: ObjectMapper
        -domainServiceRegistry: DomainServiceRegistry
        -globalSessionStore: MemorySessionStateStoreAdapter
        -orchestrationProperties: OrchestrationProperties
        +handle(sessionId, userInput) Flux
        +getDomainName() String
        -handleWaitingUser(sessionId, userInput) Flux
        -decomposeByIntent(input, steps, q) DecomposeResult
        -applyDecomposeOperations(ops, state) Map
        -startOrchestration(sessionId, userInput) Flux
        -resumeGraph(sessionId, updateData) Flux
        -scanL1Interrupts(sessionId) L1InterruptScanResult
        -extractFinalResult(sessionId) Flux
        -createStepFromIntent(intent, stepId) OrchestrationStep
    }

    class StepPreparator {
        +prepareStep(state) Map
        -parsePlanToSteps(planText) List
        -buildStepInput(step, state) String
        -handleReplanSteps(state) Map
        -isSkillIntent(intent) boolean
    }

    class OrchestrationCondition {
        +checkAndRoute(state) Map
        -findNextPendingStep(steps) int
        -compareStepResults(results, threshold, cmp) boolean
        -evaluateCondition(step, state) boolean
        -scopeResultsForDependency(dep, results) Map
        -findStepByIndexOrId(indexOrId, steps) OrchestrationStep
    }

    class OrchestrationGraphConfig {
        +orchestrationGraph(...) CompiledGraph
        -routeByIntent(state) String
        -routeAfterCondition(state) String
        -routeAfterWaitUser(state) String
    }

    class OrchAgentConfig {
        +plannerAgent(...) ReactAgent
        +domainAgents(...) Map
        +domainToAgentMap(...) Map
        +summaryAgent(...) ReactAgent
    }

    class L2GraphTool {
        -graph: CompiledGraph
        -graphExecutionEngine: GraphExecutionEngine
        -orchestrationGraphRef: AtomicReference
        +call(input) String
        -executeNew(threadId, input) String
        -resumeExisting(threadId, input) String
        -cancelSubGraph(threadId) void
    }

    class AskUserTool {
        -orchestrationGraphRef: AtomicReference
        -sinkRegistry: StepResultSinkRegistry
        +call(question) String
    }

    class WaitingUserHook {
        +getType() HookType
        +onBeforeModel(state) Map
    }

    class SkillStepToolInterceptor {
        -intentTypeCache: Map
        +intercept(request) Object
    }

    class StreamingModelInterceptor {
        -sinkRegistry: StepResultSinkRegistry
        -streamingMode: StreamingMode
        +intercept(request) Object
    }

    class OrchestrationStateBridge {
        -stateService: OrchestrationStateService
        +syncFromGraphState(sessionId, state) void
    }

    class StepResultSinkRegistry {
        -sinks: ConcurrentHashMap
        +getOrCreate(sessionId) Sinks.Many
        +emitChunk(sessionId, chunk) void
    }

    class OrchestrationStateService {
        -states: ConcurrentHashMap
        -pendingInputs: LinkedList
        +getOrCheckExpired(sessionId) OrchestrationState
        +update(sessionId, updater) void
    }

    class OrchestrationLifecycleListener {
        +onNodeStart(state, node) void
        +onNodeEnd(state, node) void
    }

    class OrchestrationSummary {
        +buildSummaryPrompt(state) Map
    }

    class OrchestrationRelevance {
        +classifyInput(input) String
    }

    class OrchestrationStep {
        +stepId: String
        +intent: String
        +domain: String
        +status: StepStatus
        +rewrittenInput: String
        +l2ThreadId: String
        +dependsOnStepIndex: String
        +conditionalAnswer: ConditionalAnswer
        +cancelSignal: boolean
    }

    class OrchestrationStateKeys {
        <<constants>>
        +STEPS
        +CURRENT_STEP_INDEX
        +STEP_RESULTS
        +WAITING_QUESTION
        +WAITING_STEP_ID
        +L2_STEP_THREAD_MAP
        +ORCH_STATUS
    }

    class OrchestrationProperties {
        +agents: List
        +global: GlobalConfig
    }

    class ConditionalAnswer {
        +condition: String
        +answer: String
        +targetStepId: String
    }

    DomainHandler <|.. OrchestrationAgent : implements

    OrchestrationAgent ..> OrchestrationGraphConfig : creates graph
    OrchestrationAgent ..> OrchAgentConfig : creates agents
    OrchestrationAgent ..> StepPreparator : uses
    OrchestrationAgent ..> OrchestrationCondition : uses
    OrchestrationAgent ..> OrchestrationSummary : uses
    OrchestrationAgent ..> L2GraphTool : uses
    OrchestrationAgent ..> AskUserTool : uses

    OrchestrationGraphConfig ..> StepPreparator : uses
    OrchestrationGraphConfig ..> OrchestrationCondition : uses
    OrchestrationGraphConfig ..> OrchestrationSummary : uses

    OrchAgentConfig ..> L2GraphTool : configures
    OrchAgentConfig ..> AskUserTool : configures
    OrchAgentConfig ..> WaitingUserHook : configures
    OrchAgentConfig ..> SkillStepToolInterceptor : configures
    OrchAgentConfig ..> StreamingModelInterceptor : configures

    L2GraphTool ..> OrchestrationStateKeys : reads
    L2GraphTool ..> OrchestrationStep : reads

    AskUserTool ..> OrchestrationStateKeys : writes
    AskUserTool ..> StepResultSinkRegistry : emits

    StepPreparator ..> OrchestrationStateKeys : reads/writes
    StepPreparator ..> OrchestrationStep : creates

    OrchestrationCondition ..> OrchestrationStateKeys : reads/writes
    OrchestrationCondition ..> OrchestrationStep : reads/writes
    OrchestrationCondition ..> StepResultSinkRegistry : emits

    OrchestrationStateBridge ..> OrchestrationStateService : syncs to
    OrchestrationStateService ..> OrchestrationStep : contains

    OrchestrationStep ..> ConditionalAnswer : contains
    OrchestrationStep ..> OrchestrationStateKeys : referenced by

    note for OrchestrationAgent "1525 LOC God Class\napplyDecomposeOperations: 582 LOC 单方法\n12 个注入字段, 8 个单方法使用"
    note for OrchestrationRelevance "DEAD CODE: 90 行\n无调用者, 待清理"
    note for OrchestrationStateService "pendingInputs 队列: DEAD\n只写入队, 无消费者"
    note for OrchestrationStep "dependsOnStepIndex 误命名\n重映射后存储 stepId 字符串"
    note for OrchestrationCondition "compareStepResults 用贪婪正则\n匹配文本中所有数字"
```

**类图说明**：

- `OrchestrationAgent` 实现 `DomainHandler` 接口，依赖 12 个注入字段，是核心 God Class
- `OrchestrationGraphConfig` 与 `OrchAgentConfig` 是两个配置类，分别构建 StateGraph 与 ReactAgent
- `L2GraphTool` 与 `AskUserTool` 都持有 `orchestrationGraphRef`（反向引用父图），形成双向耦合
- `OrchestrationRelevance` 与 `pendingInputs` 是死代码（橙色标注）
- `OrchestrationStep.dependsOnStepIndex` 字段误命名，实际存储 stepId 字符串
- `OrchestrationCondition.compareStepResults` 用贪婪正则匹配文本中所有数字，存在误匹配风险

### 1.5.3 意图分解与执行流程图

下图展示 4 种核心流程：新编排、中断加回答、中断加新意图、条件性回答。4 种流程共享 `executeStepNode`、`conditionCheckNode` 等节点，但在拆解与状态更新路径上分叉。

```mermaid
flowchart TB
    subgraph Flow1["Flow 1: 新编排（蓝色）"]
        direction TB
        F1U[/"用户: 查收入, 买600股, 转1000"/]
        F1Router[DomainRouter 路由]
        F1Start["startOrchestration<br/>ORCH_STATUS=PLANNING"]
        F1Scan["scanL1Interrupts<br/>检查 L1 上下文"]
        F1Plan["planNode<br/>PlannerAgent 生成 orch_plan"]
        F1Exec["executeStepNode<br/>parsePlanToSteps<br/>→ BILL_QUERY, WEALTH_PURCHASE, TRANSFER"]
        F1Route1["routeByIntent<br/>BILL_QUERY → wealth_agent"]
        F1L2["L2GraphTool<br/>执行 bill_query L2 子图"]
        F1Cond["conditionCheckNode<br/>检查状态 → nextStep"]
        F1Loop["循环: routeByIntent<br/>→ domain agent → conditionCheckNode"]
        F1Summary["prepareSummary → summarizeNode → END"]

        F1U --> F1Router --> F1Start --> F1Scan --> F1Plan --> F1Exec
        F1Exec --> F1Route1 --> F1L2 --> F1Cond --> F1Loop --> F1Summary
    end

    subgraph Flow2["Flow 2: 中断 + 回答（绿色）"]
        direction TB
        F2L2["L2GraphTool 执行<br/>需要用户信息"]
        F2Write["写 WAITING_QUESTION<br/>步骤标记 INTERRUPTED"]
        F2Hook["WaitingUserHook 检测 WAITING_USER<br/>jump_to=end 终止 ReactAgent"]
        F2Cond["conditionCheckNode<br/>ORCH_STATUS=WAITING_USER"]
        F2Wait["interruptBefore(waitUserNode)<br/>暂停图"]
        F2U[/"用户: 先转5000, 再买600股"/]
        F2Handle["handleWaitingUser<br/>decomposeByIntent"]
        F2Split["LLM 拆分:<br/>ANSWER(转5000→TRANSFER)<br/>ANSWER(买600股→WEALTH_PURCHASE)"]
        F2Apply["applyDecomposeOperations<br/>Pass2: ANSWER 更新 rewrittenInput"]
        F2Resume["恢复图 → executeStepNode<br/>→ routeByIntent → domain agent"]

        F2L2 --> F2Write --> F2Hook --> F2Cond --> F2Wait
        F2Wait -.->|"用户回答"| F2U
        F2U --> F2Handle --> F2Split --> F2Apply --> F2Resume
    end

    subgraph Flow3["Flow 3: 中断 + 新意图（橙色）"]
        direction TB
        F3U[/"用户: 查收入<br/>(TRANSFER 正在 INTERRUPTED)"/]
        F3Handle["handleWaitingUser<br/>decomposeByIntent"]
        F3Split["LLM 拆分:<br/>INSERT(BILL_QUERY)<br/>MERGE(TRANSFER 上下文)"]
        F3Pass1["Pass1: INSERT 创建新 BILL_QUERY 步骤<br/>插入到 INTERRUPTED 之后<br/>设置 ConditionalAnswer 自动恢复"]
        F3Pass2["Pass2: MERGE 合并新信息<br/>到已有 PENDING 步骤"]
        F3Resume["恢复图<br/>自动恢复 INTERRUPTED 步骤<br/>→ 继续执行"]

        F3U --> F3Handle --> F3Split --> F3Pass1 --> F3Pass2 --> F3Resume
    end

    subgraph Flow4["Flow 4: 条件性回答（紫色）"]
        direction TB
        F4U[/"用户: 如果超过1万就转5000"/]
        F4Handle["handleWaitingUser<br/>decomposeByIntent"]
        F4Split["LLM 拆分:<br/>CONDITION(TRANSFER, >1万, 转5000)"]
        F4Apply["applyDecomposeOperations<br/>CONDITION → 设置 ConditionalAnswer"]
        F4Exec["步骤执行<br/>conditionCheckNode 评估条件"]
        F4Branch{"条件满足?"}
        F4Yes["满足 → 自动恢复<br/>用 answer 作为输入"]
        F4No["不满足 → 跳过/重新规划"]

        F4U --> F4Handle --> F4Split --> F4Apply --> F4Exec --> F4Branch
        F4Branch -->|"是"| F4Yes
        F4Branch -->|"否"| F4No
    end

    classDef flow1 fill:#cce5ff,stroke:#0066cc,stroke-width:2px,color:#000
    classDef flow2 fill:#ccffcc,stroke:#006600,stroke-width:2px,color:#000
    classDef flow3 fill:#ffe5cc,stroke:#cc6600,stroke-width:2px,color:#000
    classDef flow4 fill:#f0ccff,stroke:#660066,stroke-width:2px,color:#000

    class F1U,F1Router,F1Start,F1Scan,F1Plan,F1Exec,F1Route1,F1L2,F1Cond,F1Loop,F1Summary flow1
    class F2L2,F2Write,F2Hook,F2Cond,F2Wait,F2U,F2Handle,F2Split,F2Apply,F2Resume flow2
    class F3U,F3Handle,F3Split,F3Pass1,F3Pass2,F3Resume flow3
    class F4U,F4Handle,F4Split,F4Apply,F4Exec,F4Branch,F4Yes,F4No flow4
```

**6 种 DecomposeOperation 类型与效果**：

下图展示 `applyDecomposeOperations` 处理的 6 种操作类型，分两个 Pass 执行。Pass 1 处理结构性变更（CANCEL、INSERT），Pass 2 处理内容性更新（ANSWER、MERGE、CONDITION）。

```mermaid
flowchart LR
    subgraph Pass1["Pass 1: 结构性变更"]
        direction TB
        INSERT["INSERT<br/>创建新步骤<br/>插入到 INTERRUPTED 之后<br/>设置 ConditionalAnswer 自动恢复"]
        CANCEL["CANCEL<br/>按 intent 取消特定步骤<br/>设置 cancelSignal=true"]
        CANCEL_ALL["CANCEL_ALL<br/>取消所有非 COMPLETED 步骤<br/>批量设置 cancelSignal"]
    end

    subgraph Pass2["Pass 2: 内容性更新"]
        direction TB
        ANSWER["ANSWER<br/>更新 PENDING 步骤的 rewrittenInput<br/>用用户回答替换"]
        MERGE["MERGE<br/>合并新信息到已有<br/>PENDING/INTERRUPTED 步骤的 rewrittenInput"]
        CONDITION["CONDITION<br/>设置 ConditionalAnswer<br/>(condition + answer + targetStepId)"]
    end

    subgraph Effects["效果"]
        direction TB
        E1["新步骤加入计划"]
        E2["步骤标记 CANCELLED"]
        E3["所有步骤标记 CANCELLED"]
        E4["步骤输入被回答替换"]
        E5["步骤输入被信息丰富"]
        E6["步骤绑定条件性自动恢复"]
    end

    INSERT --> E1
    CANCEL --> E2
    CANCEL_ALL --> E3
    ANSWER --> E4
    MERGE --> E5
    CONDITION --> E6

    classDef pass1 fill:#ffe5cc,stroke:#cc6600,stroke-width:2px,color:#000
    classDef pass2 fill:#cce5ff,stroke:#0066cc,stroke-width:2px,color:#000
    classDef effect fill:#f5f5f5,stroke:#666666,stroke-width:1px,color:#000

    class INSERT,CANCEL,CANCEL_ALL pass1
    class ANSWER,MERGE,CONDITION pass2
    class E1,E2,E3,E4,E5,E6 effect
```

**流程说明**：

- Flow 1 是默认路径，PlannerAgent 一次性生成全部步骤，顺序执行
- Flow 2 是最常见的中断恢复路径，用户回答可能包含多个步骤的信息，需要 LLM 拆分
- Flow 3 是 Intent Merge 语义，新意图不取消旧步骤，而是合并信息到已有 PENDING 步骤
- Flow 4 是条件性回答，`ConditionalAnswer` 绑定到步骤，`conditionCheckNode` 在执行前评估条件
- 6 种操作分两个 Pass 执行，Pass 1 先处理结构变更（INSERT/CANCEL/CANCEL_ALL），Pass 2 再处理内容更新（ANSWER/MERGE/CONDITION），避免顺序依赖问题
- INSERT 操作会自动设置 `ConditionalAnswer` 在 INTERRUPTED 步骤上，实现步骤的自动恢复

### 1.5.4 优化后架构总览图

下图展示优化后的目标架构。绿色标注新增组件，蓝色标注变更组件，灰色标注未变组件。核心变化是将 God Class 拆分为 6 个职责单一的组件，SSE 事件统一到生命周期监听器，状态变更统一到 `StepTransitionManager`。

```mermaid
flowchart TB
    User([用户])

    subgraph EntryLayer["编排入口层"]
        Router["DomainRouter<br/>未变"]
        Agent["OrchestrationAgent<br/>精简至 ~250 LOC<br/>仅 4 个共享依赖"]
        RequestRouter["OrchestrationRequestRouter<br/>NEW: 路由 PLANNING/WAITING_USER/EXECUTING"]
        StateSvc["OrchestrationStateService<br/>变更: 移除 pendingInputs"]
        StateBridge["OrchestrationStateBridge<br/>未变"]
    end

    subgraph DecomposeLayer["拆解层（NEW）"]
        Planner["PlannerAgent<br/>首问意图拆解<br/>LLM → 步骤列表 + rewrittenInput"]
        Decomposer["WaitingUserDecomposer<br/>NEW: decomposeByIntent + 4 级回退"]
        OpExecutor["DecomposeOperationExecutor<br/>NEW: 2-Pass 策略模式执行"]
        Strategies["4 个 DecomposeOperationStrategy<br/>NEW: Insert/Answer/Merge/Condition<br/>+ CANCEL/CANCEL_ALL 保留为方法"]
        DecomposeCtx["DecomposeContext<br/>NEW: 跨 Pass 共享状态"]
    end

    subgraph GraphLayer["StateGraph 控制层"]
        Graph["CompiledGraph<br/>未变"]
        PlanNode["planNode<br/>调用 PlannerAgent 意图拆解"]
        ExecNode["executeStepNode<br/>StepPreparator 未变"]
        CondNode["conditionCheckNode<br/>变更: 委托 ConditionEvaluator"]
        WaitNode["waitUserNode<br/>未变"]
        SumNode["summarizeNode<br/>未变"]
    end

    subgraph DomainLayer["域执行层"]
        DomainAgents["Domain Agents<br/>未变"]
        StepTypeResolver["StepTypeResolver<br/>NEW: 从 yml intentTypeCache 解析类型"]
        StepExecutor["StepExecutor 接口<br/>NEW: 统一执行入口"]
        L2Executor["L2StepExecutor<br/>NEW: implements StepExecutor"]
        SkillExecutor["SkillStepExecutor<br/>NEW: implements StepExecutor"]
        TransitionMgr["StepTransitionManager<br/>NEW: 状态变更单一入口"]
        CondEvaluator["ConditionEvaluator<br/>NEW: 结构化条件评估"]
        ReplanMerge["ReplanMergeStrategy<br/>NEW: Intent Merge 语义"]
    end

    subgraph L2Layer["L2 子图层"]
        L2Tool["L2GraphTool<br/>变更: 移除 SSE emit"]
        L2Graph["L2 CompiledGraph<br/>未变"]
        GraphEngine["GraphExecutionEngine<br/>未变"]
    end

    subgraph SSELayer["SSE 推送层"]
        SinkRegistry["StepResultSinkRegistry<br/>未变"]
        SSE["SSE → 前端"]
    end

    subgraph LifecycleLayer["生命周期观察者"]
        LifecycleListener["OrchestrationLifecycleListener<br/>变更: 统一发射 SSE 生命周期事件"]
        L1Scanner["L1InterruptScanner<br/>NEW: 扫描 L1 中断 + 检测取消信号"]
        GraphRunner["GraphRunner<br/>NEW: 启动/恢复/提取结果"]
    end

    User -->|"首问 / 回答"| Router
    Router --> Agent
    Agent --> RequestRouter

    RequestRouter -->|"PLANNING<br/>(首问)"| GraphRunner
    RequestRouter -->|"WAITING_USER<br/>(回答/打岔)"| Decomposer
    RequestRouter -->|"EXECUTING<br/>(恢复)"| GraphRunner

    %% === 首问意图拆解路径 ===
    GraphRunner -->|"启动"| Graph
    PlanNode -->|"调用"| Planner
    Planner -->|"步骤列表 → parsePlanIntoSteps"| ExecNode

    %% === 回答意图拆解路径 ===
    Decomposer --> OpExecutor
    OpExecutor --> Strategies
    OpExecutor --> DecomposeCtx

    %% === Graph 内部流转 ===
    Graph --- PlanNode
    Graph --- ExecNode
    Graph --- CondNode
    Graph --- WaitNode
    Graph --- SumNode

    GraphRunner -->|"恢复"| WaitNode

    ExecNode --> CondNode
    CondNode -->|"next/replan"| ExecNode
    CondNode -->|"WAITING_USER"| WaitNode
    CondNode -->|"all done"| SumNode

    ExecNode -->|"routeByIntent"| DomainAgents
    ExecNode --> StepTypeResolver
    DomainAgents --> StepExecutor
    StepExecutor --> L2Executor
    StepExecutor --> SkillExecutor
    L2Executor --> L2Tool
    SkillExecutor --> DomainAgents

    L2Tool --> GraphEngine
    GraphEngine --> L2Graph

    CondNode --> CondEvaluator
    CondNode --> ReplanMerge
    ExecNode --> TransitionMgr
    CondNode --> TransitionMgr
    L2Tool --> TransitionMgr

    LifecycleListener -->|"STEP_START/COMPLETE/INTERRUPT"| SinkRegistry
    SinkRegistry --> SSE
    SSE --> User

    Agent --> L1Scanner
    Graph -.->|"lifecycle events"| LifecycleListener

    classDef newComp fill:#ccffcc,stroke:#006600,stroke-width:3px,color:#000
    classDef changedComp fill:#cce5ff,stroke:#0066cc,stroke-width:2px,color:#000
    classDef unchangedComp fill:#f5f5f5,stroke:#666666,stroke-width:1px,color:#000

    class Planner,RequestRouter,Decomposer,OpExecutor,Strategies,DecomposeCtx,StepTypeResolver,StepExecutor,L2Executor,SkillExecutor,TransitionMgr,CondEvaluator,ReplanMerge,L1Scanner,GraphRunner newComp
    class Agent,CondNode,L2Tool,LifecycleListener,StateSvc,PlanNode changedComp
    class Router,StateBridge,Graph,ExecNode,WaitNode,SumNode,DomainAgents,L2Graph,GraphEngine,SinkRegistry,SSE unchangedComp
```

**优化要点**：

- `OrchestrationAgent` 从 1525 LOC 精简至 ~250 LOC，仅保留 4 个共享依赖（`requestRouter`、`graphRunner`、`stateService`、`sinkRegistry`）
- 拆解逻辑提取到 `WaitingUserDecomposer` + `DecomposeOperationExecutor`，6 种操作用策略模式实现，每个策略类约 50 LOC
- `StepTypeResolver` 从 yml `intentTypeCache` 解析步骤类型，替代 `l2ThreadId != null` 运行时检查，消除首次执行误分类
- `StepTransitionManager` 统一 13+ 状态写入点为单一入口，所有状态转换（transition、interrupt、complete、bindL2Thread）都经过它，消除状态多源问题
- `ConditionEvaluator` 用结构化字段提取替代贪婪正则，先解析条件左侧字段名，再在结果中定位语义对应的数字，消除数字误匹配
- `OrchestrationLifecycleListener` 统一发射 SSE 事件（STEP_START、STEP_COMPLETE、STEP_INTERRUPT），移除 `L2GraphTool` 与 `OrchestrationCondition` 的 SSE 发射职责
- `ReplanMergeStrategy` 用 Intent Merge 替代 SKIPPED Replan Cleanup，统一 replan 语义，新意图合并到已有 PENDING 步骤而非取消

### 1.5.5 优化后类图

下图展示优化后的目标类结构。绿色标注新增类，蓝色标注变更类，灰色标注未变类。

```mermaid
classDiagram
    class DomainHandler {
        <<interface>>
        +handle(sessionId, userInput) Flux
        +getDomainName() String
    }

    class OrchestrationAgent {
        -requestRouter: OrchestrationRequestRouter
        -graphRunner: GraphRunner
        -stateService: OrchestrationStateService
        -sinkRegistry: StepResultSinkRegistry
        +handle(sessionId, userInput) Flux
        +getDomainName() String
    }

    class OrchestrationRequestRouter {
        -decomposer: WaitingUserDecomposer
        -stateService: OrchestrationStateService
        +route(sessionId, state, userInput) RoutingDecision
    }

    class WaitingUserDecomposer {
        -decomposeChatClient: ChatClient
        -operationExecutor: DecomposeOperationExecutor
        +decomposeAndApply(input, steps, q) DecomposeResult
        -classifyInput(input) String
        -fallbackReplan(sessionId) Flux
    }

    class DecomposeOperationExecutor {
        -strategies: Map
        +execute(operations, context) DecomposeResult
        -executePass1(operations, context) void
        -executePass2(operations, context) void
        -reorderPendingSteps(context) void
    }

    class DecomposeOperationStrategy {
        <<interface>>
        +type() DecomposeOpType
        +pass() int
        +apply(operation, context) void
    }

    class InsertOperation {
        +type() DecomposeOpType
        +pass() int
        +apply(operation, context) void
    }

    class CancelOperation {
        +type() DecomposeOpType
        +pass() int
        +apply(operation, context) void
    }

    class CancelAllOperation {
        +type() DecomposeOpType
        +pass() int
        +apply(operation, context) void
    }

    class AnswerOperation {
        +type() DecomposeOpType
        +pass() int
        +apply(operation, context) void
    }

    class MergeOperation {
        +type() DecomposeOpType
        +pass() int
        +apply(operation, context) void
    }

    class ConditionOperation {
        +type() DecomposeOpType
        +pass() int
        +apply(operation, context) void
    }

    class DecomposeContext {
        +stepsMutable: List
        +interruptedStep: OrchestrationStep
        +l2ThreadMap: Map
        +updateData: Map
        +appliedCount: int
    }

    class L1InterruptScanner {
        -domainServiceRegistry: DomainServiceRegistry
        +scan(sessionId) L1InterruptScanResult
        +detectCancelSignal(input) CancelledL1Intent
    }

    class GraphRunner {
        -domainRouter: DomainRouter
        -globalSessionStore: MemorySessionStateStoreAdapter
        -orchestrationProperties: OrchestrationProperties
        +startOrchestration(sessionId, input, graph) Flux
        +resumeGraph(sessionId, updateData, graph) Flux
        +extractFinalResult(sessionId, graph) Flux
    }

    class StepTypeResolver {
        -intentTypeCache: Map
        +resolve(step) StepType
    }

    class StepType {
        <<enumeration>>
        L2
        SKILL
    }

    class StepExecutor {
        <<interface>>
        +execute(step, input, state) StepResult
        +resume(step, input, state) StepResult
        +cancel(step, state) void
    }

    class L2StepExecutor {
        -graphExecutionEngine: GraphExecutionEngine
        -orchestrationGraphRef: AtomicReference
        +execute(step, input, state) StepResult
        +resume(step, input, state) StepResult
        +cancel(step, state) void
    }

    class SkillStepExecutor {
        +execute(step, input, state) StepResult
        +resume(step, input, state) StepResult
        +cancel(step, state) void
    }

    class StepTransitionManager {
        +transition(step, newStatus) void
        +interrupt(step, question) void
        +complete(step, result) void
        +bindL2Thread(step, threadId) void
    }

    class ConditionEvaluator {
        +evaluate(step, summaries) boolean
        -extractFieldValue(key, text) Optional
        -evaluateWithLLM(condition, context) boolean
    }

    class ReplanMergeStrategy {
        +merge(existingStep, newIntent) OrchestrationStep
    }

    class OrchestrationLifecycleListener {
        -sinkRegistry: StepResultSinkRegistry
        +onNodeStart(state, node) void
        +onNodeEnd(state, node) void
    }

    class StepPreparator {
        +prepareStep(state) Map
    }

    class OrchestrationCondition {
        +checkAndRoute(state) Map
    }

    class OrchestrationGraphConfig {
        +orchestrationGraph(...) CompiledGraph
    }

    class OrchAgentConfig {
        +plannerAgent(...) ReactAgent
        +domainAgents(...) Map
    }

    class L2GraphTool {
        -graph: CompiledGraph
        -graphExecutionEngine: GraphExecutionEngine
        +call(input) String
    }

    class AskUserTool {
        -orchestrationGraphRef: AtomicReference
        +call(question) String
    }

    class OrchestrationStateService {
        -states: ConcurrentHashMap
        +getOrCheckExpired(sessionId) OrchestrationState
        +update(sessionId, updater) void
    }

    class OrchestrationStep {
        +stepId: String
        +intent: String
        +domain: String
        +status: StepStatus
        +rewrittenInput: String
        +l2ThreadId: String
        +dependsOnStepIds: String
        +conditionalAnswer: ConditionalAnswer
    }

    DomainHandler <|.. OrchestrationAgent : implements

    OrchestrationAgent --> OrchestrationRequestRouter : delegates
    OrchestrationAgent --> GraphRunner : delegates
    OrchestrationAgent --> OrchestrationStateService : reads
    OrchestrationAgent --> StepResultSinkRegistry : uses

    OrchestrationRequestRouter --> WaitingUserDecomposer : delegates
    OrchestrationRequestRouter --> OrchestrationStateService : reads

    WaitingUserDecomposer --> DecomposeOperationExecutor : delegates

    DecomposeOperationExecutor --> DecomposeOperationStrategy : uses
    DecomposeOperationExecutor --> DecomposeContext : uses

    DecomposeOperationStrategy <|.. InsertOperation
    DecomposeOperationStrategy <|.. AnswerOperation
    DecomposeOperationStrategy <|.. MergeOperation
    DecomposeOperationStrategy <|.. ConditionOperation

    StepExecutor <|.. L2StepExecutor
    StepExecutor <|.. SkillStepExecutor

    L2StepExecutor --> L2GraphTool : uses
    L2StepExecutor --> StepTypeResolver : uses

    OrchestrationCondition --> ConditionEvaluator : delegates
    OrchestrationCondition --> ReplanMergeStrategy : uses
    OrchestrationCondition --> StepTransitionManager : uses

    StepPreparator --> StepTypeResolver : uses
    StepPreparator --> StepTransitionManager : uses

    L2GraphTool --> StepTransitionManager : uses

    OrchestrationLifecycleListener --> StepResultSinkRegistry : emits SSE

    GraphRunner --> OrchestrationStateService : updates

    L1InterruptScanner --> OrchestrationStateService : reads

    note for OrchestrationAgent "CHANGED: 精简至 ~250 LOC\n仅 4 个共享依赖"
    note for OrchestrationRequestRouter "NEW: 从 handle + handleWaitingUser 提取"
    note for WaitingUserDecomposer "NEW: 从 handleWaitingUser + decomposeByIntent 提取"
    note for DecomposeOperationExecutor "NEW: 从 applyDecomposeOperations 582 LOC 提取\n策略模式替代 switch/case"
    note for DecomposeOperationStrategy "NEW: 6 个实现类\n每个约 50 LOC"
    note for L1InterruptScanner "NEW: 从 scanL1Interrupts + detectCancelSignal 提取"
    note for GraphRunner "NEW: 从 startOrchestration + resumeGraph + extractFinalResult 提取"
    note for StepTypeResolver "NEW: 替代 l2ThreadId != null 检查\n从 yml intentTypeCache 派生"
    note for StepExecutor "NEW: 统一 L2/SKILL 执行入口"
    note for StepTransitionManager "NEW: 统一 13+ 状态写入点\n单一状态变更入口"
    note for ConditionEvaluator "NEW: 结构化字段提取\n替代贪婪正则"
    note for ReplanMergeStrategy "NEW: Intent Merge 语义\n替代 SKIPPED Replan Cleanup"
    note for OrchestrationLifecycleListener "CHANGED: 统一发射 SSE 事件\n移除 L2GraphTool/Condition 的 SSE 职责"
    note for L2GraphTool "CHANGED: 移除 SSE emit\n移至 LifecycleListener"
    note for OrchestrationCondition "CHANGED: 条件评估委托 ConditionEvaluator"
    note for OrchestrationStep "CHANGED: dependsOnStepIndex → dependsOnStepIds"
    note for OrchestrationStateService "CHANGED: 移除 pendingInputs 死代码"
```

**类图说明**：

- `OrchestrationAgent` 精简为门面，仅委托 `OrchestrationRequestRouter` 与 `GraphRunner`，从 1525 LOC 降至 ~250 LOC
- 6 个 `DecomposeOperationStrategy` 实现类各自处理一种操作类型，替代 582 行的 `applyDecomposeOperations` switch/case，每个策略类约 50 LOC
- `StepExecutor` 接口统一 L2 与 SKILL 步骤的执行入口，`StepTypeResolver` 从 yml `intentTypeCache` 派生类型，消除 `l2ThreadId != null` 运行时检查
- `StepTransitionManager` 是状态变更的唯一入口，所有状态转换（transition、interrupt、complete、bindL2Thread）都经过它，消除 13+ 写入点的状态多源问题
- `ConditionEvaluator` 用结构化字段提取替代贪婪正则，先解析条件左侧字段名，再在结果中定位语义对应的数字，`evaluateWithLLM` 作为回退
- `OrchestrationLifecycleListener` 变更为统一 SSE 发射点，`L2GraphTool` 与 `OrchestrationCondition` 不再直接推 SSE
- `OrchestrationStep.dependsOnStepIndex` 重命名为 `dependsOnStepIds`，消除误命名
- `OrchestrationStateService` 移除 `pendingInputs` 死代码队列

### 1.5.6 Step 生命周期：输入改写与结果传播

> **定位**：本节用一张端到端数据流图和 6 张场景表，精确展示一个 `OrchestrationStep` 从创建到完成的全过程中，`rewrittenInput` 如何被设置、改写、消费，`STEP_RESULTS` 如何从当前步骤流向后续步骤。所有结论均引用源码 `[File:line]` 证据。

#### Step 数据流总览

```mermaid
flowchart TB
    subgraph Creation["① 创建（rewrittenInput 初始设置）"]
        C1["PlannerAgent JSON<br/>StepPreparator:518<br/>setRewrittenInput(plan.rewrittenInput)"]
        C2["INSERT 操作<br/>OrchestrationAgent:1003<br/>setRewrittenInput(op.content)"]
    end

    subgraph Modification["② 改写（WAITING_USER 期间，applyDecomposeOperations）"]
        M1["ANSWER order=1 Skill<br/>:592/:595<br/>Q&A 累积格式"]
        M2["ANSWER order=1 L2<br/>:601<br/>直接替换"]
        M3["ANSWER order>1<br/>:644<br/>设 CA + 替换"]
        M4["CONDITION<br/>:601+:607<br/>设 CA + 替换"]
        M5["MERGE<br/>:679<br/>语义合并"]
        M6["CANCEL<br/>:397/:433/:452<br/>设为'用户取消该操作'"]
        M7["Auto-resume CA<br/>:544<br/>CA.answerIfMet=原 rewrittenInput"]
    end

    subgraph Construction["③ 输入构建（StepPreparator.prepareStep）"]
        S1[":313 读取 step.rewrittenInput"]
        S2[":328 +步骤边界指令"]
        S3[":331 +同意图已完成步骤上下文"]
        S4[":334 +前序步骤结果 STEP_RESULTS"]
        S5[":337 SKILL→注入 SKILL.md"]
        S6[":380 L1上下文+设 l2ThreadId"]
        S7[":398 INTERRUPTED Skill→注入 Q&A 上下文"]
        S8[":430 → messages = UserMessage enrichedInput"]
    end

    subgraph Execution["④ 执行"]
        E1["L2 NEW<br/>L2GraphTool:186<br/>actualInput → GES.executeGraph"]
        E2["L2 RESUME<br/>L2GraphTool:176<br/>step.rewrittenInput → GES.resumeGraph"]
        E3["SKILL<br/>ReactAgent 执行<br/>接收 UserMessage enrichedInput"]
    end

    subgraph ResultCapture["⑤ 结果捕获（conditionCheckNode）"]
        R1["L2 完成 → STEP_SUMMARIES<br/>L2GraphTool:334"]
        R2["SKILL 完成 → outputKey<br/>ReactAgent 输出"]
        R3["统一写入 STEP_RESULTS<br/>OrchestrationCondition:204-216<br/>3 键: stepId + outputKey + outputKey_text"]
    end

    subgraph Propagation["⑥ 结果传播"]
        P1["StepPreparator:824<br/>enrichWithPriorStepResults<br/>读 s-* 键 → 注入 rewrittenInput"]
        P2["OrchestrationCondition:851<br/>collectStepResults<br/>读 outputKey 键 → 条件评估"]
        P3["OrchestrationCondition:368<br/>findConditionalAnswerTarget<br/>条件满足 → AUTO_RESUME"]
        P4["OrchestrationSummary:60<br/>读 s-* 键 → 最终摘要"]
    end

    C1 & C2 --> S1
    M1 & M2 & M3 & M4 & M5 & M6 & M7 --> S1

    S1 --> S2 --> S3 --> S4 --> S5 --> S6 --> S7 --> S8

    S8 --> E1 & E2 & E3
    E1 --> R1
    E3 --> R2
    R1 & R2 --> R3
    R3 --> P1 & P2 & P3 & P4

    P1 -.->|"注入下一步 rewrittenInput"| S1
    P3 -.->|"AUTO_RESUME → StepPreparator"| S1

    classDef create fill:#ccffcc,stroke:#006600
    classDef modify fill:#ffe5cc,stroke:#cc6600
    classDef construct fill:#cce5ff,stroke:#0066cc
    classDef execute fill:#f0ccff,stroke:#660066
    classDef result fill:#ffcccc,stroke:#cc0000
    classDef propagate fill:#e6f2e6,stroke:#006600

    class C1,C2 create
    class M1,M2,M3,M4,M5,M6,M7 modify
    class S1,S2,S3,S4,S5,S6,S7,S8 construct
    class E1,E2,E3 execute
    class R1,R2,R3 result
    class P1,P2,P3,P4 propagate
```

#### OrchestrationStep 字段速查

| 字段 | 类型 | 作用 | 设置时机 |
|------|------|------|---------|
| `stepId` | String | 稳定唯一 ID（如 `"s-0"`, `"s-ins-a3f2"`） | 创建时 |
| `intent` | String | 具体意图（如 `"BILL_QUERY"`） | 创建时，从 yml 派生 |
| `domain` | String | 域（如 `"BILL"`） | 创建时，从 yml 派生 |
| `rewrittenInput` | String | **自包含输入** — Agent 只看到这个 | 创建时 + 改写时（见下表） |
| `condition` | String | 条件表达式（如 `"收入>10000"`） | PlannerAgent 输出 |
| `status` | StepStatus | 生命周期状态 | 状态机转换 |
| `dependsOnStepIndex` | String | 依赖步骤 ID（可逗号分隔） | PlannerAgent 输出 + replan 重映射 |
| `waitingQuestion` | String | 中断时的问题 | L2/SKILL 中断时 |
| `l2ThreadId` | String | L2 子图线程 ID | L2 首次执行时 |
| `conditionalAnswer` | ConditionalAnswer | 条件性回答 | applyDecomposeOperations |
| `cancelSignal` | boolean | L1 取消信号 | L1 采纳取消时 |

#### rewrittenInput 全场景改写表

> **核心原则**：`rewrittenInput` 是 Agent 的**唯一输入源**。StepPreparator 读取 `step.getRewrittenInput()` 后做丰富注入，但**不追加 `LATEST_USER_INPUT`**（注释 `StepPreparator:311-312` 明确："rewrittenInput is already the complete, enriched input"）。L2GraphTool RESUME 时也直接读 `step.rewrittenInput`（`L2GraphTool:170`），而非 `actualInput`。

| 场景 | 触发条件 | rewrittenInput 变更 | 证据 |
|------|---------|-------------------|------|
| **初始：新编排** | PlannerAgent 生成计划 | `= planJSON.rewrittenInput`，fallback 到 `description` | `StepPreparator:518` |
| **初始：INSERT** | 用户在中断时插入新意图 | `= op.content`（LLM 提取的意图相关部分） | `OrchestrationAgent:1003` |
| **ANSWER order=1 + Skill** | 用户立即回答，且步骤是 SKILL（无 l2ThreadId） | **Q&A 累积**：`"Q1 → A1\nQ2 → A2"` — 保留多轮 ask_user 历史 | `OrchestrationAgent:592/595` |
| **ANSWER order=1 + L2** | 用户立即回答，且步骤是 L2（有 l2ThreadId） | **直接替换**：`= op.content`（如 `"5000"`） | `OrchestrationAgent:601` |
| **ANSWER order>1** | 延迟回答（等 INSERT 完成后再回答） | `= op.content`；同时设 `ConditionalAnswer.answerIfMet = op.content` | `OrchestrationAgent:644` |
| **CONDITION** | 用户说"如果X就Y" | `= op.content`（answer 部分）；同时设 `ConditionalAnswer` 含 condition + answerIfMet | `OrchestrationAgent:601+607` |
| **MERGE** | 同意图新信息合并到已有步骤 | **语义合并**：不重叠时 `existing + "，" + content`；重叠时取更丰富的 | `OrchestrationAgent:679` |
| **CANCEL / CANCEL_ALL** | 用户取消 | `= "用户取消该操作"` | `OrchestrationAgent:397/433/452` |
| **Auto-resume CA** | INSERT 存在但无立即 ANSWER | **不改写** — 保持原 rewrittenInput；设 `CA.answerIfMet = 原rewrittenInput`，INSERT 完成后自动恢复 | `OrchestrationAgent:544` |
| **L1 采纳取消** | L1 域检测到取消信号 | `= "用户取消该操作"` | `StepPreparator:721` |

#### 输入构建管道（StepPreparator.prepareStep）

StepPrePARATOR 对 `rewrittenInput` 做丰富注入，构建最终发送给 Agent 的 `UserMessage`。每一步追加内容，而非替换：

| 步骤 | 代码位置 | 追加内容 | 目的 |
|------|---------|---------|------|
| 1. 读取 | `:313` | `rewrittenInput = step.getRewrittenInput()` (fallback description) | 基础输入 |
| 2. 步骤边界 | `:328` | `【步骤边界】你是第N/M步(intent=X)...只调用匹配工具` | 约束 Agent 行为 |
| 3. 同意图上下文 | `:331→:869` | `【同意图已完成步骤上下文】` + COMPLETED 同 intent 步骤的 rewrittenInput | 消歧义（如"再转1000"→"转给我妈1000"） |
| 4. 前序结果 | `:334→:824` | `【前序步骤结果】` + STEP_RESULTS 中 `s-*` 键的摘要 | 让 Agent 知道前序步骤产出的数据（如余额数值） |
| 5. SKILL 注入 | `:337-375` | `【SKILL执行指令】` + SKILL.md 方法论全文 | SKILL 步骤需要方法论指导 |
| 6. L1 上下文 | `:380→:593` | `【L1上下文】` + activeAgent 信息 + 设 `step.l2ThreadId` | L1 域上下文传递 + L1 threadId 继承 |
| 7. Q&A 上下文 | `:398-428` | 仅 INTERRUPTED Skill：`【之前你问了...】用户回答...` + Memory 历史 | Skill 无检查点，需注入 Q&A 上下文 |

**关键区分**：
- **L2 步骤 RESUME 时不走 StepPreparator 的 Q&A 注入** — L2 子图有检查点，知道自己的上下文
- **L2GraphTool RESUME 时直接读 `step.rewrittenInput`**（`L2GraphTool:170`），而非 `actualInput` — 因为 `actualInput` 包含 StepPreparator 的丰富文本，L2 子图从中会错误提取参数

#### STEP_RESULTS 传播机制

```mermaid
flowchart LR
    subgraph Write["写入"]
        W1["L2 完成<br/>L2GraphTool:334<br/>→ STEP_SUMMARIES[stepId]<br/>= output.getSummary()"]
        W2["SKILL 完成<br/>ReactAgent 输出<br/>→ state[outputKey]<br/>= AssistantMessage"]
    end

    subgraph Unify["统一写入点"]
        U["OrchestrationCondition:204-216<br/>读 STEP_SUMMARIES 或 outputKey fallback<br/>→ STEP_RESULTS 写 3 键"]
    end

    subgraph Keys["STEP_RESULTS 三键"]
        K1["stepId 键<br/>(如 s-0)<br/>→ StepPreparator<br/>→ OrchestrationSummary"]
        K2["outputKey 键<br/>(如 bill_result)<br/>→ 条件评估"]
        K3["outputKey_text 键<br/>(如 bill_result_text)<br/>→ Message 文本变体"]
    end

    subgraph Read["读取"]
        R1["StepPreparator:824<br/>enrichWithPriorStepResults<br/>仅读 s-* 键，跳过 _text"]
        R2["OrchestrationCondition:851<br/>collectStepResults<br/>读 outputKey 键<br/>+ state *_result fallback"]
        R3["OrchestrationCondition:368<br/>条件评估→AUTO_RESUME<br/>scopeResultsForDependency"]
        R4["OrchestrationSummary:60<br/>仅读 s-* 键"]
    end

    W1 --> U
    W2 --> U
    U --> K1 & K2 & K3
    K1 --> R1 & R4
    K2 --> R2 & R3
    K3 --> R2

    classDef write fill:#ffcccc,stroke:#cc0000
    classDef unify fill:#ffe5cc,stroke:#cc6600
    classDef key fill:#fff0cc,stroke:#cc8800
    classDef read fill:#ccffcc,stroke:#006600

    class W1,W2 write
    class U unify
    class K1,K2,K3 key
    class R1,R2,R3,R4 read
```

**domain → outputKey 映射**（从 yml `orchestration.agents[].domain + .outputKey` 构建，`OrchestrationCondition:71-77`）：

| domain | outputKey | yml 行 |
|--------|-----------|-------|
| TRANSFER | `transfer_result` | :269 |
| BILL | `bill_result` | :300 |
| WEALTH | `wealth_result` | :351 |

**条件评估的作用域隔离**（`OrchestrationCondition:573-618` `scopeResultsForDependency`）：
- 条件 `"收入>10000"` 仅在**依赖步骤的 outputKey 结果**中评估
- 防止转账流水号 "TXN277519" 中的数字 277519 错误满足 "收入>100000"
- 当 `dependsOn` 为空时回退到全部结果（未隔离 — 已知风险，见 §2.4）

#### ConditionalAnswer 与 AUTO_RESUME 路径

当用户说"如果收入超过1万就转5000"，数据流如下：

```mermaid
sequenceDiagram
    participant User as 用户
    participant OA as OrchestrationAgent<br/>applyDecomposeOperations
    participant Step as INTERRUPTED Step<br/>(TRANSFER)
    participant OC as OrchestrationCondition<br/>conditionCheckNode
    participant SP as StepPreparator
    participant L2 as L2GraphTool

    User->>OA: "如果收入超过1万就转5000"
    OA->>OA: decomposeByIntent → CONDITION op
    OA->>Step: setConditionalAnswer({<br/>condition="收入>10000",<br/>answerIfMet="5000",<br/>dependsOnStepId="s-ins-abc"<br/>})
    OA->>Step: setRewrittenInput("5000")
    OA->>OA: INSERT BILL_QUERY 步骤 (s-ins-abc)

    Note over Step: 步骤保持 INTERRUPTED<br/>等待依赖步骤完成

    SP->>SP: prepareStep for BILL_QUERY
    L2->>L2: 执行 BILL_QUERY 子图
    L2->>OC: 完成 → STEP_SUMMARIES["s-ins-abc"]=<br/>"账户余额45000, 上月收入8000"

    OC->>OC: conditionCheckNode: 标记 COMPLETED<br/>写 STEP_RESULTS[3 键]
    OC->>OC: findConditionalAnswerTarget<br/>→ 发现 TRANSFER 的 CA.dependsOnStepId="s-ins-abc"
    OC->>OC: scopeResultsForDependency<br/>→ 仅取 bill_result 作用域
    OC->>OC: evaluateCondition("收入>10000", scopedResults)
    OC->>OC: 结果: 8000 > 10000 = false
    alt 条件满足
        OC->>Step: setConditionalAnswer(null) [一次性消费]
        OC->>Step: setStatus(RUNNING)
        OC->>OC: set AUTO_RESUME_STEP_ID, AUTO_RESUME_ANSWER
        OC->>SP: routeAfterCondition → "nextStep"
        SP->>Step: prepareStep → 读 rewrittenInput="5000"
        SP->>L2: 执行 TRANSFER 子图，输入 "5000"
    else 条件不满足
        alt cancelIfNotMet=true
            OC->>Step: setStatus(CANCELLED)
        else cancelIfNotMet=false
            OC->>Step: setConditionalAnswer(null) [清除，不执行]
            OC->>OC: popTopInterrupted → 恢复其他 INTERRUPTED 步骤
        end
    end
```

**关键细节**：
1. **`rewrittenInput` 不在 AUTO_RESUME 路径中被修改** — 它在 `applyDecomposeOperations` 创建 `ConditionalAnswer` 时已设为 `op.content`（如 `"5000"`）。AUTO_RESUME 仅设 `AUTO_RESUME_ANSWER` 供下游消费。
2. **`ConditionalAnswer` 是一次性的** — 条件评估后立即 `setConditionalAnswer(null)` 消费掉。
3. **`AUTO_RESUME_*` 信号也是一次性的** — 下一个 `checkAndRoute` 周期开头清除（`OrchestrationCondition:122-123`）。
4. **条件评估先做代码快速路径**（正则提取数字+比较），失败时回退 LLM 评估（`OrchestrationCondition:676-788`）。

#### OrchestrationStep 类图

> **源码**: `OrchestrationStep.java:1-32`, `ConditionalAnswer.java:1-26`, `StepStatus.java:1-5`

```mermaid
classDiagram
    class OrchestrationStep {
        +String stepId              // 编排内唯一稳定ID "s-0", "s-ins-a3f2"
        +int index                  // 位置序号（插入后可能变化）
        +String domain              // "TRANSFER"/"BILL"/"WEALTH" — from yml
        +String intent              // "TRANSFER_QUERY"/"BILL_QUERY" — from yml
        +String description         // "查询收款人信息"
        +String rewrittenInput      // ★ 自包含输入 — Agent唯一输入源
        +String condition           // "余额>50000"
        +StepStatus status          // 生命周期状态（6值枚举）
        +String dependsOnStepIndex  // 依赖步骤ID（可逗号分隔）
        +String cancelReason        // 取消原因
        +String waitingQuestion     // L2中断时的问题
        +String l2ThreadId          // L2子图threadId
        +ConditionalAnswer conditionalAnswer  // 条件性回答（一次性）
        +boolean cancelSignal       // L1取消意图领养信号
    }

    class ConditionalAnswer {
        +String dependsOnStepId     // 条件依赖的步骤ID
        +String condition           // "收入 > 10000"
        +String answerIfMet         // 条件满足时的答案 "5000"
        +boolean cancelIfNotMet     // 条件不满足时取消步骤
    }

    class StepStatus {
        <<enumeration>>
        PENDING
        RUNNING
        COMPLETED
        INTERRUPTED
        SKIPPED
        CANCELLED
    }

    OrchestrationStep --> StepStatus : status
    OrchestrationStep --> ConditionalAnswer : conditionalAnswer
```

**字段生命周期说明**：

| 字段 | 创建时 | 运行时变更 | 终态 |
|------|--------|-----------|------|
| `stepId` | `StepPreparator:527` 生成 `"s-"+i` 或 `StepPreparator:187` `"s-ins-"+hex+"-"+i` | **不变**（但 @Data 生成 public setter，无强制不可变） | — |
| `index` | 创建时赋值 | replan/insert 时可能重排 | — |
| `rewrittenInput` | PlannerAgent JSON 或 `op.content` | ANSWER/CONDITION/MERGE/CANCEL 改写（见改写表） | 不再变更 |
| `status` | PENDING | 6值状态机转换（见下节） | COMPLETED/SKIPPED/CANCELLED |
| `l2ThreadId` | null | L2 首次执行时绑定（`OrchestrationCondition:147` 中断时绑定；`StepPreparator:639` L1 继承绑定） | 不再变更 |
| `waitingQuestion` | null | L2 中断时设置（`OrchestrationCondition:139`） | resume 后不清除（供 Q&A 注入） |
| `conditionalAnswer` | null | applyDecomposeOperations CONDITION/ANSWER>1 设置 | 评估后立即 null（一次性消费） |
| `cancelSignal` | false | L1 采纳取消时设 true（`StepPreparator:721`） | L2GraphTool 处理后不再变更 |

#### StepStatus 状态机

> **源码证据**: 17 个 setStatus 调用分布在 3 个文件中，覆盖所有合法转换路径。

```mermaid
stateDiagram-v2
    [*] --> PENDING : 创建步骤\nStepPreparator:188/524\nOrchestrationAgent:1004

    PENDING --> RUNNING : 准备执行\nStepPreparator:447\n(正常路径)\n---\nStepPreparator:232\n(Replan首步)

    PENDING --> SKIPPED : 条件不满足\nOrchestrationCondition:900\n(findNextPendingStep)\n---\n冗余条件步骤折叠\nOrchestrationCondition:492\n---\nReplan替换同意图旧步骤\nStepPreparator:220

    PENDING --> CANCELLED : CANCEL/CANCEL_ALL\nOrchestrationAgent:404/439\n(无L2子图)

    RUNNING --> COMPLETED : 正常完成\nOrchestrationCondition:176\n(无cancelSignal)

    RUNNING --> INTERRUPTED : L2 ask_user\nOrchestrationCondition:139\n(WAITING_QUESTION非空)\n---\nDecompose标记\nOrchestrationAgent:365

    RUNNING --> CANCELLED : cancelSignal处理\nOrchestrationCondition:170\n(L2处理取消)

    INTERRUPTED --> RUNNING : AUTO_RESUME\nOrchestrationCondition:300\n(条件满足)\n---\n用户回答后resume\nStepPreparator:447

    INTERRUPTED --> CANCELLED : 条件不满足+cancelIfNotMet\nOrchestrationCondition:397\n---\nCANCEL操作(无L2)\nOrchestrationAgent:404/439/457

    COMPLETED --> [*]
    SKIPPED --> [*]
    CANCELLED --> [*]
```

**转换统计**（17 条转换路径）：

| 转换 | 次数 | 文件:行 | 触发条件 |
|------|------|---------|---------|
| (new)→PENDING | 3 | StepPreparator:188, :524; OrchestrationAgent:1004 | 创建步骤 |
| PENDING→RUNNING | 2 | StepPreparator:232, :447 | 准备执行 |
| PENDING→SKIPPED | 3 | StepPreparator:220; OrchestrationCondition:492, :900 | 条件不满足/冗余/替换 |
| PENDING→CANCELLED | 2 | OrchestrationAgent:404, :439 | CANCEL操作(无L2) |
| RUNNING→COMPLETED | 1 | OrchestrationCondition:176 | 正常完成（快乐路径） |
| RUNNING→INTERRUPTED | 2 | OrchestrationCondition:139; OrchestrationAgent:365 | L2中断/Decompose标记 |
| RUNNING→CANCELLED | 1 | OrchestrationCondition:170 | cancelSignal处理 |
| INTERRUPTED→RUNNING | 2 | OrchestrationCondition:300; StepPreparator:447 | AUTO_RESUME/用户回答 |
| INTERRUPTED→CANCELLED | 3 | OrchestrationCondition:397; OrchestrationAgent:404, :439, :457 | 条件不满足/CANCEL操作 |

**终止态**: COMPLETED、SKIPPED、CANCELLED 一旦到达不再转换。

**两阶段取消**: 当 CANCEL 目标步骤有活跃 L2 子图（l2ThreadId 非空）时，不能直接 setStatus(CANCELLED)。而是：
1. 第一阶段：设 `cancelSignal=true`（`OrchestrationAgent:396/432/451`），步骤保持 INTERRUPTED/PENDING
2. 第二阶段：L2GraphTool 检测 cancelSignal → 调用 GES `cancelAndResumeGraph` → 下一个 checkAndRoute 周期中 `OrchestrationCondition:170` 过渡到 CANCELLED

这确保 L2 子图能干净终止（走 `cancelExecution` 路径），而非被强杀。

#### 编排主循环：checkAndRoute 流程

> **源码**: `OrchestrationCondition.java:118-347` (checkAndRoute), `OrchestrationGraphConfig.java:342-400` (routeAfterCondition)

checkAndRoute 是编排引擎的**心跳**——每步执行完毕后触发，决定下一步走向。它操作 OverAllState 中的信号键来驱动 LangGraph4j 的条件边路由。

```mermaid
flowchart TD
    START([步骤执行完毕]) --> CLEAR["清除一次性信号\nAUTO_RESUME_STEP_ID\nAUTO_RESUME_ANSWER\n:122-123"]

    CLEAR --> CHECK_WQ{WAITING_QUESTION\n非空?}
    CHECK_WQ -->|是| INTERRUPT["标记当前步骤 INTERRUPTED\n:139\n保存 l2ThreadId\nORCH_STATUS=WAITING_USER"]
    INTERRUPT --> ROUTE_WU["→ waitUserNode\n(等用户回答)"]

    CHECK_WQ -->|否| CHECK_RUNNING{当前步骤\nstatus==RUNNING?}
    CHECK_RUNNING -->|否| COLLAPSE
    CHECK_RUNNING -->|是| CHECK_CANCEL{cancelSignal?}
    CHECK_CANCEL -->|是| MARK_CANCEL["当前步骤→CANCELLED\n:170\n取消原因写cancelReason"]
    CHECK_CANCEL -->|否| MARK_COMPLETE["当前步骤→COMPLETED\n:176\n写 STEP_RESULTS[3键]\n推 SSE COMPLETE(SKILL)\n写 Memory agent_summary"]

    MARK_CANCEL --> COLLAPSE
    MARK_COMPLETE --> COLLAPSE

    COLLAPSE["折叠冗余条件步骤\ncollapseRedundantConditionSteps\n:272\nPENDING+同意图+条件 → COMPLETED/SKIPPED"]

    COLLAPSE --> PHASE2D{Phase 2D:\nINTERRUPTED步骤有\nconditionalAnswer?}
    PHASE2D -->|否| FIND_NEXT
    PHASE2D -->|是| CHECK_CA_DEP{dependsOnStepId\n的步骤刚完成?}
    CHECK_CA_DEP -->|否| FIND_NEXT
    CHECK_CA_DEP -->|是| EVAL_COND["评估条件\nscopeResultsForDependency\n:573-618\n仅取依赖步骤作用域结果"]

    EVAL_COND --> COND_MET{条件满足?}
    COND_MET -->|是| AUTO_RESUME["步骤→RUNNING\n:300\nsetConditionalAnswer(null)\n设 AUTO_RESUME 信号\nORCH_STATUS=EXECUTING"]
    AUTO_RESUME --> ROUTE_NS["→ executeStepNode\n(AUTO_RESUME)"]

    COND_MET -->|否| CHECK_CANCEL_IF{cancelIfNotMet?}
    CHECK_CANCEL_IF -->|是| CANCEL_CA["步骤→CANCELLED\n:397\n原因:'条件不满足: '+condition"]
    CANCEL_CA --> FIND_NEXT
    CHECK_CANCEL_IF -->|否| CLEAR_CA["setConditionalAnswer(null)\n(清除，不执行)"]
    CLEAR_CA --> FIND_NEXT

    FIND_NEXT["findNextPendingStep\n:310\n按index顺序遍历\n依赖检查+条件评估"]
    FIND_NEXT --> FOUND_PENDING{找到\nPENDING步骤?}

    FOUND_PENDING -->|是| CHECK_DEP{依赖步骤\n全部完成?}
    CHECK_DEP -->|否| SKIP_DEPEND["跳过，继续搜索"]
    SKIP_DEPEND --> FOUND_PENDING
    CHECK_DEP -->|是| CHECK_COND{有条件?\n评估条件}
    CHECK_COND -->|条件不满足| SKIP_COND["步骤→SKIPPED\n:900\n继续搜索"]
    SKIP_COND --> FOUND_PENDING
    CHECK_COND -->|条件满足或无条件| SET_CURRENT["设 CURRENT_STEP_INDEX\nORCH_STATUS=EXECUTING"]
    SET_CURRENT --> ROUTE_NS2["→ executeStepNode"]

    FOUND_PENDING -->|否| POP_INTERRUPTED{popTopInterrupted\n(LIFO by index)}
    POP_INTERRUPTED -->|找到| REASK["恢复INTERRUPTED步骤\n设 WAITING_QUESTION\nORCH_STATUS=WAITING_USER"]
    REASK --> ROUTE_WU2["→ waitUserNode\n(重新提问)"]

    POP_INTERRUPTED -->|没有| ALL_DONE["ORCH_STATUS=DONE"]
    ALL_DONE --> ROUTE_END["→ prepareSummary\n→ summarizeNode\n→ END"]

    classDef decision fill:#ffe5cc,stroke:#cc6600
    classDef action fill:#cce5ff,stroke:#0066cc
    classDef terminal fill:#ccffcc,stroke:#006600
    classDef route fill:#f0ccff,stroke:#660066

    class CHECK_WQ,CHECK_RUNNING,CHECK_CANCEL,PHASE2D,CHECK_CA_DEP,COND_MET,CHECK_CANCEL_IF,FOUND_PENDING,CHECK_DEP,CHECK_COND decision
    class CLEAR,INTERRUPT,MARK_CANCEL,MARK_COMPLETE,COLLAPSE,EVAL_COND,AUTO_RESUME,CANCEL_CA,CLEAR_CA,FIND_NEXT,SKIP_DEPEND,SKIP_COND,SET_CURRENT,REASK,ALL_DONE action
    class ROUTE_WU,ROUTE_NS,ROUTE_NS2,ROUTE_WU2,ROUTE_END route
```

**routeAfterCondition 边路由映射**（`OrchestrationGraphConfig.java:342-400`）：

| 优先级 | 条件 | 图边 | 目标节点 |
|--------|------|------|---------|
| 1 | `ORCH_STATUS == "WAITING_USER"` (:345) | `waitUser` | waitUserNode |
| 2 | `ORCH_STATUS == "DONE"` (:353) | `complete` | prepareSummary → END |
| 3 | `AUTO_RESUME_STEP_ID` 非空 (:360) | `nextStep` | executeStepNode |
| 4 | 当前步骤 status == INTERRUPTED (:374) | `nextStep` | executeStepNode |
| 5 | 有 PENDING 步骤 (:385) | `nextStep` | executeStepNode |
| 6 | 默认 | `complete` | prepareSummary → END |

**waitUserNode 路由**（`routeAfterWaitUser`, `OrchestrationGraphConfig:274-297`）：

| 条件 | 图边 | 目标节点 |
|------|------|---------|
| 有 CANCELLED 步骤 | `cancel` | conditionCheckNode（跳过已取消，找下一步） |
| 否则 | `answer` | executeStepNode（用用户回答恢复当前步骤） |

#### 完整编排时序图（端到端示例）

以下展示一个典型的多步骤编排：用户说"查收入，如果超过1万就转5000"，包含 INTERRUPT → INSERT → CONDITION → AUTO_RESUME 完整路径。

```mermaid
sequenceDiagram
    participant U as 用户
    participant G as LangGraph4j<br/>编排图
    participant SP as StepPreparator
    participant L2 as L2GraphTool<br/>(域子图)
    participant CC as conditionCheckNode<br/>(OrchestrationCondition)
    participant OA as OrchestrationAgent<br/>(applyDecomposeOperations)
    participant SUM as OrchestrationSummary

    rect rgb(230,245,230)
        Note over U,SUM: Phase 1: 初始编排
        U->>G: "查收入，如果超过1万就转5000"
        G->>SP: parsePlanIntoSteps
        Note over SP: s-0: BILL_QUERY(PENDING)<br/>s-1: TRANSFER(PENDING, condition="收入>10000")
        SP->>SP: s-0 → RUNNING
        G->>SP: prepareStep(s-0)
        Note over SP: rewrittenInput="查询收入"<br/>+步骤边界+前序结果注入
    end

    rect rgb(230,230,245)
        Note over U,SUM: Phase 2: 执行 BILL_QUERY
        SP->>L2: executeGraph("BILL_QUERY", actualInput)
        L2-->>CC: 完成 → output.summary="上月收入15000元"
        CC->>CC: s-0 → COMPLETED<br/>写 STEP_RESULTS["s-0"]<br/>写 STEP_RESULTS["bill_result"]<br/>写 STEP_RESULTS["bill_result_text"]
    end

    rect rgb(245,230,230)
        Note over U,SUM: Phase 2D: 条件评估
        CC->>CC: findConditionalAnswerTarget<br/>→ s-1(TRANSFER) 的 CA.dependsOnStepId="s-0"
        CC->>CC: scopeResultsForDependency<br/>→ 仅取 bill_result 作用域
        CC->>CC: evaluateCondition("收入>10000")<br/>→ 15000 > 10000 = true
        CC->>CC: s-1 → RUNNING (AUTO_RESUME)<br/>clear conditionalAnswer
        Note over CC: 设 AUTO_RESUME_STEP_ID="s-1"
    end

    rect rgb(245,245,230)
        Note over U,SUM: Phase 3: 执行 TRANSFER (条件满足)
        G->>SP: prepareStep(s-1)
        Note over SP: rewrittenInput="5000"<br/>+前序结果(bill_result="上月收入15000元")
        SP->>L2: executeGraph("TRANSFER", actualInput="5000")
        L2-->>L2: ask_user: "确认转账5000元?"
        L2-->>CC: WAITING_QUESTION="确认转账5000元?"
        CC->>CC: s-1 → INTERRUPTED<br/>ORCH_STATUS=WAITING_USER
    end

    rect rgb(255,240,230)
        Note over U,SUM: Phase 4: 用户回答 + 插入新意图
        U->>G: "确认，顺便查一下我的理财"
        G->>OA: applyDecomposeOperations
        Note over OA: decomposeByIntent →<br/>ANSWER(转账确认) + INSERT(理财查询)
        OA->>OA: s-1.rewrittenInput = "确认" (ANSWER order=1 L2)
        OA->>OA: 创建 s-ins-abc: WEALTH_QUERY(PENDING)
        Note over OA: s-1 仍 INTERRUPTED<br/>s-ins-abc PENDING
    end

    rect rgb(240,255,240)
        Note over U,SUM: Phase 5: 执行新插入步骤
        G->>SP: prepareStep(s-ins-abc)
        SP->>L2: executeGraph("WEALTH_QUERY", actualInput)
        L2-->>CC: 完成 → output.summary="理财产品: 朝朝盈"
        CC->>CC: s-ins-abc → COMPLETED<br/>写 STEP_RESULTS
    end

    rect rgb(240,240,255)
        Note over U,SUM: Phase 6: 恢复 INTERRUPTED 步骤
        CC->>CC: findNextPendingStep → 无<br/>popTopInterrupted → s-1(TRANSFER)
        Note over CC: ORCH_STATUS=WAITING_USER<br/>重新提问 s-1.waitingQuestion
        G->>SP: prepareStep(s-1, RESUME)
        Note over SP: L2 RESUME 路径<br/>直接读 step.rewrittenInput="确认"<br/>不走 StepPreparator 丰富
        SP->>L2: resumeGraph(threadId, "确认")
        L2-->>CC: 完成 → output.summary="转账成功，流水号TXN277519"
        CC->>CC: s-1 → COMPLETED
    end

    rect rgb(255,255,230)
        Note over U,SUM: Phase 7: 编排完成
        CC->>CC: findNextPendingStep → 无<br/>popTopInterrupted → 无
        CC->>CC: ORCH_STATUS=DONE
        G->>SUM: prepareSummary
        SUM-->>U: "查询到上月收入15000元(超过1万条件满足)，已转账5000元，流水号TXN277519。查询到理财产品朝朝盈。"
    end
```

**时序图要点**：
1. **checkAndRoute 在每个步骤执行后被调用**，形成"执行→检查→路由"的循环
2. **AUTO_RESUME 不经过 waitUserNode** — 条件满足时直接从 conditionCheckNode 路由到 executeStepNode
3. **INSERT 后优先执行新步骤** — 新 PENDING 步骤 index 在 INTERRUPTED 步骤之后，findNextPendingStep 按 index 顺序找到
4. **INTERRUPTED 步骤 LIFO 恢复** — popTopInterrupted 取 index 最大的，即最近中断的
5. **L2 RESUME 路径不走 StepPreparator 丰富** — 直接读 `step.rewrittenInput`（`L2GraphTool:170`），因为 L2 子图有检查点上下文

---

## 2. 架构现状分析（10 个维度）

### 2.1 God Class 问题

**风险等级**：**HIGH**

**Source**: `OrchestrationAgent.java`（1525 行）

#### 2.1.1 超过 50 行的方法

按行数降序排列，行范围从签名/注解到闭合括号（实现代码，不含 Javadoc）：

| # | 方法 | 起始行 | 结束行 | 行数 | 描述 |
|---|------|--------|--------|------|------|
| 1 | `applyDecomposeOperations` | 342 | 923 | **582** | 两阶段应用拆解操作（ANSWER/MERGE/INSERT/CANCEL/CANCEL_ALL/CONDITION）到图状态 |
| 2 | `decomposeByIntent` | 215 | 316 | **102** | 调用 LLM 通过 `orch-answer-split.st` 模板拆分用户输入为有序操作列表 |
| 3 | `startOrchestration` | 1104 | 1189 | **86** | 启动新编排：扫描 L1 中断、注入对话历史、启动 StateGraph |
| 4 | `scanL1Interrupts` | 1242 | 1314 | **73** | 扫描所有域处理器查找 L1 中断上下文，为 PlannerAgent 构建摘要 |
| 5 | `extractFinalResult` | 1372 | 1432 | **61** | Flux 完成后提取最终结果，检测 INTERRUPTED vs COMPLETE，同步状态 |

**边界情况（接近 50 行）**：

| # | 方法 | 起始行 | 结束行 | 行数 | 描述 |
|---|------|--------|--------|------|------|
| 6 | `handleWaitingUser` | 151 | 199 | **49** | WAITING_USER 三级回退链：decompose → replan → terminal |

**关键发现**：`applyDecomposeOperations` 单方法 582 行，占整个文件的 **38%**，是第二大方法的 **5.7 倍**。这一方法本身就是 God Class 的主要症状。

#### 2.1.2 依赖分析（12 个注入字段）

所有依赖通过构造器注入 `[OrchestrationAgent.java:75-99]`：

| # | 字段 | 类型 | 使用方法数 | 单方法使用？ |
|---|------|------|-----------|-------------|
| 1 | `orchestrationGraph` | `CompiledGraph` | 7 | 否 — 核心 |
| 2 | `stateService` | `OrchestrationStateService` | 4 | 否 — 核心 |
| 3 | `stateBridge` | `OrchestrationStateBridge` | 2 | 否 |
| 4 | `sinkRegistry` | `StepResultSinkRegistry` | 2 | 否 |
| 5 | `domainRouter` | `DomainRouter` | 1 | **是** `[OrchestrationAgent.java:1418]` |
| 6 | `decomposeChatClient` | `ChatClient` | 1 | **是** `[OrchestrationAgent.java:262]` |
| 7 | `subGraphProperties` | `SubGraphProperties` | 1 | **是** `[OrchestrationAgent.java:987]` |
| 8 | `subGraphRegistry` | `SubGraphRegistry` | 1 | **是** `[OrchestrationAgent.java:251]` |
| 9 | `objectMapper` | `ObjectMapper` | 1 | **是** `[OrchestrationAgent.java:277]` |
| 10 | `domainServiceRegistry` | `DomainServiceRegistry` | 1 | **是** `[OrchestrationAgent.java:1248]` |
| 11 | `globalSessionStore` | `MemorySessionStateStoreAdapter` | 1 | **是** `[OrchestrationAgent.java:1129]` |
| 12 | `orchestrationProperties` | `OrchestrationProperties` | 1 | **是** `[OrchestrationAgent.java:1128]` |

**单方法依赖：8/12（67%）** — 这是最强的 God Class 指标。每个单方法依赖都代表一个不属于本类的职责：

| 单方法依赖 | 仅被使用于 | 应归属的提取类 |
|-----------|-----------|---------------|
| `decomposeChatClient` | `decomposeByIntent` | DecomposeService |
| `subGraphRegistry` | `decomposeByIntent` | DecomposeService |
| `objectMapper` | `decomposeByIntent` | DecomposeService |
| `subGraphProperties` | `createStepFromIntent` | DecomposeService |
| `domainServiceRegistry` | `scanL1Interrupts` | L1InterruptScanner |
| `domainRouter` | `extractFinalResult` | GraphRunner |
| `globalSessionStore` | `startOrchestration` | GraphRunner |
| `orchestrationProperties` | `startOrchestration` | GraphRunner |

仅 4 个依赖（`orchestrationGraph`、`stateService`、`stateBridge`、`sinkRegistry`）被多个方法共享，有理由留在精简后的编排器中。

#### 2.1.3 可提取的内聚方法组（4 组）

**Group 1: DecomposeService（多意图拆解）**

| 方法 | 行范围 | 行数 | 描述 |
|------|--------|------|------|
| `decomposeByIntent` | 215-316 | 102 | 调用 LLM 拆分输入为有序操作 |
| `applyDecomposeOperations` | 342-923 | 582 | 两阶段应用操作到图状态 |
| `resolveDependsOnStepId` | 932-955 | 24 | 解析 dependsOnIntent → stepId（支持逗号分隔） |
| `resolveSingleDependsOnIntent` | 960-976 | 17 | 解析单个 intent → stepId |
| `createStepFromIntent` | 982-1006 | 25 | 从 yml intent 配置创建 OrchestrationStep |
| `DecomposeResult`（内部类） | 1507-1510 | — | LLM 响应容器 |
| `DecomposeOperation`（内部类） | 1516-1524 | — | 单操作 DTO |

**合计**：5 方法 + 2 内部类 = **750 行**（占文件 49%）

**独占依赖**（随组迁移）：`decomposeChatClient`、`subGraphRegistry`、`objectMapper`、`subGraphProperties`、`orchestrationGraph`（⚠️ 修正：原分析遗漏 `orchestrationGraph`，该方法组在 `decomposeByIntent:218` 和 `applyDecomposeOperations:344,904` 中使用 `orchestrationGraph`，共需 5 个依赖）

**Group 2: L1InterruptScanner（L1 中断检测）**

| 方法 | 行范围 | 行数 | 描述 |
|------|--------|------|------|
| `scanL1Interrupts` | 1242-1314 | 73 | 扫描所有处理器，构建 L1 中断摘要 |
| `detectCancelSignal` | 1322-1337 | 16 | 检测取消关键词（算了/取消/不要了） |
| `CancelledL1Intent`（内部类） | 1222-1226 | — | 取消意图 DTO |
| `L1InterruptScanResult`（内部类） | 1232-1240 | — | 扫描结果容器 |

**合计**：2 方法 + 2 内部类 = **113 行**（占文件 7%）

**独占依赖**：`domainServiceRegistry`

**Group 3: GraphRunner（图执行与恢复）**

| 方法 | 行范围 | 行数 | 描述 |
|------|--------|------|------|
| `startOrchestration` | 1104-1189 | 86 | 启动新编排，启动 StateGraph |
| `resumeGraph` | 1057-1089 | 33 | 通用图恢复模式 |
| `extractFinalResult` | 1372-1432 | 61 | 提取最终结果，检测 INTERRUPTED/COMPLETE |
| `handleGraphResponse` | 1341-1367 | 27 | 处理图节点完成事件 |
| `syncState` | 1485-1499 | 15 | 从图状态同步外部状态 |
| `saveWaitingQuestionToStep` | 1438-1455 | 18 | 保存 waitingQuestion 到 INTERRUPTED 步骤 |
| `extractStepIntent` | 1458-1476 | 19 | 提取步骤 intent 用于 INTERRUPTED 事件 |
| `extractTextFromState` | 1478-1483 | 6 | 从 state key 提取文本 |

**合计**：8 方法 = **265 行**（占文件 17%）

**依赖**（⚠️ 修正：原分析仅列 3 个独占依赖，实际需 7 个）：`orchestrationGraph`（startOrchestration:1173, resumeGraph:1071, extractFinalResult:1375, syncState:1491）、`stateService`（startOrchestration:1115, resumeGraph:1062, syncState:1487）、`stateBridge`（extractFinalResult:1387,1411, syncState:1494）、`sinkRegistry`（startOrchestration:1170, resumeGraph:1067）、`orchestrationProperties`（startOrchestration:1128）、`globalSessionStore`（startOrchestration:1129）、`domainRouter`（extractFinalResult:1418）

**⚠️ 关键发现**：Group3 与 Group4 共享 `orchestrationGraph`、`stateService`、`stateBridge`、`sinkRegistry` 四个依赖。Group3 不可按原方案干净提取为独立类，需与 SlimAgent 共享或通过参数传递

**Group 4: SlimAgent（精简编排器，剩余）**

| 方法 | 行范围 | 行数 | 描述 |
|------|--------|------|------|
| `handle`（public） | 103-129 | 27 | 入口 — 按 OrchestrationStatus 路由 |
| `getDomainName`（public） | 131-134 | 4 | 返回 "编排" |
| `handleWaitingUser` | 151-199 | 49 | 三级回退链：decompose → replan → terminal |
| `buildReplanData` | 1016-1047 | 32 | 构建 replan 回退数据 |

**合计**：4 方法 = **112 行**（占文件 7%）

**共享依赖**（保留）：`orchestrationGraph`、`stateService`、`stateBridge`、`sinkRegistry`

#### 2.1.4 提取汇总

| 提取类 | 方法数 | 行数 | 迁移的独占依赖 | 占文件比 |
|--------|--------|------|---------------|---------|
| `DecomposeService` | 5 + 2 内部类 | 750 | 5（⚠️ 含 `orchestrationGraph`） | 49% |
| `GraphRunner` | 8 | 265 | 3 独占 + 4 共享（⚠️ 与 SlimAgent 共享 `orchestrationGraph`/`stateService`/`stateBridge`/`sinkRegistry`） | 17% |
| `L1InterruptScanner` | 2 + 2 内部类 | 113 | 1 | 7% |
| `SlimAgent`（保留） | 4 | 112 | 0 | 7% |
| **合计** | **19 方法** | **1240** | **9 独占 + 4 共享** | **81%** |

提取后 `OrchestrationAgent` 从 **1525 → ~285 行**，9 个独占依赖迁移到各自归属，4 个共享依赖（`orchestrationGraph`、`stateService`、`stateBridge`、`sinkRegistry`）由 GraphRunner 和 SlimAgent 共同使用，需通过参数传递或保留在 OrchestrationAgent 中。

#### 2.1.5 `applyDecomposeOperations` 内部结构（9 阶段）

**确认行范围**：`[OrchestrationAgent.java:342-923]` = **582 行**

| 阶段 | 行范围 | 描述 |
|------|--------|------|
| 1. Setup | 343-377 | 获取图状态、提取 steps/currentIdx/waitingQuestion、查找 INTERRUPTED 步骤、按 order 排序操作、获取 L2_STEP_THREAD_MAP |
| 2. Pass 1 — CANCEL/INSERT switch | 378-500 | `switch(type)` 3 个 case |
| └ `CANCEL_ALL` | 388-412 | 取消所有非 COMPLETED/SKIPPED 步骤 |
| └ `CANCEL` | 413-463 | 按 intent 取消特定步骤 |
| └ `INSERT` | 464-496 | INSERT→ANSWER/MERGE 转换检测 |
| 3. INSERT 步骤创建 | 502-528 | 通过 `createStepFromIntent` 创建新步骤，插入到 INTERRUPTED 之后，重建索引 |
| 4. INSERT 自动恢复设置 | 534-550 | 在 INTERRUPTED 步骤上设置无条件 `ConditionalAnswer` |
| 5. Pass 2 — ANSWER/MERGE/CONDITION switch | 552-717 | `switch(type)` 2 个 case |
| └ `ANSWER`/`CONDITION` | 557-650 | order≤1：立即回答；order>1：延迟条件回答 |
| └ `MERGE` | 651-713 | 查找匹配的 PENDING/INTERRUPTED 步骤，合并 rewrittenInput |
| 6. 按 LLM order 重排 PENDING 步骤 | 719-792 | 基于 order 字段重排，重建索引 |
| 7. 健全性检查 | 794-825 | 验证至少一个操作被应用 |
| 8. 更新图状态 | 827-903 | 基于 4 路优先级构建 updateData，清理 L2_STEP_THREAD_MAP |
| 9. 调试日志 | 908-922 | 打印完整拆解步骤状态 |

**圈复杂度指标**：
- 2 个 switch/case 块（Pass 1：3 case，Pass 2：2 case）
- 4 路 if-else 链用于状态更新优先级（846-879 行）
- 6 个嵌套 for 循环遍历 `stepsMutable`
- 多个状态检查：COMPLETED、SKIPPED、CANCELLED、INTERRUPTED、PENDING
- Skill vs L2 步骤的条件分支：`l2ThreadId == null` 区分（586 行）

此方法处理 **6 种操作类型**、**2 个执行 Pass**、**1 个重排 Pass**、**1 个状态更新优先级链** — 严重违反单一职责原则。

---

### 2.2 状态不一致

**风险等级**：**CRITICAL**

编排模块存在 5 类状态不一致问题，每类都涉及多个写入点和多个真相源。

#### 2.2.1 `waitingQuestion` 三重写入

`waitingQuestion` 同时存储在 **3 个位置**：
1. 全局图状态键 `WAITING_QUESTION`（`"orch_waitingQuestion"`）
2. 步骤级字段 `OrchestrationStep.waitingQuestion`
3. 外部状态 `OrchestrationStateService.OrchestrationState.waitingQuestion`

**全局 `WAITING_QUESTION` 状态键写入点（13 处）**：

设置问题（3 处）：

| 文件:行 | 代码 | 上下文 |
|---------|------|--------|
| `[L2GraphTool.java:292]` | `extraState.put(OrchestrationStateKeys.WAITING_QUESTION, question);` | `processOutput()` — L2 子图返回 INTERRUPTED |
| `[AskUserTool.java:105]` | `extraState.put(OrchestrationStateKeys.WAITING_QUESTION, question);` | `call()` — SKILL ReactAgent 调用 ask_user |
| `[OrchestrationCondition.java:333-334]` | `updates.put(OrchestrationStateKeys.WAITING_QUESTION, interruptedStep.getWaitingQuestion() != null ? interruptedStep.getWaitingQuestion() : "");` | `checkAndRoute()` 步骤 5 — 弹出 INTERRUPTED 重新提问 |

清除问题（10 处）：

| 文件:行 | 代码 | 上下文 |
|---------|------|--------|
| `[L2GraphTool.java:342]` | `extraState.put(OrchestrationStateKeys.WAITING_QUESTION, "");` | L2 正常完成 |
| `[L2GraphTool.java:642]` | `extraState.put(OrchestrationStateKeys.WAITING_QUESTION, "");` | 取消步骤（无 threadId） |
| `[L2GraphTool.java:698]` | `extraState.put(OrchestrationStateKeys.WAITING_QUESTION, "");` | 取消步骤（有 sink 清理） |
| `[OrchestrationCondition.java:296]` | `updates.put(OrchestrationStateKeys.WAITING_QUESTION, "");` | AUTO_RESUME 条件回答满足 |
| `[OrchestrationAgent.java:197]` | `fallbackData.put(OrchestrationStateKeys.WAITING_QUESTION, "");` | 终端回退 |
| `[OrchestrationAgent.java:850]` | `updateData.put(OrchestrationStateKeys.WAITING_QUESTION, "");` | ANSWER order=1 |
| `[OrchestrationAgent.java:859]` | `updateData.put(OrchestrationStateKeys.WAITING_QUESTION, "");` | INSERT |
| `[OrchestrationAgent.java:867]` | `updateData.put(OrchestrationStateKeys.WAITING_QUESTION, "");` | cancelSignal |
| `[OrchestrationAgent.java:875]` | `updateData.put(OrchestrationStateKeys.WAITING_QUESTION, "");` | MERGE-only/CANCEL PENDING |
| `[OrchestrationAgent.java:1039]` | `replanData.put(OrchestrationStateKeys.WAITING_QUESTION, "");` | replan 回退 |

**步骤级 `waitingQuestion` 字段写入点（3 处）**：

| 文件:行 | 代码 | 上下文 |
|---------|------|--------|
| `[OrchestrationCondition.java:140]` | `currentStep.setWaitingQuestion(waitingQuestion);` | L2 中断检测，从全局复制到步骤字段 |
| `[OrchestrationAgent.java:363]` | `step.setWaitingQuestion(waitingQuestion);` | applyDecomposeOperations 查找 INTERRUPTED 步骤 |
| `[OrchestrationAgent.java:1447]` | `step.setWaitingQuestion(waitingQuestion);` | `saveWaitingQuestionToStep()` — extractFinalResult |

**循环同步模式**：

```
L2GraphTool/AskUserTool → 写全局 WAITING_QUESTION
    ↓
OrchestrationCondition → 读全局，写 step.waitingQuestion
    ↓
OrchestrationAgent.applyDecomposeOperations → 读全局，写 step.waitingQuestion（再次）
    ↓
OrchestrationAgent.saveWaitingQuestionToStep → 读全局，写 step.waitingQuestion（第三次）
    ↓
OrchestrationCondition.popTopInterrupted → 读 step.waitingQuestion，写回全局
```

**结构缺陷**：问题被写入全局状态，然后在 3 个不同位置复制到步骤字段，再在重新提问时复制回全局。任何一次同步失败（如框架状态重置）都会导致两个源不一致。

#### 2.2.2 `WAITING_STEP_ID` 多写入点（9 处）

| 文件:行 | 代码 | 值 | 上下文 |
|---------|------|----|--------|
| `[L2GraphTool.java:303]` | `extraState.put(OrchestrationStateKeys.WAITING_STEP_ID, stepId);` | stepId（设置） | L2 中断 |
| `[AskUserTool.java:111]` | `extraState.put(OrchestrationStateKeys.WAITING_STEP_ID, currentStepId);` | currentStepId（设置） | SKILL 中断 |
| `[OrchestrationCondition.java:153]` | `updates.put(OrchestrationStateKeys.WAITING_STEP_ID, currentStep.getStepId());` | currentStep.getStepId()（设置） | 标记 INTERRUPTED |
| `[OrchestrationCondition.java:336]` | `updates.put(OrchestrationStateKeys.WAITING_STEP_ID, interruptedStep.getStepId());` | interruptedStep.getStepId()（设置） | 弹出 INTERRUPTED 重新提问 |
| `[StepPreparator.java:245]` | `updates.put(OrchestrationStateKeys.WAITING_STEP_ID, "");` | ""（清除） | REPLANNING 路径 |
| `[OrchestrationAgent.java:851]` | `updateData.put(OrchestrationStateKeys.WAITING_STEP_ID, "");` | ""（清除） | ANSWER order=1 |
| `[OrchestrationAgent.java:860]` | `updateData.put(OrchestrationStateKeys.WAITING_STEP_ID, "");` | ""（清除） | INSERT |
| `[OrchestrationAgent.java:868]` | `updateData.put(OrchestrationStateKeys.WAITING_STEP_ID, "");` | ""（清除） | cancelSignal |
| `[OrchestrationAgent.java:876]` | `updateData.put(OrchestrationStateKeys.WAITING_STEP_ID, "");` | ""（清除） | MERGE-only/CANCEL PENDING |

**结构缺陷**：4 个组件设置/清除此键。`[OrchestrationAgent.java:855-857]` 的注释明确承认了这个 bug 类：

> *"MUST clear WAITING_STEP_ID: new INSERT steps have no L2 subgraph to resume. Without this, L2GraphTool reads old WAITING_STEP_ID (e.g. cancelled WEALTH_PURCHASE's s-1), finds the old L2 threadId, and tries to resume a wrong subgraph with wrong intent → ERROR."*

这是对结构缺陷的补丁。步骤 ID 应从 `CURRENT_STEP_INDEX` 派生，而非作为独立键存储并手动同步。

#### 2.2.3 `l2ThreadId` 双源

L2 threadId 存储在 **2 个位置**，代码明确承认这是框架状态丢失的变通方案：

**源 A：`L2_STEP_THREAD_MAP` 状态键（Map<stepId, threadId>）**：

| 文件:行 | 代码 | 上下文 |
|---------|------|--------|
| `[L2GraphTool.java:301-302]` | `stepThreadMap.put(stepId, l2ThreadId); extraState.put(...L2_STEP_THREAD_MAP, stepThreadMap);` | L2 中断保存 |
| `[L2GraphTool.java:321-322]` | `stepThreadMap.remove(stepId); extraState.put(...L2_STEP_THREAD_MAP, stepThreadMap);` | L2 完成移除 |
| `[L2GraphTool.java:695-696]` | `stm.remove(stepId); extraState.put(...L2_STEP_THREAD_MAP, stm);` | 取消清理 |
| `[StepPreparator.java:652-653]` | `stepThreadMap.put(step.getStepId(), l1ThreadId); updates.put(...L2_STEP_THREAD_MAP, stepThreadMap);` | L1 threadId 继承 |
| `[StepPreparator.java:734-735]` | `stepThreadMap.put(step.getStepId(), ci.get("threadId")); updates.put(...L2_STEP_THREAD_MAP, stepThreadMap);` | 取消 L1 采用 |
| `[OrchestrationAgent.java:898]` | `updateData.put(...L2_STEP_THREAD_MAP, mutableMap);` | 清理已取消 stepId |

**源 B：`OrchestrationStep.l2ThreadId` 字段**：

| 文件:行 | 代码 | 上下文 |
|---------|------|--------|
| `[OrchestrationCondition.java:147]` | `currentStep.setL2ThreadId(l2ThreadId);` | 从 stepThreadMap 复制到步骤字段 |
| `[StepPreparator.java:639]` | `step.setL2ThreadId(l1ThreadId);` | L1 继承 |
| `[StepPreparator.java:725]` | `step.setL2ThreadId(ci.get("threadId"));` | 取消 L1 采用 |

**明确承认双源作为变通方案**：

`[OrchestrationStep.java:22]`：
```java
private String l2ThreadId;  // L2子图的threadId — 存在步骤上而非图级stepThreadMap，避免框架状态丢失
```

`[L2GraphTool.java:127-149]` — 证明双源的两级回退逻辑：
```java
// 4. Resume or new? — Check L2_STEP_THREAD_MAP, then step's l2ThreadId, then legacy fallback
// Fallback 1: check step's l2ThreadId field (survives framework state resets)
```

**结构缺陷**：两个源必须手动同步。`StepPreparator` 同时写两者（639+653 行、725+735 行），但 `L2GraphTool` 只写 map（301-302 行），依赖 `OrchestrationCondition` 后续同步到步骤字段。如果同步步骤被跳过（如错误路径），步骤字段就会过期。

#### 2.2.4 `ORCH_STATUS` 字符串 vs 枚举

**字符串写入 `ORCH_STATUS` 状态键（14 处）**：

| 文件:行 | 值 | 上下文 |
|---------|----|--------|
| `[L2GraphTool.java:294]` | `"WAITING_USER"` | L2 中断 |
| `[AskUserTool.java:107]` | `"WAITING_USER"` | SKILL 中断 |
| `[OrchestrationCondition.java:157]` | `"WAITING_USER"` | L2 中断检测 |
| `[OrchestrationCondition.java:297]` | `"EXECUTING"` | AUTO_RESUME |
| `[OrchestrationCondition.java:321]` | `"EXECUTING"` | 下一个 PENDING 步骤 |
| `[OrchestrationCondition.java:335]` | `"WAITING_USER"` | 弹出 INTERRUPTED 重新提问 |
| `[OrchestrationCondition.java:342]` | `"DONE"` | 所有步骤完成 |
| `[StepPreparator.java:244]` | `"EXECUTING"` | REPLANNING 第一步 |
| `[StepPreparator.java:266]` | `"DONE"` | REPLANNING 无步骤 |
| `[StepPreparator.java:280]` | `"DONE"` | 计划解析失败 |
| `[StepPreparator.java:306]` | `"DONE"` | 无步骤 |
| `[StepPreparator.java:444]` | `"EXECUTING"` | 步骤已准备 |
| `[OrchestrationAgent.java:1042]` | `"REPLANNING"` | replan 回退 |
| `[OrchestrationAgent.java:1140]` | `"PLANNING"` | 启动编排 |

**字符串字面量读取（4 处）**：

| 文件:行 | 代码 |
|---------|------|
| `[WaitingUserHook.java:58]` | `if ("WAITING_USER".equals(orchStatus))` |
| `[OrchestrationGraphConfig.java:345]` | `if ("WAITING_USER".equals(orchStatus))` |
| `[OrchestrationGraphConfig.java:353]` | `if ("DONE".equals(orchStatus))` |
| `[StepPreparator.java:175]` | `if ("REPLANNING".equals(orchStatus) && state.value("orch_plan").isPresent())` |

**枚举使用（`OrchestrationStatus` 枚举）**：

| 文件:行 | 代码 | 上下文 |
|---------|------|--------|
| `[OrchestrationStateService.java:56]` | `private OrchestrationStatus status = OrchestrationStatus.PLANNING;` | 外部状态字段（枚举） |
| `[OrchestrationAgent.java:108]` | `state.getStatus() == OrchestrationStatus.EXECUTING` | 外部状态读取（枚举） |
| `[OrchestrationAgent.java:116]` | `state.getStatus() == OrchestrationStatus.WAITING_USER` | 外部状态读取（枚举） |
| `[OrchestrationAgent.java:122]` | `state.getStatus() == OrchestrationStatus.SUSPENDED` | 外部状态读取（枚举） |
| `[OrchestrationAgent.java:1061]` | `extState.setStatus(OrchestrationStatus.EXECUTING);` | 外部状态写入（枚举） |
| `[OrchestrationAgent.java:1114]` | `state.setStatus(OrchestrationStatus.PLANNING);` | 外部状态写入（枚举） |

**桥接层（不一致性的证明）**：

`[OrchestrationStateBridge.java:25-38]`：
```java
String orchStatus = graphState.value(OrchestrationStateKeys.ORCH_STATUS, "");
if (orchStatus != null && !orchStatus.isEmpty()) {
    view.setStatus(mapStatus(orchStatus));
}
// ...
private OrchestrationStatus mapStatus(String status) {
    try {
        return OrchestrationStatus.valueOf(status);
    } catch (Exception e) {
        return OrchestrationStatus.EXECUTING; // default
    }
}
```

**结构缺陷**：图状态存字符串，外部状态存枚举，桥接层用 try-catch 静默默认为 `EXECUTING`。任何拼写错误（如 `"WAITING_USER "` 带尾空格）都会静默路由到 EXECUTING 而非等待 — 整个 bug 类。枚举 `SUSPENDED` 和 `CANCELLED` 从不写入图状态（仅在外部状态使用），意味着图状态无法表示这些状态。

#### 2.2.5 `INTERRUPTED` 多重写入（6 路状态变异）

当步骤被标记为 INTERRUPTED 时，跨 **3 个存储位置**发生 **6+ 次状态变异**：

**步骤状态设置为 INTERRUPTED（2 处）**：

| 文件:行 | 代码 | 上下文 |
|---------|------|--------|
| `[OrchestrationCondition.java:139]` | `currentStep.setStatus(StepStatus.INTERRUPTED);` | L2 中断检测 |
| `[OrchestrationAgent.java:365]` | `step.setStatus(StepStatus.INTERRUPTED);` | applyDecomposeOperations 查找当前步骤 |

**INTERRUPTED 发生时的相关状态变异**：

| # | 文件:行 | 代码 | 存储位置 |
|---|---------|------|----------|
| 1 | `[OrchestrationCondition.java:139]` | `currentStep.setStatus(StepStatus.INTERRUPTED);` | 步骤字段 |
| 2 | `[OrchestrationCondition.java:140]` | `currentStep.setWaitingQuestion(waitingQuestion);` | 步骤字段 |
| 3 | `[OrchestrationCondition.java:147]` | `currentStep.setL2ThreadId(l2ThreadId);` | 步骤字段 |
| 4 | `[OrchestrationCondition.java:153]` | `updates.put(OrchestrationStateKeys.WAITING_STEP_ID, currentStep.getStepId());` | 图状态 |
| 5 | `[OrchestrationCondition.java:157]` | `updates.put(OrchestrationStateKeys.ORCH_STATUS, "WAITING_USER");` | 图状态 |
| 6 | `[OrchestrationCondition.java:152]` | `updates.put(OrchestrationStateKeys.STEPS, stepsRaw);` | 图状态（持久化步骤字段变更） |

**加上** L2GraphTool/AskUserTool 在 conditionCheckNode 运行前已写入全局 `WAITING_QUESTION`：

| 7 | `[L2GraphTool.java:292]` 或 `[AskUserTool.java:105]` | `extraState.put(OrchestrationStateKeys.WAITING_QUESTION, question);` | 图状态 |

**加上** 外部状态服务通过桥接同步：

| 8 | `[OrchestrationAgent.java:1387]` | `stateBridge.syncFromGraph(sessionId, state);` | 外部状态（枚举 + 字符串） |

**完整 INTERRUPTED 写入序列（时序）**：

```
1. L2GraphTool.processOutput() / AskUserTool.call()
   → 写 WAITING_QUESTION（全局）、INTERRUPTION_REASON、ORCH_STATUS="WAITING_USER"、WAITING_STEP_ID、L2_STEP_THREAD_MAP
   [L2GraphTool.java:292-304] / [AskUserTool.java:105-111]

2. OrchestrationAgent.extractFinalResult()
   → 调用 saveWaitingQuestionToStep() — 写 step.waitingQuestion（与步骤 3 冗余）
   [OrchestrationAgent.java:1385, 1447]

3. OrchestrationCondition.checkAndRoute() 步骤 1
   → 写 step.status=INTERRUPTED、step.waitingQuestion（再次）、step.l2ThreadId
   → 写 WAITING_STEP_ID（再次）、ORCH_STATUS="WAITING_USER"（再次）、STEPS
   [OrchestrationCondition.java:139-157]

4. OrchestrationAgent.applyDecomposeOperations()（下次用户输入时）
   → 写 step.status=INTERRUPTED（再次）、step.waitingQuestion（再次）
   [OrchestrationAgent.java:363-365]
```

**结构缺陷**：INTERRUPTED 不是单一原子状态转换。它是跨 3 个组件（L2GraphTool/AskUserTool → OrchestrationAgent → OrchestrationCondition）的 6 路写入，`step.waitingQuestion` 在 3 个位置冗余写入。如果任何组件在序列中途失败，状态就会不一致 — 例如步骤是 INTERRUPTED 但 `WAITING_STEP_ID` 为空，或 `WAITING_QUESTION` 已设置但步骤状态仍是 RUNNING。

---

### 2.3 字段误命名

**风险等级**：**MEDIUM**

#### 2.3.1 字段声明

`[OrchestrationStep.java:17]`：
```java
private String dependsOnStepIndex;
```

字段名 `dependsOnStepIndex` 在词法上暗示它存储 **步骤索引**（整数位置）。然而同文件第 9 行的兄弟字段澄清 `stepId` 是稳定字符串 ID：

`[OrchestrationStep.java:9]`：
```java
private String stepId;          // 编排内唯一稳定ID，如 "s-0", "s-ins-a3f2"
private int index;              // 位置序号（插入步骤后可能变化）
```

#### 2.3.2 证明：重映射后字段存储 stepId

`[StepPreparator.java:180-212]` — replan 合并逻辑显式将原始计划索引重映射为新 stepId 字符串并存回 `dependsOnStepIndex`：

```java
// Build mapping: original plan index → new stepId (for dependsOnStepIndex remapping)
Map<Integer, String> origIndexToNewStepId = new LinkedHashMap<>();
...
String newStepId = "s-ins-" + Integer.toHexString(...) + "-" + i;
ps.setStepId(newStepId);
origIndexToNewStepId.put(i, newStepId);
// Remap dependsOnStepIndex from original index to new stepId
// Supports comma-separated dependsOnStepIndex (e.g., "1,2")
String dependsOn = ps.getDependsOnStepIndex();
if (dependsOn != null && !dependsOn.isEmpty()) {
    String[] depParts = dependsOn.split("\\s*,\\s*");
    ...
    int origDepIdx = Integer.parseInt(depPart);
    String depStepId = origIndexToNewStepId.get(origDepIdx);
    if (depStepId != null) {
        remappedParts.add(depStepId);   // ← stepId 存入 dependsOnStepIndex
    }
    ...
    ps.setDependsOnStepIndex(remapped);  // ← 字段现在持有 "s-ins-a3f2-0,s-ins-a3f2-1"
}
```

重映射后 `dependsOnStepIndex` 持有 **stepId 字符串**（如 `"s-ins-a3f2-0,s-ins-a3f2-1"`），而非索引。设计文档确认：`[docs/dynamic-planning-decompose.md:370]` — *"dependsOnStepIndex 重映射 | 原始 index → stepId"*。

#### 2.3.3 双路径查找方法（误命名的后果）

因为字段可能持有索引 **或** stepId，存在双路径查找方法：

`[OrchestrationCondition.java:623-637]`：
```java
private OrchestrationStep findStepByIndexOrId(String indexOrId, List<?> steps) {
    // Try as numeric index first
    try {
        int idx = Integer.parseInt(indexOrId);
        return getStep(steps, idx);
    } catch (NumberFormatException e) {
        // Not a number — search by stepId
        for (Object obj : steps) {
            if (obj instanceof OrchestrationStep step && indexOrId.equals(step.getStepId())) {
                return step;
            }
        }
        return null;
    }
}
```

方法先尝试 `Integer.parseInt`（索引路径），`NumberFormatException` 时回退到 stepId 字符串匹配。这个双路径存在 ** solely because the field name lies about its content**。

#### 2.3.4 所有使用点

| 文件:行 | 用途 |
|---------|------|
| `[OrchestrationStep.java:17]` | 声明 |
| `[StepPreparator.java:180]` | 注释："original plan index → new stepId" |
| `[StepPreparator.java:191-212]` | 从索引重映射到 stepId，存回字段 |
| `[StepPreparator.java:529-532]` | 从 Planner JSON 输出解析（可能是索引或 stepId） |
| `[OrchestrationCondition.java:476, 479, 483]` | `collapseRedundantConditionSteps` — split + `findStepByIndexOrId` |
| `[OrchestrationCondition.java:504, 509, 513, 516]` | `isDependencyMet` — split + `findStepByIndexOrId` |
| `[OrchestrationCondition.java:529, 540]` | `evaluateStepCondition` — 传给 `scopeResultsForDependency` |
| `[OrchestrationCondition.java:580, 587]` | `scopeResultsForDependency` — split + `findStepByIndexOrId` |
| `[OrchestrationCondition.java:880, 891, 892]` | `findNextPendingStep` — 日志 + 依赖检查 |

**结论**：字段 `dependsOnStepIndex` **误命名**。重映射后存储 **stepId 字符串**，双路径 `findStepByIndexOrId` 是命名不一致的结构性变通。正确名称应为 `dependsOnStepId`（与 `[OrchestrationCondition.java:34]` 引用的 `ConditionalAnswer.dependsOnStepId` 一致）。

---

### 2.4 条件评估风险

**风险等级**：**HIGH**

#### 2.4.1 贪婪正则

`[OrchestrationCondition.java:826]`：
```java
java.util.regex.Matcher m = java.util.regex.Pattern.compile("[\\d]+\\.?[\\d]*").matcher(normalized);
```

模式 `[\\d]+\\.?[\\d]*` 匹配文本中 **任何连续数字序列**（带可选小数点）。它在正则意义上不贪婪（量词没有 `?` 使其懒惰），但在作用域上 **功能贪婪**：匹配结果文本中的 **每个数字**，而非语义相关的那个。

#### 2.4.2 匹配循环

`[OrchestrationCondition.java:805-843]` — `compareStepResults` 遍历所有值和所有数字：

```java
private boolean compareStepResults(Map<String, Object> stepResults, double threshold, ThresholdComparator comparator) {
    boolean anyNumberFound = false;
    for (Object val : stepResults.values()) {
        ...
        if (text != null) {
            String normalized = text.replaceAll("(\\d),(\\d)", "$1$2");
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("[\\d]+\\.?[\\d]*").matcher(normalized);
            while (m.find()) {                          // ← 遍历所有数字
                try {
                    double d = Double.parseDouble(m.group());
                    anyNumberFound = true;
                    if (comparator.compare(d, threshold)) return true;  // ← 第一个匹配即返回
                } catch (NumberFormatException ignored) {}
            }
        }
    }
    ...
    return false;
}
```

**关键缺陷**：如果文本中 **任何** 数字满足比较器，方法立即返回 `true`（831 行）。条件左侧字段（如"收入"/"余额"）与匹配数字之间没有语义对齐。

#### 2.4.3 作用域隔离（部分缓解）

`[OrchestrationCondition.java:573-618]` — `scopeResultsForDependency` 将 `stepResults` 限制为仅依赖步骤的输出：

```java
private Map<String, Object> scopeResultsForDependency(String dependsOn, ...) {
    if (dependsOn == null || dependsOn.isEmpty()) {
        return allResults; // ← 无依赖 — 对所有结果评估（未隔离）
    }
    ...
    OrchestrationStep depStep = findStepByIndexOrId(depId, allSteps);
    String outputKey = domainToOutputKey.get(depStep.getDomain());
    ...
    if (allResults.containsKey(outputKey)) {
        scopedResults.put(outputKey, allResults.get(outputKey));  // ← 仅依赖步骤的结果
    }
    ...
    if (!anyResolved) {
        return allResults; // ← 安全回退返回所有结果（未隔离）
    }
    return scopedResults;
}
```

#### 2.4.4 作用域隔离不能完全防止误匹配的原因

作用域隔离有 **3 个逃逸舱**：

1. **`dependsOn` 为 null/空**（575-577 行）：返回 `allResults` — 每个步骤的结果都被扫描
2. **`anyResolved == false`**（611-613 行）：如果依赖步骤的 outputKey 不在结果中，回退到 `allResults`
3. **即使在单个隔离结果内**，正则匹配该结果文本中的所有数字 — 单个步骤输出通常包含多个数字（金额、流水号、日期、计数）

#### 2.4.5 具体误提取示例

**示例 1 — 转账流水号误判为金额**：
- 结果文本：`"转账成功，流水号 TXN277519，转账金额 5000元"`
- 条件：`"金额 > 10000"`
- 正则匹配：`277519`、`5000`
- `277519 > 10000` → `true`（错误 — 实际转账金额是 5000）
- 此场景在代码自身 Javadoc 中有记录：`[OrchestrationCondition.java:35-36]`

**示例 2 — 账户余额误判为收入**：
- 结果文本：`"账户余额 15086.50，上月收入 8000，流水号 202401150001"`
- 条件：`"收入 > 10000"`
- 正则匹配：`15086.50`、`8000`、`202401150001`
- `15086.50 > 10000` → `true`（错误 — 实际收入是 8000；15086.50 是余额）

**示例 3 — 市值误判为收益**：
- 结果文本：`"持仓 300 股，成本价 12.5，市值 3750，收益 750"`
- 条件：`"收益 > 1000"`
- 正则匹配：`300`、`12.5`、`3750`、`750`
- `3750 > 1000` → `true`（错误 — 实际收益是 750；3750 是市值）

**结论**：`[OrchestrationCondition.java:826]` 的正则 `[\\d]+\\.?[\\d]*` 是字段无关的 — 提取每个数字，如果 **任何** 数字满足阈值则返回 `true`。作用域隔离减少但不消除风险。正确修复是解析条件左侧字段名，在结果中定位 **语义对应** 的数字。

---

### 2.5 死代码

**风险等级**：**LOW** → ✅ **已清理（2026-07-20）**

> **清理状态**：以下死代码已在 2026-07-20 清理完毕。保留原始分析供参考。

#### 2.5.1 `pendingInputs` 队列 — ~~DEAD~~ ✅ 已清理

| 项目 | 位置 | 清理状态 |
|------|------|---------|
| 声明 | `[OrchestrationStateService.java:61]` | ✅ P1 已移除 |

#### 2.5.2 `OrchestrationRelevance.java` — ~~DEAD~~ ✅ 已清理

| 项目 | 位置 | 清理状态 |
|------|------|---------|
| 整个文件 | `[OrchestrationRelevance.java]` | ✅ P1 已删除 |

#### 2.5.3 `WAITING_STEP_INDEX` 状态键 — ~~DEAD~~ ✅ 已清理

| 项目 | 位置 | 清理状态 |
|------|------|---------|
| 定义 + 策略注册 | `[OrchestrationStateKeys.java:42]`, `[OrchestrationGraphConfig.java:454]` | ✅ P1 已移除 |

#### 2.5.4 `readUserRawInput()` 方法 — ~~DEAD~~ ✅ 已清理

| 项目 | 位置 | 清理状态 |
|------|------|---------|
| 私有方法 | `[L2GraphTool.java:394]` | ✅ P1 已移除 |

#### 2.5.5 `isResumeHint()` 方法 — ~~DEBUG~~ ✅ 已清理

| 项目 | 位置 | 清理状态 |
|------|------|---------|
| 调试方法 + 调用点 | `[L2GraphTool.java:725,95]` | ✅ 2026-07-20 移除 `[DEBUG-DUP]` 代码时一并清理 |

#### 2.5.6 2026-07-20 额外清理项

| 项目 | 类型 | 清理状态 |
|------|------|---------|
| `OrchestrationStateWriter.java` 整个类（215 行） | 死代码 | ✅ 已删除 |
| `PromptLoggingAdvisor.java` 整个类（39 行） | 死代码 | ✅ 已删除 |
| `STEP_L2_STATUS` 常量 + KeyStrategy 注册 | 死代码 | ✅ 已移除 |
| `extractCurrentStep()` 方法（22 行） | 死代码 | ✅ 已移除 |
| `OrchestrationStatus.CANCELLED` 枚举值 | 死代码 | ✅ 已移除 |
| `OrchestrationStatus.SUSPENDED` 枚举值 + 死分支 | 死代码 | ✅ 已移除 |
| `OrchestrationState.waitingQuestion` 字段 + Bridge 同步 | 写而未读 | ✅ 已移除 |
| L2_PENDING_THREAD_ID 过时注释（4 处） | 过时注释 | ✅ 已移除 |
| 29 行重复 `OrchestrationStatus` import（6 文件） | 重复代码 | ✅ 已清理 |
| `[DEBUG-DUP]` 调试代码（L2GraphTool + StepResultSinkRegistry） | 调试代码 | ✅ 已移除 |

---

### 2.6 L2/SKILL 隐式区分

**风险等级**：**HIGH**

#### 2.6.1 区分器使用

`[StepPreparator.java:399]`：
```java
boolean isL2Step = step.getL2ThreadId() != null && !step.getL2ThreadId().isEmpty();
if (resumingFromInterrupt && !isL2Step) {
    // Skill step resume logic (inject Q&A context)
}
```

`[OrchestrationAgent.java:581-586]`：
```java
// Distinction: step.l2ThreadId == null → Skill step, l2ThreadId != null → L2 step.
String l2ThreadId = interruptedStep.getL2ThreadId();
String currentQuestion = interruptedStep.getWaitingQuestion();
...
if (l2ThreadId == null && currentQuestion != null && !currentQuestion.isEmpty()) {
    // Skill step with ask_user: accumulate Q&A so ReactAgent sees full history on resume
```

两处使用 `step.getL2ThreadId() != null` 作为 L2/SKILL 区分器。

#### 2.6.2 Bug：首次执行误分类

`l2ThreadId` 字段是 **运行时状态**，不是 **类型属性**。其生命周期：

1. **字段声明为 null**：`[OrchestrationStep.java:22]` — `private String l2ThreadId;`（无默认值，构造时为 `null`）
2. **首次 L2 执行 — 尚未赋值**：L2 步骤首次运行时，`L2GraphTool` 在 `[L2GraphTool.java:178]` 生成新 threadId：
   ```java
   l2ThreadId = traceId + "-" + toolName + "-" + (currentStepId != null ? currentStepId : "anon")
       + "-" + System.currentTimeMillis();
   ```
3. **仅在中断时保存到步骤**：threadId 仅在中断处理块内持久化到步骤对象，`[OrchestrationCondition.java:141-150]`：
   ```java
   // Save l2ThreadId from stepThreadMap to step — survives framework state resets
   Map<String, String> stepThreadMap = (Map<String, String>) state.value(...L2_STEP_THREAD_MAP...);
   if (stepThreadMap != null && currentStep.getStepId() != null) {
       String l2ThreadId = stepThreadMap.get(currentStep.getStepId());
       if (l2ThreadId != null && !l2ThreadId.isEmpty()) {
           currentStep.setL2ThreadId(l2ThreadId);   // ← 仅在此赋值
       }
   }
   ```

**Bug 场景**：如果 L2 步骤在 **首次** 执行时被 INTERRUPTED，`stepThreadMap` 可能尚未包含映射（竞态条件），或步骤可能在 `setL2ThreadId` 调用前被 `StepPreparator`/`OrchestrationAgent` 处理。在此窗口内：
- `step.getL2ThreadId() == null` → `isL2Step = false` → **L2 步骤被误分类为 SKILL 步骤**
- `[StepPreparator.java:400]` 进入 Skill 分支 → 将 Q&A 上下文注入 `rewrittenInput`
- 此污染输入随后传给 `L2GraphTool`，转发到 L2 子图恢复 — 破坏 L2 的检查点上下文

设计文档确认此区分器：`[docs/skill_enhancement.md:2395]` — *"判断依据 | `step.l2ThreadId != null` | `step.l2ThreadId == null`"*。

#### 2.6.3 正确区分器：`intentTypeCache`

代码库已有 **正确的、基于类型的区分器**：`intentTypeCache`，`Map<String, String>` 映射 intent 名 → intent-type（如 `"BILL_ACCOUNT_QUERY" → "QUERY"`、`"ACCOUNT_ASSET_ANALYSIS" → "SKILL"`）。

**从 yml 构建（单一真相源）**：

`[OrchAgentConfig.java:182-185]`：
```java
Map<String, String> intentTypeCache = new LinkedHashMap<>();
for (SubGraphConfigProps intent : routingProps.getIntents()) {
    if (intent.getName() != null && intent.getIntentType() != null) {
        intentTypeCache.put(intent.getName(), intent.getIntentType());
    }
}
```

**在 4 个其他位置正确使用作为区分器**：

| 文件:行 | 用途 |
|---------|------|
| `[L2GraphTool.java:112]` | `if (stepIntent != null && "SKILL".equals(intentTypeCache.get(stepIntent)))` — SKILL 守卫阻止 L2 工具调用 |
| `[OrchestrationCondition.java:188]` | `if (... && "SKILL".equals(intentTypeCache.getOrDefault(currentStep.getIntent(), "")))` — SKILL 回退摘要 |
| `[OrchestrationCondition.java:226]` | `String intentType = intentTypeCache.getOrDefault(currentStep.getIntent(), "");` — SKILL SSE 事件决策 |
| `[StepPreparator.java:76-85]` | `private boolean isSkillIntent(String intent) { ... return "SKILL".equals(intentTypeCache.get(intent)); }` — **正确的区分器方法已存在** |
| `[SkillStepToolInterceptor.java:65]` | `String intentType = stepIntent != null ? intentTypeCache.get(stepIntent) : null;` — ask_user 门控 |

**`StepPreparator` 已有 `isSkillIntent()`（76-85 行）** — 但 399 行忽略它，使用 `l2ThreadId != null`。这是架构缺陷：正确的类型区分器（`intentTypeCache` / `isSkillIntent()`）可用且在别处正确使用，但 `[StepPreparator.java:399]` 和 `[OrchestrationAgent.java:582]` 的 L2/SKILL 恢复策略决策使用了错误信号（`l2ThreadId`）。

**结论**：`l2ThreadId != null` 检查是 **运行时状态区分器**，在 `l2ThreadId` 尚未持久化时（首次执行、竞态条件、状态重置）将 L2 步骤误分类为 SKILL 步骤。正确区分器是 `intentTypeCache.get(intent).equals("SKILL")` — 从 yml `intent-type` 派生，已实现为 `StepPreparator.isSkillIntent()`（76 行），已在 4 个其他位置正确使用。

---

### 2.7 SSE 事件模型

**风险等级**：**HIGH**

#### 2.7.1 OrchestrationLifecycleListener.java（仅日志）

`[OrchestrationLifecycleListener.java:16-39]` — 实现 `GraphLifecycleListener`，4 个方法全部仅日志：

| 方法 | 行 | 行为 |
|------|----|------|
| `before()` | 16-21 | `log.info("[OrchestrationLifecycleListener] BEFORE node={} step={} threadId={}", ...)` |
| `after()` | 24-29 | `log.info("[OrchestrationLifecycleListener] AFTER node={} status={} threadId={}", ...)` |
| `onError()` | 32-34 | `log.error("[OrchestrationLifecycleListener] ERROR node={} error={}", ...)` |
| `onComplete()` | 37-39 | `log.info("[OrchestrationLifecycleListener] COMPLETE node={}", nodeId)` |

**关键发现**：监听器 **不** 发射任何 SSE 事件。无 `sink.tryEmitNext()` 或 `sinkRegistry` 引用。AGENTS.md 要求的统一生命周期发射（"SSE 事件只有一个出口：编排层的生命周期观察者"）**未实现**。

#### 2.7.2 L2GraphTool.java — L2 COMPLETE SSE 发射

L2GraphTool 直接从工具回调发射 SSE 事件（违反单一出口原则）：

| 行 | 上下文 | 事件类型 |
|----|--------|----------|
| `[L2GraphTool.java:224]` | 终端 chunk 有内容（L2 COMPLETE） | `sink.tryEmitNext(chunk)` — 转发终端 COMPLETE chunk |
| `[L2GraphTool.java:235]` | 非终端流式 chunk | `sink.tryEmitNext(chunk)` — 转发流式 CHUNK |
| `[L2GraphTool.java:665]` | 取消步骤终端 chunk | `sink.tryEmitNext(chunk)` — 取消 COMPLETE |
| `[L2GraphTool.java:668]` | 取消步骤非终端 chunk | `sink.tryEmitNext(chunk)` — 取消 CHUNK |

**L2 COMPLETE 发射位置**：`[L2GraphTool.java:224]` — 在 205 行的 `resultFlux.subscribe()` lambda 内，当 `chunk.isTerminal()` 且内容非空。这是 L2 步骤 COMPLETE 事件发射点，**在 L2GraphTool 内**，而非生命周期监听器。

#### 2.7.3 OrchestrationCondition.java — SKILL COMPLETE SSE 发射

条件检查节点直接发射 SKILL COMPLETE 事件（违反单一出口原则）：

| 行 | 上下文 | 事件类型 |
|----|--------|----------|
| `[OrchestrationCondition.java:234]` | streamable SKILL 完成 | `sink.tryEmitNext(StreamChunk.streamingDone(skillIntent))` |
| `[OrchestrationCondition.java:238]` | 非 streamable SKILL 完成 | `sink.tryEmitNext(StreamChunk.complete(skillIntent, summary))` |

**SKILL COMPLETE 发射位置**：`[OrchestrationCondition.java:227-248]` — 在 `checkAndRoute()` 内，当 `"SKILL".equals(intentType)` 且步骤刚完成。代码注释明确：`[OrchestrationCondition.java:224]` — *"★ SKILL 步骤补推 COMPLETE/STREAMING_DONE 到 SSE — L2 步骤由 L2GraphTool 推，不重复"*。

#### 2.7.4 额外 SSE 发射器：StreamingModelInterceptor.java

这是 **第三个** SSE 发射点：

| 行 | 上下文 | 事件类型 |
|----|--------|----------|
| `[StreamingModelInterceptor.java:137]` | `sink.tryEmitNext(chunk)` — 推送 SKILL CHUNK 或 THINK CHUNK |
| `[StreamingModelInterceptor.java:149]` | `sink.tryEmitNext(StreamChunk.streamingDone(intent))` — 推送 THINK 模式 STREAMING_DONE |

#### 2.7.5 结论 — 单一出口原则违反

**违反确认。** SSE 事件模型有 **4 个独立发射点**，没有一个是 OrchestrationLifecycleListener：

| 发射器 | 事件类型 | 文件:行 | 步骤类型 |
|--------|----------|---------|----------|
| L2GraphTool | L2 COMPLETE/CHUNK | `[L2GraphTool.java:224,235,665,668]` | L2 步骤 |
| OrchestrationCondition | SKILL COMPLETE/STREAMING_DONE | `[OrchestrationCondition.java:234,238]` | SKILL 步骤 |
| StreamingModelInterceptor | SKILL CHUNK / THINK CHUNK | `[StreamingModelInterceptor.java:137,149]` | SKILL 流式 + Planner |
| OrchestrationAgent | tryEmitComplete（sink 关闭） | `[OrchestrationAgent.java:1075,1080,1176,1180]` | 生命周期完成 |

OrchestrationLifecycleListener（`[File:13-39]`）仅做日志 — **不** 实现统一 SSE 发射。SKILL COMPLETE 从 `OrchestrationCondition.checkAndRoute()` 发射，L2 COMPLETE 从 `L2GraphTool.call()` 发射，正是 AGENTS.md 描述的违反。

---

### 2.8 Replan 逻辑冲突

**风险等级**：**HIGH**

#### 2.8.1 StepPreparator.java — Replan Cleanup（SKIPPED）

`[StepPreparator.java:214-224]` — REPLANNING 合并逻辑使用 **SKIPPED 状态** 处理同 intent PENDING 步骤：

```java
// Skip same-intent old PENDING steps (simple cleanup)
for (Object obj : merged) {
    if (obj instanceof OrchestrationStep oldStep
            && oldStep.getStatus() == StepStatus.PENDING
            && oldStep.getIntent() != null
            && oldStep.getIntent().equals(ps.getIntent())) {
        oldStep.setStatus(StepStatus.SKIPPED);
        oldStep.setCancelReason("被新计划替代");
        log.info("[StepPreparator] SKIPPED old PENDING step: stepId={} intent={}", oldStep.getStepId(), oldStep.getIntent());
    }
}
```

这是 **Replan Cleanup** — 取消（SKIPPED）与新步骤同 intent 的旧 PENDING 步骤。214 行注释明确说 "simple cleanup"。

**当前验证状态**：Replan 是 fallback 路径（`OrchestrationAgent:181-186`），只有 `decomposeByIntent` 失败或返回 `needsReplan=true` 时才触发。Replan 时 PlannerAgent 看到的输入是 `"原始请求: 买朝朝盈\n新请求: 买600股"`，通常会保留上下文生成 `rewrittenInput="买600股朝朝盈"`。**目前功能验证未发现明显的上下文丢失问题**。风险在于完全依赖 PlannerAgent 输出质量——如果 LLM 输出不完整，旧步骤的 `rewrittenInput` 在 SKIPPED 后无法恢复。

#### 2.8.2 OrchestrationAgent.applyDecomposeOperations — Intent Merge

`[OrchestrationAgent.java:464-496]` — 实现 **INSERT→MERGE 转换**：

```java
case "INSERT":
    // Check if intent already exists as INTERRUPTED or PENDING step
    // If so, convert to ANSWER (INTERRUPTED) or MERGE (PENDING) instead of creating duplicate
    String existingIntent = op.getIntent();
    boolean converted = false;
    if (existingIntent != null) {
        for (Object o : stepsMutable) {
            if (o instanceof OrchestrationStep s) {
                if (existingIntent.equals(s.getIntent())) {
                    ...
                    else if (s.getStatus() == StepStatus.PENDING) {
                        // Same intent as PENDING step → convert to MERGE
                        op.setType("MERGE");
                        converted = true;
                        log.info("[OrchestrationAgent.applyDecomposeOperations] INSERT→MERGE conversion: intent={} matches pending step",
                            existingIntent);
                        break;
                    }
                }
            }
        }
    }
```

`[OrchestrationAgent.java:651-713]` 的 MERGE 操作将内容合并到现有 PENDING 步骤的 `rewrittenInput`，而非取消：

```java
[File:679]:
    s.setRewrittenInput(merged);
    log.info("[OrchestrationAgent.applyDecomposeOperations] MERGE stepId={}: rewrittenInput='{}' → '{}'",
        s.getStepId(), existing, merged);
```

#### 2.8.3 策略不一致

**两个不同的 replan 策略共存**：

| 组件 | 策略 | 文件:行 | 行为 | 触发场景 |
|------|------|---------|------|---------|
| `StepPreparator.prepareStep()`（REPLANNING 路径） | **Replan Cleanup** | `[StepPreparator.java:214-224]` | SKIPPED 旧 PENDING 同 intent 步骤 | `decomposeByIntent` 失败/needsReplan → PlannerAgent 重新规划 |
| `OrchestrationAgent.applyDecomposeOperations()` | **Intent Merge** | `[OrchestrationAgent.java:481-486]` | INSERT→MERGE 转换，保留旧步骤 | WAITING_USER 期间 `decomposeByIntent` 成功 |

**AGENTS.md 规定**：*"Replan Intent Merge（不是 Replan Cleanup）... 把新意图的信息 merge 到旧 PENDING 步骤的 rewrittenInput（Intent Merge ✅）"*

**StepPreparator 的 SKIPPED 与 AGENTS.md 规定不一致**，但与 Intent Merge 路径并非同一触发场景——SKIPPED 走 PlannerAgent 重新规划（fallback），MERGE 走 decomposeByIntent 拆解（主路径）。两者的不一致是**架构语义不统一**：同 intent 步骤在不同入口得到不同处理。ReplanMergeStrategy 的目标是统一语义，同时作为防御性保障——不依赖 PlannerAgent 输出完整性。

---

### 2.9 图中断机制

**风险等级**：**MEDIUM**

#### 2.9.1 4 层中断栈

```mermaid
graph TB
    subgraph "4层中断栈"
        L1[Layer 1: Tool 写 WAITING_QUESTION<br/>AskUserTool:105 / L2GraphTool:292]
        L2[Layer 2: SkillStepToolInterceptor 阻止 ask_user<br/>SkillStepToolInterceptor:62-87]
        L3[Layer 3: WaitingUserHook 终止 ReactAgent<br/>WaitingUserHook:56-66]
        L4[Layer 4: interruptBefore 暂停图<br/>OrchestrationGraphConfig:234]
    end

    L1 -->|extraState 合并到 OverAllState| L2
    L2 -->|阻止下一工具调用| L3
    L3 -->|jump_to=end 终止 ReactAgent| L4
    L4 -->|conditionCheckNode 路由到 waitUserNode| PAUSE[图暂停]
```

#### 2.9.2 各层详解

**Layer 1: Tool 写 WAITING_QUESTION 到状态**

两个工具写 WAITING_QUESTION：

| 工具 | 文件:行 | 触发器 |
|------|---------|--------|
| `AskUserTool.call()` | `[AskUserTool.java:105]` | SKILL 步骤调用 ask_user → `extraState.put(WAITING_QUESTION, question)` |
| `L2GraphTool.processOutput()` | `[L2GraphTool.java:292]` | L2 子图返回 INTERRUPTED → `extraState.put(WAITING_QUESTION, question)` |

两者还写 `ORCH_STATUS=WAITING_USER`：
- `[AskUserTool.java:107]`：`extraState.put(ORCH_STATUS, "WAITING_USER")`
- `[L2GraphTool.java:294]`：`extraState.put(ORCH_STATUS, "WAITING_USER")`

**Layer 2: SkillStepToolInterceptor 阻止 ask_user**

`[SkillStepToolInterceptor.java:62-87]`：
```java
if ("ask_user".equals(toolName)) {
    StepStatus currentStepStatus = readCurrentStepStatus(state);
    String stepIntent = readCurrentStepIntent(state);
    String intentType = stepIntent != null ? intentTypeCache.get(stepIntent) : null;

    if (currentStepStatus == StepStatus.INTERRUPTED) {
        log.warn("[SkillStepToolInterceptor] BLOCKED: ask_user on INTERRUPTED step.");
        return ToolCallResponse.error(...);
    }

    if (!"SKILL".equals(intentType)) {
        log.warn("[SkillStepToolInterceptor] BLOCKED: ask_user on non-SKILL step.");
        return ToolCallResponse.error(...);
    }

    // SKILL + RUNNING → 放行
    return handler.call(request);
}
```

**Layer 3: WaitingUserHook 终止 ReactAgent**

`[WaitingUserHook.java:42-43, 56-66]`：
```java
@HookPositions({HookPosition.BEFORE_MODEL})
public class WaitingUserHook extends ModelHook {
    ...
    @Override
    public CompletableFuture<Map<String, Object>> beforeModel(OverAllState state, RunnableConfig config) {
        String orchStatus = state.value(OrchestrationStateKeys.ORCH_STATUS, "");
        if ("WAITING_USER".equals(orchStatus)) {
            log.info("[WaitingUserHook] Agent='{}' detected ORCH_STATUS=WAITING_USER, setting jump_to=END", agentName);
            return CompletableFuture.completedFuture(Map.of(
                "jump_to", JumpTo.end
            ));
        }
        return CompletableFuture.completedFuture(Map.of());
    }
```

**Layer 4: interruptBefore("waitUserNode") 暂停图**

`[OrchestrationGraphConfig.java:230-235]`：
```java
CompiledGraph compiled = graph.compile(CompileConfig.builder()
    .saverConfig(SaverConfig.builder().register(new MemorySaver()).build())
    .withLifecycleListener(lifecycleListener)
    .recursionLimit(recursionLimit)
    .interruptBefore("waitUserNode") // 暂停等待用户输入
    .build());
```

路由到 waitUserNode 在 `[OrchestrationGraphConfig.java:344-348]`：
```java
String orchStatus = state.value(OrchestrationStateKeys.ORCH_STATUS, "");
if ("WAITING_USER".equals(orchStatus)) {
    log.info("[OrchestrationGraphConfig.routeAfterCondition] WAITING_USER → waitUserNode (interrupt)");
    return "waitUser";
}
```

#### 2.9.3 时序窗口和冗余问题

| 层 | 触发点 | 机制 | 延迟 |
|----|--------|------|------|
| Layer 1（Tool） | 工具执行完成 | 写 WAITING_QUESTION 到 extraState | 0ms（立即） |
| Layer 2（Interceptor） | 下次工具调用尝试 | 阻止 ask_user 如果 INTERRUPTED | 下次工具调用周期 |
| Layer 3（Hook） | 下次模型调用尝试 | jump_to=end 终止 ReactAgent | 下次模型调用周期 |
| Layer 4（Graph） | conditionCheckNode 路由 | interruptBefore 暂停图 | conditionCheckNode 之后 |

**冗余问题**：

1. **Layer 2 vs Layer 3 冗余**：SkillStepToolInterceptor（`[File:67]`）阻止 INTERRUPTED 步骤的 ask_user，但 WaitingUserHook（`[File:58]`）会在下次模型调用前终止 ReactAgent。拦截器是"纵深防御"，如 `[SkillStepToolInterceptor.java:22-23]` 文档所述：*"WaitingUserHook 是主防线...此拦截是兜底"*。但这创造了 **两个独立终止路径** 必须保持同步。

2. **Layer 1 与 Layer 3 之间的时序窗口**：Layer 1 写 WAITING_USER 后，ReactAgent 可能仍执行 1+ 次工具调用才触发下次 `beforeModel` hook。Layer 2（拦截器）覆盖此窗口内的 ask_user，但 **其他工具未被阻止** — ReactAgent 可能再次调用 L2GraphTool，后者会检查 `isResumeHint` 并可能用错误状态恢复。

3. **Layer 4 时序依赖**：Layer 4（`interruptBefore`）仅在 `conditionCheckNode` 运行并路由到 "waitUser" 后触发。但 `[OrchestrationCondition.java:134-158]` 的 conditionCheckNode **首先** 检查 WAITING_QUESTION 并立即返回 `ORCH_STATUS=WAITING_USER`。这意味着 Layer 4 对 L2 中断与 Layer 3 冗余 — 图会路由到 waitUserNode，但 ReactAgent 已在 Layer 3 终止。

4. **ORCH_STATUS 同步延迟**：Layer 1 写 `extraState`（ToolContextHelper），在"下一节点前"合并到 OverAllState。Layer 3 从 `state.value(ORCH_STATUS)` 读取。如果框架未在下次 beforeModel hook 前合并 extraState，Layer 3 可能错过 WAITING_USER 状态并无法终止。这在 `[SkillStepToolInterceptor.java:22-23]` 中承认：*"ORCH_STATUS 同步延迟等边界情况"*。

5. **AskUserTool 返回值被忽略**：`[AskUserTool.java:121]` 返回 "INTERRUPT: 需要用户回答问题后才能继续..." 但 ReactAgent 可能将其解释为工具结果并继续推理。实际终止完全依赖 Layer 3（WaitingUserHook），而非工具返回值。

---

### 2.10 关键不变量

**风险等级**：**HIGH**

#### 2.10.1 8 个关键不变量

| # | 不变量 | 状态 | 证据 |
|---|--------|------|------|
| 1 | stepId 不可变 | **未强制** | 3 处 setStepId：`[StepPreparator.java:187]`、`[StepPreparator.java:527]`、`[OrchestrationAgent.java:999]` |
| 2 | L2_STEP_THREAD_MAP 同步 | **未强制** | LinkedHashMap（非同步），10+ 访问点 |
| 3 | DONE 在 AUTO_RESUME 之前检查 | **强制** | `[OrchestrationGraphConfig.java:353]` 在 `[OrchestrationGraphConfig.java:360]` 之前 |
| 4 | 步骤索引单调 | **部分强制** | 插入后重建索引，但无并发访问守卫 |
| 5 | waitingQuestion 单写者 | **未强制** | 12+ 写入点跨 4 文件 |
| 6 | L2 threadId 在首个 chunk 前设置 | **未强制** | 仅在 processOutput（latch.await 后）持久化 |
| 7 | 条件评估作用域隔离 | **部分强制** | 包装器强制，但 public evaluateCondition() 可绕过 |
| 8 | Replan 保留用户输入 | **强制** | `[OrchestrationAgent.java:1030-1034]` 合并原始 + 新 |

#### 2.10.2 未强制不变量详解

**不变量 1：stepId 不可变 — 未强制**

`[OrchestrationStep.java:9]` 声明 `private String stepId`，Lombok `@Data` 生成 public setter。无 `final` 修饰符，无不可变性守卫。REPLANNING 路径在 `[StepPreparator.java:186-187]` 显式重新生成 stepId 为 `"s-ins-" + hex + "-" + i`，覆盖任何先前 stepId。

**Gap**：replan 期间 stepId 被变异，破坏以原 stepId 为键的外部引用（如 `L2_STEP_THREAD_MAP` 或 `STEP_RESULTS`）。

**不变量 2：L2_STEP_THREAD_MAP 同步 — 未强制**

Map 存储为 `LinkedHashMap`（非 `ConcurrentHashMap`），从多组件访问：

| 文件:行 | 访问类型 |
|---------|----------|
| `[L2GraphTool.java:300]` | `new LinkedHashMap<>()` — 创建可变 LinkedHashMap |
| `[L2GraphTool.java:301]` | `stepThreadMap.put(stepId, l2ThreadId)` — 非同步写 |
| `[L2GraphTool.java:321]` | `stepThreadMap.remove(stepId)` — 非同步移除 |
| `[OrchestrationAgent.java:896-898]` | `mutableMap.keySet().removeAll(cancelledStepIds)` — 非同步批量移除 |
| `[StepPreparator.java:652]` | `stepThreadMap.put(step.getStepId(), l1ThreadId)` — 非同步写 |
| `[StepPreparator.java:734]` | `stepThreadMap.put(step.getStepId(), ci.get("threadId"))` — 非同步写 |

**Gap**：所有访问使用 `LinkedHashMap` 无同步。虽然图框架可能序列化节点执行，但 `StepPreparator` 和 `OrchestrationAgent` 在图外操作（在 `handleWaitingUser`），创建竞态窗口。

**不变量 5：waitingQuestion 单写者 — 未强制**

12+ 写入点跨 4 文件（详见 2.2.1 节）。无单写者模式。状态级 `WAITING_QUESTION` 和步骤级 `waitingQuestion` 独立写入，创建潜在不同步。

**不变量 6：L2 threadId 在首个 chunk 前设置 — 未强制**

`[L2GraphTool.java]` NEW 路径时序：
1. 178-180 行：`l2ThreadId` 生成为局部变量
2. 186 行：`executeGraph(l2Graph, ..., l2ThreadId)` — 流式开始
3. 205 行：`resultFlux.subscribe(...)` — chunk 开始流动
4. 224、235 行：chunk 发射到 sink **流式期间**
5. 253 行：`latch.await()` — 阻塞直到 flux 完成
6. 257 行：`processOutput(output, ...)` **flux 完成后** 调用
7. 296-305 行：`stepThreadMap.put(stepId, l2ThreadId)` — l2ThreadId **仅在 processOutput 写入状态**

**Gap**：l2ThreadId 在流式期间持有在局部变量但 **未持久化到状态**，直到 processOutput（253 行 latch.await 之后）。如果编排在流式期间崩溃或中断，l2ThreadId 丢失。步骤的 `l2ThreadId` 字段仅由 `[OrchestrationCondition.java:147]` 在步骤标记 INTERRUPTED 后设置。

**不变量 7：条件评估作用域隔离 — 部分强制**

**强制路径（隔离）**：
- `evaluateStepCondition()` `[OrchestrationCondition.java:537-542]` 调用 `scopeResultsForDependency`
- `evaluateConditionalAnswerCondition()` `[OrchestrationCondition.java:549-554]` 调用 `scopeResultsForDependency`

**未强制路径**：
- `evaluateCondition()`（public）`[OrchestrationCondition.java:655]` **无隔离** — 接受 `stepResults` 原样

`[OrchestrationCondition.java:645-648]` 文档：*"IMPORTANT: Callers should use `evaluateStepCondition` or `evaluateConditionalAnswerCondition` which scope results... Calling this directly with all stepResults may produce false matches."*

**Gap**：`evaluateCondition()` 是 `public`，可被直接调用绕过隔离。无编译时强制阻止未来调用者绕过。`scopeResultsForDependency()` 的 `[File:612-613]` 回退在无依赖解析时返回 `allResults` — 安全回退但仍破坏隔离。

#### 2.10.3 3 个未在代码中强制执行的不变量

1. **stepId 不可变** — 应为 final，但 Lombok @Data 生成 setter，3 处显式变异
2. **L2_STEP_THREAD_MAP 原子访问** — 应使用 ConcurrentHashMap 或同步块，但使用 LinkedHashMap 无同步
3. **waitingQuestion 单写者** — 应有单一写入组件，但 12+ 写入点跨 4 文件

---

## 3. 优化设计（8 个方向）

### 3.1 God Class 分解

**风险等级**：**HIGH** → 目标 **LOW**

#### 3.1.1 目标类结构

```mermaid
classDiagram
    class OrchestrationAgent {
        <<Facade>>
        +handle(sessionId, userInput) Flux~StreamChunk~
        +getDomainName() String
        -stateService: OrchestrationStateService
        -orchestrationGraph: CompiledGraph
        -stateBridge: OrchestrationStateBridge
        -sinkRegistry: StepResultSinkRegistry
        -decomposeService: DecomposeService
        -graphRunner: GraphRunner
        -l1Scanner: L1InterruptScanner
    }

    class DecomposeService {
        +decomposeByIntent(graphThreadId, userInput) DecomposeResult
        +applyDecomposeOperations(graphThreadId, userInput, result) void
        -decomposeChatClient: ChatClient
        -subGraphRegistry: SubGraphRegistry
        -objectMapper: ObjectMapper
        -subGraphProperties: SubGraphProperties
        -orchestrationGraph: CompiledGraph
    }

    class GraphRunner {
        +startOrchestration(sessionId, userInput) Flux~StreamChunk~
        +resumeGraph(sessionId, threadId, extState, userInput, resumeData) Flux~StreamChunk~
        +extractFinalResult(sessionId, threadId) StreamChunk
        -orchestrationGraph: CompiledGraph
        -stateService: OrchestrationStateService
        -stateBridge: OrchestrationStateBridge
        -sinkRegistry: StepResultSinkRegistry
        -domainRouter: DomainRouter
        -globalSessionStore: MemorySessionStateStoreAdapter
        -orchestrationProperties: OrchestrationProperties
    }

    class L1InterruptScanner {
        +scanL1Interrupts(sessionId, userInput) L1InterruptScanResult
        +detectCancelSignal(userInput) boolean
        -domainServiceRegistry: DomainServiceRegistry
    }

    class WaitingUserDecomposer {
        +handleWaitingUser(sessionId, userInput, extState) Flux~StreamChunk~
        -decomposeService: DecomposeService
        -graphRunner: GraphRunner
    }

    class DecomposeOperationExecutor {
        +execute(graphThreadId, userInput, result) void
        -strategies: Map~String, DecomposeOperationStrategy~
    }

    class L1InterruptScanner {
        +scanL1Interrupts(sessionId, userInput) L1InterruptScanResult
    }

    class GraphRunner {
        +resumeGraph(sessionId, threadId, extState, userInput, resumeData) Flux~StreamChunk~
    }

    class ReplanFallbackHandler {
        +buildReplanData(graphThreadId, userInput) Map
        +handleReplan(sessionId, userInput) Flux~StreamChunk~
    }

    OrchestrationAgent --> DecomposeService
    OrchestrationAgent --> GraphRunner
    OrchestrationAgent --> L1InterruptScanner
    OrchestrationAgent --> WaitingUserDecomposer
    OrchestrationAgent --> ReplanFallbackHandler
    DecomposeService --> DecomposeOperationExecutor
    WaitingUserDecomposer --> DecomposeService
    WaitingUserDecomposer --> GraphRunner
```

#### 3.1.2 迁移路径（6 步，每步独立 PR）

| 步骤 | PR | 内容 | 风险 | 估算 |
|------|----|------|------|------|
| 1 | PR-1 | 提取 `L1InterruptScanner`（113 行 + 2 内部类 + `domainServiceRegistry` 依赖） | LOW — 纯函数，无共享状态 | 1 天 |
| 2 | PR-2 | 提取 `GraphRunner`（265 行 + 3 独占依赖） | MEDIUM — 涉及 sink 生命周期 | 2 天 |
| 3 | PR-3 | 提取 `DecomposeService` 基础结构（`decomposeByIntent` + 辅助方法 + 4 独占依赖） | MEDIUM — LLM 调用迁移 | 2 天 |
| 4 | PR-4 | 提取 `DecomposeOperationExecutor`（`applyDecomposeOperations` 582 行拆分为策略模式） | HIGH — 最复杂方法重构 | 4 天 |
| 5 | PR-5 | 提取 `WaitingUserDecomposer`（`handleWaitingUser` 49 行 + `buildReplanData` 32 行） | LOW — 薄编排层 | 1 天 |
| 6 | PR-6 | 清理 `OrchestrationAgent` 为 facade（~285 行） | LOW — 删除已迁移代码 | 1 天 |

**总计**：11 工作日，6 个独立 PR，每个可独立验证和回滚。

---

### 3.2 步骤类型抽象

**风险等级**：**HIGH** → 目标 **LOW**

#### 3.2.1 StepType 枚举

```java
public enum StepType {
    L2,          // L2 子图委派（TRANSFER, BILL_QUERY 等）
    SKILL,       // ReactAgent + SkillsAgentHook 方法论
    API_CALL,    // 预留：直接 API 调用
    HUMAN_TASK   // 预留：人工任务
}
```

从 yml `intent-type` 派生，替代运行时 `l2ThreadId != null` 区分器。

#### 3.2.2 StepTypeResolver

```java
@Component
public class StepTypeResolver {
    private final Map<String, StepType> intentTypeMap;

    // 从 yml routing.intents 构建（单一真相源）
    public StepTypeResolver(SubGraphProperties props) {
        this.intentTypeMap = new ConcurrentHashMap<>();
        for (SubGraphConfigProps intent : props.getIntents()) {
            if (intent.getIntentType() != null) {
                StepType type = mapIntentType(intent.getIntentType());
                intentTypeMap.put(intent.getName(), type);
            }
        }
    }

    public StepType resolve(String intent) {
        return intentTypeMap.getOrDefault(intent, StepType.L2); // 默认 L2
    }

    public boolean isSkill(String intent) {
        return resolve(intent) == StepType.SKILL;
    }
}
```

替代 `[StepPreparator.java:399]` 的 `step.getL2ThreadId() != null` 和 `[OrchestrationAgent.java:582]` 的 `l2ThreadId == null`。

#### 3.2.3 StepExecutor 接口

> ⚠️ **已推迟** — P2 实现时仅创建了 StepType 枚举 + StepTypeResolver，未提取 StepExecutor 接口。当前 L2/SKILL 分发用 `stepTypeResolver.resolve(intent) == StepType.L2` 的 if/else 判断。仅 2 种类型时 if/else 比策略模式更简洁，符合"最小过度设计"原则。详见 §5.1 推迟文件清单。

```java
public interface StepExecutor {
    StepType getType();
    StepResult execute(StepExecutionContext context);
    StepResult resume(StepExecutionContext context, String userInput);
    void cancel(StepExecutionContext context);
    String buildResumeInput(OrchestrationStep step, String userInput);
}
```

#### 3.2.4 L2StepExecutor vs SkillStepExecutor

```mermaid
classDiagram
    class StepExecutor {
        <<interface>>
        +getType() StepType
        +execute(context) StepResult
        +resume(context, userInput) StepResult
        +cancel(context) void
        +buildResumeInput(step, userInput) String
    }

    class L2StepExecutor {
        -graphExecutionEngine: GraphExecutionEngine
        -l2Graph: CompiledGraph
        -sinkRegistry: StepResultSinkRegistry
        +execute(context) StepResult
        +resume(context, userInput) StepResult
    }

    class SkillStepExecutor {
        -reactAgent: ReactAgent
        -skillRegistry: SkillRegistry
        +execute(context) StepResult
        +resume(context, userInput) StepResult
    }

    StepExecutor <|.. L2StepExecutor
    StepExecutor <|.. SkillStepExecutor
```

**修复**：`[StepPreparator.java:399]` 的 `isL2Step = step.getL2ThreadId() != null` 替换为 `isL2Step = stepTypeResolver.resolve(step.getIntent()) == StepType.L2`。`[OrchestrationAgent.java:586]` 的 `l2ThreadId == null` 替换为 `stepTypeResolver.isSkill(interruptedStep.getIntent())`。

---

### 3.3 统一状态模型

**风险等级**：**CRITICAL** → 目标 **LOW**

#### 3.3.1 StepTransitionManager — 唯一状态写入组件

```java
@Component
public class StepTransitionManager {
    private final CompiledGraph orchestrationGraph;

    // 4 个核心方法 — 唯一的状态写入入口
    public void transition(String threadId, String stepId, StepStatus newStatus) { ... }
    public void interrupt(String threadId, String stepId, String question, String l2ThreadId) { ... }
    public void complete(String threadId, String stepId, String result) { ... }
    public void bindL2Thread(String threadId, String stepId, String l2ThreadId) { ... }
}
```

#### 3.3.2 每个概念单一真相源

| 概念 | 当前多源 | 目标单一源 | 迁移策略 |
|------|----------|-----------|----------|
| waitingQuestion | 全局键 + 步骤字段 + 外部状态（3 源） | **仅步骤字段** `OrchestrationStep.waitingQuestion` | 全局视图通过扫描 INTERRUPTED 步骤派生 |
| WAITING_STEP_ID | 9 写入点 | **从 CURRENT_STEP_INDEX 派生** | 完全移除键，查找用 `steps.get(currentStepIndex)` |
| l2ThreadId | Map + 步骤字段（2 源） | **仅步骤字段** `OrchestrationStep.l2ThreadId` | 移除 `L2_STEP_THREAD_MAP`（`[OrchestrationStep.java:22]` 注释已说明此意图） |
| ORCH_STATUS | 字符串 + 枚举（2 源） | **仅枚举** `OrchestrationStatus` | 图状态存 `enum.name()`，读取时 `valueOf` 验证 |
| INTERRUPTED | 6 路写入跨 3 组件 | **单一原子转换** 在 `StepTransitionManager.interrupt()` | 移除所有组件的分散写入 |

#### 3.3.3 4 个核心方法

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> RUNNING: transition()
    RUNNING --> COMPLETED: complete()
    RUNNING --> INTERRUPTED: interrupt()
    INTERRUPTED --> RUNNING: transition() [resume]
    INTERRUPTED --> SKIPPED: transition() [cancel]
    PENDING --> SKIPPED: transition() [skip]
    PENDING --> CANCELLED: transition() [cancel]
    RUNNING --> CANCELLED: transition() [cancel]
    COMPLETED --> [*]
    SKIPPED --> [*]
    CANCELLED --> [*]
```

**`interrupt()` 方法** — 替代当前 6 路写入：

```java
public void interrupt(String threadId, String stepId, String question, String l2ThreadId) {
    // 原子写入 — 所有状态变更在一次 updateState 调用中
    Map<String, Object> updates = new HashMap<>();
    updates.put(OrchestrationStateKeys.ORCH_STATUS, OrchestrationStatus.WAITING_USER.name());
    // 不再写 WAITING_QUESTION 全局键 — 从步骤字段派生
    // 不再写 WAITING_STEP_ID — 从 CURRENT_STEP_INDEX 派生

    List<OrchestrationStep> steps = readSteps(threadId);
    for (OrchestrationStep step : steps) {
        if (step.getStepId().equals(stepId)) {
            step.setStatus(StepStatus.INTERRUPTED);
            step.setWaitingQuestion(question);  // 唯一写入点
            if (l2ThreadId != null) {
                step.setL2ThreadId(l2ThreadId);  // 唯一写入点
            }
            break;
        }
    }
    updates.put(OrchestrationStateKeys.STEPS, steps);

    orchestrationGraph.updateState(
        RunnableConfig.builder().threadId(threadId).build(),
        updates, null
    );
}
```

---

### 3.4 条件评估改造

**风险等级**：**HIGH** → 目标 **LOW**

#### 3.4.1 重命名 dependsOnStepIndex → dependsOnStepIds

```java
// Before
private String dependsOnStepIndex;  // 实际存储 stepId

// After
private String dependsOnStepIds;    // 明确表示存储 stepId 列表（逗号分隔）
```

#### 3.4.2 StructuredStepSummary

> ⚠️ **已推迟** — Oracle 评审建议"重命名+单路径先行，结构化摘要视需要再添加"。P4 实现时仅做了重命名（dependsOnStepIndex→dependsOnStepIds）+ 单路径查找（findStepById），未创建 StructuredStepSummary。当前条件评估用贪婪正则从结果文本中提取数字。详见 §5.1 推迟文件清单。

```java
@Data
public class StructuredStepSummary {
    private Map<String, Object> fields = new LinkedHashMap<>();  // 结构化字段
    private String text;                                          // 原始文本（兜底）

    public Double getNumericField(String fieldName) {
        Object val = fields.get(fieldName);
        if (val instanceof Number n) return n.doubleValue();
        if (val instanceof String s) {
            try { return Double.parseDouble(s); } catch (Exception e) { return null; }
        }
        return null;
    }
}
```

L2 子图和 SKILL 步骤输出结构化字段（如 `{"收入": 8000, "余额": 15086.50}`），而非纯文本。

#### 3.4.3 ConditionEvaluator（结构化优先，LLM 兜底）

> ⚠️ **已推迟** — 与 StructuredStepSummary 同步推迟。当前条件评估逻辑保留在 OrchestrationCondition 的 `evaluateCondition()` / `compareStepResults()` 方法中，用贪婪正则匹配。详见 §5.1 推迟文件清单。

```java
@Component
public class ConditionEvaluator {
    private final ChatClient chatClient;

    public boolean evaluate(String condition, StructuredStepSummary summary) {
        // 1. 解析条件左侧字段名（如 "收入"）
        String fieldName = parseConditionField(condition);
        Double threshold = parseConditionThreshold(condition);
        String operator = parseConditionOperator(condition);

        // 2. 结构化优先 — 从 fields 中精确取值
        Double actualValue = summary.getNumericField(fieldName);
        if (actualValue != null) {
            return compare(actualValue, threshold, operator);
        }

        // 3. LLM 兜底 — 结构化字段缺失时，用 LLM 从 text 中语义提取
        return evaluateWithLLM(condition, summary.getText());
    }
}
```

#### 3.4.4 单路径查找替代 findStepByIndexOrId

```java
// Before — 双路径（索引 + stepId）
private OrchestrationStep findStepByIndexOrId(String indexOrId, List<?> steps) {
    try {
        int idx = Integer.parseInt(indexOrId);
        return getStep(steps, idx);
    } catch (NumberFormatException e) {
        // search by stepId
    }
}

// After — 单路径（仅 stepId）
private OrchestrationStep findStepById(String stepId, List<?> steps) {
    return steps.stream()
        .filter(o -> o instanceof OrchestrationStep s && stepId.equals(s.getStepId()))
        .map(o -> (OrchestrationStep) o)
        .findFirst()
        .orElse(null);
}
```

---

### 3.5 SSE 事件统一

**风险等级**：**HIGH** → 目标 **LOW**

#### 3.5.1 OrchestrationLifecycleListener — 单一 SSE 出口

```mermaid
graph TB
    subgraph "当前 — 4 个发射点"
        A1[L2GraphTool:224,235,665,668]
        A2[OrchestrationCondition:234,238]
        A3[StreamingModelInterceptor:137,149]
        A4[OrchestrationAgent:1075,1080,1176,1180]
    end

    subgraph "目标 — 单一出口"
        B[OrchestrationLifecycleListener]
        C[STEP_START]
        D[STEP_COMPLETE]
        E[STEP_INTERRUPT]
        F[ORCH_COMPLETE]
    end

    A1 --> B
    A2 --> B
    A3 -.->|CHUNK 保持| A3
    A4 --> B
    B --> C
    B --> D
    B --> E
    B --> F
```

#### 3.5.2 事件类型矩阵

| 事件类型 | 触发 | 载荷 | 设计目标发射者 | 实际发射者（Stage 2 后） |
|----------|------|------|--------------|-------------------|
| `STEP_COMPLETE` | 步骤状态 → COMPLETED/CANCELLED | `{stepId, intent, content}` | LifecycleListener | StepLifecycleEventEmitter ✅（统一出口：L2 content 从 STEP_DISPLAY_CONTENT 读取，SKILL content 从 outputKey 读取；双 COMPLETE 避让补丁已移除） |
| `STEP_INTERRUPT` | 步骤状态 → INTERRUPTED | `{stepId, intent, question}` | LifecycleListener | StepLifecycleEventEmitter ✅ |
| `ORCH_COMPLETE` | ORCH_STATUS → DONE | `{summary}` | OrchestrationAgent | OrchestrationAgent（via Flux return，非 sink）✅（P7 提取 GraphRunner 时再统一） |
| `CHUNK` | token 流（保持不变） | `{intent, delta}` | StreamingModelInterceptor / L2GraphTool | StreamingModelInterceptor + L2GraphTool ✅（按设计保留） |
| `THINK` | PlannerAgent 思考增量 | `{intent, delta}` | StreamingModelInterceptor | StreamingModelInterceptor ✅（按设计保留） |
| `STREAMING_DONE` (THINK) | PlannerAgent 思考完成 | `{intent}` | — | StreamingModelInterceptor:155 ✅（模型调用级事件，非步骤生命周期事件，按设计保留） |

> **STEP_START 已移除**：原设计提议的 `STEP_START` 事件从未被前端要求，前端在没有它的情况下正常工作。按"减少过度设计"原则，不实现此事件。

#### 3.5.3 迁移计划（已实施 — Stage 2）

**实际实现**（2026-07-20）：

1. **L2GraphTool terminal COMPLETE 迁移** ✅：
   - `processOutput()` 新增：将 `output.getContent()`（客户可见文本）写入 state key `STEP_DISPLAY_CONTENT`
   - `executeCancelStep()` 新增：将 cancel content 写入 `STEP_DISPLAY_CONTENT`（两处 cancel 路径）
   - 移除 `sink.tryEmitNext(chunk)` 的 terminal COMPLETE 转发（正常路径 + cancel 路径）
   - 保留 CHUNK 流式转发（`sink.tryEmitNext(chunk)` for non-terminal chunks）
2. **OrchestrationCondition 双 COMPLETE 避让补丁移除** ✅：
   - 移除 `STEP_SUMMARIES.containsKey(stepId)` 避让逻辑
   - 改为读 `STEP_DISPLAY_CONTENT`（L2 content）作 SSE content，回退 `completedStepSummary`（SKILL/fallback）
   - CANCELLED 步骤也走 emitter（读 `STEP_DISPLAY_CONTENT`）
3. **CHUNK 保持** ✅：`StreamingModelInterceptor` + `L2GraphTool` 的 token 流 CHUNK 保留（流式增量，非生命周期事件）
4. **Listener 保持 logging-only** ✅：`OrchestrationLifecycleListener` 不发射 SSE——`after()` 时序不对（在节点完成后触发，状态已推进）。`StepLifecycleEventEmitter` 由 `conditionCheckNode` 在状态变更点直接调用，时序正确。IRON RULE 修正为"生命周期事件单一出口 = StepLifecycleEventEmitter"

**content vs summary 区分**（LL-1 教训）：
- `STEP_SUMMARIES` 存 `output.getSummary()`——结构化业务摘要，供 Memory + 下游步骤
- `STEP_DISPLAY_CONTENT` 存 `output.getContent()`——客户可见文本，供 SSE COMPLETE 事件
- 两者是不同的字段，不可混用

---

### 3.6 操作策略模式

**风险等级**：**HIGH** → 目标 **MEDIUM**

#### 3.6.1 DecomposeOperationStrategy 接口

```java
public interface DecomposeOperationStrategy {
    String type();                              // "INSERT" / "CANCEL" / "ANSWER" / "MERGE" / "CONDITION"
    int pass();                                 // 1 或 2
    void apply(DecomposeContext context, DecomposeOperation op);
}
```

#### 3.6.2 DecomposeContext（跨 Pass 状态显式化）

```java
@Data
public class DecomposeContext {
    private String graphThreadId;
    private String userInput;
    private List<OrchestrationStep> stepsMutable;
    private int currentStepIndex;
    private OrchestrationStep interruptedStep;
    private Map<String, String> l2StepThreadMap;
    private boolean hasImmediateAnswer;
    private Integer firstInsertIndex;
    private Integer firstCancelSignalIndex;
    private Map<String, String> insertedIntentToStepId;
}
```

#### 3.6.3 策略类（Oracle 评审修正：4 策略 + 2 方法）

> ⚠️ **修正**：原方案 6 个策略类，Oracle 评审认为 CANCEL/CANCEL_ALL 逻辑简单（5-15 行），独立策略类是过度工程。修正方案：仅对复杂操作（INSERT/ANSWER/MERGE/CONDITION）提取策略类，CANCEL/CANCEL_ALL 保留为 DecomposeOperationExecutor 的私有方法。

```mermaid
classDiagram
    class DecomposeOperationStrategy {
        <<interface>>
        +type() String
        +pass() int
        +apply(context, op) void
    }

    class InsertOperation {
        +type() "INSERT"
        +pass() 1
        +apply(context, op) void
    }
    class AnswerOperation {
        +type() "ANSWER"
        +pass() 2
        +apply(context, op) void
    }
    class MergeOperation {
        +type() "MERGE"
        +pass() 2
        +apply(context, op) void
    }
    class ConditionOperation {
        +type() "CONDITION"
        +pass() 2
        +apply(context, op) void
    }

    class DecomposeOperationExecutor {
        -strategies: Map~String, DecomposeOperationStrategy~
        -stateReducer: StepTransitionManager
        +execute(context, operations) void
        -applyCancel(context, op) void
        -applyCancelAll(context, op) void
    }

    DecomposeOperationStrategy <|.. InsertOperation
    DecomposeOperationStrategy <|.. AnswerOperation
    DecomposeOperationStrategy <|.. MergeOperation
    DecomposeOperationStrategy <|.. ConditionOperation

    DecomposeOperationExecutor ..> DecomposeOperationStrategy : 委托复杂操作
    DecomposeOperationExecutor ..> InsertOperation : 无

    note for DecomposeOperationExecutor "CANCEL/CANCEL_ALL 逻辑简单\n保留为私有方法，不提策略类"
```

#### 3.6.4 DecomposeOperationExecutor（2-Pass 编排）

```java
@Component
public class DecomposeOperationExecutor {
    private final Map<String, DecomposeOperationStrategy> strategies;
    private final StepTransitionManager stateReducer;

    public void execute(DecomposeContext context, List<DecomposeOperation> operations) {
        // Pass 1: CANCEL / CANCEL_ALL / INSERT
        operations.stream()
            .sorted(Comparator.comparingInt(DecomposeOperation::getOrder))
            .forEach(op -> {
                DecomposeOperationStrategy strategy = strategies.get(op.getType());
                if (strategy != null && strategy.pass() == 1) {
                    strategy.apply(context, op);
                }
            });

        // Pass 2: ANSWER / MERGE / CONDITION
        operations.stream()
            .sorted(Comparator.comparingInt(DecomposeOperation::getOrder))
            .forEach(op -> {
                DecomposeOperationStrategy strategy = strategies.get(op.getType());
                if (strategy != null && strategy.pass() == 2) {
                    strategy.apply(context, op);
                }
            });

        // Re-sort PENDING steps by LLM order
        resortPendingSteps(context);

        // Sanity check
        if (!context.hasAnyOperationApplied()) {
            throw new IllegalStateException("No operation applied");
        }

        // Update graph state via StepTransitionManager
        stateReducer.updateSteps(context.getGraphThreadId(), context.getStepsMutable());
    }
}
```

**效果**：`applyDecomposeOperations` 从 582 行 → ~80 行（executor 编排） + 4 个策略类各 50-100 行 + CANCEL/CANCEL_ALL 2 个私有方法各 10-15 行。

---

### 3.7 Replan 上下文保留

**风险等级**：**MEDIUM** → 目标 **LOW**

> **当前验证状态**：Replan 是 fallback 路径，目前功能验证未发现明显的上下文丢失问题。PlannerAgent 通常会保留上下文。本优化的目标是**防御性保障**和**语义统一**——不依赖 PlannerAgent 输出完整性，并使 REPLANNING 路径与 WAITING_USER 路径的 Intent Merge 语义一致。

#### 3.7.1 ReplanMergeStrategy 替代 SKIPPED

```java
@Component
public class ReplanMergeStrategy {
    /**
     * Merge same-intent new steps into existing PENDING steps.
     * Returns list of new steps that should be DISCARDED (already merged into existing).
     *
     * ⚠️ Caller MUST NOT add discarded steps to the steps list —
     *     otherwise duplicate intents in the plan.
     */
    public Set<String> mergeSameIntentSteps(List<OrchestrationStep> newSteps, List<OrchestrationStep> existingSteps) {
        Set<String> discardedNewStepIds = new LinkedHashSet<>();

        for (OrchestrationStep newStep : newSteps) {
            Optional<OrchestrationStep> existing = existingSteps.stream()
                .filter(s -> s.getStatus() == StepStatus.PENDING
                          && s.getIntent().equals(newStep.getIntent()))
                .findFirst();

            if (existing.isPresent()) {
                OrchestrationStep old = existing.get();
                // 合并 rewrittenInput — 幂等：如果新输入已包含旧信息，不重复拼接
                String mergedInput = mergeRewrittenInput(old.getRewrittenInput(), newStep.getRewrittenInput());
                old.setRewrittenInput(mergedInput);

                // 保留 l2ThreadId — 避免首次执行误分类
                if (old.getL2ThreadId() != null && newStep.getL2ThreadId() == null) {
                    newStep.setL2ThreadId(old.getL2ThreadId());
                }

                // 保留 waitingQuestion — 如果旧步骤已提问
                if (old.getWaitingQuestion() != null && !old.getWaitingQuestion().isEmpty()) {
                    newStep.setWaitingQuestion(old.getWaitingQuestion());
                }

                // 保留 dependsOnStepIndex — 旧步骤已有依赖关系
                if (old.getDependsOnStepIndex() != null && !old.getDependsOnStepIndex().isEmpty()
                    && (newStep.getDependsOnStepIndex() == null || newStep.getDependsOnStepIndex().isEmpty())) {
                    newStep.setDependsOnStepIndex(old.getDependsOnStepIndex());
                }

                // 标记新步骤为待丢弃 — 调用方不得加入 steps 列表
                discardedNewStepIds.add(newStep.getStepId());

                log.info("[ReplanMergeStrategy] Merged intent={}: oldInput='{}' + newInput='{}' → '{}'",
                    newStep.getIntent(), old.getRewrittenInput(), newStep.getRewrittenInput(), mergedInput);
            }
        }
        return discardedNewStepIds;
    }

    /**
     * 幂等合并：如果新输入已包含旧信息（或旧输入已包含新信息），返回较长者。
     * 仅当两者互不包含时才拼接。
     */
    private String mergeRewrittenInput(String oldInput, String newInput) {
        if (oldInput == null || oldInput.isEmpty()) return newInput;
        if (newInput == null || newInput.isEmpty()) return oldInput;
        if (newInput.contains(oldInput)) return newInput;  // 新输入已包含旧信息
        if (oldInput.contains(newInput)) return oldInput;  // 旧输入已包含新信息
        return oldInput + " " + newInput;  // 互补拼接
    }
}
```

#### 3.7.2 具体场景

**场景**：买朝朝盈 → 中断 → decomposeByIntent 失败触发 replan fallback → 新步骤保留产品上下文

```
已有: [WEALTH_PURCHASE(PENDING, rewrittenInput="买朝朝盈", l2ThreadId=null)]
用户说: "买600股" (decomposeByIntent 失败，触发 replan fallback)

当前行为 (Replan Cleanup — SKIPPED):
  PlannerAgent 看到输入 "原始请求: 买朝朝盈\n新请求: 买600股"
  → 通常生成 rewrittenInput="买600股朝朝盈" (上下文保留 ✅)
  → 但如果 LLM 输出不完整: rewrittenInput="买600股" (丢失"朝朝盈" ⚠️)
  旧步骤: [WEALTH_PURCHASE(SKIPPED, cancelReason="被新计划替代")]  ← 已无法恢复

目标行为 (Intent Merge — 防御性保障):
  即使 PlannerAgent 输出 rewrittenInput="买600股"
  → ReplanMergeStrategy 强制合并旧步骤的 rewrittenInput="买朝朝盈"
  → 结果: [WEALTH_PURCHASE(PENDING, rewrittenInput="买朝朝盈 600股")]  ← 信息不丢
```

#### 3.7.3 修复点

移除 `[StepPreparator.java:214-224]` 的 SKIPPED 逻辑，替换为 `ReplanMergeStrategy.mergeSameIntentSteps()` 调用，与 `[OrchestrationAgent.java:481-486]` 的 INSERT→MERGE 转换语义一致。作为防御性保障，不依赖 PlannerAgent 输出完整性。

**⚠️ Oracle 审计风险（ReplanMergeStrategy 实现时必须处理）**：
- **新步骤丢弃**：`mergeSameIntentSteps()` 返回 `discardedNewStepIds`。调用方（`StepPreparator` replan 流程 `:225`）**不得将已合并的新步骤加入 `merged` 列表**，否则同 intent 双步骤。当前代码 `merged.add(ps)` 需加条件：`if (!discardedStepIds.contains(ps.getStepId())) merged.add(ps);`
- **首步骤选取**：当前 replan 流程 `:231-261` 选新计划的首步骤为 RUNNING。merge 后首步骤可能是旧步骤（已合并），需判断：若首步骤 intent 被 merge，则 `firstStep = existingStep`（旧步骤），非 `ps`（新步骤）。
- **dependsOnStepIndex 重映射交互**：replan 流程 `:191-213` 将原始索引映射到新 stepId。若旧步骤保留（非 SKIPPED），其 `dependsOnStepIndex` 已是 stepId 格式（前次执行已 remap）。新步骤的 `dependsOnStepIndex` 引用其他新步骤的 stepId。若新步骤被丢弃（合并到旧步骤），其 `dependsOnStepIndex` 引用变为悬挂。解决方案：丢弃前将新步骤的 `dependsOnStepIndex` 转移到旧步骤（仅当旧步骤无依赖时）。
- **幂等 merge**：PlannerAgent 可能已在 `rewrittenInput` 中包含完整上下文（如"买600股朝朝盈"）。`mergeRewrittenInput()` 使用 `contains()` 检测避免重复拼接（"买朝朝盈 买600股朝朝盈" → 返回"买600股朝朝盈"）。
- **索引重分配**：merge 后步骤列表长度可能减少（丢弃新步骤），需在 merge 完成后重新分配 `step.index` 和 `step.stepId`（如果 stepId 含索引）。
- **P5 依赖 P4**：P5 需处理 `dependsOnStepIndex`（或 P4 后的 `dependsOnStepIds`）。若 P4 先完成，P5 代码使用新字段名；若 P5 先完成，使用旧字段名。建议 P5 在 P4 之后实现，或使用 getter 方法名（`getDependsOnStepIds()`）抽象字段名变更。

---

### 3.8 死代码清理

**风险等级**：**LOW**

| # | 死代码项 | 位置 | 清理操作 | 风险 |
|---|----------|------|----------|------|
| 1 | `pendingInputs` 队列 | `[OrchestrationStateService.java:61,44,41]` | 移除字段 + `enqueuePendingInput` 方法 + `[OrchestrationAgent.java:109]` 调用；**同步修改 `[OrchestrationAgent.java:112]` 返回消息**（`"收到您的消息，当前步骤完成后将处理。"` → `"当前步骤执行中，请稍候..."`） | LOW — 无消费者；⚠️ 行为变更：删除后 EXECUTING 状态下用户输入被静默丢弃（原队列入队但无消费者，等同丢弃），消息需诚实反映 |
| 2 | `OrchestrationRelevance.java` | 整个文件（90 行） | 删除文件 | LOW — 无引用 |
| 3 | `WAITING_STEP_INDEX` 状态键 | `[OrchestrationStateKeys.java:42]` + `[OrchestrationGraphConfig.java:454]` | 移除常量 + 策略注册 | LOW — 从未写入 |
| 4 | `readUserRawInput()` 方法 | `[L2GraphTool.java:394-410]` | 移除方法 | LOW — 从未调用 |
| 5 | `isResumeHint()` 方法 | `[L2GraphTool.java:725]` | 保留（仅调试日志）或移除 | LOW — 仅日志 |
| 6 | `OrchestrationStateBridge.mapStatus()` 默认值 | `[OrchestrationStateBridge.java:38]` | 改为抛异常而非静默默认 EXECUTING | MEDIUM — 已验证爆破半径：当前仅写入 5 个合法枚举值（PLANNING/EXECUTING/WAITING_USER/REPLANNING/DONE），`SUSPENDED`/`CANCELLED` 从未写入图状态（见 §2.2.4）；两个调用者 `extractFinalResult(:1387,:1411)` 和 `syncState(:1494)` 均有 try-catch 包裹，throw 被捕获后仅打 warn 日志、外部状态同步降级而非崩溃 |

---

## 4. 实施优先级与依赖

> **对齐说明**：本节优先级与 §7 代码验证优先级完全一致。§7 基于源码验证 + Oracle 独立评审确定 P1-P8 序列，本节按此序列安排 Group A/B 分组。先前版本将"统一状态模型"放在 Phase 1 首位（高优先级先行），这与 §7 验证结论矛盾——统一状态模型是 P8（最难），依赖 God Class 分解（P7）先完成。Replan 上下文保留先前被放在 Phase 4 末尾，§7 验证它是语义不一致 + 防御性风险（当前功能验证未发现明显 bug），应在 Group A 优先统一语义。

### 4.1 依赖图

```mermaid
flowchart LR
    subgraph GroupA["Group A: 立即执行（全部并行）"]
        P1["P1: 死代码清理\n&lt;1h, 极低风险"]
        P2["P2: StepType 抽象\n1-4h, 低风险"]
        P3["P3: SSE 事件统一\n1-2d, 中风险, 强制"]
        P4["P4: 条件评估改造\n1-2d, 中风险"]
        P5["P5: Replan 上下文保留\n1-2d, 中风险, 防御性改进"]
    end

    subgraph GroupB["Group B: 串行执行（Group A 之后）"]
        P6["P6: 操作策略模式\n2-3d, 中高风险"]
        P7["P7: God Class 分解\n3d+, 高风险"]
        P8["P8: 统一状态模型\n3d+, 高风险"]
    end

    P6 --> P7
    P7 --> P8

    style P1 fill:#ccffcc
    style P2 fill:#ccffcc
    style P3 fill:#cce5ff
    style P4 fill:#cce5ff
    style P5 fill:#ffe5cc
    style P6 fill:#ffebcc
    style P7 fill:#ffcccc
    style P8 fill:#ffcccc
```

**依赖关系说明**：
- P1-P5 无互相依赖，不同开发者可各自负责（Group A 全并行）
- P6 → P7：先提取操作方法（Extract Method），再提取类（God Class 分解）
- P7 → P8：单写入点边界需要稳定的类结构，God Class 分解在前
- P3 和 P5 涉及 AGENTS.md 合规性，建议在 Group A 中优先排期

### 4.2 分组实施计划

#### Group A：立即执行（全部并行，~2 天挂钟时间）

| 优先级 | 优化点 | 风险 | 工时 | 修改文件数 | LOC 变化 | 备注 |
|--------|--------|------|------|-----------|---------|------|
| P1（最易） | #8 死代码清理 | 极低 | <1h | 3-5 | -100 | 安全删除，零影响 |
| P2 | #2 StepType 抽象 | 低 | 1-4h | 3-4 | +120-200 | 替代 l2ThreadId 区分器 |
| P3 | #5 SSE 事件统一 | 中 | 1-2d | 4-5 | +200-300 | **AGENTS.md IRON RULE 强制** |
| P4 | #4 条件评估改造 | 中 | 1-2d | 3-4 | +200-300 | 重命名 + 单路径查找优先 |
| P5 | #7 Replan 上下文保留 | 中 | 1-2d | 2-3 | +150-250 | **语义统一 + 防御性改进** |

**Group A 目标**：清除死代码、统一语义、实现合规性、为 Group B 铺路。

**验证标准**：
- P1: grep 各项确认零残留引用
- P2: `l2ThreadId != null` 在分发逻辑中返回零匹配
- P3: SSE 生命周期事件单源（LifecycleListener）；CHUNK 事件在流式过程中正常
- P4: `dependsOnStepIndex` 返回零匹配；条件评估测试通过
- P5: AGENTS.md 场景验证：replan + 同 intent → 步骤合并非取消

**最小可行集**（资源受限时）：P1 + P2 + P3 + P5（覆盖合规性 + 语义统一 + 使能器，~2-3 天）

#### Group B：串行执行（Group A 之后，~8-9 天）

| 优先级 | 优化点 | 风险 | 依赖 | 工时 | 修改文件数 | LOC 变化 | 备注 |
|--------|--------|------|------|------|-----------|---------|------|
| P6 | #6 操作策略模式 | 中高 | 为 P7 前置 | 2-3d | 4-6 | +400-500 | Extract Method 先行，仅复杂操作提策略 |
| P7 | #1 God Class 分解 | 高 | P6 | 3d+ | 5-7新+1缩减 | +600-900 | 1525→~250 LOC |
| P8 | #3 统一状态模型 | 高 | P7 | 3d+ | 8+ | +400-600 | per-key 逻辑属主，非单一方法 |

**Group B 目标**：OrchestrationAgent 从 God Class 瘦身为门面，状态写入集中化。

**验证标准**：
- P6: 每个操作有独立单元测试；2-Pass 排序测试确认操作按声明顺序应用
- P7: 回归套件覆盖 happy path, interrupt+answer, interrupt+NEW_INTENT, nested interrupt, error recovery, cancel
- P8: 状态属主表与代码一致；中断生命周期测试（4 层）通过

**Oracle 挑战对 Group B 的影响**（详见 §7.3）：
- P6 不强制 6 策略类——INSERT/ANSWER/MERGE/CONDITION 提策略，CANCEL/CANCEL_ALL 保留为简单方法
- P7 Group3（GraphRunner）不可干净提取（7 字段耦合），共享依赖保留在 OrchestrationAgent 通过方法参数传递
- P8 "单一方法"改为"per-key 逻辑属主"，每个状态键只有一类授权写入
- P7 DecomposeContext 仅在跨 Pass 状态无法参数传递时引入，避免成为新 God Object

### 4.3 总估算

| 分组 | 工作日 | 挂钟时间 | 风险 |
|------|--------|---------|------|
| Group A（并行） | ~7 人天 | ~2 天 | 低-中 |
| Group B（串行） | ~8-9 天 | ~8-9 天 | 中-高 |
| **总计** | **~15-16 人天** | **~10-11 天** | — |

**与旧版对比**：旧版 4 阶段计划估 37 工作日/8 周。新版基于源码验证的实际优先级重排后，总工时缩减至 ~15-16 人天，主要差异来自：
1. "统一状态模型"从 Phase 1（5 天独立）移至 P8（依赖 P7 完成后才能启动，且改为 per-key 属主而非整体重写，工时更可控）
2. "Replan 上下文保留"从 Phase 4 移至 Group A（语义统一 + 防御性改进，工时 1-2 天）
3. Oracle 挑战减少了过度工程（6 策略→4+2，DecomposeContext 可选，StructuredStepSummary 推迟）

---

## 5. 影响估算

### 5.1 文件变更统计

| 文件 | 当前行数 | 变更类型 | 目标行数 | 变更 |
|------|----------|----------|----------|------|
| `OrchestrationAgent.java` | 1525 | 重构为 facade | ~285 | -1240 |
| `OrchestrationCondition.java` | ~920 | 移除 SSE 发射 + 条件评估提取 | ~600 | -320 |
| `StepPreparator.java` | ~883 | 移除 SKIPPED + l2ThreadId 区分器 | ~750 | -133 |
| `L2GraphTool.java` | ~760 | 移除 COMPLETE 发射 + readUserRawInput | ~650 | -110 |
| `OrchestrationLifecycleListener.java` | ~39 | 增强 SSE 发射 | ~150 | +111 |
| `OrchestrationStateService.java` | ~110 | 移除 pendingInputs | ~90 | -20 |
| `OrchestrationRelevance.java` | 90 | 删除 | 0 | -90 |
| `OrchestrationStateBridge.java` | 41 | mapStatus 改为抛异常 | ~45 | +4 |
| **新增文件（Group A）** | — | — | — | — |
| `StepType.java` | 0 | P2: 步骤类型枚举 | ~30 | +30 |
| `StepTypeResolver.java` | 0 | P2: 从 yml 解析步骤类型 | ~80 | +80 |
| `ConditionEvaluator.java` | 0 | P4: 结构化条件评估 | ~150 | +150 |
| `ReplanMergeStrategy.java` | 0 | P5: Intent Merge 替代 SKIPPED | ~100 | +100 |
| **新增文件（Group B）** | — | — | — | — |
| `WaitingUserDecomposer.java` | 0 | P7: 提取 decomposeByIntent + 回退 | ~400 | +400 |
| `GraphRunner.java` | 0 | P7: 提取 startOrchestration/resumeGraph | ~300 | +300 |
| `L1InterruptScanner.java` | 0 | P7: 提取 scanL1Interrupts | ~150 | +150 |
| `DecomposeOperationExecutor.java` | 0 | P6: 2-Pass 策略执行器 | ~100 | +100 |
| `InsertOperation.java` | 0 | P6: INSERT 策略类 | ~100 | +100 |
| `AnswerOperation.java` | 0 | P6: ANSWER 策略类 | ~80 | +80 |
| `MergeOperation.java` | 0 | P6: MERGE 策略类 | ~100 | +100 |
| `ConditionOperation.java` | 0 | P6: CONDITION 策略类 | ~80 | +80 |
| **推迟文件（视需要再引入）** | — | — | — | — |
| `StepExecutor.java`（接口） | 0 | 推迟：分发逻辑增长后再提取 | — | — |
| `L2StepExecutor.java` | 0 | 推迟：同上 | — | — |
| `SkillStepExecutor.java` | 0 | 推迟：同上 | — | — |
| `StructuredStepSummary.java` | 0 | 推迟：Oracle 建议重命名+单路径先行 | — | — |
| `DecomposeContext.java` | ~90 | ✅ **已实现（P6）**——原标注推迟，实际 P6 实现时发现跨 Pass 状态（insertedIntentToStepId, firstInsertIndex, firstCancelSignalIndex 等）确实需要显式传递，DecomposeContext 已创建 | — | — |

### 5.2 LOC 变化

| 维度 | 当前 | 目标 | 变化 |
|------|------|------|------|
| 最大文件 | 1525 行 | ~285 行 | **-82%** |
| 最大方法 | 582 行 | ~80 行 | **-86%** |
| 单方法依赖 | 8/12（67%） | 0/4（0%） | **-100%** |
| 状态写入点（waitingQuestion） | 13+3 | 1 | **-94%** |
| SSE 发射点（生命周期事件） | 4 | 1（StepLifecycleEventEmitter）+ CHUNK 保留 | **-75%**——Stage 2 已完成：L2 terminal COMPLETE 迁移到 emitter（via STEP_DISPLAY_CONTENT），双 COMPLETE 避让补丁移除。CHUNK/THINK 流式保留在 L2GraphTool + StreamingModelInterceptor（按设计） |
| 死代码 | 5 项 | 0 | **-100%** |

### 5.3 风险矩阵

| 风险 | 当前 | 目标 | 缓解措施 |
|------|------|------|----------|
| God Class 维护困难 | HIGH | LOW | P7 提取 3+ 个类，每个 <400 行 |
| 状态不一致 | CRITICAL | LOW | P8 per-key 逻辑属主，每个键一类授权写入 |
| L2/SKILL 误分类 | HIGH | LOW | P2 StepTypeResolver 从 yml 派生 |
| 条件评估误匹配 | HIGH | LOW | P4 重命名 + 单路径查找优先，LLM 兜底 |
| SSE 事件多出口 | HIGH | ✅ LOW（Stage 2 已完成） | 生命周期事件（COMPLETE/INTERRUPTED）单一出口 = StepLifecycleEventEmitter。L2 terminal COMPLETE 通过 STEP_DISPLAY_CONTENT 迁移，双 COMPLETE 避让补丁移除。CHUNK/THINK 流式保留在执行器（按设计）。ORCH_COMPLETE 待 P7 统一 |
| Replan 上下文丢失 | MEDIUM | LOW | P5 ReplanMergeStrategy 替代 SKIPPED |
| 死代码累积 | LOW | LOW | P1 完全清理 |

### 5.4 关键指标

| 指标 | 当前 | 目标 | 改善幅度 |
|------|------|------|----------|
| 最大文件 LOC | 1525 | ~250 | 6.1x 缩小 |
| 最大方法 LOC | 582 | ~80 | 7.3x 缩小 |
| 单方法依赖比例 | 67% | 0% | 完全消除 |
| 状态写入点（waitingQuestion） | 16 | 1 | 16x 减少 |
| SSE 发射点 | 4 | 1 | 4x 减少 |
| 死代码项 | 5 | 0 | 完全清除 |

---

## 6. 交叉风险与注意事项

### 6.1 检查点兼容性

**风险等级**：**HIGH**

`MemorySaver` 存储的检查点包含 `STEPS` 列表（`OrchestrationStep` 对象序列化）。如果 `OrchestrationStep` 字段变更（如 `dependsOnStepIndex` → `dependsOnStepIds`），旧检查点反序列化会失败。

**缓解措施**：
- **POC 项目不留兼容代码**：P2 新增 `stepType` 字段、P4 重命名 `dependsOnStepIndex` → `dependsOnStepIds` 均为破坏性变更，**不添加 `@JsonAlias`、不添加 fallback**。部署时直接清空 `MemorySaver` 数据（检查点 TTL 5 分钟，等 TTL 过期即可）
- P2 + P4 的 `OrchestrationStep` 变更合并为单次提交，避免两次检查点不兼容
- 文档明确检查点不跨版本兼容，升级需清除 `MemorySaver` 数据

**影响范围**：`[OrchestrationGraphConfig.java:231]` — `new MemorySaver()` 注册的 saver 存储所有图状态。

### 6.2 框架耦合

**风险等级**：**MEDIUM**

模块深度耦合 Spring AI Alibaba StateGraph：
- `CompiledGraph` `[OrchestrationAgent.java:62]`
- `OverAllState` `[OrchestrationCondition.java:1]`
- `ReactAgent` `[OrchAgentConfig.java:134]`
- `AgentHook` `[WaitingUserHook.java:43]`
- `ModelInterceptor` `[StreamingModelInterceptor.java:43]`
- `StateAwareToolCallback` `[AskUserTool.java:47]`

**缓解措施**：
- P8（统一状态模型）通过 per-key 逻辑属主封装 `OverAllState` 访问，降低直接耦合
- P2（StepType 抽象）消除 L2/SKILL 隐式区分，为未来框架替换奠定基础
- 不在本次重构中解耦框架（范围过大），但为未来解耦奠定基础

**注意**：`extraState` 机制（`ToolContextHelper.getStateForUpdate`）是框架特定的状态写入方式，P8 的 per-key 属主需适配此机制而非直接 `put`。

### 6.3 2-Pass 顺序依赖

**风险等级**：**MEDIUM**

`applyDecomposeOperations` 的 2-Pass 顺序有隐式依赖：
- Pass 1（CANCEL/INSERT）必须在 Pass 2（ANSWER/MERGE/CONDITION）之前
- INSERT 可能转换为 ANSWER 或 MERGE（`[OrchestrationAgent.java:464-496]`），改变 Pass 2 的操作列表
- 重排 PENDING 步骤（719-792 行）必须在 Pass 2 之后

**缓解措施**：
- `DecomposeOperationExecutor` 显式编排 2-Pass 顺序
- `DecomposeContext` 记录 Pass 1 的副作用（`insertedIntentToStepId`、`firstInsertIndex`）
- 策略类的 `pass()` 方法返回值决定执行顺序
- INSERT→MERGE 转换在 `InsertOperation.apply()` 内完成，修改 `DecomposeOperation.type` 供 Pass 2 识别

**测试要求**：必须覆盖 INSERT→MERGE 转换场景，验证 Pass 2 正确处理转换后的操作。

### 6.4 interruptedStep 变异

**风险等级**：**HIGH**

`applyDecomposeOperations` 在 363-365 行变异 `interruptedStep`：

```java
[OrchestrationAgent.java:363-365]:
step.setStatus(StepStatus.INTERRUPTED);
step.setWaitingQuestion(waitingQuestion);
```

这是对已持久化步骤对象的直接变异。如果 `applyDecomposeOperations` 失败（如 794-825 行的健全性检查抛异常），步骤对象已被部分修改，但图状态未更新（`updateState` 在 904 行）。

**缓解措施**：
- P8（统一状态模型）per-key 属主的写入方法在单次 `updateState` 调用中原子写入
- `DecomposeOperationExecutor` 在内存中操作副本，仅在所有策略应用成功后调用属主写入方法
- 健全性检查在副本上执行，失败时不影响图状态

**注意**：当前代码在 `[OrchestrationAgent.java:376]` 读取 `stepsMutable` 为可变列表，直接修改步骤对象。重构后应先创建深拷贝，操作成功后原子提交。

### 6.5 扩展停条件

**风险等级**：**MEDIUM**

`WaitingUserHook`（`[WaitingUserHook.java:58]`）检测 `ORCH_STATUS=WAITING_USER` 后返回 `jump_to=JumpTo.end` 终止 ReactAgent。但 ReactAgent 可能还有未完成的工具调用或模型轮次。

**当前行为**：
- `jump_to=JumpTo.end` 跳过后续节点，直接到 end
- ReactAgent 的 `afterAgent` hook 仍会执行
- 但工具调用的结果可能丢失

**缓解措施**：
- Layer 2（`SkillStepToolInterceptor`）作为兜底，阻止 WAITING_USER 状态下的 ask_user 调用
- `AskUserTool.call()` 返回 "INTERRUPT: 需要用户回答问题后才能继续..." 提示 LLM 停止
- 重构后考虑在 `StepTransitionManager.interrupt()` 中设置原子标志，所有工具调用前检查此标志

**注意**：`[WaitingUserHook.java:58]` 的字符串比较 `"WAITING_USER".equals(orchStatus)` 依赖 ORCH_STATUS 已从 extraState 合并到 OverAllState。如果框架合并延迟，Hook 会错过 WAITING_USER 状态。这是 `[SkillStepToolInterceptor.java:22-23]` 承认的边界情况。

### 6.6 Group A 交叉风险（Oracle 审计补充）

> **来源**：Oracle 独立审计 + 行号验证交叉比对，2026-07-19。

#### 6.6.1 P2 + P4 同改 OrchestrationStep（检查点兼容性）

**风险等级**：**HIGH**

P2 新增 `stepType` 字段，P4 重命名 `dependsOnStepIndex` → `dependsOnStepIds`。两者都修改 `OrchestrationStep`（Serializable，存入 MemorySaver 检查点）。若并行实现并分别提交，中间状态的检查点兼容性无法保证。

**缓解措施**：
- P2 和 P4 的 `OrchestrationStep` 变更**合并为单次提交**，避免两次检查点不兼容
- P2 的 `stepType` 字段：直接添加，旧检查点清空（MemorySaver TTL 5 分钟，等过期即可），不添加 fallback
- P4 的 `dependsOnStepIds`：直接重命名，不添加 `@JsonAlias`，旧检查点清空

#### 6.6.2 P5 依赖 P4（字段名耦合）

**风险等级**：**MEDIUM**

P5 的 `ReplanMergeStrategy` 需处理 `dependsOnStepIndex`（或 P4 后的 `dependsOnStepIds`）。若 P4 先完成，P5 使用新字段名；若 P5 先完成，使用旧字段名。

**缓解措施**：
- P5 在 P4 之后实现，代码直接使用 `dependsOnStepIds`
- 若需并行，使用 getter 方法名抽象字段名变更

#### 6.6.3 P3 SSE 线程安全

**风险等级**：**MEDIUM**

L2GraphTool 当前在工具回调线程发射 SSE。`LifecycleListener.after()` 由图框架调用，可能使用不同线程。Reactor `Sinks.Many` 的 `tryEmitNext()` 线程安全但跨线程不保序。若 CHUNK（模型调用线程）和 COMPLETE（图框架线程）竞争，前端可能收到 COMPLETE 先于最后一个 CHUNK。

**缓解措施**：
- 验证 `after()` 是否在节点执行线程上触发
- 若非同线程，Listener 使用 `sink.emitNext(event, EmitFailureHandler.busyLoop)` 保证有序发射
- 或验证 `after()` 在 `latch.await()` 之后触发（时序上 COMPLETE 在所有 CHUNK 之后）

#### 6.6.4 P3 P5 缺少回归测试要求

**风险等级**：**MEDIUM**

§9.8 Group A 验收门仅含 grep 检查，P3（SSE 时序/来源变更）和 P5（replan 步骤处理变更）是行为变更，需功能回归测试。

**缓解措施**：
- P3 验收增加：中断 + 回答流程 SSE 事件序列与变更前一致
- P5 验收增加：replan fallback 同 intent 步骤保留 rewrittenInput + l2ThreadId

#### 6.6.5 OrchestrationRelevance 删除的 Spring 上下文影响

**风险等级**：**LOW**

`OrchestrationRelevance` 是 `@Component`（`:25`）。删除它改变 Spring 上下文。虽然无代码引用，但 `@ConditionalOnBean` 或自动配置可能间接依赖。

**缓解措施**：
- 删除前 grep `@ConditionalOnBean` + `application.yml` 确认无依赖
- 若有依赖，先移除依赖再删文件

---

## 附录 A：StateGraph 流程图

```mermaid
graph TB
    START([start]) --> PLANNER[planNode<br/>PlannerAgent]
    PLANNER --> PREP[stepPreparatorNode<br/>StepPreparator]
    PREP --> COND{conditionCheckNode<br/>OrchestrationCondition}

    COND -->|EXECUTING| DOMAIN[domainAgentNode<br/>ReactAgent]
    COND -->|WAITING_USER| WAIT[waitUserNode<br/>暂停]
    COND -->|DONE| SUM[summarizeNode<br/>SummaryAgent]
    COND -->|AUTO_RESUME| DOMAIN

    DOMAIN --> COND
    WAIT -->|用户回答| PREP
    SUM --> END([end])

    subgraph "4层中断栈"
        L1[Layer 1: Tool 写 WAITING_QUESTION]
        L2[Layer 2: SkillStepToolInterceptor 阻止]
        L3[Layer 3: WaitingUserHook 终止]
        L4[Layer 4: interruptBefore 暂停]
        L1 --> L2 --> L3 --> L4
    end

    DOMAIN -.->|中断| L1
    L4 -.-> WAIT
```

## 附录 B：关键文件清单

| 文件 | 行数 | 职责 | 风险 |
|------|------|------|------|
| `OrchestrationAgent.java` | 1525 | God Class — 编排入口 | HIGH |
| `OrchestrationCondition.java` | ~920 | 条件检查 + SKILL SSE 发射 | HIGH |
| `StepPreparator.java` | 903 | 步骤准备 + Replan Cleanup | MEDIUM |
| `L2GraphTool.java` | 739 | L2 子图委派 + L2 SSE 发射 | HIGH |
| `OrchAgentConfig.java` | 416 | Spring Bean 配置 | MEDIUM |
| `OrchestrationGraphConfig.java` | 463 | StateGraph 编译 + 路由 | MEDIUM |
| `OrchestrationStateService.java` | 71 | 外部状态服务 | MEDIUM |
| `OrchestrationStateKeys.java` | ~50 | 状态键常量 | LOW |
| `OrchestrationStep.java` | 32 | 步骤模型 | MEDIUM |
| `OrchestrationStatus.java` | 5 | 编排状态枚举 | LOW |
| `StepStatus.java` | 5 | 步骤状态枚举 | LOW |
| `OrchestrationLifecycleListener.java` | 39 | 生命周期监听（仅日志） | HIGH |
| `StepResultSinkRegistry.java` | 74 | Sink 注册表 | LOW |
| `OrchestrationSummary.java` | 90 | 摘要构建 | LOW |
| `OrchestrationStateBridge.java` | 41 | 状态桥接 | MEDIUM |
| `AskUserTool.java` | 194 | SKILL 提问工具 | MEDIUM |
| `WaitingUserHook.java` | ~70 | ReactAgent 终止 Hook | MEDIUM |
| `SkillStepToolInterceptor.java` | ~90 | ask_user 门控拦截器 | MEDIUM |
| `StreamingModelInterceptor.java` | 154 | 流式模型拦截器 | LOW |
| `StreamingMode.java` | 18 | 流式模式枚举 | LOW |
| `ProgressTraceHook.java` | 79 | 进度追踪 Hook | LOW |
| `PromptLoggingAdvisor.java` | 39 | 提示日志 Advisor | LOW |
| `OrchestrationProperties.java` | 118 | 配置属性 | LOW |
| `ConditionalAnswer.java` | 26 | 条件性回答模型 | LOW |
| `OrchestrationRelevance.java` | 90 | **死代码** | LOW |

## 附录 C：术语表

| 术语 | 定义 |
|------|------|
| God Class | 承担过多职责的类，表现为过长方法、过多依赖、多个可提取的内聚方法组 |
| Replan Cleanup | 重新规划时取消（SKIPPED）旧 PENDING 同 intent 步骤 — 与 AGENTS.md 规定的 Intent Merge 语义不一致，防御性风险 |
| Intent Merge | 重新规划时将新意图信息合并到旧 PENDING 步骤的 rewrittenInput — AGENTS.md 要求 |
| 4 层中断栈 | Tool 写状态 → Interceptor 阻止 → Hook 终止 → interruptBefore 暂停 |
| 双源 | 同一概念存储在两个位置，需手动同步 |
| 单一出口 | SSE 事件仅从一个组件（生命周期监听器）发射 |
| 步骤类型 | L2（子图委派）vs SKILL（ReactAgent 方法论）— 应从 yml intent-type 派生 |
| 2-Pass | applyDecomposeOperations 的两阶段执行：Pass 1 CANCEL/INSERT，Pass 2 ANSWER/MERGE/CONDITION |

---

> **文档结束** — 所有结论均引用 `[File:line]` 证据，经 4 个并行 explore agent 交叉验证。

---

## 7. 优化点代码验证与优先级排序

> **验证方法**：3 个 explore agent 并行扫描全部源码，1 个 Oracle agent 独立评审架构。所有结论均以源码 `[File:line]` 证据为准，Oracle 挑战仅影响执行方式，不影响诊断有效性。

### 7.1 验证结论总表

下表汇总 8 个优化方向的交叉验证结果。Explore 列代表源码证据验证，Oracle 列代表架构评审意见，最终列代表综合结论。分歧列说明 Explore 与 Oracle 的差异及采纳情况。

| # | 优化点 | Explore 验证 | Oracle 评审 | 最终结论 | 分歧说明 |
|---|--------|-------------|-------------|---------|---------|
| 1 | God Class 分解 | ✅ CONFIRMED 1525行, 582 LOC方法, 8/12单方法依赖 | ✅ CONFIRMED 但挑战7类过度粒度 | ✅ CONFIRMED, Oracle挑战采纳 | Group1需5字段(非4), Group3需7字段(非3) |
| 2 | StepType 抽象 | ✅ CONFIRMED l2ThreadId作类型代理有边缘case | ✅ CONFIRMED | ✅ CONFIRMED | 无分歧 |
| 3 | 统一状态模型 | ✅ CONFIRMED 5类状态不一致全部验证 | ✅ CONFIRMED 但挑战"单一方法"应为"单一逻辑属主" | ✅ CONFIRMED, Oracle挑战采纳 | 单一写入点应为per-key逻辑属主, 非一个Java方法 |
| 4 | 条件评估改造 | ✅ CONFIRMED 贪婪正则+双路径查找 | ✅ CONFIRMED 但挑战StructuredStepSummary可能过早 | ✅ CONFIRMED, Oracle挑战采纳 | 先做重命名+单路径, 结构化摘要后续视需要添加 |
| 5 | SSE 事件统一 | ✅ CONFIRMED 8 emit points跨3组件, 生命周期监听器仅日志 | ✅ CONFIRMED 强制(IRON RULE) | ✅ CONFIRMED (强制) | 无分歧, AGENTS.md明确规定 |
| 6 | 操作策略模式 | ✅ CONFIRMED 582 LOC方法可分解 | ⚠️ CHALLENGED 6策略类过度工程 | ✅ CONFIRMED诊断, ⚠️ Oracle挑战执行方式 | Extract Method先行, 仅复杂操作提策略类 |
| 7 | Replan 上下文保留 | ✅ CONFIRMED SKIPPED违反AGENTS.md | ✅ CONFIRMED 语义不统一（当前功能验证未发现明显bug，但依赖PlannerAgent输出质量） | ✅ CONFIRMED (防御性改进) | 无分歧 |
| 8 | 死代码清理 | ✅ CONFIRMED 4项全部验证无消费者 | ✅ CONFIRMED | ✅ CONFIRMED | 无分歧 |

### 7.2 代码级验证证据

本节列出每个优化点的关键源码证据，所有断言均引用 `[File:line]`。Explore agent 通过 grep + Read 交叉确认，Oracle agent 独立复核。

#### 7.2.1 God Class — 验证细节

`OrchestrationAgent.java` 确认 1525 行 `[OrchestrationAgent.java:1-1525]`，是模块内最大类。核心方法 `applyDecomposeOperations` 行范围 342-923 = 582 LOC `[OrchestrationAgent.java:342-923]`，单方法超过整个文件的 38%。

12 个注入字段确认 `[OrchestrationAgent.java:62-73]`，其中 8 个仅被单一方法使用，存在明显的可提取内聚类：

- `domainRouter`: 仅 1418 行（`extractFinalResult`）
- `decomposeChatClient`: 仅 262 行（`decomposeByIntent`）
- `subGraphProperties`: 仅 987 行（`buildReplanData`/`createStepFromIntent`）
- `subGraphRegistry`: 仅 251 行（`decomposeByIntent`）
- `objectMapper`: 仅 277 行（`decomposeByIntent`）
- `domainServiceRegistry`: 仅 1248 行（`scanL1Interrupts`）
- `globalSessionStore`: 仅 1129 行（`startOrchestration`）
- `orchestrationProperties`: 仅 1128 行（`startOrchestration`）

**修正：Group1（DecomposeService）实际需要 5 个字段**（原分析遗漏 `orchestrationGraph`）：

- `orchestrationGraph`: `decomposeByIntent:218`, `applyDecomposeOperations:344,904`
- `decomposeChatClient`: `decomposeByIntent:262`
- `subGraphRegistry`: `decomposeByIntent:251`
- `objectMapper`: `decomposeByIntent:277`
- `subGraphProperties`: `createStepFromIntent:987`

**修正：Group3（GraphRunner）实际需要 7 个字段**（原分析严重低估为 3 个）：

- `orchestrationGraph`: `startOrchestration:1173`, `resumeGraph:1071`, `extractFinalResult:1375`, `syncState:1491`
- `stateService`: `startOrchestration:1115`, `resumeGraph:1062`, `syncState:1487`
- `stateBridge`: `extractFinalResult:1387,1411`, `syncState:1494`
- `sinkRegistry`: `startOrchestration:1170`, `resumeGraph:1067`
- `orchestrationProperties`: `startOrchestration:1128`
- `globalSessionStore`: `startOrchestration:1129`
- `domainRouter`: `extractFinalResult:1418`

**结论**：Group3 不可按原方案干净提取，需要与 SlimAgent 共享 `orchestrationGraph`/`stateService`/`stateBridge`/`sinkRegistry`。原方案假设的"3 字段即可提取"不成立，实际为 7 字段耦合。

#### 7.2.2 状态不一致 — 验证细节

**waitingQuestion 双源真相**：

图状态 `WAITING_QUESTION` 键有 13 个写入点跨 4 组件：

- `L2GraphTool.java:292`（写问题）, `:342,642,698`（清除）
- `AskUserTool.java:105`（写问题）
- `OrchestrationCondition.java:296`（清除）, `:333`（从 step 字段回写 state）
- `OrchestrationAgent.java:197,850,859,867,875,1039`（清除）

步骤字段 `step.waitingQuestion` 有 3 个写入点跨 2 组件：

- `OrchestrationCondition.java:140`, `OrchestrationAgent.java:363,1447`

`OrchestrationCondition.java:333` 甚至将 step 字段回写到 state，形成双向同步，这是典型的双源反模式。

**WAITING_STEP_ID 9 个写入点跨 5 组件**：

- `OrchestrationCondition.java:153,336`（L2 中断/重新提问）
- `L2GraphTool.java:303`（L2 中断）
- `AskUserTool.java:111`（Skill 中断）
- `OrchestrationAgent.java:851,860,868,876`（清除，4 个不同优先级分支）
- `StepPreparator.java:245`（清除）

**l2ThreadId 双源（故意设计，但可能失同步）**：

- `step.l2ThreadId`: `OrchestrationCondition.java:147`, `StepPreparator.java:639`
- `L2_STEP_THREAD_MAP`: `L2GraphTool.java:302,322,358,696`, `OrchestrationAgent.java:898`, `StepPreparator.java:653,735`

`OrchestrationStep.java:22` 注释明确说明是防御性冗余："存在步骤上而非图级 stepThreadMap，避免框架状态丢失"。`L2GraphTool.java:127-142` 实现两级回退链：先查 `stepThreadMap`，再查 `step.l2ThreadId`。这是有意为之的容错设计，但缺乏同步保证。

**ORCH_STATUS 全部原始字符串，无枚举**：

14 个写入点跨 5 组件，全部使用原始字符串。5 个不同值：`PLANNING`, `EXECUTING`, `WAITING_USER`, `REPLANNING`, `DONE`。`OrchestrationStatus` 枚举不存在于运行时，仅 `StepStatus` 枚举存在。拼写错误如 `"WAITNG_USER"` 将编译通过但静默破坏路由，这是类型安全的明显缺口。

**INTERRUPTED 状态双重写入**：

- `OrchestrationCondition.java:139`（图驱动中断）
- `OrchestrationAgent.java:365`（拆解驱动中断）

**额外发现**：`OrchestrationAgent.java:362-365` 有路径可设置 `INTERRUPTED` 但不设置 `waitingQuestion`（当 `WAITING_QUESTION` 为空时），违反不变量。这意味着下游消费者可能看到 `INTERRUPTED` 步骤却无问题可问，导致死锁或空提示。

#### 7.2.3 字段/条件/死代码/L2-SKILL — 验证细节

**dependsOnStepIndex 误命名**：

`OrchestrationStep.java:17` `private String dependsOnStepIndex;` 类型为 `String` 非 `int`。`StepPreparator.java:211` remap 后存储 stepId 字符串如 `"s-ins-a3f2-0"`。`OrchestrationCondition.java:623-637` `findStepByIndexOrId()` 双路径查找确认，方法名暗示了类型混淆。

**贪婪正则 `[\\d]+\\.?[\\d]*` 风险**：

`OrchestrationCondition.java:826` 正则未锚定，匹配文本中任意数字序列。类 javadoc（lines 32-36）自认风险："TXN277519 (number 277519) incorrectly satisfying 'income > 100000'"。`scopeResultsForDependency()` 在 `dependsOn` 为空时返回 `allResults`（lines 575-577），无作用域隔离，加剧了正则误匹配的爆炸半径。

**4 项死代码全部确认**：

1. `pendingInputs`: `OrchestrationStateService.java:61` 定义, `:44` 写入, 零消费者
2. `OrchestrationRelevance`: 整个类 90 行, `@Component` 但零调用者, 无 import
3. `WAITING_STEP_INDEX`: `OrchestrationStateKeys.java:42` 定义, 仅 `OrchestrationGraphConfig.java:454` 策略注册, 零读写
4. `readUserRawInput()`: `L2GraphTool.java:394` 定义, 零调用者

**L2/SKILL 隐式区分**：

类型代理使用点：`OrchestrationAgent.java:581-586`, `StepPreparator.java:396-399`。正确的 `intentTypeCache` 使用：`L2GraphTool.java:112`, `OrchestrationCondition.java:188,226`, `StepPreparator.java:85`。边缘 case：L2 步骤首次中断时 `l2ThreadId` 可能为 null（`stepThreadMap` 缺条目），导致误分类为 SKILL，进而走错分发分支。

#### 7.2.4 SSE/Replan/中断/不变量 — 验证细节

**SSE 8 个数据发射点跨 3 组件**：

- `L2GraphTool.java:224,235,665,668`（4 个 `tryEmitNext`）
- `OrchestrationCondition.java:234,238`（2 个 `tryEmitNext`, SKILL COMPLETE/STREAMING_DONE）
- `StreamingModelInterceptor.java:137,149`（2 个 `tryEmitNext`, CHUNK/THINK）
- `OrchestrationLifecycleListener.java`: 仅 4 行 `log.info`，零 emit 调用

生命周期监听器名不副实，实际只是日志监听器。这违反 AGENTS.md IRON RULE "SSE 事件只有一个出口：编排层的生命周期观察者"。

**Replan SKIPPED vs MERGE 冲突**：

`StepPreparator.java:220` `oldStep.setStatus(StepStatus.SKIPPED);` — 与 AGENTS.md 规定不一致。`applyDecomposeOperations.java:651-713` MERGE 操作 — Intent Merge 语义。AGENTS.md 规定："不是 cancel 旧 PENDING 步骤（Replan Cleanup ❌），而是 merge（Intent Merge ✅）"。两处逻辑矛盾，但 Replan 是 fallback 路径，目前功能验证未发现明显 bug，PlannerAgent 通常保留上下文。`StepPreparator` 的 SKIPPED 是语义不一致 + 防御性风险，而非已验证的 bug。

**4 层中断机制 + 时序窗口**：

- Layer 1: `AskUserTool.java:105`, `L2GraphTool.java:292` 写 `WAITING_QUESTION`
- Layer 2: `SkillStepToolInterceptor.java:67` 阻塞 `ask_user`
- Layer 3: `WaitingUserHook.java:58-63` BEFORE_MODEL → `jump_to=end`
- Layer 4: `OrchestrationGraphConfig.java:234` `interruptBefore("waitUserNode")`

`SkillStepToolInterceptor.java:19-23` 自认时序窗口："覆盖 hook 失败 / jump_to 时序窗口 / ORCH_STATUS 同步延迟"。4 层防御说明单层不可靠，但也意味着任一层失效时其他层兜底，整体健壮性来自冗余。

**不变量执行状态**：

- stepId 不可变：❌ 未执行（`@Data` 生成公开 setter）
- L2_STEP_THREAD_MAP 同步：❌ 可能失同步（防御性冗余）
- DONE 在 AUTO_RESUME 之前检查：✅ 已执行（`OrchestrationGraphConfig.java:353` 在 `:359` 之前）
- INTERRUPTED 步骤有 waitingQuestion：❌ 有违反路径（`OrchestrationAgent.java:362-365`）
- cancelSignal 步骤保持 PENDING：✅ 已执行（`StepPreparator.java:720` + `L2GraphTool.java:122-125`）

### 7.3 Oracle 挑战与采纳

Oracle agent 独立评审架构后提出 5 项挑战，全部采纳。挑战仅影响执行方式，不改变诊断有效性。

1. **God Class 7 类过度粒度** → 采纳：优先 Extract Method，仅 INSERT/ANSWER/MERGE/CONDITION 提策略类，CANCEL/CANCEL_ALL 保留为方法。原方案 6 策略类过度工程，简单操作不需要独立类。
2. **DecomposeContext 风险** → 采纳：仅在跨 Pass 状态无法参数传递时引入，避免成为新 God Object。优先用方法参数传递。
3. **统一状态 "单一方法" 过于刚性** → 采纳：改为 per-key 逻辑属主，每个状态键只有一类授权写入。原方案"一个 Java 方法管所有键"不现实。
4. **StructuredStepSummary 可能过早** → 采纳：先做重命名 + 单路径查找，结构化摘要视需要添加。避免过早抽象。
5. **6 策略类过度工程** → 采纳：Extract Method 先行，仅复杂操作提策略。与挑战 1 一致。

### 7.4 优先级排序（从易到难）

下表按风险从低到高排序，工时估算基于源码规模和依赖复杂度。

| 优先级 | 优化点 | 风险 | 依赖 | 工时估算 | 修改文件数 | LOC 变化 |
|--------|--------|------|------|---------|-----------|---------|
| P1 (最易) | #8 死代码清理 | 极低 | 无 | <1h | 3-5 | -100 LOC |
| P2 | #2 StepType 抽象 | 低 | 无 | 1-4h | 3-4 | +120-200 |
| P3 | #5 SSE 事件统一 (强制) | 中 | 无 | 1-2d | 4-5 | +200-300 |
| P4 | #4 条件评估改造 | 中 | 无 | 1-2d | 3-4 | +200-300 |
| P5 | #7 Replan 上下文保留 (防御性改进) | 中 | 无 | 1-2d | 2-3 | +150-250 |
| P6 | #6 操作策略模式 | 中高 | 为#1前置 | 2-3d | 4-6 | +400-500 |
| P7 | #1 God Class 分解 | 高 | 依赖#6 | 3d+ | 5-7新+1缩减 | +600-900 |
| P8 (最难) | #3 统一状态模型 | 高 | 依赖#1 | 3d+ | 8+ | +400-600 |

### 7.5 并行/串行执行分组

下图展示 8 个优化的依赖关系。绿色为低风险，蓝色为中风险，橙色为中高风险，红色为高风险。

```mermaid
flowchart LR
    P1["P1: 死代码清理\n&lt;1h, 极低风险"]
    P2["P2: StepType 抽象\n1-4h, 低风险"]
    P3["P3: SSE 事件统一\n1-2d, 中风险, 强制"]
    P4["P4: 条件评估改造\n1-2d, 中风险"]
    P5["P5: Replan 上下文保留\n1-2d, 中风险, 防御性改进"]
    P6["P6: 操作策略模式\n2-3d, 中高风险"]
    P7["P7: God Class 分解\n3d+, 高风险"]
    P8["P8: 统一状态模型\n3d+, 高风险"]

    P6 --> P7
    P7 --> P8

    style P1 fill:#ccffcc
    style P2 fill:#ccffcc
    style P3 fill:#cce5ff
    style P4 fill:#cce5ff
    style P5 fill:#ffe5cc
    style P6 fill:#ffebcc
    style P7 fill:#ffcccc
    style P8 fill:#ffcccc
```

**Group A（立即执行，全部并行）**：P1 + P2 + P3 + P4 + P5

- 5 个优化无互相依赖，不同开发者可各自负责
- 总挂钟时间 ≈ 最大单项工时 ≈ 2 天
- 其中 P3 和 P5 涉及 AGENTS.md 合规性，建议优先排期

**Group B（串行，Group A 之后）**：P6 → P7 → P8

- P6 必须在 P7 之前（先提取操作方法，再提取类）
- P7 必须在 P8 之前（单写入点边界需要稳定的类结构）
- 三者均为高风险，需回归测试覆盖

### 7.6 最小可行集

如果资源受限只能做 4 个优化，做以下组合，覆盖合规性、语义统一、可读性和使能器：

1. **P1 死代码清理** — 减少噪音，改善可读性，<1h 即可完成
2. **P3 SSE 事件统一** — AGENTS.md IRON RULE 强制，修复合规性
3. **P5 Replan 上下文保留** — 统一 REPLANNING 路径与 WAITING_USER 路径的语义，防御性保障
4. **P2 StepType 抽象** — 低风险使能器，为后续重构铺路

这 4 项总工时约 2-3 天，覆盖了所有强制要求和语义统一，同时为 P6/P7 铺路。

### 7.7 各优化点详细修改步骤

本节为每个优化点提供原子化修改步骤，每步可独立验证。

#### P1: 死代码清理（<1h, 极低风险）

1. 删除 `OrchestrationRelevance.java` 整个文件（90 行, 零调用者）
2. 删除 `L2GraphTool.java:394` `readUserRawInput()` 方法（零调用者）
3. 删除 `OrchestrationStateKeys.java:42` `WAITING_STEP_INDEX` 常量及 `OrchestrationGraphConfig.java:454` 策略注册
4. 删除 `OrchestrationStateService.java:61` `pendingInputs` 字段, `:44` `enqueuePendingInput()` 方法, `OrchestrationAgent.java:109` 调用, 修正 `:52` 虚假注释
5. 编译 + 运行全量测试

**验证**：零编译错误，无新测试失败，grep 各项确认无残留引用。

#### P2: StepType 抽象（1-4h, 低风险）

1. 新建 `StepType` 枚举（L2/SKILL）`model/StepType.java` — 仅包含当前代码库存在的两种类型，不预留假设性未来值（违反简化原则）
2. 新建 `StepTypeResolver` 类，从 yml `intentTypeCache` 解析，注入到需要的组件
3. 在 `OrchestrationStep` 添加 `stepType` 字段，在 `createStepFromIntent` 时从 `StepTypeResolver` 填充；旧检查点直接清空，不添加 fallback
4. 替换 `OrchestrationAgent.java:581-586` `l2ThreadId == null` → `step.getStepType() == StepType.SKILL`
5. 替换 `StepPreparator.java:396-399` `l2ThreadId != null` → `step.getStepType() == StepType.L2`
6. grep `l2ThreadId != null` 和 `l2ThreadId == null` 确认零残留类型代理使用
7. （可选, 推迟）如果分发逻辑增长，提取 `StepExecutor` 接口

**验证**：grep `l2ThreadId != null` 在分发逻辑中返回零匹配；L2 和 SKILL 步骤执行测试通过。

#### P3: SSE 事件统一（1-2d, 中风险, 强制）

1. 在 `OrchestrationLifecycleListener` 定义事件类型：STEP_START, STEP_COMPLETE, STEP_INTERRUPT, ORCH_COMPLETE
2. 添加步骤状态变化钩子（监听 Step 状态转换）
3. 迁移 `L2GraphTool.java:224,665` COMPLETE emit → 生命周期监听器；L2GraphTool 仅写 state；**注意**：`:235` CHUNK 和 `:668` cancel 非 terminal CHUNK 保留在 L2GraphTool（见约束）
4. 迁移 `OrchestrationCondition.java:234,238` SKILL COMPLETE emit → 生命周期监听器
5. 在监听器补推 SKILL 步骤的 STEP_COMPLETE（当前缺失）
6. 修改 INTERRUPTED 事件的 intent 从 domain → 具体 intent
7. **CHUNK（token 流）保留在 `StreamingModelInterceptor` + `L2GraphTool:235,668` 中**，不迁移
8. 前端集成测试确认事件序列完整

**验证**：SSE 事件日志显示生命周期事件（COMPLETE/INTERRUPT）单源；前端集成测试确认无缺失/重复事件；CHUNK 事件在流式过程中正常流动。

**⚠️ Oracle 审计风险（需实现时验证）**：
- **"单一出口"仅覆盖生命周期事件**（COMPLETE/INTERRUPT），CHUNK 仍多源（StreamingModelInterceptor + L2GraphTool）。P3 后 SSE 发射点从 4 → 2（LifecycleListener + StreamingModelInterceptor/L2GraphTool CHUNK），非 4 → 1。
- **Cancel SSE 时序**：`L2GraphTool:665` COMPLETE 在 `executeCancelStep()` 工具回调内发射。`after()` 在图节点完成后触发，而工具回调在节点内执行。需验证 `after()` 触发时 sink 仍活跃（未被 `resumeGraph:1075` 的 `tryEmitComplete` 关闭）。若时序不对，cancel COMPLETE 应保留在 L2GraphTool 中作为例外。
- **Sink 范围**：当前 3 个发射点使用不同 sink 查找：L2GraphTool 用 `getSink(traceId)`（线程作用域），OrchestrationCondition 用 `getAnyActiveSink()`（任意活跃 sink）。LifecycleListener 应使用 `getSink(config.threadId())` 与 L2GraphTool 一致，**不应使用 `getAnyActiveSink()`**——多 session 并发时会发错 sink。
- **`tryEmitComplete` 迁移**：`OrchestrationAgent:1075,1080,1176,1180` 的 `sink.tryEmitComplete()`（sink 关闭）仍保留在 OrchestrationAgent。需确保 Listener 的 `after()` 不会在 sink 已关闭后发射。若 Listener 和 `tryEmitComplete` 竞争，需在 Listener 中加 `EmitFailureHandler` 降级处理。
- **状态解析**：Listener 的 `after()` 需从 `Map<String, Object> state` 中解析 `CURRENT_STEP_INDEX` → `STEPS[index]` → `intent`/`stepId`/`STEP_RESULTS`，等价于当前 `OrchestrationCondition:204-216` 的逻辑。需抽取为共享工具方法避免重复。

#### P4: 条件评估改造（1-2d, 中风险）

1. 重命名 `dependsOnStepIndex` → `dependsOnStepIds` 在 `OrchestrationStep.java` + 所有引用；**不加 `@JsonAlias`**，旧检查点直接清空（见 §6.1）
2. 更新 PlannerAgent prompt 模板（`prompts/orch-planner.st`），指示 LLM 输出 `dependsOnStepIds`（stepId 字符串）而非 `dependsOnStepIndex`（数字索引）；更新 `StepPreparator:530-532` JSON 解析字段名；更新 `orch-answer-split.st` 如 decompose 操作引用依赖
3. 删除 `findStepByIndexOrId()` 双路径查找，替换为 `findStepById()` 单路径；**不保留数字回退**——PlannerAgent prompt 强制 stepId 输出格式，LLM 输出不合规则属于 prompt 问题，修 prompt 而非代码妥协
4. （推迟）仅在 LLM 兜底评估不准确时添加 `StructuredStepSummary`

**验证**：grep `dependsOnStepIndex` 返回零匹配；6 种 DecomposeOperation 条件评估测试通过。

**⚠️ Oracle 审计风险（需实现时验证）**：
- **PlannerAgent LLM 非确定性**：即使 prompt 明确要求 stepId，LLM 可能偶尔输出数字索引。方案：优化 prompt（含 few-shot example 展示 stepId 格式），而非代码妥协。若偶发不符，在 `StepPreparator` JSON 解析层 log error + 跳过该步骤的 dependsOn，不回退双路径。
- **P2 + P4 同改 OrchestrationStep**：P2 新增 `stepType` 字段，P4 重命名 `dependsOnStepIndex`。若并行实现，需合并为单次提交以避免两次检查点不兼容。建议 P2 和 P4 的 OrchestrationStep 变更在同一个 commit 中完成。
- **`evaluateCondition` 公开方法**：当前 `evaluateCondition()` 是 public 方法，外部调用者可能传入未 scoped 的结果。P4 应将 `evaluateCondition()` 降为 private（编译时强制），或在方法内部添加 scoping 防御（defense in depth）。

#### P5: Replan 上下文保留（1-2d, 中风险, 防御性改进）

1. 定位 `StepPreparator.java:220` SKIPPED 逻辑
2. 定义 MERGE 语义：`newRewrittenInput = oldRewrittenInput + " " + newIntentInput`（结构化合并如 #4 已完成则用之）
3. 保留合并步骤的 `l2ThreadId`, `waitingQuestion`, `waitingStepId`
4. 替换 SKIPPED 分支为 MERGE 分支
5. 添加测试：replan + 同 intent 新信息 → 步骤合并（非取消），`l2ThreadId` 保留

**验证**：AGENTS.md 场景 "查收入，买600股，转1000" + 已有 TRANSFER PENDING → TRANSFER 步骤合并输入 "转1000给我妈"，非取消。

#### P6: 操作策略模式（2-3d, 中高风险）

1. 从 `applyDecomposeOperations` 提取 6 个私有方法：`applyInsert`, `applyCancel`, `applyCancelAll`, `applyAnswer`, `applyMerge`, `applyCondition`
2. 验证 2-Pass 语义保留（Pass 1 收集, Pass 2 按序应用）
3. **仅对复杂操作**（INSERT, ANSWER, MERGE, CONDITION）提取为策略类
4. CANCEL, CANCEL_ALL 保留为 `DecomposeOperationExecutor` 的简单方法
5. `DecomposeContext` **仅在**跨 Pass 状态无法参数传递时引入
6. 每个操作有独立单元测试；2-Pass 排序测试确认操作按声明顺序应用

**验证**：每个操作有独立单元测试；2-Pass 排序测试确认操作按声明顺序应用，状态传递正确。

#### P7: God Class 分解（3d+, 高风险）

1. 提取 `L1InterruptScanner`（`scanL1Interrupts` + `detectCancelSignal`）— 纯函数, 仅需 `domainServiceRegistry`
2. 提取 `GraphRunner`（`startOrchestration` + `resumeGraph` + `extractFinalResult` + `handleGraphResponse` + `syncState`）— 需要 7 个字段：`orchestrationGraph`, `stateService`, `stateBridge`, `sinkRegistry`, `orchestrationProperties`, `globalSessionStore`, `domainRouter`
3. 提取 `WaitingUserDecomposer`（`decomposeByIntent` + 4 级回退）— 需要 5 个字段：`orchestrationGraph`, `decomposeChatClient`, `subGraphRegistry`, `objectMapper`, `DecomposeOperationExecutor`
4. 提取 `DecomposeOperationExecutor`（与 P6 联合）— 2-Pass 策略模式执行器
5. `OrchestrationRequestRouter` **不强制提取** — 如果提取不简化逻辑则折叠回 `OrchestrationAgent`
6. `OrchestrationAgent` 瘦身为门面（~250 LOC），仅保留 4 个共享依赖

**验证**：回归套件覆盖：happy path, interrupt+answer, interrupt+NEW_INTENT, nested interrupt, error recovery, cancel。每次提取前后运行。

#### P8: 统一状态模型（3d+, 高风险）

1. 盘点每个状态键的全部写入点（grep `put(` + 键名）
2. **per-key 逻辑属主**：为每个键指定一个授权写入类，文档化在状态属主表中
3. 将非属主写入迁移到属主方法调用
4. 添加 dev profile 断言：非属主写入抛 `IllegalStateException`
5. 解决排序：文档化中断生命周期的必需写入序列

**验证**：状态属主表与代码一致；中断生命周期测试（4 层）通过；回归中无 `IllegalStateException`。

### 7.8 关键风险与注意事项

1. **测试覆盖是门控约束**：P6/P7/P8 之前，确保回归测试覆盖 happy path, interrupt+answer, interrupt+NEW_INTENT, interrupt+NEW_INTENT_WITH_CONDITION, nested interrupt, error recovery, cancel。无测试覆盖的高风险重构是盲目的。
2. **P3 "单写入点" 必须尊重 StateGraph 状态模型**：不要创建并行权威。每个键一个逻辑属主，而非一个 Java 方法管所有键。
3. **P6 策略模式应 Extract Method 先行**：不要过度工程。先提取方法，仅复杂操作提策略。
4. **P7 DecomposeContext 存疑**：验证它不会成为新的 God Object。优先用参数传递。
5. **P7 Group3（GraphRunner）不可干净提取**：7 个字段依赖意味着 `GraphRunner` 与 SlimAgent 需共享 `orchestrationGraph`/`stateService`/`stateBridge`/`sinkRegistry`。考虑将这些共享依赖保留在 `OrchestrationAgent` 中通过方法参数传递。

---

> **第 7 章结束** — 所有诊断经 3 个 explore agent 源码验证 + 1 个 Oracle agent 架构评审，分歧已采纳源码证据优先原则。

---

## 8. Memory 集成设计

> **背景**：编排模块当前的状态存储存在两类生产级缺陷：(1) 编排图检查点硬编码 `new MemorySaver()`，无 Redis 选项，JVM 重启或多实例路由漂移即丢失整条编排上下文；(2) `OrchestrationStateService` 基于 `ConcurrentHashMap` + 5min TTL，路由决策（新会话 vs 恢复）仅在本 JVM 有效。本章基于 `mobile-bank-memory-starter/` 34 个类的源码验证，设计编排状态与 Memory 框架的集成方案，覆盖框架概览、现状缺口、多并发要求、集成设计与增量实施 5 个维度。
>
> **核心原则**：OverAllState 是运行时权威（StateGraph 驱动），Memory 是投影/镜像（用于恢复与查询）。集成方向严格单向：OverAllState → Memory。**不将 OverAllState 整体迁移到 Memory** — StateGraph 框架管理 OverAllState 生命周期，Memory 仅作为持久化投影层。

### 8.1 Memory 框架概览

#### 8.1.1 三层架构

Memory 框架位于 `mobile-bank-memory-starter/`，共 34 个类，采用三层架构：存储服务层（`MemoryStoreService`）→ 会话管理层（`MemorySessionManager`）→ 状态存储适配层（`MemorySessionStateStoreAdapter`）。每层职责单一，上层依赖下层接口，不反向引用。

```mermaid
classDiagram
    class MemoryStoreService {
        +save(record, agentLevel) void
        +query(sessionId, filter) List
        -levelSavePolicy: LevelSavePolicy
        -hotStore: HotStore
        -coldStore: ColdStore
    }

    class MemorySessionManager {
        -sessions: ConcurrentHashMap
        -userActiveSession: ConcurrentHashMap
        -sessionCleaner: ScheduledExecutorService
        +getOrCreateSession(sessionId) S
        +getSession(sessionId) S
        +bindUserId(sessionId, userId) void
        -loadHistory(state, userId) void
        +updateSession(sessionId, Consumer) void
    }

    class MemorySessionStateStoreAdapter {
        +updateDomainState(sessionId, stateKey, Consumer) void
        +getDomainState(sessionId, stateKey) DomainState
        -sessionManager: MemorySessionManager
    }

    class MemorySession {
        -sessionId: String
        -userId: String
        -domain: String
        -messageQueue: List~MemoryRecord~
        -params: Map~IntentKey, Map~
    }

    class MemorySessionState {
        <<projection>>
        -messageQueue: List~MemoryRecord~
        -params: Map~IntentKey, Map~
        -userId: String
        -domain: String
    }

    class IntentKey {
        +of(domain, key) IntentKey
        -domain: String
        -key: String
    }

    class LevelSavePolicy {
        <<enum>>
        HOT_ONLY
        HOT_AND_COLD
        COLD_ONLY
    }

    MemoryStoreService --> MemorySessionManager : save via
    MemorySessionManager --> MemorySessionStateStoreAdapter : exposes
    MemorySessionStateStoreAdapter --> MemorySession : read-modify-write
    MemorySession *-- MemorySessionState : contains
    MemorySessionState *-- IntentKey : keyed by
    MemoryStoreService --> LevelSavePolicy : driven by
```

#### 8.1.2 核心组件职责

| 层级 | 类 | 职责 | 关键机制 |
|------|-----|------|---------|
| 存储服务层 | `MemoryStoreService` | 持久化入口，冷热双写 | `save(record, agentLevel)` 按 `LevelSavePolicy` 路由到 hot/cold store |
| 会话管理层 | `MemorySessionManager` | 会话生命周期管理 | `ConcurrentHashMap` sessions + `ScheduledExecutorService` 定时驱逐（idleThresholdMs），cold→hot fallback 在 `loadHistory()` 中触发（bindUserId 时调用），无显式 `evictIdle`/`rebindFromCold` 方法 |
| 状态适配层 | `MemorySessionStateStoreAdapter` | 域状态读写 | `updateDomainState(sessionId, stateKey, Consumer)` read-modify-write |
| 状态模型 | `MemorySessionState` | 会话状态投影 | `messageQueue: List<MemoryRecord>` + `params: Map<IntentKey, Map>` + `userId` + `domain` |
| 键约定 | `IntentKey` | 命名空间隔离 | `IntentKey.of(domain, "_state")` 约定用于 DomainState 存储 |

#### 8.1.3 冷热存储配置

Memory 框架通过 `application.yml` 配置冷热存储后端，由 `LevelSavePolicy` 决定每条记录的写入策略：

```yaml
memory:
  storage:
    hot: IN_MEMORY|REDIS    # 热存储后端
    cold: SQLITE            # 冷存储后端
  session:
    max-idle-ms: 1800000    # 30min idle 驱逐
```

| 存储层级 | 后端选项 | 用途 | 持久性 |
|---------|---------|------|--------|
| Hot | `IN_MEMORY`（默认） | 低延迟读写，活跃会话 | JVM 生命周期 |
| Hot | `REDIS` | 多实例共享，跨 JVM 可见 | Redis TTL |
| Cold | `SQLITE` | 长期持久化，冷恢复 | 磁盘持久 |

`MemoryStoreService.save()` 按 `agentLevel` 查 `LevelSavePolicy` 决定写入策略：`HOT_ONLY`（仅热）、`HOT_AND_COLD`（冷热双写）、`COLD_ONLY`（仅冷）。yml 中已存在 `ORCH_STEP` level 的 `HOT_AND_COLD` 策略配置，但当前**无任何代码以 `agentLevel="ORCH_STEP"` 调用 `save()`** — 策略已就绪，写入端缺失，这是 §8.2 缺口 G4 的根因。

#### 8.1.4 L0/L1/L2 Memory 使用全景（源码验证）

> **关键发现**：`updateDomainState()` 写入的 DomainState **从未持久化**。`MemoryStoreService` 有 `loadParams()` 但**没有 `saveParams()` 方法**。`MemoryRepository` 接口定义了 `saveParams()`，`DatabaseColdRepository` 甚至建了 `user_recent_params` 表 `[DatabaseColdRepository.java:85]`，但**整个应用零调用**。这意味着 L1 的 activeAgent/suspendedAgents 等 DomainState 在 JVM 重启后**全部丢失**。

| 层级 | 数据 | 写入方式 | 是否持久化? | 重启存活? | 证据 |
|------|------|---------|:---------:|:---------:|------|
| **L0 BankController** | 用户消息 | `addUserMessage()` → `memoryStoreService.save()` agentLevel="L0" | ✅ hot+cold | ✅ SQLite | `[BankController.java:111]` |
| **L0 BankController** | 助手回复 | `addAssistantMessage()` → `memoryStoreService.save()` agentLevel="L0" | ✅ hot+cold | ✅ SQLite | `[BankController.java:242]` |
| **L0 DomainRouter** | lastDomain | `sessionData` ConcurrentHashMap | ❌ 纯内存 | ❌ | `[MemorySessionStateStoreAdapter.java:41]` |
| **L1 DomainService** | activeAgent/suspended | `updateDomainState()` → `MemorySessionState.params` HashMap | ❌ **纯内存** | ❌ | `[AbstractDomainService.java:110-111]` |
| **L1 DomainService** | 业务完成摘要 | `markBusinessCompleted()` → `memoryStoreService.save()` agentLevel="L2" | ✅ hot+cold | ✅ SQLite | `[AbstractDomainService.java:161-162]` |
| **L1 DomainService** | 对话历史 | `formatRecentMessages()` → 读 messageQueue | N/A (读) | — | `[AbstractDomainService.java:140]` |
| **L2 子图** | 检查点(Checkpoint) | `SubGraphCheckpointSaverFactory` → `BaseCheckpointSaver.put()` | ✅ Redis 可配 | ✅ Redis 模式 | `[GraphExecutionEngine.java:149]` 框架自动存 |
| **ORCH_STEP** | 步骤完成摘要 | `markBusinessCompleted()` agentLevel="ORCH_STEP" | ✅ hot+cold | ✅ SQLite | `[OrchestrationCondition.java:254]` |

**核心结论**：
- **消息流**（addUserMessage/addAssistantMessage/markBusinessCompleted）→ **持久化**（hot+cold 双写 via `MemoryStoreService.save()`）
- **结构化状态**（updateDomainState → params）→ **未持久化**（只写 in-memory HashMap，`saveParams` 基础设施存在但从未激活）
- **检查点**（Checkpoint）→ **独立体系**（不在 Memory 框架内，由 `BaseCheckpointSaver` 管理）

#### 8.1.5 L2 子图 OverAllState 保存机制（源码验证）

L2 子图的 OverAllState 保存在 **Checkpoint** 里，由 `BaseCheckpointSaver` 管理，与 Memory 框架是**两套独立体系**：

```
L2 Checkpoint 生命周期:
  1. 编译: AbstractGraphConfig.createSaverConfig() → subGraphCheckpointSaverFactory.create()
     每编译一个 L2 图，创建一个独立 saver 实例 [AbstractGraphConfig.java:740-745]

  2. 执行: GraphExecutionEngine.executeBlocking()
     graph.stream(input, config) → Spring AI 框架每执行完一个节点，自动调 saver.put()
     保存 Checkpoint = { id, nodeId, nextNodeId, state: Map<String, Object> }
     其中 state 是 OverAllState 的完整快照 [GraphExecutionEngine.java:149]

  3. 恢复: GraphExecutionEngine.resumeBlocking()
     graph.updateState(config, updateData, null) → 更新 Checkpoint 中的 state
     graph.stream(null, updatedConfig) → 从 Checkpoint 恢复 OverAllState，从 nextNodeId 继续执行
     [GraphExecutionEngine.java:166-171]

  4. 清理: 正常完成 → clearCheckpoint() → saver.release(config) → 删除该 threadId 所有 Checkpoint
     中断 → Checkpoint 保留（resume 用）  错误 → Checkpoint 保留（不清理，潜在内存泄漏）
     [GraphExecutionEngine.java:344-356, 410]
```

**threadId 桥接**（编排 ↔ L2）：
- L2 threadId 格式：`{traceId}-{toolName}-{stepId}-{timestamp}` `[L2GraphTool.java:178-179]`
- 中断时存入编排 OverAllState 的 `L2_STEP_THREAD_MAP` `[L2GraphTool.java:296-305]`
- Resume 时从 `L2_STEP_THREAD_MAP` 查找，fallback 到 `step.l2ThreadId` `[L2GraphTool.java:128-142]`

**Redis Checkpoint 存储**（`RedisSubGraphCheckpointSaver`）：
- Key：`checkpoint:{threadId}`，Redis List，24h TTL
- 序列化：`{ id, nodeId, nextNodeId, state: Map<String, Object> }` → Jackson JSON
- `put()` → `rightPush`（追加到尾部）；`get()` → `index(-1)`（取最新）；`release()` → `delete`（全部删除）

#### 8.1.6 编排数据与 Memory 框架的适配分析

基于上述 L0/L1/L2 全景，编排数据适配 Memory 框架的结论：

| 编排数据 | 推荐存储 | 能否复用 Memory Starter? | 需要额外配置? |
|---------|---------|:---------------------:|:----------:|
| **编排图 Checkpoint**（STEPS, ORCH_STATUS, rewrittenInput, L2_STEP_THREAD_MAP, waitingQuestion 等） | Checkpoint Saver（与 L2 同机制） | ✅ 复用 `SubGraphCheckpointSaverFactory` | **1 行代码**：`OrchestrationGraphConfig:231` 把 `new MemorySaver()` 换成 `factory.create()` |
| **步骤完成摘要** | Memory `markBusinessCompleted()` | ✅ 已在用 | 无 — `[OrchestrationCondition.java:254]` 已用 agentLevel="ORCH_STEP" |
| **对话历史** | Memory `addUserMessage/addAssistantMessage` | ✅ 可复用 | 需在编排入口加调用 |
| **外部状态视图**（status, waitingQuestion） | **不需要单独存** | — | Checkpoint 在 Redis → resume 时从 OverAllState 重建 |
| **DomainState 式状态**（params 里存编排状态） | Memory `updateDomainState()` | ⚠️ 技术上可用，但**不持久化**（saveParams 从未激活） | 需激活 `saveParams` 基础设施（见 §8.6 风险 #9） |
| **SSE Sink** | 不持久化 | — | transient by design |

**⚠️ 序列化阻碍**：Redis Checkpoint 用 Jackson 序列化 `Checkpoint.state`。编排 OverAllState 存了 `List<OrchestrationStep>`、Spring AI `Message` 对象等复杂类型。需要验证这些类型能否被 Jackson 正确序列化/反序列化。如果不能，需给 `OrchestrationStep` 加 Jackson 注解，或使用 Spring AI Alibaba 框架自带的 `CheckPointSerializer`（JAR: `com/alibaba/cloud/ai/graph/serializer/check_point/CheckPointSerializer.class`）。

### 8.2 编排状态存储现状与缺口

#### 8.2.1 现状盘点

编排模块当前涉及 5 类状态存储，分散在 StateGraph 框架、编排内部服务、Memory 框架三个独立体系中，持久性与多实例可见性各异：

| 状态类 | 存储位置 | 后端 | 持久性 | 多实例可见 | 证据 |
|-------|---------|------|--------|-----------|------|
| OverAllState（编排图运行时） | StateGraph `MemorySaver` | `ConcurrentHashMap`（JVM 内） | JVM 重启即失 | ❌ 否 | `[OrchestrationGraphConfig.java:231]` 硬编码 `new MemorySaver()` |
| L2 子图检查点 | `SubGraphCheckpointSaverFactory` | `IN_MEMORY` \| `REDIS` 可配 | Redis 模式 24h TTL | ✅ Redis 模式是 | `RedisSubGraphCheckpointSaver` key=`checkpoint:{threadId}` |
| OrchestrationStateService（外部视图） | `ConcurrentHashMap` + 5min TTL | JVM 内 | TTL 过期即失 | ❌ 否 | `[OrchestrationStateService.java]` |
| OrchestrationStateBridge（同步桥） | 单向 `syncFromGraph()` | 无独立存储 | 仅同步 2 字段 | — | `[OrchestrationStateBridge.java]` sync `orch_status`, `waitingQuestion` |
| StepResultSinkRegistry（步骤结果 Sink） | `ConcurrentHashMap` | JVM 内 | 瞬态（设计如此） | ❌ 否 | `[StepResultSinkRegistry.java]` 74 LOC |

#### 8.2.2 缺口分析

| # | 缺口 | 影响 | 严重度 | 证据 |
|---|------|------|--------|------|
| G1 | 编排图检查点硬编码 `new MemorySaver()`，无 Redis 选项 | JVM 重启 mid-orchestration → 整条 plan + step progress + L2 threadId 映射全部丢失 | **P0** | `[OrchestrationGraphConfig.java:231]` |
| G2 | `OrchestrationStateService` 基于 `ConcurrentHashMap`，路由决策（新会话 vs 恢复）仅本 JVM 有效 | 多实例部署下，用户下一请求路由到不同实例 → 误判为新会话 → 重复规划 | **P0** | `[OrchestrationStateService.java]` |
| G3 | `OrchestrationStateBridge.syncFromGraph()` 单向同步，仅 2 字段 | 外部视图不完整，无法从外部视图重建 OverAllState | MEDIUM | `[OrchestrationStateBridge.java]` |
| G4 | yml 已配 `ORCH_STEP` level `HOT_AND_COLD` 策略，但无代码以 `agentLevel="ORCH_STEP"` 写入 | Memory 框架已就绪但编排未接入，策略空转 | MEDIUM | yml `memory.levels.ORCH_STEP` |
| G5 | L2 子图检查点已支持 Redis，但编排图检查点未对齐 | L2 子图可跨实例恢复，编排图不可 — 不对称的持久性 | HIGH | `SubGraphCheckpointSaverFactory` vs `[OrchestrationGraphConfig.java:231]` |
| G6 | `StepResultSinkRegistry` 瞬态存储，JVM 重启即失 | SSE 流中断后无法恢复推送 — 但这是设计如此（Sink 是一次性流） | LOW（设计如此） | `[StepResultSinkRegistry.java]` |
| G7 | **`saveParams()` 从未被调用** — `MemoryRepository` 接口定义了 `saveParams()`/`saveParamsSync()`，`DatabaseColdRepository` 实现了 `archiveParamsToSqlite()` 并建了 `user_recent_params` 表，但**全应用零调用** | `updateDomainState()` 写入的 DomainState（activeAgent、suspendedAgents、disambiguation、subAgents）**仅存于 in-memory HashMap**，JVM 重启即丢失。L1 域也受影响 — 这不是编排独有的问题，是 Memory Starter 的架构缺口 | **HIGH** | `[MemoryRepository.java]` 定义 `saveParams()`；`[DatabaseColdRepository.java:85]` 建表；`grep "saveParams"` 全应用零结果 |
| G8 | **Redis Checkpoint 序列化阻碍** — `RedisSubGraphCheckpointSaver` 用 Jackson 序列化 `Checkpoint.state: Map<String, Object>`，编排 OverAllState 包含 `List<OrchestrationStep>`、Spring AI `Message` 等复杂类型 | 编排图检查点替换为 `SubGraphCheckpointSaverFactory.create()` 后，若 `OrchestrationStep` 等类型无 Jackson 注解，Redis 序列化/反序列化可能失败 → 检查点写入成功但恢复时报错 → **比不修还差**（数据写入了但读不出来） | **P0（前置阻塞）** | `[RedisSubGraphCheckpointSaver.java]` Jackson 序列化；`[OrchestrationStep.java]` @Data 但无 @JsonProperty；Spring AI `Message` 接口多态序列化已知问题 |

**关键观察**：
- G1 与 G5 是同一根因的两种表现 — 编排图检查点未对齐 L2 子图已有的 `SubGraphCheckpointSaverFactory` 模式。修复方式高度对称：1 行代码替换即可让编排图复用 L2 子图已验证的 Redis 检查点能力。
- G4 是 G1/G5 修复后的自然延伸 — 检查点对齐后，编排状态投影到 Memory 的写入端即可激活已就绪的 `ORCH_STEP` 策略。
- **G8 是 G1 修复的前置阻塞** — 若不先验证序列化兼容性，G1 的"1 行修复"可能引入比现状更严重的问题（检查点写成功但恢复失败）。G1 的修复顺序变为：先验证序列化（G8），再替换 SaverFactory。
- G7 是 Memory Starter 层面的架构缺口，影响 L1 和编排。编排不应独立修复此问题（避免在编排模块修复 Memory Starter 的 bug），但应在 §9 实施计划中标注为 Memory Starter 的待办项。

### 8.3 多并发/生产级要求

> **本节是整个 §8 的核心**。多并发在此语境下特指**多实例部署**（horizontal scaling），而非单 JVM 内的多线程。`ConcurrentHashMap` 解决单 JVM 并发，但不解决跨 JVM 共享。生产级部署必须假设用户连续两次请求可能命中不同实例。

#### 8.3.1 多实例部署下的失效场景

下图展示双实例部署下，编排状态存储失效的典型场景。用户首次请求命中 Instance A，触发编排；第二次请求（回答中断问题）命中 Instance B — 由于状态不共享，Instance B 误判为新会话。

```mermaid
sequenceDiagram
    participant U as 用户
    participant LB as 负载均衡
    participant A as Instance A<br/>(JVM-1)
    participant B as Instance B<br/>(JVM-2)
    participant R as Redis<br/>(共享)
    participant M as MemorySaver<br/>(JVM 内)

    Note over A,B: 编排图检查点 = new MemorySaver()<br/>OrchestrationStateService = ConcurrentHashMap

    U->>LB: "买600股朝朝盈"
    LB->>A: 路由到 A
    A->>M: 写入 OverAllState (plan, steps)<br/>[OrchestrationGraphConfig.java:231]
    A->>A: OrchestrationService.put(sessionId, state)<br/>[ConcurrentHashMap, JVM-1 only]
    A->>U: STEP_INTERRUPT: "转给谁？"

    Note over A: JVM-1 重启 OR 请求路由漂移

    U->>LB: "转给我妈"
    LB->>B: 路由到 B（不同实例）
    B->>B: OrchestrationStateService.get(sessionId)<br/>返回 null（JVM-2 无此 entry）
    B->>B: 误判为新会话 → 触发新规划
    B->>U: 重新提问 / 重复执行

    Note over R: Redis 中无编排图检查点<br/>L2 子图检查点虽在 Redis，但编排图 threadId 映射丢失
```

#### 8.3.2 P0 阻塞问题

| # | 问题 | 根因 | 失效场景 | 修复方向 |
|---|------|------|---------|---------|
| P0-1 | 编排图检查点无 Redis 选项 | `[OrchestrationGraphConfig.java:231]` 硬编码 `new MemorySaver()` | JVM 重启 mid-orchestration / 多实例路由漂移 → 整条编排上下文丢失（plan + step progress + L2 threadId 映射） | 注入 `SubGraphCheckpointSaverFactory`，替换为 `factory.create()` |
| P0-2 | 路由决策状态不共享 | `OrchestrationStateService` 基于 `ConcurrentHashMap` | 多实例下用户下一请求命中不同实例 → 误判新会话 → 重复规划 | `OrchestrationStateService` 迁移到 Memory（Redis 后端），或 `handle()` 入口先尝试 Redis 检查点恢复 |

**P0-1 修复成本极低**：L2 子图已通过 `SubGraphCheckpointSaverFactory` 实现 Redis 检查点（`RedisSubGraphCheckpointSaver`，key=`checkpoint:{threadId}`，Redis List，24h TTL，implements `BaseCheckpointSaver`）。编排图只需复用同一工厂，1 行代码替换即可对齐持久性语义。

**P0-2 修复需分阶段**：`OrchestrationStateService` 是派生数据（由 `OrchestrationStateBridge.syncFromGraph()` 从 OverAllState 同步而来）。若 P0-1 修复后 OverAllState 可从 Redis 检查点恢复，则 `OrchestrationStateService` 可在恢复后由 `syncFromGraph()` 重建。但 `handle()` 入口需要新增"先尝试 Redis 检查点恢复，再判断是否为新会话"的路径。

#### 8.3.3 单 JVM 并发 vs 多实例共享

| 并发模型 | 当前状态 | 是否解决 | 修复方式 |
|---------|---------|---------|---------|
| 单 JVM 多线程 | `ConcurrentHashMap` + `synchronized` | ✅ 已解决 | 无需改动 |
| 多实例共享 | `ConcurrentHashMap` 是 per-JVM | ❌ 未解决 | 迁移到 Redis 后端 |
| 多实例路由一致性 | 路由决策基于本 JVM 状态 | ❌ 未解决 | `handle()` 入口检查点恢复 |

**关键区分**：`ConcurrentHashMap` 解决线程安全，不解决实例间共享。`StepResultSinkRegistry` 是瞬态设计（SSE 流一次性消费），**不应**持久化 — 即使多实例也无需共享。`OrchestrationStateService` 与编排图检查点则必须跨实例共享，否则路由决策失效。

### 8.4 集成设计

#### 8.4.1 数据流总览

集成设计的核心原则：**检查点是主持久化（full state），Memory 是次持久化（projection for query/recovery）**。OverAllState 是运行时权威，由 StateGraph 框架管理生命周期；Memory 是投影层，用于跨实例恢复与外部查询。同步方向严格单向：OverAllState → Memory。

```mermaid
flowchart TB
    subgraph Runtime["运行时权威层（StateGraph 驱动）"]
        OAS[OverAllState<br/>plan + steps + stepResults<br/>+ l2ThreadIdMap + orch_status<br/>+ waitingQuestion + ...]
    end

    subgraph Primary["主持久化层（检查点）"]
        CP_FACTORY[SubGraphCheckpointSaverFactory<br/>IN_MEMORY|REDIS 可配]
        CP_REDIS[RedisSubGraphCheckpointSaver<br/>key=checkpoint:threadId<br/>24h TTL]
        CP_MEM[MemorySaver<br/>JVM 内, 仅 IN_MEMORY 模式]
    end

    subgraph Secondary["次持久化层（投影）"]
        OSS[OrchestrationStateService<br/>外部视图: orch_status + waitingQuestion]
        BRIDGE[OrchestrationStateBridge<br/>syncFromGraph 单向]
        MEM_ADAPTER[MemorySessionStateStoreAdapter<br/>updateOrchestrationState 新增]
        MEM_STORE[MemoryStoreService<br/>hot/cold 双写]
        MEM_SESSION[MemorySessionState<br/>params IntentKey.of ORCHESTRATION, _state]
    end

    subgraph Transient["瞬态层（设计如此，不持久化）"]
        SINK[StepResultSinkRegistry<br/>SSE 一次性流]
    end

    OAS -->|checkpoint save| CP_FACTORY
    CP_FACTORY -->|REDIS 模式| CP_REDIS
    CP_FACTORY -->|IN_MEMORY 模式| CP_MEM
    CP_REDIS -.->|恢复时| OAS
    CP_MEM -.->|恢复时| OAS

    OAS -->|syncFromGraph| BRIDGE
    BRIDGE -->|单向同步 2 字段| OSS
    OAS -->|新增: updateOrchestrationState| MEM_ADAPTER
    MEM_ADAPTER --> MEM_STORE
    MEM_STORE --> MEM_SESSION

    OAS -->|步骤结果| SINK

    classDef primary fill:#cce5ff,stroke:#0066cc,stroke-width:2px
    classDef secondary fill:#e6f2e6,stroke:#006600,stroke-width:2px
    classDef transient fill:#fff0cc,stroke:#cc8800,stroke-width:1px
    classDef runtime fill:#ffcccc,stroke:#cc0000,stroke-width:3px

    class CP_FACTORY,CP_REDIS,CP_MEM primary
    class OSS,BRIDGE,MEM_ADAPTER,MEM_STORE,MEM_SESSION secondary
    class SINK transient
    class OAS runtime
```

**关键洞察**：

1. **检查点是主持久化**：OverAllState 完整状态由 `SubGraphCheckpointSaverFactory` 持久化到 Redis（24h TTL）。JVM 重启或多实例路由漂移后，可从 Redis 恢复完整 OverAllState — 包括 plan、step progress、L2 threadId 映射。这是恢复路径的**唯一权威源**。
2. **Memory 是次持久化（投影）**：`MemorySessionStateStoreAdapter.updateOrchestrationState()` 将 OverAllState 的关键字段投影到 Memory，用于外部查询、审计、跨域状态聚合。Memory **不参与**运行时决策 — 运行时权威始终是 OverAllState。
3. **OrchestrationStateService 是派生视图**：由 `syncFromGraph()` 从 OverAllState 同步而来，本身不持有独立真相。若 OverAllState 可从检查点恢复，`OrchestrationStateService` 可在恢复后重建。
4. **StepResultSinkRegistry 不持久化**：SSE 流是一次性消费，即使 JVM 重启也不应恢复推送 — 前端通过重新订阅或拉取最终结果恢复。这是设计如此，**不应**纳入持久化范围。

#### 8.4.2 职责划分

| 数据类 | 存储位置 | 持久化方式 | 多实例共享 | 用途 |
|-------|---------|-----------|-----------|------|
| OverAllState（完整运行时状态） | 检查点（Redis） | `SubGraphCheckpointSaverFactory` | ✅ | 运行时权威 + 恢复源 |
| orch_status, waitingQuestion（外部视图） | OrchestrationStateService → Memory | `updateOrchestrationState` 投影 | ✅（迁移后） | 外部查询 + 路由决策 |
| L2 threadId 映射 | OverAllState（检查点内） | 随检查点持久化 | ✅ | L2 子图恢复 |
| 步骤结果（stepResults） | OverAllState（检查点内） + Memory 投影 | 检查点 + `updateOrchestrationState` | ✅ | 条件评估 + 审计 |
| SSE Sink（StepResultSinkRegistry） | JVM 内 `ConcurrentHashMap` | ❌ 不持久化 | ❌ | 一次性流推送 |
| L2 子图检查点 | Redis（已实现） | `RedisSubGraphCheckpointSaver` | ✅ | L2 子图恢复 |

#### 8.4.3 Memory 集成点

新增 `updateOrchestrationState()` 方法到 `MemorySessionStateStoreAdapter`，遵循 L1 域状态的 read-modify-write 模式，但使用独立命名空间 `IntentKey.of("ORCHESTRATION", "_state")`：

```java
// 新增方法：编排状态投影到 Memory
// ⚠️ 源码验证（2026-07-20）：实际 updateDomainState 签名是 3 参数 (sessionId, stateKey, Consumer<DomainState>)
// domain 从 stateKey 派生（domainKeyFromStateKey: "_orchestrationState" → "ORCHESTRATION"），非显式传入
public void updateOrchestrationState(String sessionId, Consumer<OrchestrationProjection> updater) {
    updateDomainState(sessionId, "_orchestrationState", state -> {
        OrchestrationProjection proj = OrchestrationProjection.from(state);
        updater.accept(proj);
        proj.writeBack(state);
    });
}

// 调用点：OrchestrationStateBridge.syncFromGraph() 扩展
public void syncFromGraph(OverAllState state, String sessionId) {
    // 现有：同步到 OrchestrationStateService（本 JVM）
    stateService.update(sessionId, state.getOrchStatus(), state.getWaitingQuestion());
    // 新增：投影到 Memory（跨实例可见）
    memoryAdapter.updateOrchestrationState(sessionId, proj -> {
        proj.setOrchStatus(state.getOrchStatus());
        proj.setWaitingQuestion(state.getWaitingQuestion());
        proj.setStepProgress(extractStepProgress(state));
    });
}
```

**命名空间隔离**：`IntentKey.of("ORCHESTRATION", "_state")` 与 L1 域状态（如 `IntentKey.of("WEALTH", "_state")`）通过 domain 字段隔离，互不干扰。编排状态投影结构 `OrchestrationProjection` 包含 `orchStatus`、`waitingQuestion`、`stepProgress` 三个字段 — 是 OverAllState 的子集，仅用于外部查询，不包含运行时决策所需的完整上下文（如 plan 文本、L2 threadId 映射，这些仅存于检查点）。

#### 8.4.4 恢复路径

JVM 重启或多实例路由漂移后，`handle()` 入口的恢复路径：

```mermaid
flowchart TB
    START([handle sessionId, userInput]) --> CHECK_CP{Redis 检查点<br/>存在?}
    CHECK_CP -->|是| RESTORE[从检查点恢复 OverAllState]
    RESTORE --> REBUILD[syncFromGraph 重建<br/>OrchestrationStateService + Memory 投影]
    REBUILD --> ROUTE_RESUME[路由到 resume 分支]
    CHECK_CP -->|否| CHECK_MEM{Memory 投影<br/>存在?}
    CHECK_MEM -->|是| QUERY_MEM[查询 Memory 获取<br/>最后已知状态]
    QUERY_MEM --> DECIDE{状态完整<br/>可恢复?}
    DECIDE -->|是| RECONCILE[与用户确认<br/>是否恢复]
    DECIDE -->|否| NEW_SESSION
    CHECK_MEM -->|否| NEW_SESSION[新会话: 触发规划]
    ROUTE_RESUME --> END([继续编排])
    NEW_SESSION --> END

    classDef restore fill:#cce5ff,stroke:#0066cc
    classDef new fill:#ffcccc,stroke:#cc0000
    class RESTORE,REBUILD,ROUTE_RESUME restore
    class NEW_SESSION new
```

**恢复优先级**：检查点（完整状态）> Memory 投影（部分状态）> 新会话。检查点存在时直接恢复并继续编排；检查点缺失但 Memory 投影存在时，查询投影获取最后已知状态，与用户确认是否恢复（避免静默恢复到错误状态）；两者均无时按新会话处理。

**⚠️ 序列化验证前置条件**：上述恢复路径依赖 Redis 检查点的正确反序列化。在替换 `new MemorySaver()` 为 `factory.create()` 之前，**必须先验证编排 OverAllState 的完整序列化/反序列化往返**（见 §8.6 风险 #10）。若验证失败，恢复路径中的 `RESTORE` 节点会抛出 Jackson 反序列化异常，导致编排不可恢复 — 这比当前状态（检查点在 JVM 内，至少本 JVM 可恢复）更差。验证通过后才能切换到 Redis Checkpoint。

### 8.5 增量实施步骤

集成分 3+1 个阶段，每阶段可独立验证与回滚。Phase 0 是 Phase 1 的前置验证（序列化兼容性），Phase 1 是 P0 阻塞修复；Phase 2/3 在 Phase 1 验证通过后推进。

#### Phase 0: 序列化兼容性验证与修复（1-2d, Phase 1 前置阻塞）

**目标**：验证并修复编排 OverAllState 中所有复杂类型的 Redis Checkpoint 序列化/反序列化往返。这是 Phase 1 替换 `new MemorySaver()` 为 `factory.create()` 的前置条件。

**⚠️ 严重发现（源码验证）**：`RedisSubGraphCheckpointSaver.deserializeCheckpoint()` `[RedisSubGraphCheckpointSaver.java:105-113]` 使用 `new TypeReference<Map<String, Object>>(){}` 反序列化 `state`，这会**擦除所有类型信息**。具体后果：

| 类型 | 序列化(obj→JSON) | 反序列化(JSON→obj via Map&lt;String,Object&gt;) | 影响 |
|------|:---------------:|:------------------------------------------:|------|
| `OrchestrationStep` | ✅ 工作（Lombok getters） | ❌ 变为 `LinkedHashMap` | **50+ `instanceof OrchestrationStep` 检查全部失败**，跨 12 个文件 |
| `StepStatus`（enum） | ✅ 工作（enum name string） | ❌ 变为 `String` | **30+ `== StepStatus.X` 比较全部失败**（String == enum 永远 false） |
| Spring AI `Message` | ✅ 工作（假设 JAR 有注解） | ❌ 变为 `LinkedHashMap` | **6+ `instanceof Message/AssistantMessage` 检查失败** |
| `ConditionalAnswer` | ✅ 工作（Lombok getters） | ❌ 变为 `LinkedHashMap` | 嵌套在 OrchestrationStep 内，随父类型失败 |

**已有证据 — 代码已知晓此问题**：`StepPreparator.java:813` 注释：
```java
// PlannerAgent may output steps as LinkedHashMap (from JSON deserialization)
// Handle this gracefully — return null, caller should handle
return null;
```
代码的"优雅处理"是返回 null — 这意味着编排图将**静默崩溃**：无路由、无步骤执行、无法从中断恢复。

**修复方案（推荐 Option A — 专用 ObjectMapper + DefaultTyping）**：

```java
// 1. 新建专用 ObjectMapper Bean（不复用全局 ObjectMapper — 安全隔离）
@Bean("checkpointObjectMapper")
public ObjectMapper checkpointObjectMapper() {
    ObjectMapper mapper = new ObjectMapper();
    mapper.registerModule(new ParameterNamesModule());
    // 激活默认类型信息 — 在 JSON 中写入 @class 元数据
    PolymorphicTypeValidator ptv = BasicPolymorphicTypeValidator.builder()
        .allowBaseType(Object.class)  // 允许所有基类型
        .allowIfSubType("com.mobileagent.app.")  // 仅允许项目包
        .allowIfSubType("org.springframework.ai.")  // 仅允许 Spring AI 包
        .allowIfSubType("java.")  // 允许 Java 核心类型（String, List, Map 等）
        .build();
    mapper.activateDefaultTyping(ptv, DefaultTyping.NON_FINAL, As.PROPERTY);
    return mapper;
}

// 2. 注入到 RedisSubGraphCheckpointSaver
// 修改 SubGraphCheckpointSaverConfig.java: 使用 @Qualifier("checkpointObjectMapper")
```

**为什么不用其他方案**：
- `@JsonTypeInfo` 注解加在 `OrchestrationStep` 上**无效** — 当 `Map<String, Object>` 的目标类型是 `Object` 时，Jackson 忽略 `@JsonTypeInfo`
- 修改 Spring AI Message 类型（JAR 类）**不可行** — 无法修改依赖 JAR
- `activateDefaultTyping` 在全局 ObjectMapper 上启用**安全风险** — 仅在专用 ObjectMapper 上启用，限制允许的子类型

**验证步骤**：

```java
// 单元测试：OrchestrationCheckpointSerializationTest
@Test
void shouldRoundTripOverAllStateViaRedisCheckpoint() {
    ObjectMapper mapper = checkpointObjectMapper(); // 使用专用 ObjectMapper

    // 1. 构造包含所有复杂类型的 Checkpoint state
    Map<String, Object> state = new HashMap<>();
    state.put("STEPS", List.of(
        OrchestrationStep.builder()
            .stepId("step-1").intent("TRANSFER").domain("TRANSFER")
            .status(StepStatus.PENDING).rewrittenInput("转5000给我妈")
            .build(),
        OrchestrationStep.builder()
            .stepId("step-2").intent("WEALTH_PURCHASE").domain("WEALTH")
            .status(StepStatus.RUNNING).l2ThreadId("trace-L2GraphTool-step-2-1234")
            .build()
    ));
    state.put("ORCH_STATUS", "INTERRUPTED");
    state.put("messages", List.of(new UserMessage("买600股"), new AssistantMessage("好的")));

    // 2. 序列化
    String json = mapper.writeValueAsString(state);

    // 3. 反序列化
    Map<String, Object> deserialized = mapper.readValue(json, new TypeReference<>() {});

    // 4. 断言类型保留（而非变成 LinkedHashMap）
    Object stepsObj = deserialized.get("STEPS");
    assertThat(stepsObj).isInstanceOf(List.class);
    List<?> steps = (List<?>) stepsObj;
    assertThat(steps.get(0)).isInstanceOf(OrchestrationStep.class);  // ← 关键断言
    assertThat(((OrchestrationStep) steps.get(0)).getStatus()).isEqualTo(StepStatus.PENDING);  // ← enum 保留

    Object msgsObj = deserialized.get("messages");
    assertThat(msgsObj).isInstanceOf(List.class);
    List<?> msgs = (List<?>) msgsObj;
    assertThat(msgs.get(0)).isInstanceOf(UserMessage.class);  // ← 多态保留
}
```

**验证清单**：

| 类型 | DefaultTyping 后? | 需要额外修改? |
|------|:----------------:|:-----------:|
| `OrchestrationStep` | ✅ 类型保留 | 否 — `@class` 元数据写入 JSON |
| `StepStatus` | ✅ enum 保留 | 否 — enum 是 final 类型，DefaultTyping 保留 |
| `UserMessage` / `AssistantMessage` | ✅ 多态保留 | 需 `allowIfSubType("org.springframework.ai.")` |
| `ConditionalAnswer` | ✅ 类型保留 | 否 — 随 OrchestrationStep 的 `@class` 链保留 |
| `Map<String, Object>` 简单值 | ✅ 原生支持 | 否 |

**工时调整**：Phase 0 从 0.5d 调整为 **1-2d**（新增专用 ObjectMapper Bean + 修改 `RedisSubGraphCheckpointSaver` 注入 + 写 round-trip 测试 + 安全验证）。

**回滚**：若 DefaultTyping 方案在 Spring AI Message 类型上失败，回退到 Option B（自定义 Checkpoint 序列化器），额外增加 1-2d。若仍失败，Phase 1 暂缓，编排图检查点保持 `new MemorySaver()`。

#### Phase 1: OrchestrationGraphConfig SaverFactory 集成（1d, P0 阻塞修复, Phase 0 通过后）

**目标**：将编排图检查点从硬编码 `new MemorySaver()` 替换为 `SubGraphCheckpointSaverFactory.create()`，对齐 L2 子图的 Redis 检查点能力。

**修改清单**：

| 文件 | 修改类型 | 行号 | 修改内容 |
|------|---------|------|---------|
| `OrchestrationGraphConfig.java` | 注入 + 替换 | :231 | 注入 `SubGraphCheckpointSaverFactory`，将 `new MemorySaver()` 替换为 `factory.create()` |

**代码变更**：

```java
// Before [OrchestrationGraphConfig.java:231]
@Bean
public CompiledGraph orchestrationGraph(...) {
    return graphBuilder.build(new MemorySaver());  // 硬编码, 无 Redis 选项
}

// After
@Bean
public CompiledGraph orchestrationGraph(
        ...,
        SubGraphCheckpointSaverFactory checkpointSaverFactory) {  // 新增注入
    return graphBuilder.build(checkpointSaverFactory.create());   // 复用 L2 子图工厂
}
```

**验证**：

1. `memory.checkpoint.storage=REDIS` 配置下，编排图检查点写入 Redis（key=`checkpoint:{threadId}`，24h TTL）
2. JVM 重启后，`handle(sessionId, ...)` 能从 Redis 恢复 OverAllState，继续中断的编排
3. `memory.checkpoint.storage=IN_MEMORY` 配置下，行为与修改前一致（回归验证）
4. L2 子图检查点不受影响（已使用同一工厂）

**回滚**：单行还原 `new MemorySaver()`，无副作用。

#### Phase 2: OrchestrationStateService 迁移到 Memory（2-3d, P0 阻塞修复）

**目标**：将 `OrchestrationStateService` 的外部视图存储从 `ConcurrentHashMap` 迁移到 Memory（Redis 后端），实现跨实例可见。

**修改清单**：

| 文件 | 修改类型 | 修改内容 |
|------|---------|---------|
| `MemorySessionStateStoreAdapter.java` | 新增方法 | `updateOrchestrationState(sessionId, Consumer<OrchestrationProjection>)` |
| `OrchestrationProjection.java` | 新建 | 投影模型：`orchStatus`, `waitingQuestion`, `stepProgress` |
| `OrchestrationStateBridge.java` | 扩展 | `syncFromGraph()` 新增 Memory 投影写入 |
| `OrchestrationStateService.java` | 保留 | 作为本 JVM 缓存层（可选），或标记 `@Deprecated` 引导迁移 |
| `application.yml` | 配置 | `memory.storage.hot=REDIS` 启用多实例共享 |

**关键设计决策**：

1. **保留 `OrchestrationStateService` 作为本 JVM 缓存**（可选）：高频读取（如 `handle()` 入口路由判断）走本 JVM 缓存，避免每次都查 Redis。缓存由 `syncFromGraph()` 维护，TTL 5min（现有）。Memory 是权威源，缓存缺失时回源 Memory。
2. **`OrchestrationProjection` 仅含 3 字段**：`orchStatus`、`waitingQuestion`、`stepProgress`。不包含 plan 文本、L2 threadId 映射 — 这些仅存于检查点。投影用于外部查询与路由决策，不用于完整恢复。
3. **写入时机**：`OrchestrationStateBridge.syncFromGraph()` 扩展为双写 — 既写 `OrchestrationStateService`（本 JVM），又写 Memory（跨实例）。保持单向同步语义。

**验证**：

1. 双实例部署下，Instance A 写入状态后，Instance B 能从 Memory 读到 `orchStatus`、`waitingQuestion`
2. `handle()` 入口路由判断（新会话 vs 恢复）基于 Memory 而非本 JVM 缓存
3. 本 JVM 缓存缺失时，回源 Memory 无异常
4. `IntentKey.of("ORCHESTRATION", "_state")` 与 L1 域状态（`IntentKey.of("WEALTH", "_state")`）隔离验证

**回滚**：`OrchestrationStateBridge.syncFromGraph()` 移除 Memory 写入分支，`OrchestrationStateService` 回退为本 JVM 唯一存储。

#### Phase 3: handle() 入口恢复逻辑（1-2d, P0 阻塞修复）

**目标**：`handle()` 入口新增"先尝试 Redis 检查点恢复，再判断是否为新会话"路径，修复多实例路由漂移导致的误判。

**修改清单**：

| 文件 | 修改类型 | 修改内容 |
|------|---------|---------|
| `OrchestrationAgent.java` | 修改 `handle()` | 入口新增检查点恢复分支 |
| `OrchestrationAgent.java` | 新增私有方法 | `tryRecoverFromCheckpoint(sessionId): boolean` |

**代码变更**（伪代码）：

```java
// OrchestrationAgent.handle() 入口扩展
public Flux<String> handle(String sessionId, String userInput) {
    // 新增：先尝试检查点恢复
    if (tryRecoverFromCheckpoint(sessionId)) {
        // 检查点存在 → OverAllState 已恢复 → syncFromGraph 重建外部视图
        stateBridge.syncFromGraph(getRestoredState(sessionId), sessionId);
        return resumeGraph(sessionId, buildResumeData(userInput));
    }
    // 检查点不存在 → 查 Memory 投影判断是否有历史
    OrchestrationProjection proj = memoryAdapter.getOrchestrationState(sessionId);
    if (proj != null && proj.isRecoverable()) {
        // 投影存在但检查点缺失 → 与用户确认是否恢复
        return confirmRecoveryWithUser(sessionId, userInput, proj);
    }
    // 全新会话
    return startOrchestration(sessionId, userInput);
}
```

**验证**：

1. JVM 重启后，`handle()` 从 Redis 检查点恢复，继续中断的编排（无重复规划）
2. 多实例下，Instance B 的 `handle()` 能从 Redis 恢复 Instance A 中断的编排
3. 检查点过期（24h TTL）后，回退到 Memory 投影查询 → 与用户确认
4. 全新会话路径不受影响（无检查点、无投影 → 直接 `startOrchestration`）

**回滚**：移除 `tryRecoverFromCheckpoint` 分支，`handle()` 回退为基于本 JVM `OrchestrationStateService` 的路由判断。

### 8.6 关键风险与注意事项

1. **OverAllState 不迁移到 Memory**：OverAllState 由 StateGraph 框架管理生命周期（节点执行、状态合并、中断/恢复），Memory 仅作为投影层。将 OverAllState 整体迁移到 Memory 会破坏 StateGraph 的状态模型，引入双源真相。检查点（`SubGraphCheckpointSaverFactory`）是 OverAllState 的唯一持久化方式。
2. **StepResultSinkRegistry 不持久化**：SSE 流是一次性消费，JVM 重启后不应恢复推送。前端通过重新订阅或拉取最终结果恢复。将 Sink 纳入持久化范围是过度设计。
3. **Memory 投影不是恢复权威**：`OrchestrationProjection` 仅含 3 字段，无法重建完整 OverAllState。恢复路径优先级：检查点 > Memory 投影 > 新会话。Memory 投影缺失时不应阻塞恢复 — 检查点存在即可恢复。
4. **Phase 1 是 Phase 2/3 的前提**：若编排图检查点未先迁移到 Redis，Phase 2 的 Memory 投影写入无意义（投影源 OverAllState 仍会丢失）。Phase 3 的检查点恢复路径依赖 Phase 1 的 Redis 检查点。
5. **`IntentKey.of("ORCHESTRATION", "_state")` 命名空间隔离**：编排状态投影必须使用独立 domain，避免与 L1 域状态（WEALTH、TRANSFER 等）冲突。L1 域状态由各域 agent 写入，编排状态由 `OrchestrationStateBridge` 写入 — 写入主体不同，命名空间必须隔离。
6. **本 JVM 缓存一致性**：Phase 2 保留 `OrchestrationStateService` 作为本 JVM 缓存时，需处理缓存失效。多实例下 Instance A 写入 Memory 后，Instance B 的本 JVM 缓存可能过期（5min TTL）。`handle()` 入口的路由判断应优先查 Memory（权威），本 JVM 缓存仅作读优化 — 缓存缺失时回源 Memory，不阻塞决策。
7. **Redis 检查点 TTL 与编排时长匹配**：`RedisSubGraphCheckpointSaver` 默认 24h TTL。长编排（如用户中断后长时间未回复）可能因 TTL 过期丢失检查点。生产部署应评估编排最长挂起时间，必要时调整 TTL 或在用户活跃时续期。
8. **L2 子图检查点与编排图检查点的 threadId 一致性**：L2 子图检查点 key=`checkpoint:{l2ThreadId}`，编排图检查点 key=`checkpoint:{orchThreadId}`。`l2ThreadId` 映射存储在 OverAllState 中（随编排图检查点持久化）。恢复时先恢复编排图检查点 → 从 OverAllState 取 `l2ThreadId` 映射 → 再恢复对应 L2 子图检查点。顺序不可颠倒。
9. **`saveParams()` 从未激活是 Memory Starter 的架构缺口**：`MemoryRepository.saveParams()` / `DatabaseColdRepository.archiveParamsToSqlite()` / `user_recent_params` SQLite 表 — 基础设施全部就绪，但**零调用**。这意味着 `updateDomainState()` 写入的所有 DomainState（L1 的 activeAgent/suspendedAgents + 编排的 OrchestrationProjection）**仅存于 in-memory HashMap**。编排模块不应独立修复此问题（这是 Memory Starter 的 bug，修复应统一在 Starter 层），但有两个后果需要认知：(a) §8.5 Phase 2 的 Memory 投影（`updateOrchestrationState`）同样不会持久化到 cold storage，除非 Memory Starter 先激活 `saveParams` 调用链；(b) 当前唯一真正持久化的路径是 `memoryStoreService.save()`（消息流）和 Checkpoint Saver（检查点）。
10. **Redis Checkpoint Jackson 序列化是 Phase 1 的前置阻塞（源码验证升级）**：`RedisSubGraphCheckpointSaver.deserializeCheckpoint()` `[RedisSubGraphCheckpointSaver.java:105-113]` 使用 `new TypeReference<Map<String, Object>>(){}` 反序列化 `state`，**擦除所有类型信息**。这不是"可能有问题"——是**确定会静默崩溃**。具体后果：(a) `OrchestrationStep` → `LinkedHashMap`，50+ `instanceof OrchestrationStep` 检查全部失败；(b) `StepStatus` → `String`，30+ `== StepStatus.X` 比较全部失败；(c) Spring AI `Message` → `LinkedHashMap`，6+ `instanceof Message/AssistantMessage` 检查失败。代码已有证据：`StepPreparator.java:813` 注释 `// PlannerAgent may output steps as LinkedHashMap (from JSON deserialization)`，"优雅处理"是 `return null` — 编排图静默崩溃（无路由、无步骤执行、无法恢复）。**修复方案**：创建专用 `@Bean("checkpointObjectMapper")` 启用 `activateDefaultTyping(BasicPolymorphicTypeValidator, NON_FINAL, As.PROPERTY)`，在 JSON 中写入 `@class` 元数据保留类型信息。`@JsonTypeInfo` 注解在 `Map<String, Object>` 目标类型下**无效**（Jackson 忽略），必须用 DefaultTyping 或自定义序列化器。详见 §8.5 Phase 0。

---

> **第 8 章结束** — Memory 集成设计基于 `mobile-bank-memory-starter/` 34 个类的源码验证，所有 `[File:line]` 证据经编排模块源码交叉确认。P0 阻塞问题（编排图检查点硬编码、`OrchestrationStateService` 单 JVM）的修复方案已分解为 3+1 个独立可回滚阶段（含 Phase 0 序列化验证前置）。

---

## 9. 可执行重构计划

> **定位**：本节将 §7 的 P1-P8 优化点转化为原子化、可执行、可验证、可回滚的重构步骤。每步指定精确文件、行号、代码变更、验证命令和回滚方式。与 §4 的高层分组不同，本节是工程师的逐行执行手册。
>
> **前置条件**：执行本计划前，确保：(1) 全量测试通过（`mvn test`）；(2) 当前分支为 `main` 且工作区干净；(3) 已从 `main` 创建重构分支 `refactor/orchestration-architecture`。

### 9.1 总体流程

```mermaid
flowchart TB
    subgraph Pre["前置 (0.5d)"]
        PRE0["P0: 序列化验证<br/>§8.5 Phase 0"]
    end

    subgraph GA["Group A: 并行 (~2d 挂钟)"]
        P1["P1: 死代码清理\n&lt;1h"]
        P2["P2: StepType 抽象<br/>1-4h"]
        P3["P3: SSE 事件统一<br/>1-2d"]
        P4["P4: 条件评估改造<br/>1-2d"]
        P5["P5: Replan 上下文保留<br/>1-2d"]
    end

    subgraph GA_GATE["Group A 验收门"]
        GATE_A["全量测试通过<br/>SSE 事件序列验证<br/>Replan 场景验证"]
    end

    subgraph GB["Group B: 串行 (~8-9d)"]
        P6["P6: 操作策略模式<br/>2-3d"]
        P6_GATE["P6 验收"]
        P7["P7: God Class 分解<br/>3d+"]
        P7_GATE["P7 验收"]
        P8["P8: 统一状态模型<br/>3d+"]
    end

    subgraph MEM["Memory 集成 (4-6d, Group A/B 之后)"]
        M1["§8.5 Phase 1: SaverFactory 集成"]
        M2["§8.5 Phase 2: StateService 迁移"]
        M3["§8.5 Phase 3: 恢复逻辑"]
    end

    PRE0 --> P1 & P2 & P3 & P4 & P5
    P1 & P2 & P3 & P4 & P5 --> GATE_A
    GATE_A --> P6
    P6 --> P6_GATE --> P7
    P7 --> P7_GATE --> P8
    P8 --> M1 --> M2 --> M3

    style PRE0 fill:#fff0cc
    style GATE_A fill:#ccffcc,stroke:#006600,stroke-width:3px
    style P6_GATE fill:#ccffcc,stroke:#006600
    style P7_GATE fill:#ccffcc,stroke:#006600
```

### 9.2 P0: 序列化验证与修复（1-2d, §8.5 Phase 0 前置）

> **必须最先完成** — 决定 §8.5 Phase 1 能否启动。**不是"验证是否可行"的问题，而是"必须先修复再切换"的问题**。`RedisSubGraphCheckpointSaver` 的 `Map<String, Object>` 反序列化会擦除所有类型信息，50+ `instanceof` 检查将静默失败。详见 §8.5 Phase 0 的严重发现。

| # | 步骤 | 文件 | 操作 | 验证 |
|---|------|------|------|------|
| P0-1 | 创建专用 `checkpointObjectMapper` Bean | 新建 `CheckpointObjectMapperConfig.java` | `@Bean("checkpointObjectMapper")`，启用 `activateDefaultTyping(BasicPolymorphicTypeValidator, NON_FINAL, As.PROPERTY)`，限制允许子类型为 `com.mobileagent.app.**` + `org.springframework.ai.**` + `java.**` | 编译通过 |
| P0-2 | 修改 `RedisSubGraphCheckpointSaver` 注入 | `RedisSubGraphCheckpointSaver.java` + `SubGraphCheckpointSaverConfig.java` | 将 `ObjectMapper` 注入改为 `@Qualifier("checkpointObjectMapper")` | 编译通过 |
| P0-3 | 创建 round-trip 测试 | `src/test/.../OrchestrationCheckpointSerializationTest.java` | 构造含 `List<OrchestrationStep>` + Spring AI `Message` + `StepStatus` 的 Checkpoint state，用专用 ObjectMapper 序列化→反序列化 | 全部断言通过 |
| P0-4 | 断言类型保留（非 LinkedHashMap） | 同上 | `assertThat(deserialized.get("STEPS")).element(0).isInstanceOf(OrchestrationStep.class)` — **关键断言** | 类型保留 |
| P0-5 | 断言 enum 保留 | 同上 | `assertThat(step.getStatus()).isEqualTo(StepStatus.PENDING)` — String `==` enum 会失败，enum 必须保留 | enum 保留 |
| P0-6 | 断言 Message 多态保留 | 同上 | `assertThat(msgs.get(0)).isInstanceOf(UserMessage.class)` — 多态类型保留 | 多态保留 |
| P0-7 | 验证 L2 子图检查点兼容性 | 集成测试 | 确保 L2 子图（已有 Redis 检查点）用新 ObjectMapper 后仍能正常存取 | L2 回归通过 |
| P0-8 | 安全审计 | `CheckpointObjectMapperConfig.java` | 确认 `BasicPolymorphicTypeValidator` 仅允许白名单包，不允许任意类反序列化 | 安全评审通过 |

**验证命令**：
```bash
mvn test -pl . -Dtest=OrchestrationCheckpointSerializationTest -DfailIfNoTests=false
```

**回滚**：删除 `CheckpointObjectMapperConfig.java`，恢复 `RedisSubGraphCheckpointSaver` 的 ObjectMapper 注入为默认。

**决策点**：
- P0-4/5/6 通过 → 继续 P1
- P0-4/5/6 失败（DefaultTyping 在 Spring AI Message 上不工作） → 切换到 Option B（自定义 Checkpoint 序列化器），额外增加 1-2d
- Option B 也失败 → Phase 1 暂缓，编排图检查点保持 `new MemorySaver()`

### 9.3 P1: 死代码清理（<1h, 极低风险）

| # | 步骤 | 文件 | 行号 | 操作 | 验证 |
|---|------|------|------|------|------|
| P1-1 | 删除 `OrchestrationRelevance` | `OrchestrationRelevance.java` | 全文件 | 删除文件 | `grep -r "OrchestrationRelevance" src/` 返回零结果 |
| P1-2 | 删除 `readUserRawInput()` | `L2GraphTool.java` | :394 | 删除方法 | `grep "readUserRawInput" src/` 返回零结果 |
| P1-3 | 删除 `WAITING_STEP_INDEX` | `OrchestrationStateKeys.java` | :42 | 删除常量声明 | `grep "WAITING_STEP_INDEX" src/` 返回零结果 |
| P1-4 | 删除 `WAITING_STEP_INDEX` 策略注册 | `OrchestrationGraphConfig.java` | :454 | 删除策略注册行 | 编译通过 |
| P1-5 | 删除 `pendingInputs` 字段 + 方法 | `OrchestrationStateService.java` | :61, :44 | 删除字段和 `enqueuePendingInput()` | `grep "pendingInputs" src/` 返回零结果 |
| P1-6 | 删除 `enqueuePendingInput` 调用 + 修改返回消息 | `OrchestrationAgent.java` | :109, :112 | 删除调用行；`:112` 返回消息从 `"收到您的消息，当前步骤完成后将处理。"` 改为 `"当前步骤执行中，请稍候..."` | 编译通过；消息不再暗示输入将被后续处理 |
| P1-7 | 修正虚假注释 | `OrchestrationStateService.java` | :52 | 修正引用 `pendingInputs` 的注释 | 注释准确 |
| P1-8 | 全量编译 + 测试 | — | — | `mvn test` | 零失败 |

**验证命令**：
```bash
mvn compile && mvn test
grep -r "OrchestrationRelevance\|readUserRawInput\|WAITING_STEP_INDEX\|pendingInputs\|enqueuePendingInput" src/ --include="*.java"
```

**回滚**：`git checkout -- .`（所有 P1 变更都是删除，回退即恢复）。

**提交**：`git add -A && git commit -m "refactor(orchestration): P1 remove dead code — OrchestrationRelevance, readUserRawInput, WAITING_STEP_INDEX, pendingInputs"`

### 9.4 P2: StepType 抽象（1-4h, 低风险）

| # | 步骤 | 文件 | 操作 | 验证 |
|---|------|------|------|------|
| P2-1 | 新建 `StepType` 枚举 | `model/StepType.java` | `L2, SKILL`（仅当前代码库存在的两种类型，不预留假设性未来值） | 编译通过 |
| P2-2 | 新建 `StepTypeResolver` | `model/StepTypeResolver.java` | 从 yml `intentTypeCache` 解析 intent→StepType 映射，`@Component` | 编译通过 |
| P2-3 | 添加 `stepType` 字段 | `OrchestrationStep.java` | `private StepType stepType;` | 编译通过 |
| P2-4 | 填充 `stepType` | `OrchestrationAgent.java` `createStepFromIntent` 方法 | `step.setStepType(stepTypeResolver.resolve(intent));` | 编译通过 |
| P2-5 | 替换类型代理：L2 分发 | `OrchestrationAgent.java:581-586` | `l2ThreadId == null` → `step.getStepType() == StepType.SKILL` | `grep "l2ThreadId == null" src/` 在分发逻辑中零匹配 |
| P2-6 | 替换类型代理：L2 恢复 | `StepPreparator.java:396-399` | `l2ThreadId != null` → `step.getStepType() == StepType.L2` | `grep "l2ThreadId != null" src/` 在分发逻辑中零匹配 |
| P2-7 | 全量编译 + 测试 | — | `mvn test` | 零失败 |

**注意**：`l2ThreadId` 字段本身**不删除** — 它仍用于 L2 子图 threadId 持久化（防御性冗余，见 §7.2.2）。P2 仅替换**类型判断代理**，不消除存储冗余。消除 `l2ThreadId` 双源是 P8（统一状态模型）的范围。

**验证命令**：
```bash
mvn test
# 确认类型代理已替换
grep -n "l2ThreadId == null\|l2ThreadId != null" src/main/java/com/mobileagent/app/orchestration/ --include="*.java" -r
# 应仅在 L2GraphTool 的 threadId 查找逻辑中出现（非类型判断）
```

**回滚**：`git revert HEAD`（P2 是独立提交）。

**提交**：`git commit -m "refactor(orchestration): P2 add StepType enum replacing l2ThreadId type proxy"`

### 9.5 P3: SSE 事件统一（1-2d, 中风险, AGENTS.md 强制）

> **IRON RULE 强制** — AGENTS.md 规定"SSE 事件只有一个出口：编排层的生命周期观察者"。当前 8 个 emit 点跨 3 组件，监听器仅日志。

| # | 步骤 | 文件 | 操作 | 验证 |
|---|------|------|------|------|
| P3-1 | 定义 SSE 事件类型 | `OrchestrationLifecycleListener.java` | 新增枚举 `SseEventType`: STEP_START, STEP_COMPLETE, STEP_INTERRUPT, ORCH_COMPLETE, CHUNK | 编译通过 |
| P3-2 | 注入 `StepResultSinkRegistry` | `OrchestrationLifecycleListener.java` | `@Autowired StepResultSinkRegistry sinkRegistry` | 编译通过 |
| P3-3 | 实现 `emitStepEvent()` 方法 | `OrchestrationLifecycleListener.java` | `sinkRegistry.getSink(stepId).tryEmitNext(event)` | 编译通过 |
| P3-4 | 添加步骤状态变化钩子 | `OrchestrationLifecycleListener.java` | 监听 `STEPS` 列表变化：RUNNING→emit STEP_START, COMPLETED→emit STEP_COMPLETE, INTERRUPTED→emit STEP_INTERRUPT | 编译通过 |
| P3-5 | 迁移 L2 COMPLETE emit | `L2GraphTool.java:224,235` | 删除 `tryEmitNext`，仅写 state（`STEP_RESULTS`），COMPLETE 事件由监听器自动发射 | `grep "tryEmitNext" L2GraphTool.java` 仅剩 CHUNK 流 |
| P3-6 | 迁移 SKILL COMPLETE emit | `OrchestrationCondition.java:234,238` | 删除 `tryEmitNext`，SKILL COMPLETE 由监听器补推 | `grep "tryEmitNext" OrchestrationCondition.java` 零匹配 |
| P3-7 | 修正 INTERRUPTED 事件 intent | `OrchestrationLifecycleListener.java` | INTERRUPTED 事件的 intent 从 `domain` 改为 `step.getIntent()`（具体 intent 如 WEALTH_RISK_ASSESSMENT） | 事件 payload 含具体 intent |
| P3-8 | CHUNK 保留在 StreamingModelInterceptor | — | 不迁移 CHUNK（token 流是流式推送，不属于生命周期事件） | — |
| P3-9 | 添加 ORCH_COMPLETE 事件 | `OrchestrationAgent.java` summarize 节点后 | 在 `summarizeNode` 完成后发射 ORCH_COMPLETE | 编译通过 |
| P3-10 | 集成测试 | 新建测试 | 验证事件序列：STEP_START → (CHUNK 流) → STEP_COMPLETE → ... → ORCH_COMPLETE | 全部通过 |

**关键约束**：
- CHUNK 事件**保留在 `StreamingModelInterceptor` + `L2GraphTool:235,668`** — token 流是实时推送，不属于步骤生命周期事件。AGENTS.md 的"单一出口"指生命周期事件（COMPLETE/INTERRUPT），不含实时 token 流。P3 后 SSE 发射点从 4 → 2（LifecycleListener + CHUNK 多源），非 4 → 1。
- 迁移后 `L2GraphTool` / `OrchestrationCondition` 不再持有 `sinkRegistry` 引用 — 解耦 SSE 推送与业务逻辑。
- `StepResultSinkRegistry` 仍然是瞬态（设计如此，见 §8.2 G6）。
- **Sink 查找策略**：Listener 必须使用 `getSink(config.threadId())`，与 L2GraphTool 一致。禁止使用 `getAnyActiveSink()`——多 session 并发时会发错 sink。
- **Cancel 流 SSE**：需验证 `after()` 触发时 sink 仍活跃。若 `resumeGraph:1075` 的 `tryEmitComplete` 先于 `after()` 执行，cancel COMPLETE 事件丢失。验证不通过则 cancel COMPLETE 保留在 L2GraphTool 作为例外。
- **状态解析**：Listener 需从 `Map<String, Object> state` 解析 `CURRENT_STEP_INDEX → STEPS[index] → intent/stepId/STEP_RESULTS`，应抽取为共享工具方法（`OrchestrationStepResolver`），避免与 `OrchestrationCondition:204-216` 重复。
- **`tryEmitComplete` 不迁移**：`OrchestrationAgent:1075,1080,1176,1180` 的 sink 关闭保留在原位。Listener 需用 `EmitFailureHandler` 处理 sink 已关闭时的发射失败。

**验证命令**：
```bash
mvn test
# 确认 emit 单源
grep -n "tryEmitNext" src/main/java/com/mobileagent/app/orchestration/ -r --include="*.java"
# 应仅在 OrchestrationLifecycleListener + StreamingModelInterceptor 中出现
```

**回滚**：`git revert HEAD`，恢复 L2GraphTool/OrchestrationCondition 的 `tryEmitNext` 调用。

**提交**：`git commit -m "refactor(orchestration): P3 unify SSE events via LifecycleListener — IRON RULE compliance"`

### 9.6 P4: 条件评估改造（1-2d, 中风险）

| # | 步骤 | 文件 | 操作 | 验证 |
|---|------|------|------|------|
| P4-1 | 重命名字段 | `OrchestrationStep.java:17` | `dependsOnStepIndex` → `dependsOnStepIds` | 编译报错（预期，后续修复） |
| P4-2 | 更新 PlannerAgent prompt 模板 | `prompts/orch-planner.st` | 指示 LLM 输出 `dependsOnStepIds`（stepId 字符串）而非数字索引；含 few-shot example 展示 stepId 格式；同步更新 `StepPreparator:530-532` JSON 解析 | 编译通过；PlannerAgent 输出 stepId 格式 |
| P4-3 | 更新所有 getter/setter 调用 | 全模块 grep `dependsOnStepIndex` | 全部替换为 `dependsOnStepIds` | `grep "dependsOnStepIndex" src/` 零匹配 |
| P4-4 | 删除 `findStepByIndexOrId` | `OrchestrationCondition.java:623-637` | 删除双路径方法，替换为 `findStepById(String stepId, List<?>)` | 编译通过 |
| P4-5 | 更新所有 `findStepByIndexOrId` 调用 | `OrchestrationCondition.java` 13 处 | 替换为 `findStepById` | `grep "findStepByIndexOrId" src/` 零匹配 |
| P4-6 | `evaluateCondition` 降级为 private | `OrchestrationCondition.java:655` | `public` → `private`（编译时强制 scoping，防止外部调用者传入未 scoped 结果） | 编译通过（确认无外部调用者） |
| P4-7 | 条件评估：单路径查找优先 | `OrchestrationCondition.java` `compareStepResults` | 解析条件左侧字段名（如"收入"/"余额"），在结果中定位语义对应的数字，而非贪婪匹配所有数字 | 单元测试：`"收入 > 10000"` 对 `"余额 15086, 收入 8000"` 返回 `false` |
| P4-8 | 全量编译 + 测试 | — | `mvn test` | 零失败 |

**注意**：P4-6（结构化条件评估）是复杂变更。若工时超出 2d，可分两步：
1. P4-1~P4-5（重命名 + 单路径）— 1d 内完成
2. P4-6（条件评估语义对齐）— 推迟到独立迭代，当前保留贪婪正则 + 添加 javadoc 警告

**验证命令**：
```bash
mvn test
grep -rn "dependsOnStepIndex\|findStepByIndexOrId" src/ --include="*.java"
# 零匹配
```

**回滚**：`git revert HEAD`。部署时清空 MemorySaver 检查点数据（等 5 分钟 TTL 过期或手动清理）。

**提交**：`git commit -m "refactor(orchestration): P4 rename dependsOnStepIndex→dependsOnStepIds, single-path lookup, structured condition eval"`

### 9.7 P5: Replan 上下文保留（1-2d, 中风险, 防御性改进）

> **SKIPPED 与 AGENTS.md 规定的 Intent Merge 语义不一致**。`StepPreparator.java:220` 的 SKIPPED 在 Replan fallback 路径中跳过旧步骤，依赖 PlannerAgent 输出完整性。目前功能验证未发现明显 bug，但存在防御性风险。ReplanMergeStrategy 目标是统一语义 + 防御性保障。

| # | 步骤 | 文件 | 操作 | 验证 |
|---|------|------|------|------|
| P5-1 | 定位 SKIPPED 分支 | `StepPreparator.java:220` | 读取上下文，理解 SKIPPED 触发条件 | — |
| P5-2 | 定义 MERGE 语义 | `ReplanMergeStrategy.java`（新建） | `merge(oldStep, newIntentInput) → oldStep.rewrittenInput = mergeRewrittenInput(old, new)`；保留 `l2ThreadId`/`waitingQuestion`/`waitingStepId`/`dependsOnStepIndex`；**返回 `discardedNewStepIds`** | 编译通过 |
| P5-3 | 替换 SKIPPED 为 MERGE | `StepPreparator.java:220` | `oldStep.setStatus(StepStatus.SKIPPED)` → `Set<String> discarded = replanMergeStrategy.mergeSameIntentSteps(newSteps, existingSteps)` | `grep "StepStatus.SKIPPED" src/` 仅在测试中出现 |
| P5-4 | 丢弃已合并新步骤 | `StepPreparator.java:225` | `merged.add(ps)` 加条件：`if (!discarded.contains(ps.getStepId())) merged.add(ps)` | 无同 intent 双步骤 |
| P5-5 | 首步骤选取修正 | `StepPreparator.java:231-261` | 若首步骤 intent 被 merge，`firstStep = existingStep`（旧步骤），非 `ps`（新步骤） | 首步骤为旧步骤（含完整上下文） |
| P5-6 | 依赖转移 | `ReplanMergeStrategy.java` | 丢弃新步骤前，若新步骤有 `dependsOnStepIndex` 且旧步骤无，转移到旧步骤 | 旧步骤依赖完整 |
| P5-7 | 索引重分配 | `StepPreparator.java` | merge + 丢弃后，重新分配 `step.index` 和（如 stepId 含索引）`step.stepId` | 步骤索引连续无断裂 |
| P5-8 | 添加场景测试 | 新建测试 | AGENTS.md 场景："查收入，买600股，转1000" + 已有 TRANSFER PENDING → TRANSFER 步骤合并输入 "转1000给我妈"，非取消；**幂等测试**：PlannerAgent 已输出完整上下文时，merge 不重复拼接 | 测试通过 |
| P5-9 | 全量编译 + 测试 | — | `mvn test` | 零失败 |

**关键约束**：
- MERGE 后步骤状态设为 `PENDING`（非 SKIPPED），可被 `conditionCheckNode` 重新拾取执行
- 合并 `rewrittenInput` 时用空格连接，不覆盖原有信息
- `l2ThreadId` 保留：如果 L2 子图正在执行或已中断，不应丢失 threadId
- `waitingQuestion` 保留：如果步骤已中断，合并后仍需用户回答原问题

**验证命令**：
```bash
mvn test
grep -n "StepStatus.SKIPPED" src/main/ -r --include="*.java"
# 应仅在 P5 之前的 SKIPPED 声明处出现（StepStatus enum 定义），不在业务逻辑中
```

**回滚**：`git revert HEAD`，恢复 SKIPPED 分支。

**提交**：`git commit -m "fix(orchestration): P5 replace SKIPPED with Intent Merge — semantic consistency and defensive safeguard"`

### 9.8 Group A 验收门

Group A 全部完成后，运行以下验收检查：

| # | 检查项 | 命令/方法 | 通过标准 |
|---|--------|----------|---------|
| GA-1 | 全量测试 | `mvn test` | 零失败 |
| GA-2 | 死代码零残留 | `grep -r "OrchestrationRelevance\|readUserRawInput\|WAITING_STEP_INDEX\|pendingInputs" src/main/ --include="*.java"` | 零匹配 |
| GA-3 | 类型代理已替换 | `grep -n "l2ThreadId == null\|l2ThreadId != null" src/main/.../orchestration/ -r --include="*.java"` | 仅在 L2GraphTool threadId 查找中出现（非类型判断） |
| GA-4 | SSE 单源 | `grep -n "tryEmitNext" src/main/.../orchestration/ -r --include="*.java"` | ✅ **通过**（Stage 2 后）——生命周期事件 tryEmitNext 仅在 StepLifecycleEventEmitter。CHUNK 流式 tryEmitNext 保留在 L2GraphTool + StreamingModelInterceptor（按设计）。双 COMPLETE 避让补丁已移除 |
| GA-5 | 字段重命名完成 | `grep "dependsOnStepIndex" src/main/ --include="*.java"` | 零匹配 |
| GA-6 | SKIPPED 已替换 | `grep "StepStatus.SKIPPED" src/main/ --include="*.java"` | 仅在 enum 定义处 |
| GA-7 | 回归场景测试 | 手动或集成测试 | happy path + interrupt+answer + interrupt+NEW_INTENT + cancel 全通过 |

**验收通过后**：打 tag `orchestration-group-a-done`，创建 PR 合并到 main。

### 9.9 P6: 操作策略模式（2-3d, 中高风险）

| # | 步骤 | 文件 | 操作 | 验证 |
|---|------|------|------|------|
| P6-1 | Extract Method: `applyInsert` | `OrchestrationAgent.java` | 从 `applyDecomposeOperations` 提取 INSERT 逻辑为私有方法 | 编译通过，行为不变 |
| P6-2 | Extract Method: `applyCancel` | `OrchestrationAgent.java` | 提取 CANCEL 逻辑 | 编译通过 |
| P6-3 | Extract Method: `applyCancelAll` | `OrchestrationAgent.java` | 提取 CANCEL_ALL 逻辑 | 编译通过 |
| P6-4 | Extract Method: `applyAnswer` | `OrchestrationAgent.java` | 提取 ANSWER 逻辑 | 编译通过 |
| P6-5 | Extract Method: `applyMerge` | `OrchestrationAgent.java` | 提取 MERGE 逻辑（含 P5 的 ReplanMergeStrategy 调用） | 编译通过 |
| P6-6 | Extract Method: `applyCondition` | `OrchestrationAgent.java` | 提取 CONDITION 逻辑 | 编译通过 |
| P6-7 | 验证 2-Pass 语义保留 | `OrchestrationAgent.java` | Pass 1 (CANCEL/INSERT) → Pass 2 (ANSWER/MERGE/CONDITION) 顺序不变 | 手动跟踪 + 测试 |
| P6-8 | 提取复杂操作策略类 | 新建 4 个文件 | `InsertOperation.java`, `AnswerOperation.java`, `MergeOperation.java`, `ConditionOperation.java` — 各实现 `DecomposeOperation` 接口 | 编译通过 |
| P6-9 | 创建 `DecomposeOperationExecutor` | 新建 | 2-Pass 编排器，按声明顺序应用操作 | 单元测试：2-Pass 排序 |
| P6-10 | CANCEL/CANCEL_ALL 保留为简单方法 | `DecomposeOperationExecutor` | 不提策略类，保留为 executor 的方法 | — |
| P6-11 | `DecomposeContext` 评估 | — | 若跨 Pass 状态（如 `insertedIntentToStepId`、`firstInsertIndex`）可用方法参数传递，则不引入 DecomposeContext | 代码清晰度评审 |
| P6-12 | 每操作独立单元测试 | 新建测试 | INSERT→MERGE 转换、2-Pass 排序、状态传递 | 全部通过 |
| P6-13 | 全量编译 + 测试 | — | `mvn test` | 零失败 |

**验证命令**：
```bash
mvn test
# 确认 Extract Method 后行为不变
mvn test -Dtest="*DecomposeOperation*"
```

**回滚**：P6-1~P6-7（Extract Method）可逐步回退；P6-8~P6-10（策略类）可整体 `git revert`。

**提交策略**：P6-1~P6-7 一个提交，P6-8~P6-13 一个提交。

### 9.10 P7: God Class 分解（3d+, 高风险）

> **依赖 P6** — 先提取方法，再提取类。P7 的每次提取都是独立可验证的。

| # | 步骤 | 文件 | 操作 | 验证 |
|---|------|------|------|------|
| P7-1 | 提取 `L1InterruptScanner` | 新建，`OrchestrationAgent.java` 缩减 | `scanL1Interrupts` + `detectCancelSignal` — 仅需 `domainServiceRegistry` | `grep "scanL1Interrupts" OrchestrationAgent.java` 零匹配 |
| P7-2 | 回归测试 | — | `mvn test` + L1 中断场景 | 全部通过 |
| P7-3 | 提取 `WaitingUserDecomposer` | 新建，`OrchestrationAgent.java` 缩减 | `decomposeByIntent` + 4 级回退 — 需 5 字段：`orchestrationGraph`, `decomposeChatClient`, `subGraphRegistry`, `objectMapper`, `subGraphProperties` | `grep "decomposeByIntent" OrchestrationAgent.java` 零匹配 |
| P7-4 | 回归测试 | — | `mvn test` + 拆解场景 | 全部通过 |
| P7-5 | 提取 `GraphRunner` | 新建，`OrchestrationAgent.java` 缩减 | `startOrchestration` + `resumeGraph` + `extractFinalResult` + `handleGraphResponse` + `syncState` — 需 7 字段（见 §7.2.1 修正） | `grep "startOrchestration\|resumeGraph\|extractFinalResult" OrchestrationAgent.java` 零匹配 |
| P7-6 | 处理 7 字段耦合 | `OrchestrationAgent.java` + `GraphRunner.java` | 共享依赖（`orchestrationGraph`/`stateService`/`stateBridge`/`sinkRegistry`）保留在 `OrchestrationAgent` 通过方法参数传递给 `GraphRunner` | 编译通过 |
| P7-7 | 回归测试 | — | `mvn test` + 编排全场景 | 全部通过 |
| P7-8 | 验证 `OrchestrationAgent` 瘦身 | `OrchestrationAgent.java` | 目标 ≤ 300 LOC，仅保留 4 共享依赖 + `handle()` 入口 + 委派调用 | `wc -l OrchestrationAgent.java` ≤ 300 |
| P7-9 | 全量编译 + 测试 | — | `mvn test` | 零失败 |

**关键约束**：
- **每次提取后立即回归测试** — 不累积变更
- `GraphRunner` 的 7 字段耦合是已知的（§7.2.1 修正），通过方法参数传递而非构造器注入
- `OrchestrationRequestRouter` **不强制提取** — 如果提取不简化逻辑则折叠回 `OrchestrationAgent`
- `DecomposeContext` 仅在跨 Pass 状态确实无法参数传递时引入

**验证命令**：
```bash
mvn test
wc -l src/main/java/com/mobileagent/app/orchestration/OrchestrationAgent.java
```

**回滚**：每次提取独立提交，可逐个 `git revert`。

**提交策略**：P7-1/P7-2 一个提交，P7-3/P7-4 一个提交，P7-5~P7-9 一个提交。

### 9.11 P8: 统一状态模型（3d+, 高风险）

> **依赖 P7** — 需要稳定的类结构后才能定义 per-key 逻辑属主。

| # | 步骤 | 文件 | 操作 | 验证 |
|---|------|------|------|------|
| P8-1 | 盘点所有状态键写入点 | — | `grep -n "put(OrchestrationStateKeys\." src/ -r --include="*.java"` 生成写入点清单 | 清单完整 |
| P8-2 | 定义状态属主表 | 新建文档或注释 | 每个键指定授权写入类：`WAITING_QUESTION` → `WaitingQuestionOwner`, `ORCH_STATUS` → `OrchStatusOwner`, ... | 评审通过 |
| P8-3 | 实现属主类 | 新建 `state/` 子包 | 每个属主类提供 `write(state, value)` 方法，内部调 `extraState.put()` 或 `state.update()` | 编译通过 |
| P8-4 | 迁移非属主写入 | 各组件 | 将 `extraState.put(KEY, value)` 替换为 `owner.write(state, value)` | `grep "put(OrchestrationStateKeys" src/` 仅在属主类中出现 |
| P8-5 | 添加 dev profile 断言 | 属主类或 AOP | 非属主写入时抛 `IllegalStateException`（仅 dev profile） | dev 环境启动正常 |
| P8-6 | 解决中断生命周期排序 | 文档化 | `Tool写WAITING_QUESTION → conditionCheckNode写WAITING_STEP_ID → syncFromGraph同步外部状态` — 文档化必需序列 | 评审通过 |
| P8-7 | 全量编译 + 测试 | — | `mvn test` | 零失败，dev profile 无 `IllegalStateException` |

**验证命令**：
```bash
mvn test
grep -n "put(OrchestrationStateKeys" src/main/ -r --include="*.java"
# 应仅在 state/ 属主类中出现
```

**回滚**：P8-4（迁移写入点）可逐键回退；P8-3（属主类）可整体删除。

### 9.12 Memory 集成实施（4-6d, Group A/B 之后）

> 详见 §8.5，此处仅列步骤与 §9 其他步骤的依赖关系。

| 阶段 | 步骤 | 依赖 | 工时 | 提交策略 |
|------|------|------|------|---------|
| Phase 0 | 序列化验证（§9.2 P0） | 无 | 0.5d | 独立提交 |
| Phase 1 | SaverFactory 集成 | Phase 0 通过 + P8 完成 | 1d | 独立提交 |
| Phase 2 | StateService 迁移到 Memory | Phase 1 | 2-3d | 独立提交 |
| Phase 3 | handle() 恢复逻辑 | Phase 2 | 1-2d | 独立提交 |

**Phase 1 依赖 P8 的原因**：P8（统一状态模型）完成后，状态键有明确的逻辑属主。Memory 投影写入（`updateOrchestrationState`）应通过属主方法而非直接 `put`，确保一致性。若 P8 未完成，Phase 2 的 Memory 投影写入点可能绕过属主，引入新的不一致写入。

**例外**：若资源受限，Phase 1（SaverFactory 集成）可与 P8 并行 — Phase 1 仅修改检查点存储方式，不涉及状态写入逻辑。但 Phase 2 必须等 P8。

---

## 10. 批量重构评审

> **定位**：本节定义重构批次的依赖图、风险矩阵、测试覆盖门控和评审检查点。每个批次是可独立合并的最小单元，批次间有严格的依赖顺序。

### 10.1 批次依赖图

```mermaid
graph TB
    subgraph Batch0["Batch 0: 前置验证 (0.5d)"]
        B0["P0: 序列化验证"]
    end

    subgraph Batch1["Batch 1: 安全清理 (~2d)"]
        B1A["P1: 死代码清理"]
        B1B["P2: StepType 抽象"]
    end

    subgraph Batch2["Batch 2: 合规修复 (~3d)"]
        B2A["P3: SSE 事件统一"]
        B2B["P4: 条件评估改造"]
        B2C["P5: Replan 上下文保留"]
    end

    subgraph Batch3["Batch 3: 结构重构 (~5-6d)"]
        B3A["P6: 操作策略模式"]
        B3B["P7: God Class 分解"]
        B3C["P8: 统一状态模型"]
    end

    subgraph Batch4["Batch 4: Memory 集成 (~4-6d)"]
        B4A["M-Phase0: 序列化验证<br/>(同 B0)"]
        B4B["M-Phase1: SaverFactory"]
        B4C["M-Phase2: StateService 迁移"]
        B4D["M-Phase3: 恢复逻辑"]
    end

    B0 --> B1A & B1B
    B0 --> B2A & B2B & B2C
    B1A & B1B & B2A & B2B & B2C --> B3A
    B3A --> B3B --> B3C
    B3C --> B4B
    B4B --> B4C --> B4D

    style B0 fill:#fff0cc
    style B1A fill:#ccffcc
    style B1B fill:#ccffcc
    style B2A fill:#cce5ff
    style B2B fill:#cce5ff
    style B2C fill:#ffe5cc
    style B3A fill:#ffebcc
    style B3B fill:#ffcccc
    style B3C fill:#ffcccc
    style B4A fill:#fff0cc
    style B4B fill:#cce5ff
    style B4C fill:#cce5ff
    style B4D fill:#cce5ff
```

**批次划分原则**：
- **Batch 1-2 = Group A**，拆为两个批次：Batch 1（极低+低风险）可快速合并；Batch 2（中风险）需更多评审
- **Batch 3 = Group B**，串行但有内部门控
- **Batch 4 = Memory 集成**，依赖 Batch 3 完成
- 每个批次是可独立合并的 PR，主分支始终可部署

### 10.2 风险矩阵

| 批次 | 风险等级 | 最大回退范围 | 影响面 | 关键风险 |
|------|---------|------------|--------|---------|
| Batch 0 | 极低 | 无生产变更 | 测试代码 | 序列化失败 → Phase 1 延期 |
| Batch 1 | 极低 | `git revert` 1 提交 | 3-5 文件 | 遗漏死代码引用导致编译失败 |
| Batch 2 | 中 | `git revert` 最多 3 提交 | 8-12 文件 | SSE 事件遗漏/重复；SKIPPED→MERGE 语义偏差；字段重命名检查点不兼容 |
| Batch 3 | 高 | `git revert` 最多 3 提交 | 15+ 文件 | God Class 分解后行为偏差；per-key 属主迁移不完整；2-Pass 顺序破坏 |
| Batch 4 | 中-高 | `git revert` 最多 4 提交 | 5-8 文件 | Redis 序列化失败；检查点恢复逻辑死循环；Memory 投影与 OverAllState 不一致 |

### 10.3 测试覆盖门控

每个批次合并前必须通过的测试门控：

| 门控 | 检查方法 | Batch 1 | Batch 2 | Batch 3 | Batch 4 |
|------|---------|:-------:|:-------:|:-------:|:-------:|
| **G1: 编译通过** | `mvn compile` | ✅ | ✅ | ✅ | ✅ |
| **G2: 单元测试** | `mvn test` | ✅ | ✅ | ✅ | ✅ |
| **G3: 死代码零残留** | grep 验证 | ✅ | — | — | — |
| **G4: SSE 事件序列** | 集成测试 | — | ✅ | — | — |
| **G5: Replan 场景** | 场景测试 | — | ✅ | ✅ | — |
| **G6: 中断+恢复** | 场景测试 | — | — | ✅ | ✅ |
| **G7: 检查点 round-trip** | 序列化测试 | — | — | — | ✅ |
| **G8: 多实例恢复** | 双实例测试 | — | — | — | ✅ |
| **G9: LOC 不膨胀** | `wc -l` 检查 | ✅ | ✅ | ✅ | ✅ |
| **G10: 新增代码有测试** | 测试覆盖检查 | — | ✅ | ✅ | ✅ |

**场景测试矩阵**（G5/G6 必须覆盖）：

| 场景 | 描述 | Batch 2 | Batch 3 | Batch 4 |
|------|------|:-------:|:-------:|:-------:|
| Happy path | 单意图，全参数 | ✅ | ✅ | ✅ |
| Interrupt + Answer | 中断后用户回答 | ✅ | ✅ | ✅ |
| Interrupt + NEW_INTENT | 中断后用户插入新意图 | ✅ | ✅ | ✅ |
| Interrupt + NEW_INTENT_WITH_CONDITION | 新意图含条件 | — | ✅ | — |
| Nested interrupt | 中断中的中断 | — | ✅ | ✅ |
| Error recovery | L2 返回错误 | — | ✅ | ✅ |
| Cancel | 取消当前/全部步骤 | — | ✅ | — |
| Replan + Intent Merge | 同 intent 新信息合并 | ✅ | ✅ | — |
| JVM restart recovery | 重启后从检查点恢复 | — | — | ✅ |
| Multi-instance routing | 跨实例路由恢复 | — | — | ✅ |

### 10.4 评审检查点

| 检查点 | 时机 | 评审内容 | 评审人 |
|--------|------|---------|--------|
| CP-0 | Batch 0 完成后 | 序列化验证结果；是否需要额外 Jackson 注解；Phase 1 可否启动 | 架构师 |
| CP-1 | Batch 1 合并前 | 死代码清理完整性；StepType 枚举设计；编译+测试通过 | 同行评审 |
| CP-2 | Batch 2 合并前 | SSE 事件序列正确性；Replan 场景验证；字段重命名检查点兼容性 | 架构师 + 前端 |
| CP-3 | Batch 3 中间 | P6 提取方法后的 `applyDecomposeOperations` 结构 | 同行评审 |
| CP-4 | Batch 3 合并前 | God Class 瘦身结果（≤300 LOC）；per-key 属主表与代码一致性；全场景回归 | 架构师 |
| CP-5 | Batch 4 Phase 1 后 | Redis 检查点写入/恢复验证；IN_MEMORY 模式回归 | 架构师 + 运维 |
| CP-6 | Batch 4 合并前 | 多实例恢复；Memory 投影一致性；TTL 策略 | 架构师 + 运维 |

### 10.5 回滚策略

| 批次 | 回滚方式 | 预期恢复时间 | 数据影响 |
|------|---------|------------|---------|
| Batch 0 | 删除测试文件 | <1min | 无 |
| Batch 1 | `git revert` 1 提交 | <5min | 无 |
| Batch 2 | `git revert` 3 提交（P3/P4/P5 各 1） | <10min | MemorySaver 检查点数据需清空（等 5 分钟 TTL 或手动 `DEL`） |
| Batch 3 | `git revert` 3 提交（P6/P7/P8 各 1） | <15min | 无；但需重新部署 |
| Batch 4 | `git revert` 4 提交 | <20min | Redis 中已有检查点数据需手动清理（`DEL checkpoint:*`） |

**关键回滚规则**：
1. **每个 P* 是独立提交** — 可精确回退到任意优化点
2. **Batch 3 的 P6/P7/P8 必须按顺序回退** — P8 依赖 P7 的类结构，P7 依赖 P6 的方法提取
3. **Batch 4 回退后需清理 Redis** — 检查点数据格式可能随代码版本变化

### 10.6 工时总表

| 批次 | 包含优化 | 工作日 | 挂钟时间 | 风险 | 合并时机 |
|------|---------|--------|---------|------|---------|
| Batch 0 | P0 | 0.5d | 0.5d | 极低 | 合并到 main |
| Batch 1 | P1 + P2 | 1-5h | 1d | 极低-低 | 合并到 main |
| Batch 2 | P3 + P4 + P5 | 3-5d | 2-3d | 中 | CP-2 通过后合并 |
| Batch 3 | P6 + P7 + P8 | 8-9d | 8-9d | 高 | CP-4 通过后合并 |
| Batch 4 | M-Phase 0-3 | 4-6d | 4-6d | 中-高 | CP-6 通过后合并 |
| **总计** | — | **~17-21d** | **~15-18d** | — | — |

**与 §4.3 估算对比**：§4.3 估 15-16 人天/10-11 天挂钟，不含 Memory 集成。加上 §8.5 的 4-6d Memory 集成，总计 19-22 人天/14-17 天挂钟，与上表一致。

### 10.7 关键决策记录

| 决策 | 选项 | 选定 | 理由 |
|------|------|------|------|
| 序列化验证是否阻塞 Phase 1 | 是/否 | **是** | 不验证可能导致 Redis 检查点写成功但恢复失败，比不修更差 |
| SSE CHUNK 是否迁移到 LifecycleListener | 是/否 | **否** | CHUNK 是实时 token 流，非生命周期事件，保留在 StreamingModelInterceptor |
| CANCEL/CANCEL_ALL 是否提策略类 | 是/否 | **否** | Oracle 挑战：简单操作不需要独立类，保留为 executor 方法 |
| DecomposeContext 是否引入 | 是/否 | **条件性** | 仅在跨 Pass 状态无法参数传递时引入，避免成为新 God Object |
| Memory Phase 2 是否依赖 P8 | 是/否 | **是** | Phase 2 的投影写入应通过 per-key 属主，避免绕过属主引入新不一致 |
| `saveParams` 缺口由谁修 | 编排/Memory Starter | **Memory Starter** | 这是 Memory Starter 的架构缺口（L1 也受影响），编排不应独立修复 |

---

> **第 9-10 章结束** — 可执行重构计划将 P1-P8 转化为 39 个原子步骤，每步指定精确文件、行号、操作和验证命令。批量重构评审定义了 5 个批次、10 个测试门控、6 个评审检查点和完整的回滚策略。

---

## 11. Oracle 全面审计与死代码清理（2026-07-20）

> **来源**：Oracle 全面架构分析 + 死代码/冗余/代码味道扫描
> **基准**：P1-P8 重构完成后的代码（4 commits: f974663, 21c97a0, 6c41327, 1aaa51c）
> **详细报告**：`docs/orchestration-optimization-report.md`

### 11.1 P1-P8 完成状态确认

| Phase | 内容 | 状态 | 备注 |
|-------|------|------|------|
| P1 | 死代码移除 | ✅ 完成 | + 2026-07-20 额外清理（§11.3） |
| P2 | StepType 枚举 + StepTypeResolver | ✅ 完成 | 替代 `l2ThreadId != null` |
| P3 | SSE 统一 via StepLifecycleEventEmitter | ✅ ~90% 完成 | CHUNK 流式按设计保留在源，不值得继续投入 |
| P4 | dependsOn 统一 | ✅ 完成 | `dependsOnStepIndex` → `dependsOnStepIds` |
| P5 | ReplanMergeStrategy | ✅ 完成 | Intent Merge 替代 SKIPPED Replan Cleanup |
| P6 | Decompose 策略模式 | ✅ 完成 | 4 策略类 + 2 私有方法 |
| P7 | God Class 分解 | ✅ 完成 | 1525→~50 LOC |
| P8 | ORCH_STATUS 枚举 + OrchestrationStateWriter | ⚠️ 部分完成 | 枚举已用；OrchestrationStateWriter 215 行死代码已删除 |

### 11.2 Oracle 发现的 10 个问题

#### 11.2.1 🔴 跨会话 Sink 泄漏（CRITICAL）

**根因**：`StepResultSinkRegistry.getAnyActiveSink()` 用 `sinks.entrySet().stream().findFirst()` 返回任意会话的 sink。

**影响**：`StreamingModelInterceptor.pushToSink()` 在并发场景下将 SKILL 流式 chunk 推到错误会话的 SSE 流 → **银行应用跨会话数据泄漏**。

**修复方案**：
- 快速（1-4h）：ThreadLocal<String> 方案
- 正规（1-2d）：`getSink(threadId)` 替代 `getAnyActiveSink()`

#### 11.2.2 🔴 共享 `currentStreamableIntent`（CRITICAL）

**根因**：`StepResultSinkRegistry.currentStreamableIntent` 是全局 `AtomicReference<String>` 跨所有会话共享。

**影响**：并发会话 A 设 WEALTH_PLANNING，会话 B 设 TRANSFER → 会话 A 的 SKILL 流式读错 intent → SSE 事件错乱。

**修复方案**：`AtomicReference<String>` → `ConcurrentHashMap<String, String>` 按 threadId 隔离，更新 3 个访问点（1-4h）。

#### 11.2.3 🔴 `latch.await()` 无超时（CRITICAL）

**根因**：`L2GraphTool.call()` 的 `latch.await()` 无超时参数；`OrchestrationProperties.timeoutSeconds=300` 已定义但从未注入。

**影响**：L2 子图挂死（LLM 超时、网络分区）→ 编排线程永久阻塞 → SSE 流卡死 → 会话卡在 EXECUTING 无法恢复。

**修复方案**：注入 `OrchestrationProperties`，用 `latch.await(timeout, SECONDS)`，超时后 emit error chunk + 返回失败（1-4h）。

#### 11.2.4 🔴 无持久化状态恢复（HIGH — 路线图）

**根因**：双状态存储均为内存（`MemorySaver` + `ConcurrentHashMap`）。

**影响**：服务重启丢失全部编排状态。银行场景下用户转账中服务重启 → 编排上下文丢失，L2 检查点丢失，转账可能不一致。

**修复方案**：分 3 Phase — 持久化检查点 + Redis 外部状态 + 会话恢复（3d+，需基建决策）。

#### 11.2.5 🟡 双状态同步脆弱（MEDIUM）

**根因**：`OverAllState` + `OrchestrationStateService` 双状态存储，`GraphRunner.syncState()` 用 try-catch 在 debug 级吞掉同步错误。

**影响**：同步失败 → `OrchestrationAgent.handle()` 基于过期外部状态路由 → 错误行为。

**修复方案**：直接从图状态读 `ORCH_STATUS`（1-4h），或同步失败改为 fatal（1-2d）。

#### 11.2.6 🟡 条件评估正则误匹配（MEDIUM）

**根因**：`compareStepResults()` 用 `[\d]+\.?[\d]*` 匹配作用域内任何数字，流水号/日期/多数字场景误判。

**修复方案**：解析条件左侧为字段名 → 映射 outputKey → 提取该字段数字 → LLM 兜底（1-2d）。与 AGENTS.md "Structured Conditions" 模式一致。

#### 11.2.7 🟢 SSE 统一缺口（LOW — 已完成 ~90%）

Oracle 重新验证确认：P3 实际已完成。CHUNK 流式不可统一（必须在源发射），`streamingDone` 两处发射服务不同上下文。**不值得继续投入。**

#### 11.2.8 🟡 Cancel 边缘场景（MEDIUM）

3 个剩余边缘场景：EXECUTING 期间无法取消、已完成步骤取消的幂等性、SKILL 流式中取消的部分输出。修复预估 1-2d。

#### 11.2.9 🟡 LLM 失败无恢复（MEDIUM）

3 个失败点：PlannerAgent 空→静默 END（FIXME at line 180）、域 Agent 失败→步骤永远不完成、SummaryAgent 失败→空响应。修复预估 1-2d。

#### 11.2.10 🟢 递归限制（LOW）

`recursionLimit=50` 在复杂编排（5+ 步 × 2+ 中断）时可能撞限。提升到 100-200 + 显式 `GraphRecursionError` 处理（1-4h）。

### 11.3 死代码清理结果（2026-07-20）

| 清理项 | 行数 | 类型 |
|--------|------|------|
| `OrchestrationStateWriter.java` 删除 | 215 | 死代码 |
| `PromptLoggingAdvisor.java` 删除 | 39 | 死代码 |
| `STEP_L2_STATUS` 常量 + KeyStrategy 移除 | — | 死代码 |
| `extractCurrentStep()` 方法移除 | 22 | 死代码 |
| `OrchestrationStatus.CANCELLED` 枚举值移除 | — | 死代码 |
| `OrchestrationStatus.SUSPENDED` 枚举值 + 死分支移除 | — | 死代码 |
| `OrchestrationState.waitingQuestion` 字段 + Bridge 同步移除 | — | 写而未读 |
| L2_PENDING_THREAD_ID 过时注释移除（4 处） | — | 过时注释 |
| 29 行重复 `OrchestrationStatus` import 清理（6 文件） | 29 | 重复代码 |
| `[DEBUG-DUP]` 调试代码移除（L2GraphTool + StepResultSinkRegistry） | ~15 | 调试代码 |
| **合计** | **~320** | |

### 11.4 代码量对比

| 维度 | P1-P8 前 | P1-P8 后 + 清理 | 变化 |
|------|---------|----------------|------|
| `OrchestrationAgent.java` | 1525 行 | ~50 行 | **-97%** |
| 最大文件 | 1525 行 | ~1084 行 (StepPreparator) | -29% |
| 最大方法 | 582 行 (applyDecomposeOperations) | ~380 行 (prepareStep) | -35% |
| 依赖注入字段 | 12 | 4 | **-67%** |
| 死代码 | ~320 行 | 0 | **-100%** |

### 11.5 待决策事项

以下 3 个 P0 问题需要用户决策后才能实施：

| # | 问题 | 修复方案选项 | 预估 |
|---|------|------------|------|
| 1 | 跨会话 Sink 泄漏 | A: ThreadLocal（快）/ B: getSink(threadId)（正规） | 1-4h / 1-2d |
| 2 | 共享 currentStreamableIntent | ConcurrentHashMap 按 threadId 隔离 | 1-4h |
| 3 | latch.await() 无超时 | 注入 timeout + 超时处理 | 1-4h |

> **决策权在用户**：见 `docs/orchestration-optimization-report.md` 完整分析。
