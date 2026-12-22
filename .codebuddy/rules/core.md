---
alwaysApply: true
---

<!-- managed-rules: 2026-12-23.r1; source-sha256: 2713bcbcd50a52d414af702129a7b923b3856ec286261a158977001b254fb43d; generator: 2.0
units: (bridge; no inlined source units)
Edit source units and regenerate. A path reference is a read instruction, not an automatic include. -->



# 兼容入口（不重复通用正文）

本项目通用规则唯一正文为仓根AGENTS.md。若该正文已经在本次上下文中，不重复读取；若尚未加载，开工前主动读取AGENTS.md。路径引用不是自动include。
