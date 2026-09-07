# 深度分析：dev_hc_graph vs dev_hc_embeded_cc 编排层对比

> 分析人：Oracle + Sisyphus + Sisyphus-Junior 三方交叉验证
> 日期：2026-08-13

---

## 一、先理清场景

编排层要处理的核心场景只有 5 个：

| # | 场景 | 用户输入示例 | 预期行为 |
|---|------|------------|---------|
| S1 | 单步骤执行 | "查余额" | 直接执行 |
| S2 | 中断 + 直接回答 | "买基金" → 问金额 → "600" | INTERRUPTED → 回答 → resume |
| S3 | 中断 + 插入新意图（无条件） | 问金额时说"先帮我解读一下报告" | INSERT 执行 → **重新提问**（不是自动用原输入回答）→ 用户回答 → resume |
| S4 | 中断 + 条件性回答 | "超5000就再转2000，然后买600元" | INSERT(BILL_QUERY) 执行 → 条件评估 → MET: 转2000 → 买600元 |
| S5 | 原计划有待执行步骤 | [s-0 完成, s-1 中断, s-2 待执行] + 插入新步骤 | INSERT 执行 → s-1 恢复 → s-2 执行（s-2 不应先于 s-1 执行）|

**两个分支的差异全部集中在 S3、S4、S5 这三个场景上。**

---

## 二、场景追踪：逐场景对比

### S3：中断 + 插入新意图（无条件）

**dev_hc_graph 的流程：**
```
1. 用户说 "先帮我解读一下报告"（不回答 pending question）
2. createInsertedSteps: 在 s-1 后面插入 s-ins(解读)
3. setupInsertAutoResume: 在 s-1 上创建 ConditionalAnswer{
     condition = null,
     answerIfMet = s-1.getRewrittenInput()  ← "买些华夏现金宝货币基金"（原始输入）
     dependsOnStepId = s-ins
   }
4. s-ins 执行完成
5. evaluateConditionalAnswers: 找到 s-1，condition=null → MET → auto-resume
6. s-1 用 answerIfMet（原始输入）resume → L2 收到 "买些华夏现金宝货币基金" 作为"回答"
   → ❌ 假答案 bug：用户没回答问题，但 L2 跳过了提问直接执行
```

**dev_hc_embeded_cc 的流程：**
```
1. 用户说 "先帮我解读一下报告"
2. createInsertedSteps: 插入 s-ins(insertBefore=true)
3. setConditionDependencyOnInsert: s-1 没有现有 ConditionalAnswer → 不创建 → return
4. s-ins 执行完成
5. evaluateConditionalAnswers: 找不到 s-1 的 conditionalAnswer → return false
6. findNextPendingStep: interruptedFloor=1, s-2 在 floor 之后且 insertBefore=false(?) → DEFERRED → 返回 -1
7. popTopInterrupted: 找到 s-1 → 重新提问
   → ✅ 正确：INSERT 后重新问 pending question
```

**判断**：cc 分支修了假答案 bug，行为正确。

### S4：中断 + 条件性回答

**dev_hc_graph 的流程：**
```
1. 用户说 "超5000就再转2000，然后买600元"
2. createInsertedSteps: 插入 s-ins-1(BILL_QUERY)
3. Pass 2: ConditionOperation 在 s-1(WEALTH_PURCHASE) 上设 ConditionalAnswer{
     condition = "收入>5000",
     answerIfMet = "买600元",
     dependsOnStepId = s-ins-1
   }
4. setupInsertAutoResume: existing != null → appends s-ins-1 到 dependsOnStepId（已存在，跳过）
5. s-ins-1 执行完成
6. evaluateConditionalAnswers: s-1 的 dependsOnStepId = s-ins-1 → isDependedOnBy = true → deps resolved →
   评估 "收入>5000" → MET → auto-resume with "买600元"
   → ✅ 正确！
   但：TRANSFER 步骤呢？在 graph 分支里，TRANSFER 是另一个 INSERT AFTER 步骤。
   如果 dependsOnStepId 只包含 s-ins-1，则 s-ins-1 完成后立即 resume，
   TRANSFER 还没执行。用户说"超5000就**再转2000**，**然后**买600元"——
   应该先转再买。
   → ❌ 排序错误：先买后转，而不是先转后买
```

**dev_hc_embeded_cc 的流程：**
```
1. 用户说 "超5000就再转2000，然后买600元"
2. createInsertedSteps: 插入 s-ins-1(BILL_QUERY, insertBefore=true), s-ins-2(TRANSFER, insertBefore=true)
3. ConditionOperation 设 s-1 的 ConditionalAnswer{condition="收入>5000", answerIfMet="买600元", dependsOnStepId=s-ins-1}
4. setConditionDependencyOnInsert: existing != null, existingDeps = "s-ins-1" → write-once → 不修改
5. s-ins-1 执行完成
6. evaluateConditionalAnswers: s-1 dependsOnStepId = "s-ins-1" → isDependedOnBy("s-ins-1","s-ins-1") = true →
   deps resolved → 评估 "收入>5000" → MET →
   但 hasRemainingInsertBeforeSteps = true（s-ins-2 还 PENDING）→ DEFER
7. findNextPendingStep: s-ins-2 是 INSERT BEFORE → 调度执行
8. s-ins-2 执行完成
9. evaluateConditionalAnswers: findConditionalAnswerTarget("s-ins-2", ...) →
   isDependedOnBy("s-ins-2", "s-ins-1") = false → 跳过 s-1 → return null
   → ❌ 条件无法重新评估！s-1 的 conditionalAnswer 保留，popTopInterrupted 也跳过
   → ❌ 基金没买！这就是当前 bug
```

