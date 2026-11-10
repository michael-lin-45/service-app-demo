---
alwaysApply: false
paths: ["docs/specs/observability/**", "docs/tests/observability/**", "demo/**", "scripts/observability/**", "observability/**"]
---

<!-- managed-rules: 2026-11-05.r2; source-sha256: dd744636c86159b4f14995d006516605c66968985ef312dc6467cbd8924fba49; generator: 2.0
units: 07-signoff-hardstop.md
Edit source units and regenerate. A path reference is a read instruction, not an automatic include. -->

# 07 签收硬停

> 源单元，仅项目级使用；供专项按路径附加的短文件使用。

- 仅在涉及运行制品的正式签收时适用以下要求；纯文档和局部组件验证不自动升级。
- 未按该案合同冻结不得宣称签收；不得用开发构建目录产物签收。
- 未从冻结目录启动，不得宣称签收。
- 未跑规定原生门，不得宣称整案通过。
- 组件绿不得扩成整案绿；单层证据不得跨层证明。
- 撤回的签收必须扣回。
- 报告须原样保留 FAIL、NOT_RUN、SKIP、BLOCKED、WAITING_SOURCE。
- 未核制品哈希与启动路径，不得声称进程加载的是哪份代码。
- 改签收口径必须同批改硬停文件与口径索引，只改一处视为未完成。
