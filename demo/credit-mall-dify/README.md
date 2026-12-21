# demo/credit-mall-dify

Dify CE 1.17.1 载体（**三期候选轨**）。设计见 `docs/specs/observability/design/73-…-1003.md` /
`74-…-1003.md`。与 `demo/credit-mall-langchain` 并列，两条来源共用同一套
`semantic-mapping` 链与平台页面。

## 文件

| 文件 | 作用 |
|---|---|
| `chatflow.yml` | Dify Chatflow DSL。含 start / knowledge-retrieval / if-else / llm / tool / answer 六类节点，用于覆盖 `gen_ai.span.kind` 的 LLM / RETRIEVER / TOOL / TASK 四值域 |
| `gateway_stub.py` | 通道 D 参考实现（业务会话生成、`traceparent` 注入、`conversation_id` 映射持久化与上报） |
| `docker-compose.dify.yml` | 起 Dify CE 1.17.1（锁版本、`ENABLE_OTEL=true`、`OTEL_SAMPLING_RATE=1.0`） |
| `initdb/10-readonly.sql` | 建导出器专用只读账号（默认只读事务 + 仅 SELECT） |

## 为什么不把指标真源放在 Dify 的 OTel 上

Dify CE 的 `OTEL_SAMPLING_RATE` **默认 0.1**（ParentBased TraceIdRatioBased），90% 的 trace
直接丢，且 `ENABLE_OTEL` 默认 false、没有 OTLP logs。因此：

- **指标真源 = 它家 PostgreSQL 四表投影**（`messages` / `message_feedbacks` /
  `workflow_node_executions` / `workflow_runs`），由 `adapters/dify-db-exporter` 拉取；
- Dify 的 OTel trace 只作**交叉核验**，绝不当作总量。

改采样率是为了让交叉核验有意义，不是为了让 trace 当主源。

## 快速开始（本机当前无 Docker，以下未实跑）

银行和可观测平台本身不依赖这套可选的 Dify 实例。只有启动 Dify 才需准备以下配置。

首次本机部署在 `demo/credit-mall-dify/.env` 填入 `DIFY_SECRET_KEY` 和 `DIFY_DB_PASSWORD`。用密码管理器分别生成两个独立的 32 字节随机值，采用十六进制文本。文件仅限部署账号读取。未设置任一值时 Compose 会报错。不要把云端公开监听模板直接用于本机。

**升级已有实例时**保留当前 Dify 的应用密钥和数据库实际密码。曾依赖默认值的实例需要先将原有效值迁到私有配置，再安排单独的轮换。改环境文件不会同步重置已有 PostgreSQL 卷的账号。不要删除卷重建。

```bash
# 1) 起 Dify CE 1.17.1（含只读账号初始化）
docker compose --env-file demo/credit-mall-dify/.env -f demo/credit-mall-dify/docker-compose.dify.yml up -d

# 需要导出器时，首次建库后进入 psql，执行下方交互命令设置独立的只读口令
docker compose --env-file demo/credit-mall-dify/.env -f demo/credit-mall-dify/docker-compose.dify.yml exec db psql -U dify -d dify
# 在 psql 中运行 \password dify_readonly，然后用 \q 退出。自定义 DIFY_DB_USER 时同步替换 -U 的值。

# 2) 自测通道 D 埋点（离线，无需 Dify）
python demo/credit-mall-dify/gateway_stub.py --selftest

# 3) 起网关 stub：调用方 -> 网关 -> Dify
python demo/credit-mall-dify/gateway_stub.py --serve --port 18090 \
    --dify-url http://127.0.0.1/v1/chat-messages --dify-key app-xxx \
    --map-path tmp/debug/dify-session-map.json

# 4) 起导出器（DB 真源）
DIFY_PG_DSN="postgresql://dify_readonly:...@127.0.0.1:5433/dify" \
BANK_DFY_SESSION_SINK_URL="http://127.0.0.1:9090" \
BANK_DFY_SESSION_SINK_TOKEN="..." \
python -m dify_obs_exporter.puller
```

## 在腾讯云 Lighthouse 上跑（推荐：用它解开 Dify 的 BLOCKED）

Lighthouse 是标准 Linux 虚机，能装 Docker/Compose，因此**可以跑**。判断主要卡在内存。

### 资源门槛（Dify CE 1.17.x，官方最低 2C4G）

