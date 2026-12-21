# 手机银行 Demo 独立部署

在仓库根用 PowerShell 7 构建，`-Mode` 可选 `spring`、`jiuwen` 或 `dual`，默认 `dual`。下面的命令使用已构建好的银行 JAR。将 `$agent` 指向已核验的 OpenTelemetry Java Agent 文件。

```powershell
$build = './scripts/deploy/demo-mobile-bank/build-bank-demo-bundle.ps1'
& $build -Mode spring -SkipJavaBuild -OtelJavaAgent $agent -OutputRoot tmp/run/release/spring
& $build -Mode jiuwen -SkipJavaBuild -OutputRoot tmp/run/release/jiuwen
& $build -Mode dual   -SkipJavaBuild -OtelJavaAgent $agent -OutputRoot tmp/run/release/dual
python -B -X utf8 test/observability/spl_wp9_modes.py tmp/run/release
```

| 模式 | 银行后端 | 网关入口 | 账户请求 |
| --- | --- | --- | --- |
| spring | spring-bank.jar 和 Java Agent | /spring/ | 固定走 Spring |
| jiuwen | workflow-bank.jar | /jiuwen/ | 固定走 Jiuwen |
| dual | 上述两个进程 | /spring/ 和 /jiuwen/ | 按页面来源路由，默认 Spring |

每次使用新的输出目录。完整交付物为 `stage/` 和 `mobile-bank-demo.tar.gz`。加 `-StageOnly` 跳过归档，加 `-UiOnly` 仅生成所选页面和摘要。单栈包只安装对应的银行服务、页面和启动脚本。双栈复用同样的两个 JAR。可观测平台另行部署。Docker 镜像留至部署阶段。

未指定 `-AccountSeedDb` 时构建新的 49 项产品演示库。5 个演示客户均保留初始未评估状态，不预填问卷，不补写既有账户库。两栈仅在模拟购买路径使用 `get_demo_customer` 和 `get_sale_facts`，保留客户资格、产品可售、金额、账户、余额、确认与模拟授权检查。产品风险等级继续展示，客户风险问卷及适当性匹配不参与演示购买。升级时同时部署 Java 包和购买脚本。

目标机应具备 Java 17、Nginx、systemd、Bash、Python 3 和 curl。复制完整 stage 后，可先执行 `bash setup-bank-demo.sh --check` 校验依赖与制品。安装时执行 `sudo bash setup-bank-demo.sh`。首次安装后编辑 `/opt/mobile-bank-demo/config/bank-demo.env` 并重新运行安装器以渲染网关。随后运行 `sudo /opt/mobile-bank-demo/current/bin/bank-ctl.sh restart`。控制器只检查本次安装的银行后端和静态页面，停止操作保留共享 Nginx。

异机时以 `OBS_BACKEND_URL` 指向平台 Nginx 入口，Collector 的 HTTP 和 gRPC 端点分别通过 `OTEL_EXPORTER_OTLP_ENDPOINT` 与 `BANK_OTLP_GRPC_ENDPOINT` 设置。填写配套摄入凭据。银行网关只转发四条受控的 `/obs-api/` 请求。未配置平台时，银行网关的观测请求返回 503，银行路由仍可用。同机时使用回环平台地址，并用平台的 subpath 模式挂载 `/obs/`。银行 SQLite 与业务运行文件在 `/opt/mobile-bank-demo/data/`。

## 首次安装的 Demo

用 `sudoedit /opt/mobile-bank-demo/config/bank-demo.env` 修改目标机安装的文件。保留属主、组和 `0640` 权限。两个栈共用以下规则，切换运行模式或升级时保留现有配置。不要把环境文件放回发布包或 Git。

