# Personalized Wealth Recommendation Skill

## When to use
- The customer asks what to invest in, which wealth products suit them, or wants a portfolio recommendation.
- The customer states a risk preference but is unsure which products to choose.
- The answer needs a portfolio-level allocation built from the customer profile, not a simple product filter.

## Difference from WEALTH_FILTER
- **WEALTH_FILTER (product screening)**: the customer has an explicit risk preference and focus area; return the matching product list directly.
- **WEALTH_RECOMMEND (personalized recommendation)**: understand the need, define an allocation strategy, select products, explain the selection, and output an investment recommendation.

## Workflow

### 1. Understand the customer need
Extract from the conversation and collected parameters:
- Risk preference (Conservative / Balanced / Aggressive) - required
- Investment horizon (short-term under 1 year / medium-term 1-3 years / long-term over 3 years) - required
- Liquidity need (access anytime / lock-up acceptable) - optional; infer from the risk preference when absent
- Investment amount - optional

### 2. Define the allocation strategy
Choose the asset-allocation framework by risk preference:

**Conservative**
| Asset type | Share | Purpose |
|---|---|---|
| Cash and money-market funds | 40% | Emergency reserve and flexibility |
| Short-term fixed income | 45% | Stable growth |
| Medium/long-term fixed income | 15% | Yield enhancement |

**Balanced**
| Asset type | Share | Purpose |
|---|---|---|
| Cash and money-market funds | 20% | Flexible reserve |
| Fixed income | 50% | Portfolio anchor |
| Mixed / equity | 30% | Growth |

**Aggressive**
| Asset type | Share | Purpose |
|---|---|---|
| Cash and money-market funds | 5% | Minimum reserve |
| Fixed income | 20% | Base position |
| Equity | 55% | Main growth engine |
| Alternatives / thematic | 20% | Diversification and enhancement |

Adjust for liquidity:
- Short-term need: raise flexible redeemable exposure to 40% or more.
- Long-term need: locked products may take a larger share.

### 3. Obtain real product data
Call the query_products tool:
- Pass the customer's risk preference to obtain the matching product list.
- Call it more than once with different focusArea values when the allocation needs cross-category products.
- Never invent product names or data. Every product must come from the tool response.

### 4. Select products and explain the selection
From the products returned by query_products:
- Select the three to five products that best fit the allocation plan.
- Assign weights according to the allocation shares.
- For each product state the match rationale, its role in the portfolio, and the risk notice.
- Make sure the portfolio as a whole fits the customer's risk capacity.

### 5. Output the recommendation
Format:

```
## Investment Recommendation

**Risk level**: [Conservative/Balanced/Aggressive] | **Investment horizon**: [X] | **Liquidity**: [X]

### Recommended allocation
- [Product A]: Annualized Return [X]%, [Risk level], [Term/Liquidity], Code [CODE], Share XX%
  Rationale: [Why this product and its role in the portfolio]; Risk notice: [Risk to note]
- [Product B]: Annualized Return [X]%, [Risk level], [Term/Liquidity], Code [CODE], Share XX%
  Rationale: ...; Risk notice: ...
- [Product C]: ...

### Portfolio characteristics
- Expected return level: [description]
- Overall risk level: [description]
- Liquidity assessment: [description]
```

Product lines are a UI contract; follow this form exactly or the interface cannot render clickable product cards:
- One product per line, starting with `- [Product name]: `, fields separated by commas.
- Field order: `Annualized Return X%`, risk level (for example `Medium-low risk`), term/liquidity (`Flexible subscription and redemption`, `3-month lockup`), `Code [CODE]`, `Share XX%`.
- Do not use Markdown tables, tab-separated columns, or pack several products into one line.
- Keep the rationale line directly under the product line and do not prefix it with `-`, so the UI does not mistake it for a product line.

## Prohibitions
- Do not recommend products above the customer's risk level.
- Do not invent products without calling query_products; every product in the report must come from real tool data.
- Do not promise guaranteed returns.
- Do not ignore a risk preference the customer already stated.