**但注意**：上面第 6 步的 `hasRemainingInsertBeforeSteps` 是**我这次加的**，已提交的 cc 分支里没有这个 defer。已提交的 cc 分支和 graph 分支一样，s-ins-1 完成后立即 resume。

**判断**：两个分支在 S4 场景下都有排序错误——先买后转而非先转后买。cc 分支加了 `hasRemainingInsertBeforeSteps` defer 来修，但引入了 `isDependedOnBy` 重评估 gap。

### S5：原计划有待执行步骤

**dev_hc_graph 的流程：**
```
Steps: [s-0 COMPLETED, s-1 INTERRUPTED, s-2 PENDING, s-3 PENDING]
插入 s-ins → [s-0, s-1 INTERRUPTED, s-ins PENDING, s-2 PENDING, s-3 PENDING]

1. setupInsertAutoResume: s-1 有 ConditionalAnswer(dependsOnStepId=s-ins)
2. s-ins 执行完成
3. evaluateConditionalAnswers: 找到 s-1 → auto-resume（假答案）
4. s-1 执行完成
5. findNextPendingStep: 找到 s-2 → 执行
   → 排序正确（INSERT → s-1 → s-2 → s-3），但 s-1 用了假答案
```

**dev_hc_embeded_cc 的流程：**
```
Steps: [s-0 COMPLETED, s-1 INTERRUPTED, s-ins PENDING(insertBefore=true), s-2 PENDING(insertBefore=true), s-3 PENDING(insertBefore=true)]

1. s-ins 执行完成
2. findNextPendingStep:
   - interruptedFloor = 1
   - s-2: index=3 > floor=1, 但 s-2.insertBefore=true → 不 DEFERRED → 返回 s-2
   → ❌ s-2 在 s-1 恢复前执行了！
```

**关键发现**：**`insertBefore` 默认值为 `true`**，PlanParser 不给原始步骤设 `insertBefore=false`，导致 `interruptedFloor` 永远不生效——是**死代码**。

**判断**：cc 分支的 `interruptedFloor` 机制有 bug——默认值设错，导致和 graph 分支行为相同（都不 defer），但多了一层没用的机制。

---

## 三、因果链分析：为什么 cc 越改越复杂

```
假答案 bug（graph 独有）
  → 修法：删除 setupInsertAutoResume 的假 auto-resume
  → 副作用：丢了排序保障——INTERRUPTED 没有 conditionalAnswer
  → popTopInterrupted 会找到它，但只在 findNextPendingStep 返回 -1 时调
  → 如果有原始 PENDING 在 INTERRUPTED 后面，findNextPendingStep 先找到它们
  → 加 interruptedFloor：defer index > floor 的 PENDING 步骤
  → 发现死锁：INSERT 也在 INTERRUPTED 后面（index > floor）→ 也被 defer
  → INSERT 跑不了，INTERRUPTED 恢复不了 → 死锁！
  → 加 insertBefore：豁免 INSERT 步骤
  → 但 insertBefore 默认值=true → 原始步骤也是 true → interruptedFloor 从不生效
  → （interruptedFloor 是死代码，等于没加）
  → S4 排序仍有问题：条件评估后立即 resume，INSERT(TRANSFER) 还没跑
  → 加 hasRemainingInsertBeforeSteps defer（我这次加的）
  → defer 引入 isDependedOnBy 重评估 gap → 又一个 bug
  → 加 promoteConditionDependenciesToInsertBefore 防死锁
  → 加 write-once 原则防循环等待
  → ...
```

**根因**：修假答案 bug 时，没有意识到 `setupInsertAutoResume` 同时承担了两个职责——
1. **假答案**（bug）——用原始输入当回答
2. **排序保障**（正确）——通过 conditionalAnswer 依赖，确保 INSERT 后 INTERRUPTED 才 resume

删掉 `setupInsertAutoResume` 修了 bug 1，但丢了 bug 2 的正确功能。然后：

1. **加 `interruptedFloor`**：阻止原始 PENDING 步骤在 INTERRUPTED 恢复前执行
2. **发现死锁**：INSERT 步骤插在 INTERRUPTED 后面（index > interruptedFloor），也被 defer → INSERT 跑不了，INTERRUPTED 也恢复不了
3. **加 `insertBefore`**：豁免 INSERT 步骤，解决死锁
4. **但默认值设错**：`insertBefore = true` 对所有步骤生效，原始步骤也是 true → `interruptedFloor` 从不 defer → 死代码
5. **加 defer**：我这次加的 `hasRemainingInsertBeforeSteps`，防 S4 排序错误
6. **又引入新 bug**：defer 保留 conditionalAnswer，但 `isDependedOnBy` 阻止重评估 → 基金没买
7. **加 promote + write-once**：防死锁、防循环等待……

**这是典型的"用机制补机制，越补越乱"——每一步都是对上一步副作用的修补，而不是回到根因重新设计。**

---

## 四、逐项审判：cc 分支新增的每个机制

