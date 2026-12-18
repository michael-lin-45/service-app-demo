# 手机银行 Demo 独立部署

在仓库根运行 `pwsh -File scripts/deploy/demo-mobile-bank/build-bank-demo-bundle.ps1 -StageOnly -JiuwenMavenRepo <私有 Maven 仓>`。也可用 `-SpringJar`、`-JiuwenJar` 传入已验证的 Fat JAR。使用 `-SkipJavaBuild` 时按标准 target 路径精确取包，使用 `-UiOnly` 时仅生成两套子路径静态包及 SHA256 清单。省略 `-StageOnly` 可同时生成传输归档。业务账户种子可通过 `-AccountSeedDb` 显式提供。

目标机应具备 Java 17、Nginx、systemd、Bash、Python 3 和 curl。复制完整 stage 后，可先执行 `bash setup-bank-demo.sh --check` 校验依赖与制品。安装时执行 `sudo bash setup-bank-demo.sh`。首次安装后编辑 `/opt/mobile-bank-demo/config/bank-demo.env` 并重新运行安装器以渲染网关。随后运行 `sudo /opt/mobile-bank-demo/current/bin/bank-ctl.sh restart`。控制器独立体检两个银行后端和静态页面，停止操作保留共享 Nginx。

异机时以 `OBS_BACKEND_URL` 指向平台 Nginx 入口，Collector 的 HTTP 和 gRPC 端点分别通过 `OTEL_EXPORTER_OTLP_ENDPOINT` 与 `BANK_OTLP_GRPC_ENDPOINT` 设置。填写配套摄入凭据。银行网关只转发四条受控的 `/obs-api/` 请求。未配置平台时，银行网关的观测请求返回 503，银行路由仍可用。同机时使用回环平台地址，并用平台的 subpath 模式挂载 `/obs/`。银行 SQLite 与业务运行文件在 `/opt/mobile-bank-demo/data/`。
