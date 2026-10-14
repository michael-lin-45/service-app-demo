# FEAT-020 快意图与 Versatile Matcher 示例

本示例运行真实的 `DeepAgent → A2ADelegateRail → 父级 Runtime → A2A HTTP → L2 Runtime → Versatile Adapter → Mock 工作流 SSE`。快路径的任务数识别使用确定性规则；快路径无法处理时，父级 DeepAgent 使用配置的真实 LLM 拆解多任务、维护 todo 计划并逐项调用 `intent_match`。业务余额、转账、酒店结果为模拟数据，不执行交易或预订。

Mock 服务直接复用相邻 `versatile-controller-handoff-demo` 的 `MockControllerController` 源码和 SSE 生成函数。新增工作流分支位于同包 `FastIntentMockWorkflows`，使用专门的 agent ID；原 `agent_L1_controller` / `agent_L2_controller` 的场景行为保留。新示例通过 Maven add-source 引入这份源码，不复制报文生成器，不再使用进程内 `MockRemoteAgentCaller`。

## 构建与启动

需要 Java 17、Maven，以及 POM 当前指定的 Core `0.1.16`、Runtime `0.1.3` 和 `agent-service-adapters-agentcore-ext:0.1.2` 依赖。在当前示例目录运行：

```bash
cp application-intent_local-example.yml application-intent_local.yml
# 编辑 application-intent_local.yml，填写真实 LLM 地址、模型名和密钥
mvn -f reactor/pom.xml test
mvn -f reactor/pom.xml package -DskipTests
java -jar target/fast-intent-versatile-routing-demo-0.1.2.jar
```

`application-intent_local.yml` 已被仓库根 `.gitignore` 忽略。它只配置父级 DeepAgent；Mock Versatile 工作流和三个 L2 Runtime 不调用 LLM。自动化测试显式注入可控模型，因此不需要真实密钥，也不会请求外部模型服务。

独立聚合 POM 同时构建本地 intent-suite、Versatile 和 controller-handoff Adapter；不需要修改公共父 POM。示例单独对齐 Protobuf `4.33.2`，与 A2A SDK `1.0.0.Final` 的生成代码兼容。

若本地 JVM 禁止 Mockito 自挂载，可指定已安装的 Byte Buddy Agent：

```bash
mvn -f reactor/pom.xml test \
  -DargLine=-javaagent:$HOME/.m2/repository/net/bytebuddy/byte-buddy-agent/1.15.4/byte-buddy-agent-1.15.4.jar
```

依赖已缓存时可加 `-o`。启动一个 JAR 即可：父级 `/query` 监听 `127.0.0.1:8088`，共享 Mock 和余额、转账、酒店三个 L2 Runtime 自动绑定本机临时端口。L2 使用既有 Versatile handoff 自动装配，并排除 AgentCore handler 自动装配，确保实际执行的是工作流 Adapter。

修改后须重新打包并重启旧进程。复测使用新的 `sessionId`；同一任务后续输入复用相同 ID。入口只接受 `sessionId`、`query`、`stream`，不接受客户端注入 Runtime metadata。

## Mock 场景

| 工作流 ID | 行为 |
|---|---|
| `agent_fast_intent` | 关键词“余额” / “转账” / “酒店”分别产生 `BALANCE` / `TRANSFER` / `HOTEL`；复用原 Mock 的无 summary 回显帧、意图结果帧和结束帧。 |
| `agent_fast_balance` | 首轮问“请问您是查询尾号为1234的卡余额？还是尾号为5678的卡余额？”；确定选中 1234 / 5678 后分别返回 100 / 200 元模拟余额。 |
| `agent_fast_transfer` | 首轮问“请输入转账收款账号”；收到四位数字后问“请问您要转账多少元？”；收到金额后完成模拟流程。 |
| `agent_fast_hotel` | 返回“酒店预订请求已收到（模拟，不执行预订）。”，用于验证转账/余额跳转至其他业务。 |

选卡采用完整规则匹配，支持 `1234`、`5678`、`尾号为1234`、`第一个`、`第二个`、`第一张`、`第二张`、`第1个`、`选第一个`、`查询第一张卡的余额` 等明确表达。其他数字、同时提及两张卡、无法确定选卡、其他业务请求都会产生下游“不在范围”信号。

账号去除首尾空白后必须恰好四位数字，例如 `0000`、`1234`，不接受 `12345` 或 `收款账号1234`。金额按完整输入匹配，支持数字、小数、中文数字以及常见金额表达，例如 `100`、`100.50`、`100元`、`100块钱`、`一百元`、`十二点五元`、`转100元`、`￥25.5`。不校验真实银行额度；`订100元的酒店` 等其他业务内容不会因包含数字而被当作金额。账号阶段和金额阶段的无效输入均产生“不在范围”信号。

这里的“不在范围”是下游 SSE 控制信号，关键字段沿用原 Mock：

```text
data: {"event":"message","data":{"node_name":"不在范围","summary":"不在范围","is_finished":true,"createdTime":"..."}}

```