| # | 机制 | 行数 | 解决什么问题 | graph 有吗 | **判定** | 理由 |
|---|------|------|------------|-----------|---------|------|
| 1 | `setConditionDependencyOnInsert` 替代 `setupInsertAutoResume` | ~38 | 假答案 bug | ❌ | **✅ 保留** | 真实 bug 修复——graph 自动用原始输入 resume，行为错误 |
| 2 | `enrichRewrittenInputFromCompletedSiblingStep` | ~19 | INSERT 步骤找不到收款人 | ❌ | **✅ 保留** | 真实可用性修复——没有它 L2 问"转给谁？" |
| 3 | `sanitizeRewrittenInput` + `setRewrittenInput` override | ~18 | emoji 乱码 | ❌ | **✅ 保留** | 实用修复 |
| 4 | PlanParser 0-based index 修复 | ~28 | 索引偏一 bug | ❌ | **✅ 保留** | 真实 bug 修复 |
| 5 | `interruptedFloor` in `findNextPendingStep` | ~17 | 原始 PENDING 步骤不应先于 INTERRUPTED 执行 | ❌ | **✅ 保留但修默认值** | 逻辑正确但 `insertBefore` 默认值导致死代码。修 `OrchestrationStep.insertBefore` 默认为 `false` |
| 6 | `insertBefore` 字段 | ~3 | INSERT 豁免 interruptedFloor | ❌ | **✅ 保留但修默认值** | 被 interruptedFloor 依赖，但默认值应为 `false` |
| 7 | `promoteConditionDependenciesToInsertBefore` | ~30 | 防死锁 | ❌ | **❌ 删除** | 只有在 `dependsOnStepId` 包含被 deferred 步骤时才需要。正确修法是让 `dependsOnStepId` 包含所有 INSERT 步骤，用 `areDependenciesResolved` 天然阻塞，不需要 promote |
| 8 | `hasRemainingInsertBeforeSteps` defer | ~27 | S4 排序（先转后买） | ❌ | **❌ 删除** | 过度设计——用依赖机制天然实现：`dependsOnStepId = "s-ins-1,s-ins-2"` → `areDependenciesResolved` 在所有 INSERT 完成前返回 false → 不 resume。无需新机制 |
| 9 | write-once 原则（`setConditionDependencyOnInsert` 里不 append） | ~5 | 防循环等待 | ❌ | **❌ 删除** | 恰恰是 write-once 导致 S4 的 `dependsOnStepId` 只有第一个 INSERT → 重评估 gap。正确做法是 append 所有 INSERT ID |
| 10 | CLARIFY 路由（OrchestrationCondition §3.5） | ~67 | clarify-then-decompose | ❌ | **✅ 保留** | 新功能，用户要求保留 |
| 11 | `ClarifyPeerDomainResolver` | ~44 | 配置驱动 CLARIFY 判断 | ❌ | **✅ 保留** | 新功能，配置驱动 |
| 12 | `normalizeClarifyOps` | ~36 | CLARIFY 结构不变量 | ❌ | **✅ 保留** | LLM 不合规的安全网 |
| 13 | `buildCompletedStepsSummary` / `buildPendingStepsSummary` | ~16 | REPLANNING 上下文 | ❌ | **✅ 保留** | CLARIFY 的辅助方法 |
| 14 | 诊断日志（info 级别） | ~35 | 调试可见性 | ❌ | **⚠️ 降级 debug** | 排查有用，生产噪音。降为 debug 级别或删除 |

---

## 五、正确架构：最小改动方案

### 核心原则

**依赖机制是排序的唯一真相源。** `dependsOnStepIds` + `areDependenciesResolved` + `isDependedOnBy` 是已有的、经过验证的排序机制。不需要 `interruptedFloor`、`insertBefore`、defer、promote 等第二套排序机制。

### 需要修的东西

#### 修 1：`OrchestrationStep.insertBefore` 默认值改为 `false`

```java
// 修前
private boolean insertBefore = true;  // 所有步骤默认 true → interruptedFloor 死代码

// 修后
private boolean insertBefore = false; // 原始步骤 false，INSERT 步骤由 createInsertedSteps 设 true
```

这一行改完，`interruptedFloor` 立刻生效：
- 原始 PENDING 步骤：`insertBefore=false` → 被 `interruptedFloor` defer
- INSERT 步骤：`insertBefore=true`（由 `op.isInsertBefore()` 设）→ 豁免

#### 修 2：`setConditionDependencyOnInsert` 改为 append 所有 INSERT 步骤 ID

```java
// 修前（write-once，只用第一个 INSERT）
String existingDeps = existing.getDependsOnStepId();
if (existingDeps == null || existingDeps.isEmpty()) {
    existing.setDependsOnStepId(firstInsertId);
} else {
    log.info("already set (write-once)");  // 不 append
}

// 修后（append 所有 INSERT 步骤 ID）
String existingDeps = existing.getDependsOnStepId();
String allInsertIds = getAllInsertStepIds(context);  // "s-ins-1,s-ins-2"
if (existingDeps == null || existingDeps.isEmpty()) {
    existing.setDependsOnStepId(allInsertIds);
} else {
    // 合并去重
    existing.setDependsOnStepId(mergeDeps(existingDeps, allInsertIds));
}
```

修完后的 S4 执行流：
```
1. s-ins-1(BILL_QUERY) 执行完成
2. findConditionalAnswerTarget: s-1 的 dependsOnStepId = "s-ins-1,s-ins-2"
   → isDependedOnBy("s-ins-1", "s-ins-1,s-ins-2") = true
   → areDependenciesResolved("s-ins-1,s-ins-2") = false（s-ins-2 还 PENDING）
   → 跳过（天然 defer，不需要 hasRemainingInsertBeforeSteps）
3. findNextPendingStep: s-ins-2 是 INSERT BEFORE → 调度执行
4. s-ins-2(TRANSFER) 执行完成
5. findConditionalAnswerTarget: s-1 的 dependsOnStepId = "s-ins-1,s-ins-2"
   → isDependedOnBy("s-ins-2", "s-ins-1,s-ins-2") = true
   → areDependenciesResolved("s-ins-1,s-ins-2") = true（都完成了）
   → 评估条件 "收入>5000" → MET → auto-resume with "买600元"
   → ✅ 正确！先转后买
```

