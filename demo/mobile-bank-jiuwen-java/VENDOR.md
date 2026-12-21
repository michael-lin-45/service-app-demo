# VENDOR.md —— 上游快照登记

> 本文件的机械字段由 `scripts/observability/snapshot-jiuwen-java-carrier.ps1 -WriteVendor` 实测生成，
> 人只补判定理由，不手写数字。依据：详设 79 §2/§3.1/§3.2。

## 1. 四元组与快照结果

| 仓 | 分支 | 快照 commit | 日期 | 克隆深度 | 获取方式 | 文件数 | 含版权/SPDX 头 | 扫描结论 |
|---|---|---|---|---|---|---|---|---|
| agent-solution | common（远端分支引用，未 checkout） | c2b801fac2eb4f52c4b3b4e46e117cf8e390dd6a | 2026-10-09 | full | git archive 子树导出 | 130 | 82 | 退出码 0（凭据 10 类 + IPv4 2 类规则） |

## 0. CAR-11 升级案例核验（2026-10-24，零增量裁决）

在独立验收 worktree（不触碰本 release_base）对 agent-solution@origin/common 最新提交
`089822db38f23f2458abc804e0818d2194414ca4`（2026-10-23，`c2b801fac` 的 fast-forward 后代，
间隔 947 提交）整目录重跑 `snapshot-jiuwen-java-carrier.ps1` 七闸门：130 文件导出、字节级双
导出一致、版权头 82/82、凭据/IP 扫描 0 命中，全部通过。**载体三 demo 子树源文件相对本基线
零增零删零改，pom 版本配对不变**——上游漂移不含载体升级增量。裁决：release_base 维持
`c2b801fac` 不换版；字节一致+版本 pin 不变 ⇒ 阶段①编译回归由恒等性蕴含。证据：
`tmp/test/jiuwen-car11-20261024/parity-report.json`（含逐文件 SHA256 对照）。

导出的 demo：

- common/example/fast-intent-versatile-routing-demo
- common/example/bank-intent-acceptance-demo
- common/example/versatile-controller-handoff-demo

## 2. 依赖版本配对（实测自各 demo 根 pom）

运行分档声明（CAR-13，79 P-164）：档B使用真实模型凭据与模型名；档A仅由我方adapter/testing的回环确定性模型运行件提供，不是本上游快照自带。runner默认B，显式A不读取真实凭据、仅只读余额链路。源快照、版本配对与制品指纹不因换模型档改变，A/B分别记证据，不代签模型质量。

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
| agent-core-java | f9fc26896 | dev-jiuwen | 1FBF2CAD663359271EC18B299AE527D08FA8D8D94A8E45BE1A2BF3EA6D948170 |
| agent-runtime-java | 2e8be0d50 | dev-jiuwen | 78D11DA8AEC463B51EAF1832864EF55CCC182AB0F3AC120476E81784CE344E57 |
| agent-studio | ba3826e6e | develop | 58BEBF8CB99FE6DC8B60D39DBB1FFE1390FBE121BD1C374644E92A6D879C2EAC |
| agent-solution | ef72956c6 | dev-jiuwen | A085D9FF2469A2980D2EAF3271A2F0B608CA49278B76E0BF07DA2430C8BCBC8F |

快照前后逐仓 HEAD 与工作树状态指纹完全相同；过程未执行任何 `checkout`，未重新 clone。

## 4. 许可与只读承诺

- 上游版权头/SPDX 声明一律保留（入库副本命中 82 个文件，与参考导出一致）。
- `upstream/` 只读：与同 commit 二次导出逐文件 SHA256 相同（130 个文件，清单见下）。任何行为差异只写在 `adapter/`。
- 升级方式 = 重跑本脚本整目录替换，禁止就地改（详设 §2 归属规则）。

## 5. 清洗结论

命令：`python -X utf8 test/observability/secret_scan.py --waive-list demo/mobile-bank-jiuwen-java/upstream-waivers.tsv demo/mobile-bank-jiuwen-java/upstream`
结果：退出码 0；本次实测 **IPv4 命中 0 处**（私有/CGNAT 段无条件报，公网段要求网络地址证据），
旧版扫描器曾因同行出现占位符而跳过整行。逐值复核后共 29 处，含原 19 处和另 10 处配置回退、测试断言、变量及注释。21 组逐文件记录见 `upstream-waivers.tsv`
（路径 + 规则 + 理由 + 预期命中数 + 命中行组指纹）。数量变化或同数量替换命中行都会阻断。升级时先复核实际命中和用途，再更新数量、指纹及理由。

**验收专用限制**　FEAT-043 的 A2aAuthObservationFilter 会把请求头和正文写入日志。只使用本机生成的合成样本，不配置真实服务密钥。上游测试默认值不得用于部署。Workflow Bank 的 verify.py 会检查应用及其直接依赖，拒绝验收过滤器、注册配置类与两份验收 YAML。台账只用于核对只读快照，不能据此免除交付检查。

IP 规则的可执行性对照实测（同一扫描器，新旧规则集跑同一批上游文件）：
`agent-runtime-java@icbc_shanghai 4261937d` 的 10 个含四段点分数字的文件：改动前 5 处命中（0 处 IP），改动后 10 处命中（5 处 IP）。

机械证据：`tmp/test/jiuwen-carrier-snapshot/20261018-085206/upstream-sha256.txt`、`secret-scan.txt`、`snapshot-report.json`
