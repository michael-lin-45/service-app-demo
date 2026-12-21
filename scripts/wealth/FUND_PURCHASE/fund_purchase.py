#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
基金购买业务脚本——统一入口
用法: python scripts/wealth/FUND_PURCHASE/fund_purchase.py --action <action> [--customer-id 沈砚] [--fund-name 招商白酒] ...

Actions:
  resolve_fund          解析基金产品（名称/代码 → 详情）
  get_sale_facts        检查可售性
  get_demo_customer     演示购买只校验客户资格，不读取或补写风评
  get_prerequisites     检查前置条件（KYC/AML/风险评估状态）
  evaluate_suitability  适当性判定
  calculate_risk_score  风险评估评分 + 写入DB
  list_accounts         列出扣款账户
  get_balance           查询余额
  validate_purchase     验证购买金额
  get_fee               获取费率
  create_preview        创建预览
  verify_confirm        验证确认
  perform_auth          模拟强认证
  submit                模拟提交购买
  get_order_status      查询订单状态
"""

import argparse
import sys
import os
import json
import uuid
from datetime import datetime, timedelta

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
from db_helper import get_db, output, output_error


def _normalize_fund_query(query: str) -> list[str]:
    """
    从用户输入中提取多个候选查询词，覆盖常见格式：
    - "华夏现金宝货币基金(001051)" → ["华夏现金宝货币基金(001051)", "001051", "华夏现金宝货币基金", "华夏现金宝"]
    - "华夏现金宝" → ["华夏现金宝"]
    - "001051" → ["001051"]
    """
    import re
    candidates = [query]

    # 1. 提取括号内的代码：华夏现金宝货币基金(001051) → code="001051"
    m = re.search(r'[（(]([0-9]{6})[）)]', query)
    if m:
        code = m.group(1)
        candidates.append(code)
        # 去掉括号及内容：华夏现金宝货币基金(001051) → 华夏现金宝货币基金
        name_without_code = re.sub(r'[（(][0-9]{6}[）)]', '', query).strip()
        if name_without_code and name_without_code != query:
            candidates.append(name_without_code)

    # 2. 去常见后缀再试（基金子类型 + 基金）
    suffixes = [
        "货币基金", "混合基金", "股票基金", "债券基金", "指数基金", "QDII基金",
        "LOF基金", "ETF基金", "FOF基金",
        "基金", "理财产品", "理财", "产品", "指数", "LOF", "A", "C",
    ]
    for q in list(candidates):  # 对每个已有候选都尝试去后缀
        for suffix in suffixes:
            if q.endswith(suffix) and len(q) > len(suffix):
                stripped = q[:-len(suffix)].strip()
                if stripped and stripped not in candidates:
                    candidates.append(stripped)

    return candidates


def resolve_fund(args):
    """解析基金产品——名称/代码 → 详情。显式 fund code 只做精确匹配。"""
    explicit_code = (args.fund_code or "").strip()
    if explicit_code:
        with get_db() as conn:
            rows = conn.execute("""
                SELECT fund_code, fund_name, fund_short_name, fund_type, risk_level,
                       is_on_sale, min_amount, fee_rate, nav
                FROM fund_product
                WHERE fund_code = ?
            """, (explicit_code,)).fetchall()
        _emit_fund_rows(rows)
        return

    query = (args.fund_name or "").strip()
    if not query:
        output_error("MISSING_PARAM", "请提供基金名称或代码")
        return

    candidates = _normalize_fund_query(query)

    with get_db() as conn:
        rows = []
        for q in candidates:
            rows = conn.execute("""
                SELECT fund_code, fund_name, fund_short_name, fund_type, risk_level,
                       is_on_sale, min_amount, fee_rate, nav
                FROM fund_product
                WHERE fund_code = ? OR fund_name LIKE ? OR fund_short_name LIKE ?
            """, (q, f"%{q}%", f"%{q}%")).fetchall()
            if rows:
                break

    _emit_fund_rows(rows)


def _emit_fund_rows(rows):
    if not rows:
        output({"matches": 0, "candidates": []},
               {"fundPurchase.resolveMatches": 0})
    elif len(rows) == 1:
        r = rows[0]
        output(
            {"matches": 1, "fundCode": r["fund_code"], "fundName": r["fund_name"],
             "fundType": r["fund_type"], "riskLevel": r["risk_level"]},
            {"fundPurchase.fundCode": r["fund_code"], "fundPurchase.fundName": r["fund_name"],
             "fundPurchase.fundType": r["fund_type"], "fundPurchase.productRiskLevel": r["risk_level"],
             "fundPurchase.resolveMatches": 1}
        )
    else:
        candidates = [{"fundCode": r["fund_code"], "fundName": r["fund_name"],
                       "riskLevel": r["risk_level"]} for r in rows]
        output({"matches": len(rows), "candidates": candidates},
               {"fundPurchase.resolveMatches": len(rows),
                "fundPurchase.resolveCandidates": json.dumps(candidates, ensure_ascii=False)})


def get_sale_facts(args):
    """检查可售性"""
    code = args.fund_code or ""
    with get_db() as conn:
        row = conn.execute(
            "SELECT is_on_sale, sales_status, min_amount, max_amount, fee_rate, risk_level FROM fund_product WHERE fund_code = ?",
            (code,)).fetchone()
    if not row:
        output_error("NOT_FOUND", f"基金 {code} 不存在")
        return
    output(
        {"isOnSale": bool(row["is_on_sale"]), "salesStatus": row["sales_status"],
         "minAmount": row["min_amount"], "maxAmount": row["max_amount"],
         "feeRate": row["fee_rate"], "riskLevel": row["risk_level"]},
        {"fundPurchase.isOnSale": bool(row["is_on_sale"]),
         "fundPurchase.minAmount": row["min_amount"],
         "fundPurchase.maxAmount": row["max_amount"]}
    )


def get_demo_customer(args):
    """演示买入不读取风评表，保留真实客户资格检查。"""
    cid = args.customer_id or "沈砚"
    with get_db() as conn:
        cust = conn.execute(
            "SELECT kyc_passed, aml_passed, agreements_signed, customer_category FROM customer WHERE customer_id = ?",
            (cid,)).fetchone()
    if not cust:
        output_error("CUSTOMER_NOT_FOUND", f"客户 {cid} 不存在")
        return
    data = {"kycPassed": bool(cust["kyc_passed"]), "amlPassed": bool(cust["aml_passed"]),
            "agreementsSigned": bool(cust["agreements_signed"]), "customerCategory": cust["customer_category"]}
    return data


def demo_customer(args):
    data = get_demo_customer(args)
    if data:
        output(data, {"fundPurchase.customerId": args.customer_id or "沈砚",
                      **{f"fundPurchase.{key}": value for key, value in data.items()}})


def get_prerequisites(args):
    """保留完整风评查询供独立评估和原有脚本使用。"""
    data = get_demo_customer(args)
    if not data:
        return
    cid = args.customer_id or "沈砚"
    with get_db() as conn:
        risk = conn.execute(
            "SELECT assessment_status, risk_level FROM customer_risk_assessment WHERE customer_id = ?",
            (cid,)).fetchone()
    risk_status = risk["assessment_status"] if risk else "missing"
    risk_level = risk["risk_level"] if risk else None

    # 过期检查
    if risk_status == "valid":
        with get_db() as conn:
            r = conn.execute("SELECT expires_at FROM customer_risk_assessment WHERE customer_id = ?", (cid,)).fetchone()
            if r and r["expires_at"]:
                try:
                    if datetime.now() > datetime.fromisoformat(r["expires_at"]):
                        conn.execute("UPDATE customer_risk_assessment SET assessment_status = 'expired' WHERE customer_id = ?", (cid,))
                        risk_status = "expired"
                except (ValueError, TypeError):
                    # fail-closed: 无法解析过期时间 → 视为已过期（保守策略）
                    import sys as _sys
                    print(f"[WARN] 无法解析风险评估过期时间: {r['expires_at']}, 视为已过期", file=_sys.stderr)
                    risk_status = "expired"

    data.update(riskAssessmentStatus=risk_status, customerRiskLevel=risk_level)
    output(data, {"fundPurchase.customerId": cid,
                  **{f"fundPurchase.{key}": value for key, value in data.items()}})


def evaluate_suitability(args):
    """适当性判定"""
    cid = args.customer_id or "沈砚"
    fund_code = args.fund_code or ""
    with get_db() as conn:
        risk = conn.execute("SELECT risk_level FROM customer_risk_assessment WHERE customer_id = ?", (cid,)).fetchone()
        fund = conn.execute("SELECT risk_level FROM fund_product WHERE fund_code = ?", (fund_code,)).fetchone()

    if not risk or not risk["risk_level"]:
        output({"result": "unknown", "reason": "客户未完成风险评估"},
               {"fundPurchase.suitabilityResult": "unknown"})
        return
    if not fund:
        output_error("FUND_NOT_FOUND", f"基金 {fund_code} 不存在")
        return

    customer_level = risk["risk_level"]
    fund_level = fund["risk_level"]
    with get_db() as conn:
        rule = conn.execute(
            "SELECT result FROM suitability_rule WHERE customer_risk_level = ? AND fund_risk_level = ?",
            (customer_level, fund_level)).fetchone()

    result = rule["result"] if rule else "unknown"
    output({"result": result, "customerLevel": customer_level, "fundLevel": fund_level},
           {"fundPurchase.suitabilityResult": result})


def calculate_risk_score(args):
    """风险评估评分 + 写入DB"""
    cid = args.customer_id or "沈砚"
    age = args.age_range or ""
    income = args.income_stability or ""
    exp = args.investment_exp or ""
    loss = args.loss_tolerance or ""

    SCORE_MAP = {
        "30以下": 4, "30-45": 3, "45-60": 2, "60以上": 1, "<30": 4, ">60": 1,
        "稳定": 3, "一般": 2, "不稳定": 1,
        "丰富": 4, "3年以上": 3, "1-3年": 3, "有限": 2, "无": 1,
        "20%以上": 4, "能接受大幅亏损": 4, "10%-20%": 3, "能接受moderate": 3,
        "10%以下": 1, "不能接受亏损": 1, "不能接受": 1,
    }
    score = SCORE_MAP.get(age, 2) + SCORE_MAP.get(income, 2) + SCORE_MAP.get(exp, 2) + SCORE_MAP.get(loss, 2)
    if score <= 5:
        level = "保守"
    elif score <= 9:
        level = "稳健"
    elif score <= 12:
        level = "平衡"
    else:
        level = "进取"

    now = datetime.now()
    expires = now + timedelta(days=365)
    with get_db() as conn:
        conn.execute("""
            INSERT OR REPLACE INTO customer_risk_assessment
            (customer_id, risk_level, risk_score, assessment_status, age_range, income_stability,
             investment_exp, loss_tolerance, assessed_at, expires_at)
            VALUES (?, ?, ?, 'valid', ?, ?, ?, ?, ?, ?)
        """, (cid, level, score, age, income, exp, loss, now.isoformat(), expires.isoformat()))

    output({"riskLevel": level, "riskScore": score},
           {"fundPurchase.riskAssessmentStatus": "valid", "fundPurchase.customerRiskLevel": level,
            "risk.ageRange": age, "risk.incomeStability": income,
            "risk.investmentExperience": exp, "risk.lossTolerance": loss})


def list_accounts(args):
    """列出扣款账户"""
    cid = args.customer_id or "沈砚"
    with get_db() as conn:
        rows = conn.execute(
            "SELECT account_id, account_type, account_label, account_last4, balance, is_default "
            "FROM customer_account WHERE customer_id = ? AND status = 'ACTIVE' ORDER BY is_default DESC",
            (cid,)).fetchall()
    accounts = [{"accountId": r["account_id"], "type": r["account_type"],
                 "label": r["account_label"], "last4": r["account_last4"],
                 "balance": r["balance"], "isDefault": bool(r["is_default"])} for r in rows]
    output({"accounts": accounts, "count": len(accounts)},
           {"fundPurchase.availableAccounts": json.dumps(accounts, ensure_ascii=False)})


def get_balance(args):
    """查询余额"""
    aid = args.account_id or ""
    with get_db() as conn:
        row = conn.execute("SELECT balance FROM customer_account WHERE account_id = ?", (aid,)).fetchone()
    if not row:
        output_error("ACCOUNT_NOT_FOUND", f"账户 {aid} 不存在")
        return
    output({"balance": row["balance"]}, {"fundPurchase.accountBalance": row["balance"]})


def validate_purchase(args):
    """验证购买金额"""
    amount = float(args.amount or 0)
    fund_code = args.fund_code or ""
    account_id = args.account_id or ""

    with get_db() as conn:
        fund = conn.execute("SELECT min_amount, max_amount FROM fund_product WHERE fund_code = ?", (fund_code,)).fetchone()
        acct = conn.execute("SELECT balance FROM customer_account WHERE account_id = ?", (account_id,)).fetchone()

    if not fund:
        output_error("FUND_NOT_FOUND", f"基金 {fund_code} 不存在")
        return

    reasons = []
    if amount < fund["min_amount"]:
        reasons.append(f"最低购买金额 {fund['min_amount']} 元")
    if amount > fund["max_amount"]:
        reasons.append(f"最高购买金额 {fund['max_amount']} 元")
    if acct and amount > acct["balance"]:
        reasons.append(f"账户余额不足（当前余额 {acct['balance']} 元）")

    if reasons:
        output({"passed": False, "reasons": reasons})
    else:
        output({"passed": True}, {"fundPurchase.amount": amount, "fundPurchase.validated": True})


def get_fee(args):
    """获取费率"""
    fund_code = args.fund_code or ""
    amount = float(args.amount or 0)
    with get_db() as conn:
        row = conn.execute("SELECT fee_rate FROM fund_product WHERE fund_code = ?", (fund_code,)).fetchone()
    if not row:
        output_error("FUND_NOT_FOUND", f"基金 {fund_code} 不存在")
        return
    fee_rate = row["fee_rate"]
    fee_amount = round(amount * fee_rate, 2)
    output({"feeRate": fee_rate, "feeAmount": fee_amount},
           {"fundPurchase.subscriptionFee": fee_amount, "fundPurchase.totalFee": fee_amount,
            # 费率与费用要分开送：前者是比率（0.0012），后者是金额（元）。
            # 早先只送了金额，Java 侧却按「申购费率」展示，于是一条 10000 元的申购
            # 回执上会出现「申购费率：12.0」= 被读成 12%。
            "fundPurchase.subscriptionRate": fee_rate})


def create_preview(args):
    """创建预览"""
    fund_code = args.fund_code or ""
    amount = float(args.amount or 0)
    account_id = args.account_id or ""
    with get_db() as conn:
        fund = conn.execute("SELECT fund_name, risk_level, nav FROM fund_product WHERE fund_code = ?", (fund_code,)).fetchone()
        acct = conn.execute("SELECT account_label, account_last4 FROM customer_account WHERE account_id = ?", (account_id,)).fetchone()

    if not fund or not acct:
        output_error("DATA_MISSING", "基金或账户信息缺失")
        return

    preview_ref = f"PV-{uuid.uuid4().hex[:8]}"
    content = (f"基金名称: {fund['fund_name']}\n基金代码: {fund_code}\n风险等级: {fund['risk_level']}\n"
               f"购买金额: {amount} 元\n扣款账户: {acct['account_label']}\n"
               f"净值: {fund['nav']}\n预计份额: {round(amount / fund['nav'], 2) if fund['nav'] else '未知'}")
    output(
        {"previewRef": preview_ref, "previewContent": content, "mode": "transaction_enabled"},
        {"fundPurchase.previewRef": preview_ref, "fundPurchase.previewContent": content,
         "fundPurchase.mode": "transaction_enabled",
         "fundPurchase.debitAccount": account_id,
         "fundPurchase.debitAccountLabel": acct["account_label"]}
    )


def verify_confirm(args):
    """验证确认"""
    confirmed = args.confirmed == "true" or args.confirmed == "yes"
    confirmation_id = f"CFM-{uuid.uuid4().hex[:8]}"
    output({"confirmed": confirmed, "confirmationId": confirmation_id},
           {"fundPurchase.confirmed": confirmed, "fundPurchase.confirmationId": confirmation_id})


def perform_auth(args):
    """模拟强认证"""
    auth_id = f"AUTH-{uuid.uuid4().hex[:8]}"
    output({"authId": auth_id, "authStatus": "SUCCESS"},
           {"fundPurchase.authId": auth_id, "fundPurchase.authStatus": "SUCCESS"})


def submit(args):
    """模拟提交购买"""
    account_id = args.account_id or ""
    idempotency_key = args.idempotency_key or ""
    if not all(value.strip() for value in (args.customer_id, account_id, idempotency_key, args.auth_id)) \
            or idempotency_key != args.confirmation_id:
        output_error("SUBMIT_BINDING_INVALID", "模拟提交的账户、预览或授权绑定缺失或不一致")
        return
    with get_db() as conn:
        account = conn.execute(
            "SELECT account_label FROM customer_account "
            "WHERE account_id = ? AND customer_id = ? AND status = 'ACTIVE'",
            (account_id, args.customer_id)).fetchone()
    if not account:
        output_error("SUBMIT_ACCOUNT_UNAVAILABLE", "模拟提交账户不可用")
        return
    order_id = f"ORD-{uuid.uuid4().hex[:8]}"
    output({"orderId": order_id, "orderStatus": "ACCEPTED", "submittedAt": datetime.now().isoformat(),
            "accountId": account_id, "accountLabel": account["account_label"]},
           {"fundPurchase.orderId": order_id, "fundPurchase.orderStatus": "ACCEPTED",
            "fundPurchase.accountLabel": account["account_label"]})


def get_order_status(args):
    """返回模拟订单状态"""
    order_id = args.order_id or ""
    output({"orderId": order_id, "status": "ACCEPTED", "message": "模拟受理回执，仅供演示。"})


def eligibility_batch(args):
    """批量准入检查：get_sale_facts + evaluate_suitability（短路：不可售则不评适当性）"""
    cid = args.customer_id or "沈砚"
    fund_code = args.fund_code or ""

    with get_db() as conn:
        fund = conn.execute(
            "SELECT is_on_sale, sales_status, min_amount, max_amount, fee_rate, risk_level "
            "FROM fund_product WHERE fund_code = ?", (fund_code,)).fetchone()
        if not fund:
            output_error("FUND_NOT_FOUND", f"基金 {fund_code} 不存在")
            return

        is_on_sale = bool(fund["is_on_sale"])

        # 短路：不可售 → 直接返回，不评适当性
        if not is_on_sale:
            output(
                {"isOnSale": False, "salesStatus": fund["sales_status"], "suitabilityResult": "not_checked"},
                {"fundPurchase.isOnSale": False, "fundPurchase.suitabilityResult": "not_checked"})
            return

        # 可售 → 继续评适当性
        risk = conn.execute(
            "SELECT risk_level FROM customer_risk_assessment WHERE customer_id = ?", (cid,)).fetchone()
        if not risk or not risk["risk_level"]:
            output(
                {"isOnSale": True, "suitabilityResult": "unknown", "reason": "客户未完成风险评估"},
                {"fundPurchase.isOnSale": True, "fundPurchase.minAmount": fund["min_amount"],
                 "fundPurchase.maxAmount": fund["max_amount"], "fundPurchase.suitabilityResult": "unknown"})
            return

        customer_level = risk["risk_level"]
        fund_level = fund["risk_level"]
        rule = conn.execute(
            "SELECT result FROM suitability_rule WHERE customer_risk_level = ? AND fund_risk_level = ?",
            (customer_level, fund_level)).fetchone()
        result = rule["result"] if rule else "unknown"

        output(
            {"isOnSale": True, "salesStatus": fund["sales_status"],
             "minAmount": fund["min_amount"], "maxAmount": fund["max_amount"],
             "feeRate": fund["fee_rate"], "suitabilityResult": result,
             "customerLevel": customer_level, "fundLevel": fund_level},
            {"fundPurchase.isOnSale": True, "fundPurchase.minAmount": fund["min_amount"],
             "fundPurchase.maxAmount": fund["max_amount"], "fundPurchase.suitabilityResult": result})


def assembly_build(args):
    """批量交易组装：get_balance + validate_purchase + get_fee + create_preview（短路：验证失败则不继续）"""
    cid = args.customer_id or "沈砚"
    fund_code = args.fund_code or ""
    amount = float(args.amount or 0)
    account_id = args.account_id or ""

    with get_db() as conn:
        fund = conn.execute(
            "SELECT fund_name, risk_level, nav, min_amount, max_amount, fee_rate "
            "FROM fund_product WHERE fund_code = ?", (fund_code,)).fetchone()
        acct = conn.execute(
            "SELECT balance, account_label, account_last4 FROM customer_account WHERE account_id = ?",
            (account_id,)).fetchone()

    if not fund:
        output_error("FUND_NOT_FOUND", f"基金 {fund_code} 不存在")
        return
    if not acct:
        output_error("ACCOUNT_NOT_FOUND", f"账户 {account_id} 不存在")
        return

    # 1. 验证金额
    reasons = []
    if amount < fund["min_amount"]:
        reasons.append(f"最低购买金额 {fund['min_amount']} 元")
    if amount > fund["max_amount"]:
        reasons.append(f"最高购买金额 {fund['max_amount']} 元")
    if amount > acct["balance"]:
        reasons.append(f"账户余额不足（当前余额 {acct['balance']} 元）")

    if reasons:
        output(
            {"passed": False, "reasons": reasons, "balance": acct["balance"]},
            {"fundPurchase.accountBalance": acct["balance"]})
        return

    # 2. 计算费率
    fee_rate = fund["fee_rate"]
    fee_amount = round(amount * fee_rate, 2)

    # 3. 创建预览
    preview_ref = f"PV-{uuid.uuid4().hex[:8]}"
    content = (f"基金名称: {fund['fund_name']}\n基金代码: {fund_code}\n风险等级: {fund['risk_level']}\n"
               f"购买金额: {amount} 元\n扣款账户: {acct['account_label']}\n"
               f"净值: {fund['nav']}\n预计份额: {round(amount / fund['nav'], 2) if fund['nav'] else '未知'}")

    output(
        {"passed": True, "balance": acct["balance"],
         "feeRate": fee_rate, "feeAmount": fee_amount,
         "previewRef": preview_ref, "previewContent": content, "mode": "transaction_enabled"},
        {"fundPurchase.amount": amount, "fundPurchase.validated": True,
         "fundPurchase.accountBalance": acct["balance"],
         "fundPurchase.subscriptionFee": fee_amount, "fundPurchase.totalFee": fee_amount,
         # 见 get_fee()：费率与费用是两个量，必须分别送
         "fundPurchase.subscriptionRate": fee_rate,
         "fundPurchase.previewRef": preview_ref, "fundPurchase.previewContent": content,
         "fundPurchase.mode": "transaction_enabled",
         "fundPurchase.debitAccount": account_id,
         "fundPurchase.debitAccountLabel": acct["account_label"]})


# ─── 主入口 ───
ACTIONS = {
    "resolve_fund": resolve_fund,
    "get_sale_facts": get_sale_facts,
    "get_demo_customer": demo_customer,
    "get_prerequisites": get_prerequisites,
    "evaluate_suitability": evaluate_suitability,
    "eligibility_batch": eligibility_batch,
    "calculate_risk_score": calculate_risk_score,
    "list_accounts": list_accounts,
    "get_balance": get_balance,
    "validate_purchase": validate_purchase,
    "get_fee": get_fee,
    "create_preview": create_preview,
    "assembly_build": assembly_build,
    "verify_confirm": verify_confirm,
    "perform_auth": perform_auth,
    "submit": submit,
    "get_order_status": get_order_status,
}


def main():
    parser = argparse.ArgumentParser(description="基金购买业务脚本")
    parser.add_argument("--action", required=True, choices=list(ACTIONS.keys()))
    parser.add_argument("--customer-id", default="沈砚")
    parser.add_argument("--fund-name", default="")
    parser.add_argument("--fund-code", default="")
    parser.add_argument("--amount", default="")
    parser.add_argument("--account-id", default="")
    parser.add_argument("--age-range", default="")
    parser.add_argument("--income-stability", default="")
    parser.add_argument("--investment-exp", default="")
    parser.add_argument("--loss-tolerance", default="")
    parser.add_argument("--confirmed", default="")
    parser.add_argument("--confirmation-id", default="")
    parser.add_argument("--auth-id", default="")
    parser.add_argument("--idempotency-key", default="")
    parser.add_argument("--order-id", default="")
    args = parser.parse_args()

    try:
        ACTIONS[args.action](args)
    except Exception as e:
        output_error("SCRIPT_ERROR", str(e))


if __name__ == "__main__":
    main()