#### 修 3：删除 `hasRemainingInsertBeforeSteps`、`promoteConditionDependenciesToInsertBefore`

- `hasRemainingInsertBeforeSteps`：修 2 的依赖机制天然实现 defer，不需要额外机制
- `promoteConditionDependenciesToInsertBefore`：修 2 让 `dependsOnStepId` 包含所有 INSERT 步骤，`areDependenciesResolved` 自然阻塞，不需要 promote

#### 修 4：删除 `isDependedOnBy` 还是保留？

**保留**。修 2 后 `isDependedOnBy` 对 S4 正确工作（`"s-ins-2"` 匹配 `"s-ins-1,s-ins-2"` 中的第二项）。它仍然是一个有意义的优化：只有当完成的步骤在依赖列表里时才重评估，避免无关步骤完成时的无效重评估。

### 修完后的代码量变化

| 改动 | 行数变化 |
|------|---------|
| `insertBefore` 默认值改 `false` | -0（改一个字面量） |
| `setConditionDependencyOnInsert` append 所有 INSERT ID | +10（新增 `getAllInsertStepIds` + `mergeDeps`） |
| 删除 `hasRemainingInsertBeforeSteps` | -27 |
| 删除 `promoteConditionDependenciesToInsertBefore` | -30 |
| 删除 `evaluateConditionalAnswers` 中的 defer 逻辑 | -8 |
| 诊断日志降级 debug | -0（改 log 级别） |
| **净变化** | **-55** |

---

## 六、最终结论

### 回答用户的问题

**Q: 有没有过度设计？**
**有。** 修假答案 bug 时拆出了排序保障的正确功能，然后用 4 个新机制（interruptedFloor、insertBefore、promoteConditionDependencies、hasRemainingInsertBeforeSteps defer）补，但默认值设错导致 `interruptedFloor` 是死代码，defer 又引入新 bug。这些新机制加起来 ~80 行，用依赖机制替代只需 ~10 行。

**Q: 比起以前有没有增益？**
有真实增益，但被过度设计抵消了：
- **真实增益**：假答案 bug 修了、收款人上下文补了、emoji 修了、PlanParser 修了、CLARIFY 新功能
- **被抵消**：interruptedFloor 死代码（默认值 bug）、defer 机制（引入新 bug）、promote 机制（不必要）

**Q: 新特性哪些要留，哪些不用留？**

| 保留 | 删除 |
|------|------|
| `setConditionDependencyOnInsert`（假答案修复） | `hasRemainingInsertBeforeSteps` defer |
| `enrichRewrittenInputFromCompletedSiblingStep` | `promoteConditionDependenciesToInsertBefore` |
| `sanitizeRewrittenInput` | write-once 原则（改为 append） |
| PlanParser 0-based index | 诊断 info 日志（降级 debug） |
| `interruptedFloor`（修默认值后生效） | |
| `insertBefore` 字段（修默认值） | |
| 全部 CLARIFY 相关 | |

### 行动计划

1. `OrchestrationStep.insertBefore` 默认值改 `false`（1 字面量）
2. `setConditionDependencyOnInsert` 改为 append 所有 INSERT 步骤 ID（+10 行）
3. 删除 `hasRemainingInsertBeforeSteps` 方法及调用（-27 行）
4. 删除 `promoteConditionDependenciesToInsertBefore` 方法及调用（-30 行）
5. 删除 `evaluateConditionalAnswers` 中 defer 逻辑（-8 行）
6. 诊断日志降级 debug
7. 编译 + 跑 S3/S4/S5 场景验证

---

## 七、interruptedFloor 机制深度分析

### 7.1 为什么需要 interruptedFloor

**问题场景**：当步骤 s-1 处于 INTERRUPTED 状态（问了用户一个问题），后面还有 PENDING 步骤 s-2, s-3 时：

```
Steps: [s-0 COMPLETED, s-1 INTERRUPTED, s-2 PENDING, s-3 PENDING]
```

**没有 interruptedFloor 时**：`findNextPendingStep` 从 index 0 开始线性扫描，找到第一个 PENDING 步骤就返回。s-2 是 PENDING 且在 s-1 后面 → 返回 s-2 → **s-2 先于 s-1 执行**。

**后果**：
1. **时序语义错误**：用户说"买基金"（s-1），系统问了金额，然后系统自己去执行后面的"查余额"（s-2），用户还没回答金额问题。这违反了"然后"的时序语义——用户预期的执行顺序是 s-0 → s-1 → s-2 → s-3。
2. **数据不完整**：s-2 可能依赖 s-1 的结果（条件评估依赖 s-1 的 outputKey），s-1 还没完成 → `areDependenciesResolved` 返回 false → s-2 被跳过。但即使不跳过（无依赖时），执行顺序也是错的。
3. **用户体验混乱**：用户正在回答 s-1 的问题，系统却在后台执行 s-2，前端同时展示两个步骤的状态。

### 7.2 interruptedFloor 的工作原理

```java
// StepRouter.findNextPendingStep
int interruptedFloor = Integer.MAX_VALUE;
for (OrchestrationStep s : StepFinder.stream(steps).toList()) {
    if (s.getStatus() == StepStatus.INTERRUPTED && s.getIndex() < interruptedFloor) {
        interruptedFloor = s.getIndex();  // 找到最低 index 的 INTERRUPTED 步骤
    }
}
// 遍历 PENDING 步骤时：
if (interruptedFloor != Integer.MAX_VALUE && step.getIndex() > interruptedFloor
        && !step.isInsertBefore()) {
    continue;  // DEFERRED — index > floor 且不是 INSERT BEFORE → 跳过
}
```

