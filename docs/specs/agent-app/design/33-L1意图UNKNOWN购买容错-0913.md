# 33 - L1 意图 UNKNOWN 购买容错（0913）

> 关联：理财购买被拒答「该理财功能暂不支持」；SubGraphRouter / SubGraphResolver  
> 类型：路由稳定性  
> 日期：2026-09-13  
> 状态：**已按主人「修路由容错」施工**

## 1. 现象

同一句「我要购买稳利宝稳健版，金额10000元」：

- 17:42：`intent=WEALTH_PURCHASE`，进入购买图；
- 17:49：`intent=UNKNOWN`，`rewritten=无活跃意图，必定为新意图`，`REJECTED`，固定拒答。

不是购买脚本，也不是确认 Skill。L0 已进 WEALTH，L1 意图模型把购买判丢。

## 2. 根因

1. **模型不稳定**：`l1-intention-rules.st` 虽有「买/购买→WEALTH_PURCHASE」，但任务 2 允许「无法归入 → UNKNOWN」。短 JSON（约 33 字）只给 `intent_name=UNKNOWN`、省略 `rewritten_input`。
2. **解析兜底用了内部理由**：`parseRewriteResponse` 缺 `rewritten_input` 时用 Phase1 `reasoning`。无活跃意图短路的理由是「无活跃意图，必定为新意图」，于是日志里像提示词泄漏。
3. **UNKNOWN 直接拒**：`SubGraphResolver` 在 `fuzzyMatchIntent` / `guessIntentFromInput` **之前**就把 UNKNOWN `rejected()`。注册表里的关键词推断根本走不到。
4. **关键词表没有购买**：`guessIntentFromInput` 有转账/账单/筛选/解读，没有「购买/买入/金额」。

## 3. 修复（提示词 + 代码，双保险）

提示词单独改不够：模型仍会漏字段。代码必须在 UNKNOWN 时兜底。

### 3.1 提示词（`l1-intention.st` 与 `l1-intention-rules.st`）

- 购买/买入/要买 + 产品或金额 → **必须** `WEALTH_PURCHASE`，禁止 UNKNOWN。
- 给正例：「我要购买稳利宝稳健版，金额10000元」。
- `rewritten_input` 不可省略；自洽则用用户原话；禁止输出「无活跃意图」等内部句。
- UNKNOWN 仅留给知识问答/无 L2 子图。

### 3.2 解析

缺省或内部理由句的 `rewritten_input` → 回退为 **用户原话**，不用 Phase1 `reasoning`。

### 3.3 决议

`UNKNOWN` 先 `guessIntentFromInput(userInput)`：

| 信号 | 意图 |
|---|---|
| 购买 / 买入 / 申购 / 要买 / 想买 | `WEALTH_PURCHASE` |
| 「买」且含 金额/元/万 | `WEALTH_PURCHASE` |

推断到已注册意图则 `RESOLVED`；仍无则保持 `REJECTED`。不把「有什么可以买」单凭一个「买」判成购买。

## 4. 非目标

- 不改 L0 DomainRouter（账户卡误判闲聊是另一条）。
- 不改确认 Skill / 购买图 Gate。
- 不把知识问答强行送进购买图。

## 5. 问题处理及跟踪记录

| 日期 | 问题 | 处理 |
|---|---|---|
| 2026-09-13 | 日志 rewritten 像提示词泄漏 | 实为缺字段时套用 ContextRouter 短路 reasoning。解析回退改为用户原话。 |
| 2026-09-13 | UNKNOWN 且 belongs_to_domain=false | 关键词能推断出已注册意图时先恢复，避免提示词把购买写成 UNKNOWN+false 后走 REROUTE 而不是购买图。 |
