---
name: assembly
description: Collect the purchase amount and debit account, validate the transaction, retrieve the fee quote, and generate a preview after the suitability check passes.
---

# Transaction Entry and Preview

## Your role

Collect the customer's purchase amount and debit account in the specified order. Use the validation service to prepare the transaction preview. If you need customer input, call `l2_ask_user`. If the purchase cannot continue, explain the reason and stop.

Collect the facts. The gate decides whether the checks pass.

## Available tools

- `execute_script_stateful(command="...")` runs a Python business script, returns a `data` summary, and applies `stateUpdates` automatically.
- `l2_ask_user(question="...", paramName="...")` asks the customer for input. Stop after this call.

## Resume rule

The progress summary at the start of the input marks completed steps with ✅ and incomplete steps with ⬜. Start at the first ⬜ and reuse the results of completed steps without calling those tools again.

## Inputs

Use `{customerId}` from the current purchase and the fund code already saved in `fundPurchase.fundCode` by the eligibility skill.

## Execution steps

### Step 1 — Collect the purchase amount

- If the input includes an amount, proceed to step 2.
- Otherwise, call `l2_ask_user` with `paramName="ASK_AMOUNT"` and `question="How much would you like to invest?"`. Output “Please enter the amount you would like to invest” and stop.

### Step 2 — Find eligible debit accounts

```
execute_script_stateful(command="python scripts/wealth/FUND_PURCHASE/fund_purchase.py --action list_accounts --customer-id {customerId}")
```

- One eligible account: use it and proceed to step 3.
- Multiple eligible accounts: call `l2_ask_user` with `paramName="ASK_DEBIT_ACCOUNT"` and ask “Which account would you like to debit?” List each account's `label` on its own line. Output “Please select a debit account” and stop.
- No eligible accounts: output “No eligible debit account is available. The purchase has ended” and stop.

### Step 3 — Check the balance

Use the `accountId` from step 2.

```
execute_script_stateful(command="python scripts/wealth/FUND_PURCHASE/fund_purchase.py --action get_balance --customer-id {customerId} --account-id {accountId}")
```

- Sufficient funds: proceed to step 4.
- Insufficient funds: output “Your available balance is too low. Please choose another account or add funds” and stop.

### Step 4 — Validate the transaction

```
execute_script_stateful(command="python scripts/wealth/FUND_PURCHASE/fund_purchase.py --action validate_purchase --customer-id {customerId} --fund-code {fundCode} --amount {amount} --account-id {accountId}")
```

- `passed=true`: proceed to step 5.
- `passed=false`: call `l2_ask_user` with `paramName="ASK_AMOUNT_RETRY"`. Include the returned `reasons` and ask the customer to re-enter the amount. Output “Please re-enter the purchase amount” and stop.

### Step 5 — Retrieve the fee quote

```
execute_script_stateful(command="python scripts/wealth/FUND_PURCHASE/fund_purchase.py --action get_fee --customer-id {customerId} --fund-code {fundCode} --amount {amount}")
```

- If a fee is returned, proceed to step 6.
- If the lookup fails, output “We couldn't retrieve the fee. Please try again later” and stop.

### Step 6 — Create the preview

```
execute_script_stateful(command="python scripts/wealth/FUND_PURCHASE/fund_purchase.py --action create_preview --customer-id {customerId} --fund-code {fundCode} --amount {amount} --account-id {accountId}")
```

The tool writes `previewRef`, `previewContent`, and `mode` into state. Show `previewContent` verbatim. When `mode=preview_only`, append “This is a preview only. Trading is currently unavailable.” Then stop. The graph uses `mode` to determine whether to continue.

## Rules

- Follow the sequence. Skip only completed steps. Call `validate_purchase` before `create_preview`.
- After outputting a stop message or calling `l2_ask_user`, make no further tool calls. Tools write their own structured results into state.
- Use only the fee and preview disclosures returned by the tools. Do not estimate the fee or draft disclosures yourself.
- Show masked account labels only. Never show full account numbers.
- Do not predict returns or imply principal protection. Use the latest balance and limits.
- Do not split the order, change the amount, or select a different account.
- If a tool fails, say “The service is temporarily unavailable. Please try again later” and stop.
