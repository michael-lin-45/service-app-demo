# FAST 可靠会话事件

直接构建 upstream 示例只能验证示例功能。验收可靠投递时，在仓库根准备专用副本。下面的 $private 是本次独占的空目录，放在仓库 demo 目录之外。

```powershell
$carrier = Join-Path $private 'demo/mobile-bank-jiuwen-java'
python -B scripts/observability/stage-fast-intent-reliable.py . $carrier
if ($LASTEXITCODE) { throw 'FAST stage failed' }
mvn.cmd -f "$carrier/upstream/fast-intent-versatile-routing-demo/pom.xml" "-Dmaven.repo.local=$private/m2" clean package
```

私有 Maven 库须预先准备与 FAST 示例 POM 匹配的依赖。脚本要求 $carrier 尚不存在，会复制两个示例及适配器。使用同一私有根下配套的 scripts/observability/run-jiuwen-java-carrier.ps1 和辅助脚本启动，核对实际 JAR 路径与摘要。启动器按自身路径定位仓库。WP-9 的 Workflow Bank 交付包不包含 FAST 示例。

普通请求在成功路径调用 completed。SSE 经 observeStream 转发，收到非空 answer 且正常完成才投递一次。中断、错误、取消或空回答不能计为成功。分别用独立会话核对余额、流结束、同一事件的 Outbox SENT、Inbox PROCESSED、TURN_COMPLETED 和授权会话回读。
