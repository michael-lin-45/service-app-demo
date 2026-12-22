---
description: "Common policy and project entry"
alwaysApply: true
---

<!-- managed-rules: 2026-12-23.r1; source-sha256: bd0500b11df683ad72e0c43ecfd6a7958821648e84fcf124481a6f271a54a616; generator: 2.0
units: (bridge; no inlined source units)
Edit source units and regenerate. A path reference is a read instruction, not an automatic include. -->



# 兼容入口（不重复通用正文）

本项目通用规则唯一正文为仓根AGENTS.md。若该正文已经在本次上下文中，不重复读取；若尚未加载，开工前主动读取AGENTS.md。路径引用不是自动include。
