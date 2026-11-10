---
alwaysApply: true
---

<!-- managed-rules: 2026-11-05.r2; source-sha256: 3f6c23641c57a595119206b0a2edbb2608441627d94c6e23957b87682c097e4f; generator: 2.0
units: (bridge; no inlined source units)
Edit source units and regenerate. A path reference is a read instruction, not an automatic include. -->



# 兼容入口（不重复通用正文）

本项目通用规则唯一正文为仓根AGENTS.md。若该正文已经在本次上下文中，不重复读取；若尚未加载，开工前主动读取AGENTS.md。路径引用不是自动include。
