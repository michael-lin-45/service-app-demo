# 兼容线测试判据补正（不是上游生产代码补丁）

原封上游测试的运行结果必须保留；本覆盖件不放进 `upstream/`，只应用于本轮 `tmp/test/` 独立构建副本。

`test-correction.json` 钉完整提交、原始文件 SHA256、覆盖件 SHA256 与路径。任何哈希不符即停止，不能把未来新增的上游安全测试悄悄覆盖掉。原六个测试全部保留，只改“代理对跨越预算时必须恰4000单元”的矛盾断言，并增加“完整代理对恰好装入预算”和“纯BMP文本超限”两个正控制。不是跳过四个红例，也不声称上游原封测试全绿。

三个实际源问题修在 `agent-solution` 开发仓的 `FastIntentRail.java`，对应 `FastIntentBoundaryTest`；不改 Core，不把 OTel WIP 混入旧银行制品。原上游先复跑，预期只剩上述长度断言失败；再在 owned 副本应用此覆盖件，完整构建不得跳测试。新 intent jar 与原三枚 OTel/guardrail jar 形成单独闭包，必须记录新哈希和原生复跑，不沿用旧四枚指纹冒签。

详设：79 P-149。实际命令、XML及每次退出码见1018施工报告后续章节；仅有文件或单模块绿不算银行E2E验收。

### 在受控副本复核原版和补正版

在仓库根目录运行以下命令。使用已配好依赖的私有 Maven 仓，目录名每次换新。脚本只复制 Git 受控的上游文件，校验 VENDOR 版本和两个固定摘要，兼容 Git 的 LF 与 CRLF 换行转换。任何其他字节漂移都会终止。

```powershell
$run = "bank-compat-$([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds())"
python demo/mobile-bank-jiuwen-java/adapter/testing/prepare_compat_build.py $run
if ($LASTEXITCODE) { throw '准备兼容副本失败' }
foreach ($variant in 'original','corrected') {
    mvn.cmd -o -B -f "tmp/test/$run/$variant/bank-intent-acceptance-demo/pom.xml" clean package '-Dagent-core-java.version=0.1.17-obs-bank-consumer-1' *> "tmp/test/$run/$variant.log"
    $LASTEXITCODE | Set-Content "tmp/test/$run/$variant.exit"
}
```

分别查验两个退出码、日志与 Surefire XML。原版若有其他失败须单独调查。补正版须跑完全部模块，保留原用例并追加两条边界测试。上面的版本覆盖只适用于专用银行兼容线，不用于 Workflow Bank。