| 场景 | 设置 |
|---|---|
| 单独演示银行 | 检查 `LLM_BASE_URL`、`LLM_MODEL_NAME`，自行填写 `LLM_API_KEY`。不接平台时将 `OBS_BACKEND_URL` 和 `OBS_INGEST_TOKEN` 同时留空。 |
| 同时演示可观测平台 | 配置 `OBS_BACKEND_URL`，将平台 `/opt/observability/config/obs.env` 的 `OBS_INGEST_TOKEN` 通过受控方式填入同名字段。按本页说明配置 Collector 地址及所启用模块的签名密钥。 |
| 浏览器登录可观测 UI | 在平台初次安装时单独设置管理员。银行端不填平台登录密码、管理端密码和自动化验收账号。 |

按上文重新渲染网关并重启后，执行 `sudo /opt/mobile-bank-demo/current/bin/bank-ctl.sh verify`。发送一笔查询。已接入平台时，用同一时间窗口和系统标识核对会话或 Trace。只有页面能登录不足以确认采集成功。采集返回 401 时，先核对令牌是否配对，勿用 UI 密码替换。

## Spring 私有配置边界

启动器从 current/config/bank-routing-registry.yml 加载随包路由。存在 /opt/mobile-bank-demo/config/application-local.yml 时，单独导入该文件。不要把 /opt/mobile-bank-demo/config/ 整个目录追加到 spring.config.additional-location，否则同目录的 application.yml 也会参与加载，格式错误可令服务在配置准备阶段退出。发布包不携带私有配置。升级验证时分别测试文件缺省、显式覆盖和同目录存在无关文件的场景。

## 已有实例升级与重启

两栈从 current/demo-customer.sqlite 读取随版本交付的理财目录。账户和交易继续使用 data/sqlite/demo-customer.sqlite。升级时保留旧账户库，勿用新种子覆盖。即使旧库没有目录表，也应能从新包加载产品。回滚版本时一并核对目录版本。

Jiuwen 每次启动在 data/jiuwen-bank 下独占新建 trace-sender.XXXXXXXX 目录。目录名作为运行标识，目录内写 trace-sender.jsonl。旧日志留作排查，启动时不清空，也不自动重放。手工启动时同样要使用新的运行标识和文件路径。

门户模板默认链接 /obs/，需要同源代理挂载该路径。平台独立部署时通过 render-bank.py 渲染实际地址。两栈按 bank-demo.env.example 各自配置交互和客户端时序的签名标识及密钥，并按系统和生产者在平台登记。

## 模型和交付输入

双栈的 11 个对话及编排角色统一使用 SenseNova。网关为 https://token.sensenova.cn，模型为 sensenova-6.8-flash-lite。网关地址不加 /v1。新装模板只填网关和模型，密钥由运行环境提供。已有部署需核对原 env 文件中 LLM_BASE_URL、LLM_MODEL_NAME 和凭据是否匹配；安装脚本保留原文件。开发环境使用 Spring 模块的 application.yml 与私有 config/application-local.yml，向量检索沿用独立的讯飞端点。不要把私有配置放进交付物。

两套后端各自建立内存索引，按请求在本进程内调用讯飞向量与精排服务。使用 `bank-demo.env` 时填写 `RAG_EMBEDDING_API_KEY`，确认该凭据已开通向量与精排服务。精排默认复用向量凭据，也可单独提供 `RAG_RERANK_API_KEY`。模型 `RAG_RERANK_MODEL=xop3qwen8breranker`，完整地址 `RAG_RERANK_URL=https://maas-api.cn-huabei-1.xf-yun.com/v2/rerank`。开发环境对应 `models.rag-rerank`，见 [本地配置样例](../../../demo/mobile-bank-spring-ai/config/application-local.example.yml)。请勿将密钥写入版本库。

[产品公共源码](../../../demo/shared/bank-products) 可独立执行 `mvn test`。两套后端编译相同的目录读取、推荐筛选、证据和精排逻辑。Jiuwen 安装脚本开启 `workflow.bank.products.local=true`，不要求 Spring 进程、共享接口地址或共享令牌。双栈共用演示 SQLite，索引、Trace 和检索耗时各自独立。冷启动建库未完成或模型调用失败时使用结构化目录兜底，不产生虚假的精排成功计时。