实际报文由原 `notInScopeEvent` 生成，还包含原有其他字段；随后发送 `workflow_finished`。Mock 不直接生成父级控制信封，也不把“不在范围”作为业务答案。既有 Versatile Adapter 按 `/data/node_name` 识别信号并生成 `versatile_handoff_not_in_scope` 控制信封，再经 L2 Runtime/A2A 返回父级。父级恢复原 ToolCall，重新判断任务数，决定进入快路径或慢路径。

## 请求示例

余额两轮：

```bash
curl -s http://127.0.0.1:8088/query -H 'Content-Type: application/json' \
  -d '{"sessionId":"balance-1","query":"查余额"}'
curl -s http://127.0.0.1:8088/query -H 'Content-Type: application/json' \
  -d '{"sessionId":"balance-1","query":"第二个"}'
```

预期先选卡中断，再返回尾号 5678 的卡余额 200 元（模拟）。

转账三轮：

```bash
curl -s http://127.0.0.1:8088/query -H 'Content-Type: application/json' \
  -d '{"sessionId":"transfer-1","query":"我要转账"}'
curl -s http://127.0.0.1:8088/query -H 'Content-Type: application/json' \
  -d '{"sessionId":"transfer-1","query":"1234"}'
curl -s http://127.0.0.1:8088/query -H 'Content-Type: application/json' \
  -d '{"sessionId":"transfer-1","query":"100元"}'
```

预期依次要求账号、要求金额、完成模拟转账信息接收。

转账等待账号时改订酒店：

```bash
curl -s http://127.0.0.1:8088/query -H 'Content-Type: application/json' \
  -d '{"sessionId":"switch-1","query":"我要转账"}'
curl -s http://127.0.0.1:8088/query -H 'Content-Type: application/json' \
  -d '{"sessionId":"switch-1","query":"我要定酒店"}'
```

预期第二轮先回到转账 L2，由工作流产生“不在范围”；父级重新识别并调用酒店 L2，返回酒店模拟结果。

| 其他验证场景 | 预期 |
|---|---|
| 转账 → `1234` → `改查余额` → `第一个` | 金额阶段跳转到余额，选卡后返回 100 元。 |
| 查余额 → `我要转账` → `5678` → `一百元` | 选卡阶段跳转到转账，再依次填写账号和金额。 |
| 查余额 → `不查余额了，先转账吧` | 忽略被否定的余额意图，重新识别为转账并追问收款账号。 |
| 转账 → `不转账了，查余额` | 忽略被否定的转账意图，重新识别为余额并询问选卡。 |
| 查余额 → `1234或者5678` | 下游产生“不在范围”，父级任务数判断为 UNKNOWN，进入 Demo 慢路径。 |
| 转账 → `12345` | 账号不合规则，产生控制信号并重新分流，不继续追问金额。 |
| 转账 → `1234` → `不知道` | 金额不合规则，产生控制信号并重新分流，不返回转账成功。 |
| 查余额 → `同时转账并订酒店` | 重新判断为 MULTIPLE，进入 DeepAgent 慢路径并创建多任务计划。 |
| 查余额 → `我想先查一查余额有多少钱，然后再转账` | 识别出余额和转账两个正向任务，回到 DeepAgent 创建两步计划，再逐项调用 `intent_match`。 |
| 查余额 → `先查余额，再转账` / `查完余额后转账` | 顺序表达同样按多任务处理，不再调用快意图 Matcher。 |
| 首轮 `我想先查一查余额有多少钱，然后再转账` | 直接创建两步计划；即使 LLM 的 semantic 带有两个任务关键词，也按唯一 `in_progress` 任务收敛为单点路由。 |
| `同时通过慢路匹配订酒店` | 首轮慢模型仍可调用既有 `intent_match`，经 A2A 到酒店 L2。 |
| 任一请求加 `"stream":true`，使用 `curl -N` | 验证流式中断、续办和结果，业务输出过滤快路径诊断信息和控制信封。 |

普通有效续办由 Runtime 透传给原 L2，不重复进行任务数判断；仅收到受信任控制信号才重新分流。

多任务规划场景可按以下顺序验证，五次请求必须复用同一个 `sessionId`：

```bash
curl -s http://127.0.0.1:8088/query -H 'Content-Type: application/json' \
  -d '{"sessionId":"plan-1","query":"查余额"}'
curl -s http://127.0.0.1:8088/query -H 'Content-Type: application/json' \
  -d '{"sessionId":"plan-1","query":"我想先查一查余额有多少钱，然后再转账"}'
curl -s http://127.0.0.1:8088/query -H 'Content-Type: application/json' \
  -d '{"sessionId":"plan-1","query":"第二个"}'
curl -s http://127.0.0.1:8088/query -H 'Content-Type: application/json' \
  -d '{"sessionId":"plan-1","query":"4321"}'
curl -s http://127.0.0.1:8088/query -H 'Content-Type: application/json' \
  -d '{"sessionId":"plan-1","query":"100元"}'
```

