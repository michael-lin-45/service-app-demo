# 手机银行 AI 与可观测 Demo

仓库根是手机银行对话应用（Spring Boot，本机 `8080`）。`observability/` 是可观测平台：后端、前端，以及 Collector / Prometheus 的配置。Git 只保存源码和可提交的配置。数据库、模型密钥、接入令牌、Collector / Java Agent / Prometheus 二进制都不在仓库里。克隆完成后按下面的顺序准备，再用脚本把这一套拉起来。

本文件只覆盖这条日常联调栈。Jiuwen 高码多进程银行载体是另一条启动路径，见文末。

## 环境

| 依赖 | 要求 |
|---|---|
| JDK | 17。两个 Maven 工程的 `java.version` 都是 17 |
| Maven | 不用单独装。仓库自带 `mvnw.cmd`，第一次运行会拉取 Maven 3.9.15 |
| Node.js | 20.19 或 22.12 及以上。前端锁文件里有依赖声明了这个范围 |
| PowerShell | 7（`pwsh`）。栈脚本按 pwsh 写 |
| Redis | 本机 `6379`，逻辑库 `6`。脚本不负责安装或启动 Redis。它只做指标热缓存，权威数据在 H2 文件库 |
| 网络 | 第一次 `mvnw` / `npm ci` 需要能访问 Maven Central 和 npm |

## 克隆之后要补的东西

在仓库根执行。路径都相对仓库根。

### 1. 三个本机二进制，放到 `observability\`

这些文件被 `.gitignore` 排除，换机器必须自己放好。启动脚本按下面的路径查找，名字和目录名不能改。