**逻辑**：
1. 找到所有 INTERRUPTED 步骤中 index 最小的那个（`interruptedFloor`）
2. PENDING 步骤的 index 如果 > `interruptedFloor`，且 `insertBefore=false`，则 DEFERRED
3. DEFERRED 的步骤不会被调度，直到 INTERRUPTED 步骤恢复（COMPLETED）后 floor 消失

### 7.3 不加 interruptedFloor 的后果

| 场景 | 无 interruptedFloor | 有 interruptedFloor |
|------|---------------------|---------------------|
| S5: [s-0✓, s-1⏸, s-2⏳, s-3⏳] | findNextPendingStep 返回 s-2 → 错误执行 | s-2 index > floor=1 → DEFERRED → 返回 -1 → popTopInterrupted 重新问 s-1 |
| S5 + INSERT: [s-0✓, s-1⏸, s-ins⏳, s-2⏳] | findNextPendingStep 返回 s-ins → 正确（但碰巧） | s-ins insertBefore=true → 豁免 → 返回 s-ins → 正确（显式保证） |

**关键**：没有 interruptedFloor，S5 场景下原始 PENDING 步骤会先于 INTERRUPTED 步骤执行，违反时序语义。

### 7.4 怎样找到下一个要执行的节点

`findNextPendingStep` 的完整逻辑（按优先级从高到低）：

1. **线性扫描**：从 index=0 开始，按升序遍历所有步骤
2. **跳过非 PENDING**：`status != PENDING && status != null` → 跳过（注意：`status=null` 视为 PENDING，防御性处理 PlanParser 异常）
3. **interruptedFloor 过滤**：index > floor 且 insertBefore=false → DEFERRED
4. **依赖检查**：`dependsOnStepIds` 未全部 resolve → SKIPPED
5. **条件评估**：`evaluateStepCondition` → MET 返回此步骤 / NOT_MET 标记 SKIPPED / NOT_EVALUABLE 保留 PENDING
6. **无 PENDING 可执行**：返回 -1

返回 -1 后，`advanceToNextStep` 调用 `popTopInterrupted`：
- 找到 index 最高的 INTERRUPTED 步骤（LIFO：最后插入的先恢复）
- 跳过有 `conditionalAnswer` 的步骤（由 Phase 2D 处理）
- 重新问该步骤的 `waitingQuestion`

### 7.5 之前的问题怎样被 auto pop 解决

**之前的 bug（graph 分支）**：`setupInsertAutoResume` 在 INSERT 步骤执行完时，直接 auto-resume INTERRUPTED 步骤（用原始输入当假答案）。这跳过了 `findNextPendingStep` → `popTopInterrupted` 的正常路径。

**修后（cc 分支）**：删掉 `setupInsertAutoResume`，INSERT 完成后走正常路径：
1. `evaluateConditionalAnswers` — 检查是否有条件性回答需要评估
2. 如果没有条件性回答 → `findNextPendingStep` 找下一个 PENDING
3. 如果没有 PENDING（都被 interruptedFloor defer）→ 返回 -1
4. `popTopInterrupted` — 找到 INTERRUPTED 步骤，重新提问

**这就是 auto pop**：不是 INTERRUPTED 步骤主动 resume，而是 `findNextPendingStep` 发现没有可执行的 PENDING 步骤后，`popTopInterrupted` 自动弹出 INTERRUPTED 步骤重新提问。这是被动恢复，不是主动 resume。

---

## 八、insertBefore 机制深度分析

### 8.1 为什么需要 insertBefore

**问题场景**：interruptedFloor 引入后，**所有** index > floor 的 PENDING 步骤都被 defer。但 INSERT BEFORE 步骤（打岔）是**故意**插在 INTERRUPTED 步骤前面的——用户说"先帮我解读一下报告"，"先"意味着要在回答 pending question **之前**执行。

```
Steps: [s-0✓, s-1⏸, s-ins(解读报告)⏳, s-2⏳, s-3⏳]
```

没有 insertBefore 豁免时：
- s-ins 的 index = 2 > floor = 1 → DEFERRED
- s-ins 跑不了 → s-1 恢复不了（没有步骤完成触发重评估）→ **死锁**

### 8.2 不加 insertBefore 的后果

```
Steps: [s-0✓, s-1⏸, s-ins⏳, s-2⏳, s-3⏳]

findNextPendingStep:
  s-ins: index=2 > floor=1 → DEFERRED ❌
  s-2:   index=3 > floor=1 → DEFERRED
  s-3:   index=4 > floor=1 → DEFERRED
  → return -1

popTopInterrupted: s-1 有 conditionalAnswer → skip (Phase 2D 管理)
→ 无人可问 → DONE
→ ❌ INSERT 步骤没执行，INTERRUPTED 步骤没恢复，用户卡住
```

**死锁**：interruptedFloor 阻止了 INSERT 步骤执行 → INSERT 无法完成 → 没有步骤完成触发 evaluateConditionalAnswers → INTERRUPTED 步骤永远不恢复。

### 8.3 加了 insertBefore 后为什么可以解决

