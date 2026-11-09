# Account Asset Analysis Skill

## When to use
- The customer says "analyze my assets / finances / income and spending"
- The customer asks "is my asset allocation reasonable"
- A full picture of the customer's finances is needed before wealth planning
- Estimating the investable amount and risk tolerance
- Cross-domain case: query bills + query account -> comprehensive analysis -> wealth planning

## Analysis dimensions

### 1. Asset allocation analysis (core)
- Asset overview: total assets, available balance, frozen/held amounts
- Allocation structure: share and amount of stocks / wealth products / funds / insurance
- Allocation reasonableness:
  - Single asset share > 50% -> concentration too high, recommend diversification
  - Liquid assets (available balance + short-term wealth products) share -> ability to handle emergencies
  - Risk assets (stocks) vs steady assets (wealth products / insurance) ratio
- Liquidity check: whether the available balance covers 3-6 months of essential spending

### 2. Income and spending pattern analysis
- Income stability (monthly volatility)
- Income source structure (salary / investment returns / other)
- Trend (stable / rising / falling)
- Fixed spending share (rent / mortgage / insurance, etc.)
- Flexible spending share (dining / shopping / entertainment)
- Spending rigidity (a higher fixed share means stronger rigidity)

### 3. Saving and investment capacity analysis
- Average monthly savings
- Savings rate (savings / income)
- Savings-rate health check:
  - < 20% -> low, recommend optimizing spending
  - 20%-40% -> reasonable
  - > 40% -> healthy, consider increasing investment
- Monthly investable amount = monthly income - monthly essential spending - emergency reserve
- Adjust for spending rigidity

### 4. Overall risk assessment
- Asset concentration risk
- Liquidity risk (ability to meet emergency spending)
- Single income source risk
- Impact of the savings rate on risk tolerance
- Overall risk-tolerance rating (conservative / balanced / aggressive)

## Data acquisition
- Use the `bill_account_query` tool to obtain the account overview (assets / holdings / balance / last-3-month income and spending) - required
- Use the `bill_query` tool to obtain bill detail (income and spending flows for a period) - optional, only when the customer names a specific period
- WARNING: this skill never calls L2 tools directly - data is provided by prior steps and injected through inter-step data passing
- Default prior step: BILL_ACCOUNT_QUERY (required; provides assets and the last-3-month income and spending overview)

## Output format
```
## Account Asset Analysis

### 1. Asset allocation overview
- Total assets: [amount], of which available balance [amount]
- Holdings:
  - Stocks: [amount] (share [XX]%)
  - Wealth products: [amount] (share [XX]%)
  - Funds: [amount] (share [XX]%)
  - Insurance: [amount] (share [XX]%)
- Allocation review: [reasonable / concentrated / conservative], [specific suggestion]

### 2. Income and spending pattern
- Average monthly income: [amount], source: [salary / investments / other], stability: [high / medium / low]
- Average monthly spending: [amount], fixed spending share [XX]%, flexible spending share [XX]%
- Savings rate: [XX]%, [health assessment]

### 3. Investment capacity
- Monthly investable amount: about [amount]
- Liquidity cover: the available balance covers [XX] months of essential spending

### 4. Overall assessment and suggestions
- Risk tolerance: [conservative / balanced / aggressive]
- Main risk points: [concentration / liquidity / single income source / other]
- Allocation optimization: [specific suggestion]
```

## Notes
- The analysis relies on bill and account data provided by prior steps; when data is insufficient, fill the gap via ask_user
- Asset allocation analysis is the core of this skill - do not analyze income and spending while skipping asset allocation
- The savings rate is an estimate and must be confirmed with the customer in practice
- High spending rigidity -> keep a larger emergency reserve
- The analysis feeds the subsequent risk assessment and portfolio recommendation