Jiuwen 购买由本进程调用 `scripts/wealth/FUND_PURCHASE/fund_purchase.py` 与 `scripts/wealth/db_helper.py`。Linux 启动器指定安装根与 python3，Windows 手工栈从银行清单核验这两个文件，复制到 Jiuwen 自己的运行目录。只给 Spring 复制技能会导致购买在选账户前失败。使用标准演示种子时，可在仓库根执行 `pwsh -File test/observability/Test-JiuwenPurchaseBundle.ps1 -StageRoot <stage绝对路径>`，检查缺件、摘要不符及独立目录的 HTF-WJ 查询。

银行导出无需平台目录。构建前用 scripts/split/contract.py bank 检查契约，含 Spring 的交付包需外部传入 Java Agent。独立入口按 [WP-8 说明](../../split/README.md) 运行，原工作树手工联调脚本由集成任务维护。

## WP-7 银行源码构建

含 Jiuwen 的源码构建先按 [SDK 与银行构建说明](../../../demo/mobile-bank-jiuwen-java/adapter/owned-sdk/wp7/README.md) 在独立 Maven 缓存执行完整构建。打包时用 -JiuwenMavenRepo 指向该缓存。使用自定义镜像时通过 MAVEN_ARGS 传入同一份 -s 设置，以便离线解析版本区间。源码模式离线重建银行模块，检查九个 SDK、三个银行模块和路由模板。预构建模式传 -SkipJavaBuild 与 -JiuwenJar，传入同一缓存即可校验 SDK 摘要，未传入缓存时仅检查模块版本、关键类和模板。构建机需要 Python 3.11+。旧版外置业务模块和上游全载体示例包会被拒绝。

## WP-6 迁移与联调

Spring 的 Maven、技能和路由均从 [银行模块](../../../demo/mobile-bank-spring-ai/README.md) 读取。先安装模块内的记忆组件，再从仓库根打包。仅下沉银行配置，平台显示模板与指标字典仍归平台。打包器仅复制所需运行脚本，私有 application-local.yml、真实数据库和开发目录不得随源码入包。旧根 target 不再作为候选。

本机 Windows 候选清单联调入口仍用于双栈。三种安装模式使用上面的打包器。手工栈使用 pwsh -File scripts/observability/restart-jiuwen-manual-stack.ps1 -WorkflowBank -Action preflight -CandidateManifest <清单路径>。通过后将 preflight 换成 start 或 restart。stop 按当前工作树的 PID、启动时间及路径校验归属。清单记录 sourceCommit、phoneCommit、仓内 phoneSource、toolsRoot、localInputRoot 和 artifacts。platform、spring、jiuwen、bankStage、modelConfig 提供 path 和 sha256，三套 UI 提供 path 和 files。localInputRoot 仅用于定位受控的 config/application-local.yml。缺少冻结输入时明确失败。新库须通过环境提供引导管理员，专用联调库显式开启演示种子。

同机多实例为每个工作树设置独立 OBS_STACK_PORT_OFFSET。启停时使用相同偏移，网关 upstream 与健康检查同步。标准栈另设 OBS_STACK_LOG_DIR、OBS_STACK_DATA_DIR。标准栈 -StartAgent 可配 -AgentJar、-AgentWorkingDirectory、-AgentLocalConfig。工作目录需包含银行 config、skills、scripts，账户与会话库只使用隔离副本。

源码构建 Workflow Bank 时，打包器按下沉后的相对路径将 Spring 模块的两份路由模板放入临时构建目录。源码和预构建两种模式均检查所选银行 JAR 的 prompts/l0-domain-rules.st 和 prompts/l1-intention-rules.st。缺失或与当前源码字节不一致时，须从同一版本重建对应银行包。
