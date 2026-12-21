# 手机银行 AI 与可观测 Demo

本仓库提供手机银行 AI 助手和一套可接入多个业务系统的 Agent 可观测平台。手机银行可使用 Spring AI 或 OpenJiuwen Java 运行时。两个运行时分别上报数据，可以在同一观测平台按系统和时间窗口查看。

## 1. 系统主体功能

| 组件 | 功能与代码入口 |
| --- | --- |
| 手机银行前端 | 对话、账户与业务卡片、办理确认及中英文界面。开发与打包默认使用[仓内手机银行前端](demo/mobile-bank-ui/README.md)。 |
| 手机银行业务后端 | 支持账户与余额查询、交易查询、模拟转账，以及理财推荐、解读和购买演示。支持多轮追问、确认与取消。Spring AI 后端在 [Spring AI 子工程](demo/mobile-bank-spring-ai/README.md)，OpenJiuwen Java 后端有独立的 [运行入口](demo/mobile-bank-jiuwen-java/README.md)。不同运行时的场景覆盖以各自入口和验收记录为准。 |
| 可观测平台 | 提供会话回放、Trace 树和瀑布、日志、调用与 Token 用量、指标目录及趋势、告警和可配置的 AI 洞察。后台支持用户角色和系统级可见范围。见 [平台后端](observability/backend/README.md) 和 [平台前端](observability/frontend/)。 |
| 遥测采集与查询 | 银行服务将 Trace、日志、指标和会话事件发往观测平台。Collector 负责接收和转发，Prometheus 提供热指标查询，H2 存储平台账号、会话、Trace 和指标事实。见 [Collector](observability/otel-collector/README.md) 和 [Prometheus](observability/prometheus/README.md)。 |

银行操作使用演示数据。标准 Windows 联调栈默认运行 Spring AI 银行后端和观测平台，手机银行前端在 `demo/mobile-bank-ui` 单独启动。Jiuwen 银行从[固定版本源码构建](demo/mobile-bank-jiuwen-java/adapter/owned-sdk/wp7/README.md)。

## 2. 部署与使用

| 目标 | 从这里开始 |
| --- | --- |
| Windows 本机部署 | [Windows 部署指南](docs/guides/local-deployment.md)。 |
| Linux 或 macOS 本机部署 | [Linux 与 macOS 部署指南](docs/guides/linux-macos-deployment.md)，包含系统依赖、H2、账号、采集令牌、Prometheus 和逐组件启动。 |
| 已有平台，领取登录账号或接入新来源 | [平台接入与联调](observability/backend/README.md#本机平台接入与联调)。 |
| 联调 OpenJiuwen Java 银行 | [Jiuwen 部署路径](docs/guides/local-deployment.md#jiuwen-java-路径)。 |
| 构建部署制品 | [JAR、网页制品和反向代理](docs/guides/local-deployment.md#构建部署制品)。 |

标准入口为手机银行页面 <http://127.0.0.1:5173/>、观测页面 <http://127.0.0.1:8765/>。观测平台管理员账号在首次启动时创建，银行演示客户由银行应用配置。

## 3. 接入令牌（启动前必须有）

新平台初始化与已有平台凭据取用见 [Windows 接入令牌](docs/guides/local-deployment.md#接入令牌) 或 [Linux 与 macOS 数据预处理](docs/guides/linux-macos-deployment.md#2-构建与数据预处理)。