| 放到 | 是什么 | 缺了会怎样 |
|---|---|---|
| `observability\otelcol-contrib.exe` | OpenTelemetry Collector Contrib。配置目录 `observability\otel-collector\` 写明本仓用过的版本是 0.156.0 | Collector 被跳过，手机银行的 trace / metric / log 到不了后端 |
| `observability\opentelemetry-javaagent.jar` | OpenTelemetry Java Agent 2.x。启动参数按 2.x 的 HTTP protobuf 写死，导出到 Collector 的 `4318`。一次云端运行日志里出现过 2.28.1，那是那台机器的版本，仓库没有锁这份 jar 的校验和 | 手机银行进程仍可能起来，但没有自动插桩 |
| `observability\prometheus-3.14.0.windows-386\` | Prometheus 3.14.0 的 Windows 386 发行目录，**整个解压目录都要放进来** | 脚本找不到 `prometheus.exe`，Prometheus 被跳过 |

Prometheus 要整个文件夹，原因有三条：

- 脚本写死了 `observability\prometheus-3.14.0.windows-386\prometheus.exe`。只拷一个 exe、或改成 amd64 目录名，都会被当成“二进制不存在”。
- 同目录里的 `promtool.exe` 给 `tools\verify-observability.ps1` 用。
- 官方 zip 里的 `consoles\`、`console_libraries\`、许可证一并留下。不要只挑 exe。

发行包自带的 `prometheus.yml` **不是**本仓库在用的配置。脚本传的是 `observability\prometheus\prometheus.yml`。不要用发行包里的 yml 覆盖仓库这份。

官方发行页：

- Collector Contrib 0.156.0：<https://github.com/open-telemetry/opentelemetry-collector-releases/releases/tag/v0.156.0>  
  取 Windows amd64 包，把里面的 `otelcol-contrib.exe` 放到 `observability\` 根上，不要放进 `otel-collector\` 子目录。
- Java Agent 2.x：<https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases>  
  资产名是 `opentelemetry-javaagent.jar`。
- Prometheus 3.14.0：<https://github.com/prometheus/prometheus/releases/tag/v3.14.0>  
  资产名是 `prometheus-3.14.0.windows-386.zip`。解压后的目录原样放到 `observability\` 下。

这是 32 位 Prometheus，和脚本里的目录名一致。64 位 Windows 上可以跑，但不要改成 amd64 包再靠改名蒙混，除非同时改启动脚本里的路径。

### 2. 数据目录：自动生成，不需关注

仓库里没有 `dada` 目录。下面三处都是运行时自动生成的产物，不需要从旧环境拷贝。

| 目录 | 谁写的 | 克隆后怎么处理 |
|---|---|---|
| `data\`（仓库根） | 旧的相对路径残留。现行启动脚本不使用它 | 不用拷，也不用预建 |
| `observability\data\` | Prometheus 的本地 TSDB。脚本的工作目录是 `observability\`，默认就把时序写到这里 | 第一次启动自己生成。拷旧库会带上别人的指标历史 |
| `observability\backend\data\` | 可观测后端的 H2 文件库，文件名是 `observability.mv.db`（另有 trace 库等） | 库文件不用拷。第一次启动时 `SchemaInitializer` 会执行 `schema.sql` 建表 |

这个目录里**唯一要自己先放的文件**是接入令牌，见下一节。令牌和库都在 `observability\backend\data\` 下，所以这个目录要存在，但里面不该有从别处复制来的 `*.mv.db`。

### 3. 接入令牌（启动前必须有）

共享栈读 `observability\backend\data\obs-ingest-token.txt`。文件不在 Git 里。内容是一行可见 ASCII，长度 32 到 512，不能有空格或换行。下面这条会在本机生成 64 位十六进制，值不要提交、不要写进 README：

```powershell
New-Item -ItemType Directory -Force -Path observability\backend\data | Out-Null
$bytes = New-Object byte[] 32
[System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
[Convert]::ToHexString($bytes).ToLowerInvariant() |
  Set-Content -NoNewline -Encoding ascii observability\backend\data\obs-ingest-token.txt
```

业务采集默认 `OBS_INGEST_SYSTEMS=ALL`，覆盖所有框架/系统；未设置或空值同样为 ALL。带完整 OTLP resource `system_key`、`producer.id`、`service.name` 的新来源会在现有目录自动登记，保留已有管理员映射，身份缺失或冲突不会归到银行。平台用户的可读系统权限和指标公式资格分别沿用其原合同。仅需隔离收窄某个接收实例时，才设置显式名单，例如 `OBS_INGEST_SYSTEMS=mobile-bank-jiuwen-java`。采集接口 `401` 查与目标实例匹配的令牌；`403` 再查该实例是否选择了显式受限模式。详情见 [平台采集范围](observability/backend/README.md#业务来源范围与首次登记)与 [Jiuwen 启动说明](demo/mobile-bank-jiuwen-java/README.md#workflow-bank-接入令牌)。

令牌文件缺失时，`restart-observability-stack.ps1` 在停任何进程之前就失败。

### 4. 第一次的管理员账号

H2 里还没有用户时，后端拒绝启动，除非当前进程环境里有：

- `OBS_BOOTSTRAP_ADMIN_USERNAME`：小写字母、数字以及 `._@-`，最长 64
- `OBS_BOOTSTRAP_ADMIN_PASSWORD`：12 到 128 位，且不能等于用户名

只在**空库第一次启动**时需要。用户表里已经有人之后，这两项可以不设。把它们留在启动那个窗口的环境变量里，不要写进 yml，不要提交。

```powershell
$env:OBS_BOOTSTRAP_ADMIN_USERNAME = 'admin'
$env:OBS_BOOTSTRAP_ADMIN_PASSWORD = '<至少 12 位，且不同于用户名>'
```

### 5. 前端依赖

`observability\frontend\node_modules\` 不入库。启动脚本直接跑 `node_modules\vite\bin\vite.js`，所以要先装：

```powershell
npm ci --prefix observability/frontend
```

手机银行前端由独立 `mobile-ai-bank-ui` 仓的 `dev-obs` 分支维护。本机目录是 `D:/GitHub/mobile-ai-bank-ui`。
在该目录运行 `npm ci` 安装依赖，使用 `npm run dev` 启动或 `npm run build` 生成 `dist/`。
Vite 默认转发至本机 8080，
可用 `VITE_BACKEND_HOST`、`VITE_BACKEND_PORT` 与 `VITE_API_PATH` 指定后端。
页面的语言选项随聊天请求发送 locale，Spring AI 手机银行后端按该语言处理可见回复与卡片。
切到 Jiuwen 高码网关时，后端业务回复仍以该网关和运行时所提供的内容为准。

可用 `python scripts/deploy/deploy-ui.py --plan-only` 在本机检查独立 UI 仓 `dist/` 的文件及哈希。
`--dist` 可指定已验证的其他制品目录。`--dry-run` 会实际上传并校验远端临时目录。

### 6. 大模型配置

手机银行 Agent 的模型配置分两层。

`src\main\resources\application.yml` **在 Git 里**。它声明各槽的默认 `base-url`、`model`，以及空的 `api-key`（形如 `${DOMAIN_API_KEY:}`）。这里不要填真实密钥。它还写了：

```yaml
spring.config.import: "optional:file:./config/application-local.yml"
```

这条按**进程工作目录**去找本地文件。栈脚本把 Agent 的工作目录设成仓库根，所以会读到仓库根的 `config\application-local.yml`。换一个目录手动 `java -jar`，这条导入就会落空。

`config\application-local.yml` **不在 Git 里**。仓库里有模板 `config\application-local.example.yml`。复制后只改本机这份：

```powershell
Copy-Item config\application-local.example.yml config\application-local.yml
```

然后把 10 个槽的 `YOUR_API_KEY_HERE` 换成真实 key：`domain`、`context`、`intent`、`param-extract`、`chat`、`wealth-interpret`、`wealth-purchase`、`orch-planner`、`orch`、`decompose`。`rag-embedding` 默认继承理财解读那个槽，模板里不用单独写。

同一槽还有两个可选键，默认保持注释，需要换地址或换模型时再打开：

- `base-url`：不要带 `/v1`。客户端自己拼 `/v1/chat/completions`，写重了会 404。
- `model`：不写就继续用 `application.yml` 里的默认模型名。

优先级是：环境变量（例如 `DOMAIN_API_KEY`、`DOMAIN_BASE_URL`、`DOMAIN_MODEL`）高于 `application-local.yml`，再高于 `application.yml`。日常改 key、改某一槽的地址或模型名，只改 `config\application-local.yml`。不要把 key 写回 `application.yml`。

没有这份本地文件、环境变量里也没有 key 时，Agent 会在要凭据的地方失败。可观测后端和前端不读这个文件。

## 启动、停止、重启

脚本已经在仓库里，克隆后不用再拷：

```powershell
pwsh -File observability\scripts\restart-observability-stack.ps1
```

它做的事是：先核对接入令牌，再停掉本栈，再全部拉起。拉起的是这五个组件：

1. 可观测后端（API `9090`，健康检查 `9092`）
2. Collector（健康检查 `13133`，OTLP `4317` 与 `4318`）
3. Prometheus（`9091`）
4. 仓库根的手机银行 Agent（`8080`）
5. 可观测前端（`8765`）

冷启动时后端就绪窗口是 240 秒，Agent 是 300 秒。第一次还要下载 Maven 依赖，会更久。

只停、只起：

```powershell
pwsh -File observability\scripts\stop-observability-stack.ps1
pwsh -File observability\scripts\start-observability-stack.ps1
```

`restart` 忽略“只重启某一个组件”的参数，始终是全栈。要单独拉一个组件，直接对 `start-observability-stack.ps1` 使用 `-Component`。

起来之后：

| 入口 | 地址 |
|---|---|
| 可观测界面 | <http://127.0.0.1:8765/> |
| 可观测 API | <http://127.0.0.1:9090> |
| 可观测健康检查 | <http://127.0.0.1:9092/actuator/health> |
| 手机银行 Agent | <http://127.0.0.1:8080/actuator/health> |
| 对话 | `POST /api/bank/chat?sessionId=...` |
| Prometheus 就绪 | <http://127.0.0.1:9091/-/ready> |
| Collector 健康 | <http://127.0.0.1:13133/health> |

界面登录用上面准备的管理员账号。首次登录会要求改密码。


## Jiuwen 高码载体

`demo\mobile-bank-jiuwen-java\` 是另一套银行业务运行时，不由上面的 restart 脚本启动。它同样依赖已经放好的 `observability\otelcol-contrib.exe`，另外还有自己的构建和令牌约定。入口说明在 `demo\mobile-bank-jiuwen-java\README.md`，手工栈脚本是 `scripts\observability\restart-jiuwen-manual-stack.ps1`。

## 再往下读

- 可观测栈脚本目录：`observability\scripts\`
- Collector 版本与配置：`observability\otel-collector\README.md`
- Prometheus 在本方案里的位置：`observability\prometheus\README.md`（热层，不是审计权威库）
- 可观测后端接收入口：`observability\backend\README.md`
- 给后续开发任务用的仓库约定：`AGENTS.md`
