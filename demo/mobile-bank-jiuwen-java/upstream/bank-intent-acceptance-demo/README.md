# bank-intent-acceptance-demo

FEAT-020（DeepAgent 意图匹配 + 下游调用委托）的验收示例。它把上游
`bank-intent-routing-a2a-demo` 的五个服务移植进本仓，按 OpenJiuwen SPEC 重构
`agent/` / `runtime/` 分层，并附带一套**真实 LLM + 真实 Reranker** 驱动的验收测试
（28 个场景 + 5 个 fixture），用于验证入口 DeepAgent 的意图匹配与多服务路由行为。

对应测试方案：`docs/develop/04-testplan/FEAT-020-agent-intent-matching-deepagent.md`
（28 场景 A1~H1，本文与之一一对应）。

---

## 1. 被测系统拓扑

| 服务 | 端口 | 角色 | 暴露 Skill |
|------|------|------|-----------|
| intent-agent-runtime | 18200 | 统一入口 DeepAgent（意图匹配 + 路由） | `route_bank_intent` |
| balance-agent-runtime | 18201 | 余额查询 | `query_balance` |
| transfer-agent-runtime | 18202 | 转账（确认中断） | `execute_transfer` |
| wealth-advisor-agent-runtime | 18203 | 理财推荐 | `recommend_wealth` |
| wealth-purchase-agent-runtime | 18204 | 理财购买（确认中断） | `purchase_wealth` |

调用链：客户端 → `intent-agent-runtime`（`route_bank_intent`）→ 意图匹配
（本地工具或 `a2a_delegate` 远端委托）→ 四个业务 Agent → 原路返回。

五个服务共享同一份 `bank.demo.*` 模型/重排配置，通过
`spring.config.import: optional:file:./application-intent_local.yml` 注入真实凭据。

---

## 2. 代码分层（遵循 OpenJiuwen SPEC）

```
com.openjiuwen.example.bankintent            # 业务基准包（脱钩上游 intentbank）
├── agent                                     # 语义层：Agent 定义 / Tool / Rail（纯 Java，不依赖 Spring）
│   ├── BankAgentDefinition                   #   身份与行为设置（record）
│   ├── BankAgentRuntimeOptions               #   纯 Java 运行时选项（record）
│   ├── BankDemoAgentFactory                  #   DeepAgent 工厂（HarnessFactory）
│   ├── BankTools                             #   确定性工具（余额/转账/推荐/购买/计算/日期/天气/追问）
│   ├── BankIntentFunctions                   #   意图结果函数（IntentResultFunction SPI）
│   ├── BankInterruptRails                    #   确认/追问/意图变化中断 Rail
│   ├── BankPlanProgressRail                  #   多任务计划进度 Artifact Rail
│   ├── BankToolAuditRail                     #   工具调用审计 Rail（beforeToolCall / afterToolCall）
│   └── IntentOnlyToolVisibilityRail          #   入口模型侧只暴露 intent_match 的可见性 Rail
├── runtime                                   # 共享运行时配置（@ConfigurationProperties）
│   └── BankDemoRuntimeProperties             #   bank.demo.* 绑定 + toRuntimeOptions()
├── intent.runtime.IntentAgentApplication     # 入口运行时（JiuwenCoreAgentExtHandler + Reranker）
├── balance.runtime.BalanceAgentApplication   # 余额运行时（JiuwenCoreAgentHandler）
├── transfer.runtime.TransferAgentApplication # 转账运行时（JiuwenCoreAgentHandler + 中断 Rail）
├── wealthadvisor.runtime.WealthAdvisorAgentApplication
└── wealthpurchase.runtime.WealthPurchaseAgentApplication
```

关键重构点（相对上游）：

1. 语义层的 `BankDemoAgentFactory` 不再接收 Spring 的 `@ConfigurationProperties`，
   改为接收纯 Java 的 `BankAgentRuntimeOptions`，保证 `agent/` 层零 Spring 依赖。
2. 原 `BankDemoProperties` 更名 `BankDemoRuntimeProperties` 并下沉到 `runtime/` 子包，
   新增 `toRuntimeOptions()` 完成「配置 → 纯 Java 选项」的转换，交由各运行时调用。

---

## 3. 模块结构

```
bank-intent-acceptance-demo/
├── pom.xml                          # 父 pom（modules + 版本属性）
├── bank-demo-common/                # 共享语义层 + 共享运行时配置
├── intent-agent-runtime/            # 入口运行时
├── balance-agent-runtime/
├── transfer-agent-runtime/
├── wealth-advisor-agent-runtime/
├── wealth-purchase-agent-runtime/
├── acceptance-tests/                # 验收测试（fixture + 28 场景）
├── application-intent_local-example.yml
├── run-acceptance.sh                # 一键构建 + 跑验收测试
├── smoke-bank-intent.sh             # 快速 smoke（B~G 组等价场景）
└── README.md
```

---

## 4. 版本口径（对齐 `agent-runtime-acceptance/docs/compatibility.md`）

