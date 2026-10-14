# VENDOR.md —— 上游快照登记

> 本文件的机械字段由 `scripts/observability/snapshot-jiuwen-java-carrier.ps1 -WriteVendor` 实测生成，
> 人只补判定理由，不手写数字。依据：详设 79 §2/§3.1/§3.2。

## 1. 四元组与快照结果

| 仓 | 分支 | 快照 commit | 日期 | 克隆深度 | 获取方式 | 文件数 | 含版权/SPDX 头 | 扫描结论 |
|---|---|---|---|---|---|---|---|---|
| agent-solution | common（远端分支引用，未 checkout） | 68fcb1c3186b96042df9db9dbaa2b91eb198c27c | 2026-09-30 | full | git archive 子树导出 | 120 | 76 | 退出码 0（凭据 10 类 + IPv4 2 类规则） |

导出的 demo：

- common/example/fast-intent-versatile-routing-demo
- common/example/bank-intent-acceptance-demo
- common/example/versatile-controller-handoff-demo

## 2. 依赖版本配对（实测自各 demo 根 pom）

demo 侧属性名是 `agent-core-java.version`，**没有** `agent-core.git.branch` 字段；
分支配对只存在于 runtime 仓侧 pom。因此"0.1.16 从哪条分支来"必须连 runtime 线一起记，
否则详设 §3.2-3 的配对要求（core 版本是字面量、`-D` 覆盖无效）在这份快照里看不见。

### fast-intent-versatile-routing-demo

- `java.version` = 17
- `agent-core-java.version` = 0.1.16
- `agent-core-ext-intent-suite.version` = 0.1.2

### bank-intent-acceptance-demo

- `java.version` = 17
- `agent-core-java.version` = 0.1.16
- `agent-runtime-java.version` = 0.1.3
- `agent-runtime-ext-java.version` = 0.1.2
- `agent-core-ext-intent-suite.version` = 0.1.2
- `protobuf.version` = 4.33.2

### versatile-controller-handoff-demo

- `java.version` = 17
- `agent-runtime-java.version` = 0.1.3
- `agent-runtime-ext-java.version` = 0.1.2

runtime 侧配对（我方交付线，详设 §14-Q1 批准的制品线）：

- `agent-runtime-java@dev-jiuwen 2e8be0d5` = 0.1.3，pom 同时钉 `agent-core.version` = 0.1.16 与 `agent-core.git.branch` = 930
- 本机 m2 实测具备 core 0.1.16 / runtime 0.1.3 / ext 0.1.2 / intent-suite 0.1.2，与上表一致（CAR-07）

## 3. 七仓快照前后状态（CAR-02）

| 仓 | HEAD | 分支 | 工作树状态指纹 |
|---|---|---|---|
| jiuwenswarm | 78e161752 | dev-stable | 69A8A56ABEA7504CC6FB4DC5446419EBE7AE61A7A33427CC03B242ECFE50BC8A |
| openjiuwen-agent-core | 8089b291d | dev-stable | CF5FC0E06E4FAEEC70B6C88550A0EA6E2214591258BA272CBA55AC091768D0CB |
| agent-runtime | bcc6b66d3 | develop | CLEAN |
| agent-core-java | f9fc26896 | dev-jiuwen | CD92D38EE7086335FF362DE38063B32FA4889A7C6EA7A471A7C639B0A0124FE8 |
| agent-runtime-java | 2e8be0d50 | dev-jiuwen | BD5EB4FE4D65E3A4E4352FB45B387F91C87A27B7CE13164EAACDCE6AFC8B24DC |
| agent-studio | ba3826e6e | develop | 58BEBF8CB99FE6DC8B60D39DBB1FFE1390FBE121BD1C374644E92A6D879C2EAC |
| agent-solution | 95a290504 | dev-jiuwen | 05C2C45C323CE9B9DD2D6A928D38BF63EFEF0E32C4A822CCCF7C078546A4D5BA |

快照前后逐仓 HEAD 与工作树状态指纹完全相同；过程未执行任何 `checkout`，未重新 clone。

## 4. 许可与只读承诺

- 上游版权头/SPDX 声明一律保留（入库副本命中 76 个文件，与参考导出一致）。
- `upstream/` 只读：与同 commit 二次导出逐文件 SHA256 相同（120 个文件，清单见下）。任何行为差异只写在 `adapter/`。
- 升级方式 = 重跑本脚本整目录替换，禁止就地改（详设 §2 归属规则）。

## 5. 清洗结论

命令：`python -X utf8 test/observability/secret_scan.py --waive-list demo/mobile-bank-jiuwen-java/upstream-waivers.tsv demo/mobile-bank-jiuwen-java/upstream`
结果：退出码 0；本次实测 **IPv4 命中 0 处**（私有/CGNAT 段无条件报，公网段要求网络地址证据），
凭据类命中 19 处已逐条判定为上游演示常量或读取请求头的代码形态，登记在 `upstream-waivers.tsv`
（路径 + 规则 + 理由 + 预期命中数）。台账条目一旦空转或数量不符，扫描器自身返回非 0。

IP 规则的可执行性对照实测（同一扫描器，新旧规则集跑同一批上游文件）：
`agent-runtime-java@icbc_shanghai 4261937d` 的 10 个含四段点分数字的文件：改动前 5 处命中（0 处 IP），改动后 10 处命中（5 处 IP）。

机械证据：`tmp/test/jiuwen-carrier-snapshot/20261014-031922/upstream-sha256.txt`、`secret-scan.txt`、`snapshot-report.json`