| Lighthouse 规格 | 能否跑 | 说明 |
|---|---|---|
| 1C2G | ❌ | 不够，会 OOM |
| 2C2G | ❌ | 不够 |
| **2C4G** | ⚠️ 勉强 | 必须开 2–4G **swap**，且只跑精简集（跳过 web/向量库） |
| **4C8G** | ✅ 舒适 | 可跑完整栈 + 我方 Collector |
| 8C16G | ✅ 富余 | 可同时跑平台后端做端到端 |

> 磁盘：镜像 + 数据约 10–20 GB，40 GB 起够用。带宽小（3–6 Mbps）时首次拉镜像较慢，建议先 `docker pull`。

### 三条拓扑（按成本从低到高）

| 路径 | 组成 | 适用 |
|---|---|---|
| **A. 只做 D1 实测**（最省） | `db + api + worker`（跳过 web/向量库），本机导出器远程连 PG 拉数据 | 只需解 `DFYD-1`（键名/列名回填）。**完全契合「指标真源 = DB 投影」设计**——不需要 Collector、不需要 Dify 控制台 |
| **B. 采集全链路** | 栈 + 同机 Collector，trace 交叉核验走通 | 要验 `gen_ai.span.kind` 值域与 OTLP 细节 |
| **C. 端到端** | 栈 + Collector + 我方 backend/frontend | 要跑浏览器侧页面验收 |

路径 A 只需要 2C4G + swap，是性价比最高的第一步。

### Lighthouse 特有的坑

1. **`host.docker.internal` 在 Linux 不解析** —— compose 已加 `extra_hosts: host.docker.internal:host-gateway`（Docker 20.10+）。
2. **防火墙两层**：Lighthouse 有**独立防火墙**（不是 CVM 安全组），要手动放行 `3000`/`5001`；放行后还需 `DIFY_WEB_BIND=0.0.0.0`，否则容器仍只监听回环。
3. **控制台加载失败**：`CONSOLE_API_URL`/`APP_API_URL` 必须填**公网地址**，写 `127.0.0.1` 时浏览器访问不到。
4. **PG 别对全网开**：远程拉数据用 `DIFY_PG_BIND=0.0.0.0` + 防火墙**只放行你的出口 IP**；更稳的是把导出器也放 Lighthouse 上。
5. **优先用官方 compose 做基座**：本目录的 `docker-compose.dify.yml` 是**精简骨架**，缺 `plugin_daemon`/`sandbox`/`ssrf_proxy`，工具与插件类节点会失败。跑完整功能请用 Dify 官方 release 的 compose，再把 OTel 环境变量与 `initdb/` 叠加进去。

### 合规边界（务必守住）

这是**银行可观测**项目的载体，放到公网云上必须保持"纯 Demo"属性：

- 只用 `probe-test-token-not-a-real-credential` 这类**假凭据**，不得放真实客户数据、真实接口地址、真实凭据；
- 不得让这台机器回连行内生产网；
- 它产出的数据**不得**汇入生产平台。即：**只作本地/沙箱验证，不作生产链路的一环**。
- 仓库战略层的 G-SEC/G-SCAN/G-LICENSE 三门与"迁出"议题（`54`）**不受本 Demo 影响**——本 Demo 不构成任何迁出动作。

### 配置

```bash
# 只在新环境创建，不覆盖已有文件
umask 077
cp -n demo/credit-mall-dify/.env.lighthouse.example demo/credit-mall-dify/.env
# 编辑目标文件，填写公网入口和上面的两个随机值
docker compose --env-file demo/credit-mall-dify/.env -f demo/credit-mall-dify/docker-compose.dify.yml up -d
```

## 待实测项（D1，需实例）

- `messages` / `message_feedbacks` / `workflow_node_executions` / `workflow_runs` 的
  **确切列名**（回填 `dify_obs_exporter/schema_check.py` 并关掉 `PROVISIONAL`）。
- Dify OTel 实发 span 的属性键名（`gen_ai.span.kind` 值域、TTFT 属性形态 `RUN-004`）。
- `OTEL_*` 环境变量的确切键名（以实例为准）。


## WP-10.2 应用自检

在应用独立导出根使用 `python test/split/suite.py run A-dify`。依赖和应用资产清单见 test/split/A.json，需安装 pytest 与 PyYAML。原同仓适配器目录命令只执行平台检查。联合执行器须校验两端后另跑 joint.py --mall。真实实例、外部信号及授权回读单列。
