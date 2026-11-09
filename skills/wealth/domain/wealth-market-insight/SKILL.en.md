---
name: wealth-market-insight
description: Fetch a current market snapshot to support investment decisions. Reads the demo market data through an external script and combines it with the customer's holdings for a concise insight.
parameters: []
---

# Market Insight Skill

## When to use
- The customer asks "how is the market doing", "where is the index heading", or "what is the current market environment".
- The customer wants to understand the current market backdrop before making an investment decision.
- The insight is used as an input before a wider wealth-planning conversation.

## Difference from other intents
- **WEALTH_MARKET_INSIGHT (market insight)**: returns a concise summary of the current macro market snapshot.
- **WEALTH_RECOMMEND (personalized recommendation)**: recommends concrete products based on the customer's risk preference.
- **WEALTH_FILTER (product screening)**: lists wealth products that match explicit screening conditions.

## Workflow

### 1. Obtain the market snapshot
Call the `execute_script` tool to run the script:
```
execute_script(command="python scripts/seed/market_insight.py")
```
The script returns the current market snapshot (key indicators for A-shares, bonds, gold and so on).

### 2. Combine the customer context
Extract from the conversation history and completed step results:
- The customer's holdings (when an earlier BILL_ACCOUNT_QUERY step exists)
- The customer's risk preference (when an earlier WEALTH_RISK_ASSESSMENT step exists)

### 3. Output the insight summary
Combine the script snapshot with the customer context into a concise insight:

Format:
```
## Market Insight

**Snapshot**: [market data returned by the script]

**What it means for your current holdings**:
- [One or two concise points linking the customer's holdings with the snapshot]
- [Give general guidance when holding information is unavailable]

This Demo market information is for reference only and does not constitute investment advice.
```

## Prohibitions
- Never fabricate market data without calling `execute_script`; the snapshot must come from the script output.
- Never promise guaranteed returns or recommend a precise trading time.
- Never ignore the script snapshot and guess market moves independently.
