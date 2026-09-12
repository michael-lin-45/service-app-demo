---
name: dev-lifecycle
description: Enforces design-then-test-then-E2E for every development task, with issue tracking back into the design doc. Use when implementing features, fixing bugs, remediating code, writing specs, test plans, or test reports.
---

# 开发任务通用流程

对任何开发任务都适用。先读本 skill，再动代码。

## 强制顺序

1. 开发设计文档（`docs/specs/`）或实施计划（`docs/plans/`）
2. **停住，等主人确认方案**（未说可以改代码 / 按方案施工 / 开始开发，禁止改生产代码）
3. 测试方案、测试用例（`docs/tests/`）
4. 实现（测试先行）与完整开发自测
5. 严格测试；失败则开发返工
6. E2E 验证
7. 最终测试报告（`docs/tests/`）

## 回写规则

- 开发过程中遇到新问题、设计冲突、或设计文档没考虑到的：同步修改设计文档，并更新测试方案和用例。
- 遗留问题、需要和用户确定的问题：全部同步更新到设计文档；增加章节「问题处理及跟踪记录」。
- 小问题优先直接解决；大功能模块或大的方案选型只记录，先对齐方案，暂不改。
- 发现开发设计或测试用例不完整：向设计过程提出质疑，要求返工完善后再继续。

## 目录

| 产物 | 路径 |
|---|---|
| 规划 | `docs/plans/` |
| 设计 | `docs/specs/` |
| 审查 / 整理过程记录 | `docs/reviews/` |
| 测试方案/用例/报告 | `docs/tests/` |
| 可复用脚本 | `scripts/` |
| 可复跑自动化测试 | `test/` |
| 测试当次产物 | `tmp/test/`（gitignore） |
| 编码调试草稿 | `tmp/debug/`（gitignore） |