```
Steps: [s-0✓, s-1⏸, s-ins⏳(insertBefore=true), s-2⏳(insertBefore=false), s-3⏳(insertBefore=false)]

findNextPendingStep:
  s-ins: index=2 > floor=1, 但 insertBefore=true → 豁免 → 继续
         dependsOn=null → deps met
         condition=null → MET
  → return s-ins ✅

s-ins 执行完成 → evaluateConditionalAnswers → 无条件性回答 →
findNextPendingStep:
  s-2: index=3 > floor=1, insertBefore=false → DEFERRED
  s-3: index=4 > floor=1, insertBefore=false → DEFERRED
  → return -1
→ popTopInterrupted: s-1 → 重新提问 ✅
```

**insertBefore=true 是 interruptedFloor 的豁免阀**：它告诉调度器"这个步骤虽然 index > floor，但它是打岔步骤，必须在 INTERRUPTED 恢复之前执行"。

### 8.4 默认值为什么必须是 false

| 默认值 | 原始步骤行为 | INSERT 步骤行为 | interruptedFloor 效果 |
|--------|------------|---------------|---------------------|
| `true` | insertBefore=true → 豁免 | insertBefore=true → 豁免 | **死代码**：所有步骤都豁免，floor 从不 defer |
| `false` | insertBefore=false → 被 defer | insertBefore=true → 豁免 | **正常**：原始步骤被 defer，INSERT 步骤豁免 |

`insertBefore=true` 作为默认值导致 interruptedFloor 完全不生效——这就是之前 S5 场景下原始 PENDING 步骤在 INTERRUPTED 之前执行的根本原因。

### 8.5 insertBefore 的设置时机

| 步骤来源 | insertBefore 值 | 设置位置 |
|---------|-----------------|---------|
| PlanParser（初始计划） | `false`（默认值） | `OrchestrationStep` 字段默认 |
| DecomposeOperation INSERT BEFORE | `true` | `DecomposeOperation.insertBefore` 默认 true，`createInsertedSteps` 中 `newStep.setInsertBefore(op.isInsertBefore())` |
| DecomposeOperation INSERT AFTER | `false`（LLM 指定） | `DecomposeOperation.insertBefore` 由 LLM 输出 JSON 的 `insertBefore` 字段决定 |

---

## 九、description 与 rewrittenInput 深度分析

### 9.1 两者的定义

| 字段 | 定义 | 来源 | 示例 |
|------|------|------|------|
| `description` | 步骤的自然语言描述——**给人看**的步骤摘要 | PlannerAgent LLM 输出的 JSON `description` 字段 | "查询账户余额信息" |
| `rewrittenInput` | 步骤的自包含输入——**给 Agent 看**的完整执行指令 | PlannerAgent LLM 输出的 JSON `rewrittenInput` 字段（fallback 到 description） | "查询华夏现金宝货币基金的可用余额和持仓信息" |

**为什么需要两个**：

- `description` 是**概要**（observability）：用于 `CURRENT_ACTION`、`NEXT_ACTION`、日志、前端展示。短、稳定、不随执行上下文变化。
- `rewrittenInput` 是**指令**（execution）：用于 ReactAgent 的 user message。长、详细、包含具体参数和上下文。随执行过程中不断 enriched。

**类比**：`description` 是函数签名，`rewrittenInput` 是函数调用参数。

### 9.2 PlanParser 中的初始赋值

```java
// PlanParser.parsePlanIntoSteps
step.setDescription(stepNode.path("description").asText(""));
step.setRewrittenInput(stepNode.path("rewrittenInput").asText(
    stepNode.path("description").asText("")));  // fallback to description
```

**赋值逻辑**：
1. `description` 从 JSON 的 `description` 字段读取
2. `rewrittenInput` 从 JSON 的 `rewrittenInput` 字段读取，**如果不存在则 fallback 到 `description`**
3. 这意味着 PlannerAgent 可以只为简单步骤提供 `description`，`rewrittenInput` 自动 fallback

### 9.3 两者怎样被使用

#### description 的使用场景

| 使用位置 | 用途 | 代码 |
|---------|------|------|
| `OrchestrationStep.describe()` | 可观测性展示 | `intent + "→" + description` |
| `StepPreparator` 第 139-142 行 | `rewrittenInput` 为空时的 fallback | `initialInput = step.getDescription()` |
| `DecomposeOperationExecutor.enrichRewrittenInputFromCompletedSiblingStep` | INSERT 步骤 enriched 时的上下文来源 | `priorDesc = s.getDescription()` → `"转2000元（之前：向须珏华转账1000元作为家用）"` |

#### rewrittenInput 的使用场景

| 使用位置 | 用途 | 代码 |
|---------|------|------|
| `StepPreparator` 第 139 行 | ReactAgent 的 user message 来源 | `initialInput = step.getRewrittenInput()` |
| `OrchestrationStep.applyAnswerInput` | 用户回答后更新步骤输入 | `this.rewrittenInput = sanitized` |
| `buildCompletedStepsSummary` | REPLANNING 上下文 | `s.getRewrittenInput()` |
| `buildPendingStepsSummary` | REPLANNING 上下文 | `s.getRewrittenInput()` |
| `enrichWithCompletedStepContext` | 同意图已完成步骤上下文 | `s.getRewrittenInput()` |

**核心差异**：`description` 只读不改（PlanParser 设一次，之后只用于展示和 fallback）。`rewrittenInput` 会被多次改写——applyAnswerInput、enrichRewrittenInputFromCompletedSiblingStep、StepInputEnricher pipeline。

### 9.4 enrichment 管线：从 rewrittenInput 到 ReactAgent 收到的最终输入

