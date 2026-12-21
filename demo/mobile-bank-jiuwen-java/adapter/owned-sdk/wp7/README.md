# WP-7 · 从正式版本重建银行 SDK

只针对 Workflow Bank。准备 Java 17、Maven 3.9、Git、Python 3.11+ 和包含下表原始提交的三个本地 Git 仓库。仓库所在目录通过 `--repos` 指定，可使用普通克隆或只含相应发布提交的克隆。无需私有开发分支、历史银行包或开发机原有 Maven 缓存。

| 仓库目录 | 起点 | 保留差异的原因 |
| --- | --- | --- |
| agent-core-java | v0.1.18 | 采集真实模型请求、物理 HTTP 交换和用量 |
| agent-runtime-java | v0.1.5 | 业务结果、执行边界、结算等类型和接口 |
| agent-solution | v0.2.0 | 会话投递、调用归属、观测与流式输出适配 |

`sources.json` 固定上游提交、补丁 SHA256 和应用补丁后的 Git tree。构建器在新的临时目录中只读取上游 Git 对象，不检出或更改原仓库。临时目录通过 Git alternates 引用上游对象，应保留原仓库直到构建结束。补丁来自已验收的银行兼容分支，完整来源提交见 [WP-6 锁](../bank-java-solution020-1220/source.lock.json) 的 sources 段。该旧锁中的二进制交付清单不参与重建。仅保留银行运行所需的 SDK 模块及其 Maven 上游模块，未给未改动的类另建私有二进制基线。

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
python "$sdk/verify.py" "$adapter/workflow-bank/target/workflow-bank-0.1.2-wp7.jar" --sdk-receipt "$m2/wp7-sdk.json" --reactor $adapter
if ($LASTEXITCODE) { throw 'Bank artifact mismatch' }
~~~

可在构建器加 `--settings <settings.xml>`，银行命令同步加 `-s <settings.xml>`。镜像仅需提供第三方库及插件。禁止预置 com.bankdemo、com.openjiuwen 或配置第二个本地依赖库。构建器默认只安装 SDK 生产件，`--test-sdk` 另跑上游测试。银行测试独立执行。会话归属的 Redis 测试通过 `-Dfeat037.redis.executable=<绝对路径>` 启用，独立端口、临时目录，含 AOF 恢复。

`wp7-sdk.json` 记录本次源锁与 SDK 制品摘要。验收须同时指定 `--sdk-receipt` 与 `--reactor`，对比九个 SDK 和三个业务模块实际入包字节。未提供这两个参数时只核对依赖集合、名称与关键类。旧版银行 JAR 不能通过。保留清单和锁，勿将本机缓存当成源码交付。

若官方升级后移除了接口差异，应逐项移除补丁、重算源锁、重跑构建和双栈回归。不可将带扩展的产物发布到上游原版坐标。