预期第二次请求触发 `todo_create`，建立“查余额、转账”两步计划并再次询问选卡；第三次请求先展示余额步骤的 `result_summary`（包含所选银行卡及余额），再由转账工作流询问账号；第四次请求由同一转账工作流继续询问金额，并且不重复展示余额结果；第五次请求完成转账和整个计划。同步响应的 `content` / `_interrupt.message` 与流式 `interrupt.data.message` 都会展示该步骤结果，`items` 中用于恢复的原工作流中断信息保持不变。DeepAgent 不自行询问账号、金额或银行卡选择。计划保存在 `target/fast-intent-workspace/.todo`，中断续传期间不会重建。

## 配置与范围

JVM 属性放在 `-jar` 前；工作流鉴权从环境变量读取。

| 配置 | 默认值 / 含义 |
|---|---|
| `demo.port` | `8088` |
| `demo.fast.enabled` | `true`；设为 `false` 保留原慢路径 Binder。 |
| `demo.workflow.url` | 自动生成的本机 `agent_fast_intent` 工作流 URL，支持 `{conversation_id}` 占位符；仅替换意图 Matcher 的工作流。 |
| `demo.workflow.connectTimeoutMs` / `demo.workflow.readTimeoutMs` / `demo.workflow.totalTimeoutMs` | `2000` / `5000` / `15000`；分别限制连接、单次读取和整个工作流调用，响应大小上限 1 MiB。 |
| `demo.workflow.resultNode` | `意图返回` |
| `demo.workflow.balanceExternalId` / `transferExternalId` / `hotelExternalId` | `BALANCE` / `TRANSFER` / `HOTEL`，映射到对应 A2A skill。后两项同样以 `demo.workflow.` 为前缀。 |
| `demo.workflow.maxMessages` / `demo.workflow.maxChars` | `12` / `2000`，历史条数 / 每条最大字符数。 |
| `DEMO_WORKFLOW_AUTHORIZATION` | 环境变量，完整 Authorization 值。 |

默认工作流使用本机回环 HTTP Mock。连接远端工作流时，应通过受信任的启动配置设置 HTTPS 端点，例如 `-Ddemo.workflow.url=https://versatile.example.internal/intent-workflow`，并从环境变量或密钥源注入鉴权值。工作流 URL 的 `{conversation_id}` 只能位于路径或查询部分；用户输入不能改变目标主机、端口或协议。HTTPS 连接沿用 JDK 的证书和主机名校验，不使用下表中属于 LLM 配置的 `ssl-verify` 开关。工作流 POST 本版不自动重试。

HTTP Client 的单次调用句柄支持主动取消；等待调用结果的线程被中断时也会取消请求。取消、总时限到期和其他 HTTP 失败都作为匹配失败处理，不触发 fallback 或下游目标。该能力不表示父 Task 取消或浏览器断开能够自动传递到 Matcher；后者需要上游另行提供取消事件。

真实模型参数位于 `application-intent_local.yml` 的 `fast.intent.demo.llm` 下，包括 `provider`、`api-key`、`api-base`、`model-name`、`ssl-verify`、`temperature`、`top-p`、`timeout`、`completion-timeout` 和 `max-iterations`。缺少地址、模型名或密钥时，示例会在占用端口之前直接拒绝启动。

意图 Matcher POST 请求结构为 `{"inputs":{"query":"...","messages":[{"role":"user","content":"..."}]}}`。从完整 SSE 中提取指定节点唯一完成 `summary`，忽略无 summary 的回显；空值、多值、重复结果、异常事件、截断帧、映射缺失、HTTP 失败均作为 Matcher 失败处理。

本次只修改 example。快路径仍使用之前实现的 core-ext 扩展，Runtime/core 与已有 Adapter 源码没有本次新增修改。每个父任务最多重新分流一次，并拒绝重新选择已执行意图。**慢路径发起后的“不在范围”重分流仍属于后续 extension。**

每个 session 表示一个父任务，不支持同一 session 并发提交。Mock 等待阶段按工作流与会话保存在内存中；结束或“不在范围”时清理，未完成会话持续到示例进程退出。todo 计划会写入工作区，但 Mock 的下游等待状态不会跨进程恢复，因此示例不承诺重启整个进程后续办。自动化测试不请求真实模型，也不连接生产 Versatile 服务。

验证包括真实本机 Runtime/A2A 多轮与流式集成测试、选卡/金额规则、原 Mock 场景回归，以及既有 intent-suite / Versatile Adapter 测试。

新增的完整规划恢复链路为：`todo_create → intent_match(余额) → 选卡中断恢复 → todo_modify → intent_match(转账) → 账号中断恢复 → 金额中断恢复 → todo_modify`。自动化测试同时检查每次中断后的落盘 todo 状态和模型工具可见性。

当前示例完整测试 39 项全部通过。测试包含首轮直接多任务、混合 semantic 收敛、Mock 多意图拒绝、计划步骤结果展示，以及余额选卡和转账账号/金额三次中断恢复；可执行 JAR 也已使用真实模型完成“首轮多任务 → 第二个 → 2468 → 100元”四轮冒烟验证，两个 todo 最终均为 `COMPLETED`。
