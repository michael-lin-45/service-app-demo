# Wealth Planning Report Skill

## When to use
- After risk assessment + product scan + portfolio recommendation have all completed, to produce the final report
- The customer asks for "a wealth planning proposal"
- Multi-step analysis results must be synthesized into a document the customer can understand

## Prerequisites
- Risk profile assessment result (from risk-profile-assessment or wealth_risk_assessment)
- Market product scan result (from market-product-scan)
- Portfolio recommendation (from portfolio-recommendation)

## Report structure

### 1. Executive summary
- One sentence stating the core recommendation
- Risk level + recommended plan + key figures

### 2. Risk profile
- Risk level and its main drivers
- Key findings from the assessment process
- Tone: professional but easy to understand

### 3. Market analysis and product screening
- Screening criteria (based on the risk profile)
- Overview of screening results
- Key product characteristics

### 4. Recommended portfolio
- Asset allocation ratios and the reasoning
- Allocation logic for each product
- Expected return and risk explanation

### 5. Action recommendations
- Concrete, actionable next steps
- Phased entry suggestions (if applicable)
- Periodic review suggestions

### 6. Risk disclosure
- Standard risk statement
- Allocation does not guarantee returns
- Adjust in time when market conditions change

## Synthesis method

### How to weave a coherent narrative
1. Start from the customer's needs, not from the products
2. Every recommendation needs a "why" that points to a specific finding in the risk assessment
3. State the conclusion first, then the reasoning
4. Figures must be concrete and recommendations must be actionable

### Tone and style
- Professional but easy to understand; avoid jargon
- Do not use vague words such as "maybe" or "perhaps" — give a clear recommendation
- Respect the customer's risk preference; never push products above their risk level

### Personalization
- If the customer cares about liquidity -> emphasize flexible redemption
- If the customer has had losses -> emphasize risk control and conservative options
- If the customer is new to investing -> simplify terminology and add explanations

## Output format
Generate a complete, structured Markdown report written for the customer to read.

## Notes
- The report must be based on the actual results of the preceding steps; never invent figures
- If the preceding steps lack information, ask the customer via ask_user; do not assume
- The risk disclosure is a compliance requirement and must be included
- The report is not static; advise the customer to review and adjust periodically