| 构件 | 版本 |
|------|------|
| agent-core-java | 0.1.14.post1 |
| agent-runtime-java（agent-service-app / agent-service-adapters-agentcore） | 0.1.1.post1 |
| agent-runtime-ext-java（agent-service-adapters-agentcore-ext） | 0.1.0 |
| agent-core-ext-intent-suite | 0.1.0 |
| protobuf-java | 4.33.2 |
| Spring Boot | 4.0.6 |

---

## 5. 前置条件

1. JDK 17+（`JAVA_HOME` 指向可用的 JDK）。
2. 本地 Maven 仓库已安装上述五个 OpenJiuwen 构件（`D:\repository` 已齐备时无需额外操作）。
3. 真实 LLM 与 Reranker 凭据：将 `application-intent_local-example.yml` 复制为
   `application-intent_local.yml` 并填入两套模型的 `api-key` 等字段。
4. 端口 18200~18204 未被占用。

---

## 6. 构建与运行

### 6.1 一键验收

```bash
./run-acceptance.sh
```

脚本等价于：

```bash
mvn -q clean package -DskipTests          # 1. 构建全部模块（含五服务 fat jar）
mvn -q -Pexample-acceptance -pl acceptance-tests -am test # 2. 启动五服务并跑 feat-020 验收测试
```

验收测试通过 `SutStack` 自动拉起五个 fat jar（business 先行、intent 殿后，等 `/health` 就绪），
在单一 JVM 内跑完 28 个场景后统一回收进程。日志落地在 `acceptance-tests/target/sut-logs/`。

### 6.2 快速 smoke（无 JUnit）

```bash
./smoke-bank-intent.sh
```

覆盖 B~G 组等价场景（余额/推荐/计算/日期/天气/fallback、转账确认、意图变化、多任务计划）。

### 6.3 手动启停（调试用）

```bash
mvn -q clean package -DskipTests
java -jar balance-agent-runtime/target/bank-balance-agent-runtime-0.1.2.jar &
# ……依次启动其余四个，最后启动 intent-agent-runtime……
```

---

## 7. 场景矩阵（28 场景）

| 组 | 场景 | 关注点 |
|----|------|--------|
| A | A1~A4 | Agent Card 能力面 / 意图目录初始化 / 模型侧工具可见性 |
| B | B1~B5 | 本地工具路由（计算/日期/天气/fallback/非法算式） |
| C | C1~C5 | 远端委托（余额/推荐/单次路由/状态收束/下游失败传播·manual） |
| D | D1~D7 | 确认中断（追问/续接/确认执行/取消/模糊输入） |
| E | E1~E3 | 中断期间意图变化（切换/不执行原任务/无冗余匹配） |
| F | F1~F2 | 同会话语义指代（引用推荐结果/指代解析后确认） |
| G | G1~G3 | 多任务规划（先建计划/逐笔确认/汇总无串线） |
| H | H1 | 非流式回归看守（复跑 B1+C1 各恰好一次） |

验收测试采用**增量日志断言**：每个场景先记录计数基线，驱动一轮 A2A 后断言计数恰好 +1，
避免多场景共享日志造成的累计串扰。

---

## 8. 测试 fixture

| Fixture | 职责 |
|---------|------|
| `SutStack` | 依序拉起/回收五服务 fat jar，等 `/health`，暴露日志文件路径 |
| `A2aServiceClient` | `SendStreamingMessage` 到 `/a2a/`，收集 SSE 帧，归类终态 + 提取 taskId，支持续接 |
| `A2aEventCollector` | 从事件流抽取状态序列 / Artifact（如 `bank_plan_progress`）/ 事件顺序 |
| `A2aHttpProbe` | `GET /.well-known/agent-card.json`，校验 Skill 能力面 |
| `LogTailProbe` | 按固定前缀（`BANK_DEMO_EXECUTION tool=` / `intent_match` / `a2a_delegate` / `BANK_DEMO_PLAN_PROGRESS`）做计数与顺序断言 |

---

## 9. 验证边界与注意事项

- 默认 `mvn test` 编译验收测试源码，但不启动服务。显式启用 `-Pexample-acceptance` 后执行
  **真实模型**验收，需要真实 LLM + Reranker；普通构建通过不代表这些验收场景通过。
- A3（意图目录初始化日志）、A4（模型侧工具可见性）与 C5（下游失败传播）依赖运行期日志
  文本与故障注入，建议首次在真实环境跑通后，按实际日志钉住精确断言词。
- C5 会停掉 `balance-agent`，默认被 `@Tag("manual")` 排除；单独跑时须保证其不破坏后续场景。
- `application-intent_local.yml` 含密钥，已被 `.gitignore` 排除，切勿提交。

---

## 10. 与 versatile-intent-acceptance-demo 的关系

本示例复刻 `versatile-intent-acceptance-demo` 的「自包含验收」形态，但 SUT 为
**多服务**（五进程），故 fixture 用 `SutStack` 拉 jar 而非 `@SpringBootTest` 内嵌启动，
并把语义层与运行时按 SPEC 拆进不同包/模块。