```
原始 rewrittenInput（PlanParser 或 createInsertedSteps 设的）
  │
  ├─① enrichRewrittenInputFromCompletedSiblingStep（DecomposeOperationExecutor，创建时）
  │    └ 拼接：rewrittenInput + "（之前：" + priorStep.description + "）"
  │
  ├─② StepPreparator.prepareStep（执行时）
  │    ├─ rewrittenInput 为空？fallback 到 description
  │    ├─ cancelSignal？覆盖为强制调 L2 工具指令
  │    │
  │    ├─③ StepInputEnricher.executeEnrichmentPipeline
  │    │    ├─ step boundary：拼接步骤边界指令（第几步、intent、约束）
  │    │    ├─④ enrichWithCompletedStepContext：拼接同意图已完成步骤的 rewrittenInput
  │    │    ├─⑤ enrichWithPriorStepResults：拼接 STEP_RESULTS 中所有 s-* 开头的结构化摘要
  │    │    ├─⑥ buildSkillInstruction：SKILL 步骤注入 SKILL.md 方法论
  │    │    └─⑦ enrichWithL1Context：拼接 L1 上下文 + threadId 传递
  │    │
  │    └─⑧ Skill resume：拼接 waitingQuestion + 用户回答的 Q&A 上下文
  │        └─⑨ enrichWithMemoryHistory：拼接对话历史摘要
  │
  └→ 最终 enrichedInput → UserMessage → ReactAgent
```

### 9.5 enrichment 是拼接还是改写？

| 阶段 | 方式 | 代码证据 | 性质 |
|------|------|---------|------|
| ① enrichRewrittenInputFromCompletedSiblingStep | **拼接** | `currentInput + "（之前：" + priorDesc + "）"` | 附加上下文，不改原始内容 |
| ③ step boundary | **拼接** | `rewrittenInput + buildStepBoundary(...)` | 附加约束指令 |
| ④ enrichWithCompletedStepContext | **拼接** | `enriched.append("\n\n【同意图已完成步骤上下文...】")` | 附加上下文 |
| ⑤ enrichWithPriorStepResults | **拼接** | `enriched.append("\n\n【前序步骤结果...】")` | 附加所有前序步骤的结构化结果 |
| ⑥ buildSkillInstruction | **拼接** | `rewrittenInput + skillInstruction` | 注入 SKILL 方法论 |
| ⑦ enrichWithL1Context | **拼接** | `enriched.append("\n\n【L1上下文...】")` | 附加 L1 上下文 |
| ⑧ Skill resume Q&A | **改写** | `enrichedInput = "【之前你问了...】\n用户回答: " + enrichedInput` | 包装原始输入为 Q&A 格式 |
| ⑨ enrichWithMemoryHistory | **拼接** | `enriched.append("\n\n【对话历史摘要...】")` | 附加对话历史 |

**结论**：
- **大部分是拼接**（append 上下文信息），原始 `rewrittenInput` 的内容**完整保留**
- **唯一例外**是 Skill resume 的 Q&A 注入，它用 `【之前你问了...】\n用户回答:` **包装**原始输入——但原始输入仍然完整出现在 "用户回答:" 后面
- **没有真正改写**：没有任何 enrichment 阶段会修改/替换 `rewrittenInput` 中的原始内容（删改、缩写、重述）

### 9.6 enrichment 是基于前一个 step_result 还是全部前序信息？

| 阶段 | 信息范围 | 代码证据 |
|------|---------|---------|
| ① enrichRewrittenInputFromCompletedSiblingStep | **同 intent 的 COMPLETED 步骤**的 `description` | `newStep.getIntent().equals(s.getIntent()) && s.getStatus() == COMPLETED` → 只看同 intent，只取第一个 |
| ④ enrichWithCompletedStepContext | **同 intent 的所有 COMPLETED 步骤**的 `rewrittenInput` | `currentStep.getIntent().equals(s.getIntent()) && s.getStatus() == COMPLETED` → 同 intent，但取所有 |
| ⑤ enrichWithPriorStepResults | **所有前序步骤的 STEP_RESULTS**（`s-*` 开头的 key） | 遍历 `stepResults` 所有 entry，不限 intent/domain → **全部前序信息** |
| ⑦ enrichWithL1Context | **当前 domain 的 L1 上下文** | `domainServiceRegistry.getHandler(stepDomain)` → 当前 domain 的 L1 |
| ⑨ enrichWithMemoryHistory | **全局对话历史** | `globalSessionStore.formatRecentItems(sessionId, orchMaxMessages)` → 全部历史 |

**结论**：
- ①④ 是**同意图范围**的 enrichment（只在同 intent 的步骤间传递上下文，如"再转2000"需要知道之前"转给我妈"的收款人）
- ⑤ 是**全前序范围**的 enrichment（所有已完成步骤的结构化结果都拼接，ReactAgent 可以引用任何前序步骤的数据，如"余额的一半"引用 BILL_QUERY 的可用余额）
- ⑦⑨ 是**全局范围**的 enrichment（L1 上下文、对话历史）
- **不是只基于前一个 step_result**，而是根据不同阶段选择不同范围

---

## 十、Condition 判断机制深度分析

### 10.1 条件的来源

条件有两个来源：

| 来源 | 设置时机 | 示例 |
|------|---------|------|
| PlannerAgent 初始计划 | PlanParser 解析 JSON 的 `condition` 字段 | `condition="可用余额>50000"` |
| DecomposeOperation INSERT | `createInsertedSteps` 中从 `op.getCondition()` 设置 | 用户说"超5000就再转2000" → `condition="收入>5000"` |

### 10.2 条件评估的两种场景

#### 场景 A：findNextPendingStep 中的步骤条件评估

在 `findNextPendingStep` 中，每个 PENDING 步骤通过 `conditionEvaluator.evaluateStepCondition(step, steps, stepResults)` 评估：

