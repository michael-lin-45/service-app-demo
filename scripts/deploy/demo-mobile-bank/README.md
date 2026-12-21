# 手机银行 Demo 独立部署

在仓库根运行 `pwsh -File scripts/deploy/demo-mobile-bank/build-bank-demo-bundle.ps1 -StageOnly -OtelJavaAgent <已核验的外部Agent路径> -JiuwenMavenRepo <本轮源码重建后的 Maven 缓存>`。也可用 `-SpringJar`、`-JiuwenJar` 传入已验证的 Fat JAR。使用 `-SkipJavaBuild` 时按标准 target 路径精确取包，使用 `-UiOnly` 时仅生成两套子路径静态包及 SHA256 清单。省略 `-StageOnly` 可同时生成传输归档。默认在输出目录生成全新演示库，含 49 项产品目录。已审核的演示种子也可通过 `-AccountSeedDb` 显式提供。

目标机应具备 Java 17、Nginx、systemd、Bash、Python 3 和 curl。复制完整 stage 后，可先执行 `bash setup-bank-demo.sh --check` 校验依赖与制品。安装时执行 `sudo bash setup-bank-demo.sh`。首次安装后编辑 `/opt/mobile-bank-demo/config/bank-demo.env` 并重新运行安装器以渲染网关。随后运行 `sudo /opt/mobile-bank-demo/current/bin/bank-ctl.sh restart`。控制器独立体检两个银行后端和静态页面，停止操作保留共享 Nginx。

异机时以 `OBS_BACKEND_URL` 指向平台 Nginx 入口，Collector 的 HTTP 和 gRPC 端点分别通过 `OTEL_EXPORTER_OTLP_ENDPOINT` 与 `BANK_OTLP_GRPC_ENDPOINT` 设置。填写配套摄入凭据。银行网关只转发四条受控的 `/obs-api/` 请求。未配置平台时，银行网关的观测请求返回 503，银行路由仍可用。同机时使用回环平台地址，并用平台的 subpath 模式挂载 `/obs/`。银行 SQLite 与业务运行文件在 `/opt/mobile-bank-demo/data/`。

## 模型和交付输入

双栈的 11 个对话及编排角色统一使用 SenseNova。网关为 https://token.sensenova.cn，模型为 sensenova-6.8-flash-lite。网关地址不加 /v1。新装模板只填网关和模型，密钥由运行环境提供。已有部署需核对原 env 文件中 LLM_BASE_URL、LLM_MODEL_NAME 和凭据是否匹配；安装脚本保留原文件。开发环境使用 Spring 模块的 application.yml 与私有 config/application-local.yml，向量检索沿用独立的讯飞端点。不要把私有配置放进交付物。

业务 RAG 在 Spring 侧执行。使用 `bank-demo.env` 时填写 `RAG_EMBEDDING_API_KEY`，确认该凭据已开通向量与精排服务。精排默认复用向量凭据，也可单独提供 `RAG_RERANK_API_KEY`。模型 `RAG_RERANK_MODEL=xop3qwen8breranker`，完整地址 `RAG_RERANK_URL=https://maas-api.cn-huabei-1.xf-yun.com/v2/rerank`。开发环境对应 `models.rag-rerank`，见 [本地配置样例](../../../demo/mobile-bank-spring-ai/config/application-local.example.yml)。请勿将密钥写入版本库。

现有套件安装两套后端。Jiuwen 的理财推荐和产品知识依赖 Spring 共享接口，两者使用同一份客户与产品数据。两边独立上报 Trace。Jiuwen 根据共享接口返回的计时记录检索与精排，无需在 Jiuwen 侧再调用一次模型。

Jiuwen 购买由本进程调用 `scripts/wealth/FUND_PURCHASE/fund_purchase.py` 与 `scripts/wealth/db_helper.py`。Linux 启动器指定安装根与 python3，Windows 手工栈从银行清单核验这两个文件，复制到 Jiuwen 自己的运行目录。只给 Spring 复制技能会导致购买在选账户前失败。使用标准演示种子时，可在仓库根执行 `pwsh -File test/observability/Test-JiuwenPurchaseBundle.ps1 -StageRoot <stage绝对路径>`，检查缺件、摘要不符及独立目录的 HTF-WJ 查询。

银行导出无需平台目录。构建前用 scripts/split/contract.py bank 检查契约，交付时外部传入 Java Agent。独立入口按 [WP-8 说明](../../split/README.md) 运行，原工作树手工联调脚本由集成任务维护。

## WP-7 银行源码构建

先按 [SDK 与银行构建说明](../../../demo/mobile-bank-jiuwen-java/adapter/owned-sdk/wp7/README.md) 在独立 Maven 缓存执行完整构建。打包时用 -JiuwenMavenRepo 指向该缓存。使用自定义镜像时通过 MAVEN_ARGS 传入同一份 -s 设置，以便离线解析版本区间。源码模式离线重建银行模块，检查九个 SDK、三个银行模块和路由模板。预构建模式传 -SkipJavaBuild 与 -JiuwenJar，传入同一缓存即可校验 SDK 摘要，未传入缓存时仅检查模块版本、关键类和模板。构建机需要 Python 3.11+。旧版外置业务模块和上游全载体示例包会被拒绝。

## WP-6 迁移与联调

Spring 的 Maven、技能和路由均从 [银行模块](../../../demo/mobile-bank-spring-ai/README.md) 读取。先安装模块内的记忆组件，再从仓库根打包。仅下沉银行配置，平台显示模板与指标字典仍归平台。打包器仅复制所需运行脚本，私有 application-local.yml、真实数据库和开发目录不得随源码入包。旧根 target 不再作为候选。

本机手工栈使用 pwsh -File scripts/observability/restart-jiuwen-manual-stack.ps1 -WorkflowBank -Action preflight -CandidateManifest <清单路径>。通过后将 preflight 换成 start 或 restart。stop 按当前工作树的 PID、启动时间及路径校验归属。清单记录 sourceCommit、phoneCommit、仓内 phoneSource、toolsRoot、localInputRoot 和 artifacts。platform、spring、jiuwen、bankStage、modelConfig 提供 path 和 sha256，三套 UI 提供 path 和 files。localInputRoot 仅用于定位受控的 config/application-local.yml。缺少冻结输入时明确失败。新库须通过环境提供引导管理员，专用联调库显式开启演示种子。

同机多实例为每个工作树设置独立 OBS_STACK_PORT_OFFSET。启停时使用相同偏移，网关 upstream 与健康检查同步。标准栈另设 OBS_STACK_LOG_DIR、OBS_STACK_DATA_DIR。标准栈 -StartAgent 可配 -AgentJar、-AgentWorkingDirectory、-AgentLocalConfig。工作目录需包含银行 config、skills、scripts，账户与会话库只使用隔离副本。

源码构建 Workflow Bank 时，打包器按下沉后的相对路径将 Spring 模块的两份路由模板放入临时构建目录。源码和预构建两种模式均检查两套银行 JAR 的 prompts/l0-domain-rules.st 和 prompts/l1-intention-rules.st。缺失或与当前源码字节不一致时，须从同一版本重建对应银行包。
