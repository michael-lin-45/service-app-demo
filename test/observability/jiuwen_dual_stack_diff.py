# -*- coding: utf-8 -*-
"""FE-11 双栈同数据差分（确定性腿）。

三腿对账，全部只读：
  A  UI 字典（mobile-ai-bank-ui/src/data/accounts.ts）↔ 本场景逐字段；
  B  Spring 种子库（scripts/wealth/db/init_db.py 沈砚 customer_account）↔ 本场景；
  C  Jiuwen 只读 upstream（BankTools.java）↔ 场景 jiuwen_leg 记录；
     与权威腿的分歧按 FE-11 判据【报告不改】——记录必须与 upstream 现值一致，
     否则说明 upstream 换版而场景未更新（退出 1）。

退出码：0=全部对账成立（含已记录分歧与现值一致）；1=任何字段失配/结构失败。
用法：python -X utf8 test/observability/jiuwen_dual_stack_diff.py
      [--ui-repo D:/GitHub/mobile-ai-bank-ui]
      [--closure D:/GitHub/closures/bank-result-consumer-1019]
"""
import argparse
import hashlib
import json
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]


def canonical_sha256(payload: dict) -> str:
    body = {k: v for k, v in payload.items() if k != "canonical_sha256"}
    return hashlib.sha256(
        json.dumps(body, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")
    ).hexdigest()


def parse_ui_accounts(path: Path) -> dict:
    text = path.read_text(encoding="utf-8")
    accounts = {}
    for block in re.finditer(r"\{\s*accountId:\s*'([^']+)'(.*?)\}", text, re.S):
        account_id, body = block.group(1), block.group(2)

        def field(name):
            found = re.search(name + r":\s*'([^']*)'", body)
            return found.group(1) if found else None

        accounts[account_id] = {
            "type": field("type"),
            "label": field("label"),
            "last4": field("last4"),
            "balance": (field("balance") or "").replace(",", ""),
            "isDefault": "isDefault: true" in body,
        }
    return accounts


def parse_seed_accounts(path: Path) -> dict:
    text = path.read_text(encoding="utf-8")
    accounts = {}
    row = re.compile(
        r'\("(ACC_[A-Z0-9_]+)",\s*"沈砚",\s*"([A-Z_]+)",\s*"([^"]+)",\s*"(\d+)",\s*'
        r"([\d.]+),\s*\"CNY\",\s*\"ACTIVE\",\s*([01])\)"
    )
    for match in row.finditer(text):
        account_id, account_type, label, last4, balance, default = match.groups()
        accounts[account_id] = {
            "type": account_type,
            "label": label,
            "last4": last4,
            "balance": f"{float(balance):.2f}",
            "isDefault": default == "1",
        }
    return accounts


def parse_jiuwen_bank_tools(path: Path) -> dict:
    text = path.read_text(encoding="utf-8")
    balance = re.search(r'"balance",\s*([\d.]+)D,\s*"currency",\s*"CNY"', text)
    account_label = re.search(r'text\(inputs\.get\("account"\),\s*"([^"]+)"\)', text)
    recommendations = []
    pattern = re.compile(
        r'Map\.of\("product",\s*"([^"]+)",\s*"risk",\s*"([^"]+)",\s*"annualRate",\s*"([^"]+)"\)'
    )
    for product, risk, rate in pattern.findall(text):
        recommendations.append({"product": product, "risk": risk, "annualRate": rate})
    return {
        "balance": {"value": balance.group(1) if balance else None, "currency": "CNY",
                     "account_label": account_label.group(1) if account_label else None},
        "wealth_recommendations": recommendations,
    }


def compare(label: str, expected: dict, actual: dict, failures: list, matrix: list):
    for account_id, fields in expected.items():
        row = actual.get(account_id)
        if row is None:
            failures.append(f"{label}: 缺少 {account_id}")
            matrix.append((label, account_id, "-", "MISSING"))
            continue
        for field, want in fields.items():
            got = row.get(field)
            ok = str(want) == str(got)
            matrix.append((label, f"{account_id}.{field}", want, got))
            if not ok:
                failures.append(f"{label}: {account_id}.{field} 期望 {want!r} 实得 {got!r}")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--ui-repo", default="D:/GitHub/mobile-ai-bank-ui")
    parser.add_argument("--closure", default="D:/GitHub/closures/bank-result-consumer-1019")
    args = parser.parse_args()

    scenario_path = REPO / "test/observability/jiuwen_dual_stack_scenario.json"
    scenario = json.loads(scenario_path.read_text(encoding="utf-8"))
    failures = []
    matrix = []

    recorded_hash = scenario.get("canonical_sha256")
    computed = canonical_sha256(scenario)
    matrix.append(("scenario", "canonical_sha256", "match" if recorded_hash else "absent", computed[:16]))
    if recorded_hash != computed:
        failures.append(f"scenario hash 失配：文件 {recorded_hash} 实算 {computed}")

    expected_accounts = {
        row["accountId"]: {k: row[k] for k in ("type", "label", "last4", "balance", "currency", "isDefault")
                           if k in row}
        for row in scenario["accounts"]
    }
    expected_accounts = {
        account_id: {k: v for k, v in fields.items() if k != "currency"}
        for account_id, fields in expected_accounts.items()
    }

    ui_path = Path(args.ui_repo) / "src/data/accounts.ts"
    seed_path = REPO / "scripts/wealth/db/init_db.py"
    bank_tools = Path(args.closure) / (
        "platform/demo/mobile-bank-jiuwen-java/upstream/bank-intent-acceptance-demo/"
        "bank-demo-common/src/main/java/com/openjiuwen/example/bankintent/agent/BankTools.java"
    )
    for label, path in (("ui-dictionary", ui_path), ("spring-seed", seed_path), ("jiuwen-upstream", bank_tools)):
        if not path.exists():
            failures.append(f"{label}: 文件不存在 {path}")

    if not failures:
        compare("A ui-dictionary", expected_accounts, parse_ui_accounts(ui_path), failures, matrix)
        compare("B spring-seed", expected_accounts, parse_seed_accounts(seed_path), failures, matrix)

        jiuwen_expected = scenario["jiuwen_leg"]
        jiuwen_actual = parse_jiuwen_bank_tools(bank_tools)
        if jiuwen_actual["balance"] != jiuwen_expected["balance"]:
            failures.append(f"C jiuwen 记录与现实不符 balance：记录 {jiuwen_expected['balance']} 实得 {jiuwen_actual['balance']}")
        if jiuwen_actual["wealth_recommendations"] != jiuwen_expected["wealth_recommendations"]:
            failures.append(f"C jiuwen 记录与现实不符 recommendations：记录 {jiuwen_expected['wealth_recommendations']} 实得 {jiuwen_actual['wealth_recommendations']}")
        matrix.append(("C jiuwen-upstream", "balance", jiuwen_expected["balance"]["value"],
                       jiuwen_actual["balance"]["value"]))

        authority_balance = expected_accounts["ACC_SHEN_01"]["balance"]
        print("[FE-11 分歧报告] 权威（Spring/沈砚默认卡）与 Jiuwen 演示值不同："
              f"{authority_balance} vs {jiuwen_actual['balance']['value']}；"
              "理财产品名两栈无交集。按判据【报告不改】，对齐需 upstream 换版或独立场景裁决。")

    print(f"{'='*72}\nFE-11 双栈差分矩阵（{len(matrix)} 项）")
    for label, field, want, got in matrix:
        mark = "OK " if str(want) == str(got) or want == "match" else "DIFF"
        print(f"[{mark}] {label:20s} {field:28s} 期望={want!r} 实得={got!r}")
    if failures:
        print(f"\nFAIL（{len(failures)} 项）：")
        for failure in failures:
            print(" -", failure)
        return 1
    print("\nPASS：UI 字典与 Spring 种子逐字段一致；Jiuwen 分歧与场景记录一致（已按判据报告）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