- **MET** → 返回此步骤（可以执行）
- **NOT_MET** → 标记 SKIPPED（条件不满足，不需要执行）
- **NOT_EVALUABLE** → 保留 PENDING（数据不可用，稍后可能满足）

#### 场景 B：evaluateConditionalAnswers 中的条件性回答评估

在 `evaluateConditionalAnswers` 中，当一个步骤完成时，检查是否有 INTERRUPTED 步骤的 `ConditionalAnswer` 依赖此步骤：

- `findConditionalAnswerTarget` → 找到 INTERRUPTED 步骤 → 评估其 ConditionalAnswer 的 condition
- **MET** → auto-resume（用 answerIfMet 回答）
- **NOT_MET + cancelIfNotMet** → CANCELLED
- **NOT_MET + !cancelIfNotMet** → 清除 conditionalAnswer，fall through 到 popTopInterrupted
- **NOT_EVALUABLE** → 清除 conditionalAnswer，fall through 到 popTopInterrupted

### 10.3 条件评估管线：classify → route → evaluate

```
condition 字符串（如 "可用余额>50000且发了工资"）
  │
  ├─ ConditionClassifier.classify(condition)
  │    ├─ 含 "且/并且/或/或者" → COMPOUND
  │    ├─ 含 比较符+数字+字段名 → NUMERIC
  │    └─ 其他 → SEMANTIC
  │
  ├─ COMPOUND → evaluateCompoundCondition
  │    ├─ splitCompound → 拆分为子条件列表
  │    └─ 递归 evaluateCondition 每个子条件 → AND/OR 短路合并
  │
  ├─ NUMERIC → evaluateNumericCondition
  │    ├─ NumericCondition.parse → 字段名 + 运算符 + 阈值
  │    ├─ FieldTargetedExtractor.extract → 从 stepResults 提取字段值
  │    ├─ 字段未找到 → 尝试 alias fields（ConditionFieldProviderResolver）
  │    ├─ alias 也未找到 → fallback 到 LLM 评估
  │    └─ 比较：value op threshold → MET / NOT_MET
  │
  └─ SEMANTIC → evaluateWithLLM
       ├─ 加载 prompts/orch-condition-eval.st 模板
       ├─ 渲染：{condition} + {step_results}
       ├─ conditionChatClient.prompt().user(prompt).call().content()
       └─ 解析 LLM 响应 → "true"→MET / "false"→NOT_MET / "unevaluable"→NOT_EVALUABLE
```

### 10.4 结果范围限定（scoped resolution）

条件评估**不是**对所有 stepResults 盲目评估，而是通过 `filterResultsByDependency` 限定到依赖步骤的结果：

```java
// ConditionEvaluator.filterResultsByDependency
Map<String, Object> filteredResults = new LinkedHashMap<>();
for (String depId : depIdentifiers) {
    OrchestrationStep depStep = StepFinder.findById(allSteps, depId);
    String outputKey = domainOutputKeyResolver.getOutputKey(depStep.getDomain());
    // 只加入该依赖步骤的 outputKey 和 stepId 对应的结果
    filteredResults.put(outputKey, allResults.get(outputKey));
    filteredResults.put(stepIdKey, allResults.get(stepIdKey));
    // 还加入 _display 变体（自然语言形式，供 FieldTargetedExtractor 匹配中文字段名）
}
```

**为什么范围限定**：防止跨步骤污染。例如 TRANSFER 步骤的流水号 "TXN277519" 可能被误匹配为收入数值。限定到依赖步骤的结果，只评估相关数据。

**特殊情况**：`dependsOnStepIds` 为 null/empty 时，退化为评估所有结果（向后兼容）。

### 10.5 条件评估方法汇总

| 方法 | 场景 | 结果范围 | 评估方式 |
|------|------|---------|---------|
| `evaluateStepCondition` | findNextPendingStep 中 | dependsOnStepIds 限定的步骤 | classify → route → evaluate |
| `evaluateConditionalAnswerCondition` | evaluateConditionalAnswers 中 | ConditionalAnswer.dependsOnStepId 限定的步骤 | classify → route → evaluate |
| `evaluateCondition` | 内部核心方法 | 调用者传入的 filteredResults | classify → NUMERIC/SEMANTIC/COMPOUND |
| `evaluateNumericCondition` | NUMERIC 类型 | 调用者传入 | parse → extract → compare |
| `evaluateWithLLM` | SEMANTIC 类型 | 调用者传入 | LLM prompt → parse response |
| `evaluateCompoundCondition` | COMPOUND 类型 | 调用者传入 | 递归 evaluateCondition + AND/OR 短路 |

### 10.6 三态结果（ConditionResult）

| 结果 | 含义 | findNextPendingStep 行为 | evaluateConditionalAnswers 行为 |
|------|------|------------------------|------------------------------|
| **MET** | 条件满足 | 返回此步骤执行 | auto-resume INTERRUPTED 步骤 |
| **NOT_MET** | 条件不满足 | 标记 SKIPPED | cancelIfNotMet→CANCELLED / 否则清除 conditionalAnswer |
| **NOT_EVALUABLE** | 无法判定（数据缺失） | 保留 PENDING（不执行也不跳过） | 清除 conditionalAnswer → popTopInterrupted |

**NOT_EVALUABLE 的关键意义**：它是一个"诚实信号"——评估器说"我无法判断"，而不是猜一个结果。这让调用者可以做出合理决策（保留 PENDING 等数据可用后再评估），而不是基于不完整数据做出错误判断。
