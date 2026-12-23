# WP-7 · 从正式版本重建银行 SDK

只针对 Workflow Bank。准备 Java 17、Maven 3.9、Git、Python 3.11+ 和包含下表原始提交的三个本地 Git 仓库。仓库所在目录通过 `--repos` 指定，可使用普通克隆或只含相应发布提交的克隆。无需私有开发分支、历史银行包或开发机原有 Maven 缓存。

| 仓库目录 | 起点 | 保留差异的原因 |
| --- | --- | --- |
| agent-core-java | v0.1.18 | 采集真实模型请求、物理 HTTP 交换和用量 |
| agent-runtime-java | v0.1.5 | 业务结果、执行边界、结算等类型和接口 |
| agent-solution | v0.2.0 | 会话投递、调用归属、观测与流式输出适配 |

`sources.json` 固定上游提交、补丁 SHA256 和应用补丁后的 Git tree。构建器在新的临时目录中只读取上游 Git 对象，不检出或更改原仓库。临时目录通过 Git alternates 引用上游对象，应保留原仓库直到构建结束。补丁来自已验收的银行兼容分支，完整来源提交见 [WP-6 锁](../bank-java-solution020-1220/source.lock.json) 的 sources 段。该旧锁中的二进制交付清单不参与重建。仅保留银行运行所需的 SDK 模块及其 Maven 上游模块，未给未改动的类另建私有二进制基线。

WP-7.1 在上述银行补丁基础上修复了 Core 的 MCP 标准输入输出超时清理顺序。Windows 上若子进程一直不返回，读线程可能占用管道，此时先关闭读端会阻塞。现在先终止子进程并等待退出，再关读端。Core、Runtime 和 Solution 的本地兼容版本后缀统一为 `bank-compat-20261221-01`，银行模块为 `0.1.2-wp7.1`。上游的三枚发布提交保持原样。历史 WP-7 包请用原提交复现，新旧缓存不能混用。

WP-7.2 保留上述 MCP 修复，并在并行工具调度和启用超时的 Rail 调用中传递 OpenTelemetry Context。既有工具执行身份、重试序号和会话恢复逻辑保持不变。Core、Runtime、Solution 兼容版本后缀统一更新为 `bank-compat-20261222-01`，银行模块改为 `0.1.2-wp7.2`。重建时使用新的 Maven 目录，避免沿用旧依赖。

WP-7.3 将 [Runtime #277 的关流修复](https://gitcode.com/openJiuwen/agent-runtime-java/commit/65eb34b0cfae924f059ab368515f437c26d17301) 和所需的关闭重试移植到 v0.1.5。A2A 事件排空后若两次关闭都失败，向当前消费者发送本地关闭事件，保留等待输入或已取消状态。事件未排空时仍保留队列。银行原有结算接口保持不变。Core 保留 WP-7.2 的 `bank-compat-20261222-01`，Runtime 和依赖它的 Solution 使用 `bank-compat-20261223-01`，银行模块为 `0.1.2-wp7.3`。

从本仓根目录的 PowerShell 7 运行。下例中的输出根目录每次使用新的空目录。仓库根目录名称与上表一致。

~~~powershell
$adapter = 'demo/mobile-bank-jiuwen-java/adapter'
$sdk = "$adapter/owned-sdk/wp7"
$work = Join-Path $env:TEMP ("bank-build-" + [guid]::NewGuid())
$m2 = "$work/m2"
python "$sdk/build.py" --repos D:/GitHub --output "$work/sdk" --m2 $m2
if ($LASTEXITCODE) { throw 'SDK build failed' }
mvn.cmd -B -ntp "-Dmaven.repo.local=$m2" -f "$adapter/pom.xml" clean package
if ($LASTEXITCODE) { throw 'Bank build failed' }
$revision = ([xml][IO.File]::ReadAllText((Resolve-Path "$adapter/pom.xml"))).project.properties.revision
python "$sdk/verify.py" "$adapter/workflow-bank/target/workflow-bank-$revision.jar" --sdk-receipt "$m2/wp7-sdk.json" --reactor $adapter
if ($LASTEXITCODE) { throw 'Bank artifact mismatch' }
~~~

可在构建器加 `--settings <settings.xml>`，银行命令同步加 `-s <settings.xml>`。镜像仅需提供第三方库及插件。禁止预置 com.bankdemo、com.openjiuwen 或配置第二个本地依赖库。构建器默认只安装 SDK 生产件，`--test-sdk` 另跑上游测试。银行测试独立执行。会话归属的 Redis 测试通过 `-Dfeat037.redis.executable=<绝对路径>` 启用，独立端口、临时目录，含 AOF 恢复。

`wp7-sdk.json` 记录本次源锁与 SDK 制品摘要。验收须同时指定 `--sdk-receipt` 与 `--reactor`，对比九个 SDK 和三个业务模块实际入包字节。未提供这两个参数时只核对依赖集合、名称与关键类。旧版银行 JAR 不能通过。保留清单和锁，勿将本机缓存当成源码交付。

## 本地开发与 SDK 自测范围

在同一个 PowerShell 会话中，用上面的 `$m2` 运行 `pwsh -NoProfile -File scripts/dev/start-all-mvn.ps1 -Only jiuwen -JiuwenMavenRepo $m2 -BuildOnly -Clean` 可离线重建并核对入包依赖，既不停止也不启动服务。也可用 `JIUWEN_MAVEN_REPO` 传入同一目录。使用自定义镜像时，开发入口需要通过 `MAVEN_ARGS` 传入同一份 settings，SDK 构建器则要求清除该环境变量并显式传 `--settings`。Spring 和共享 RAG 从 `demo/mobile-bank-spring-ai` 构建，需先在各自使用的缓存安装 memory starter。开发入口默认使用 `demo/mobile-bank-ui`，可显式设置 UI_DIR。

`--test-sdk` 打开以下三个 Maven 构建默认选中的测试。范围是应用银行补丁后的代码，不能据此宣称官方三个仓库的全部模块都已通过。

| 工程 | Maven 选择范围 |
| --- | --- |
| Core | `core/pom.xml`，其默认配置排除 `system-test`、`perftest` |
| Runtime | `-pl :agent-service-app,:agent-service-adapters-agentcore -am` |
| Solution | `-pl :agent-service-adapters-agentcore-ext -am` |

在 Windows 上，Core 的 MCP 自测探测和启动同一 Python 解释器。构建器只在临时测试副本核对文件摘要后，把两个无扩展名的 python3 参数换成当前 Python 的绝对路径。不会修改发布仓、生产类、断言或超时。默认跳过 SDK 测试时不会写入此适配。正式版本变动时应重新检查该夹具。

并发用例需要多个任务同时到达屏障，流式取消用例还要有工作线程执行取消操作。若人为限制了 JVM 可用 CPU，可在隔离测试进程的 `JAVA_TOOL_OPTIONS` 中设置 `-Djava.util.concurrent.ForkJoinPool.common.parallelism=8`。不要向预览服务或系统环境写入测试选项。任一 Maven 工程失败都会中止后续工程，不生成完整 SDK 回执。

若官方升级后移除了接口差异，应逐项移除补丁、重算源锁、重跑构建和双栈回归。不可将带扩展的产物发布到上游原版坐标。
