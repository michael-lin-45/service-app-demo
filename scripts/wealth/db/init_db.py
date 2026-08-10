#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
基金购买 Mock 数据库初始化
运行一次即可创建所有表和测试数据

使用:
    cd D:\\mobile-agent\\mobile-ai-demo-enhanced-fix
    python scripts/wealth/db/init_db.py
"""

import sqlite3
import os
from datetime import datetime, timedelta

DB_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), "customer_risk.db")


def init_db():
    if os.path.exists(DB_PATH):
        os.remove(DB_PATH)
        print(f"[init] 已删除旧数据库: {DB_PATH}")

    conn = sqlite3.connect(DB_PATH)
    cursor = conn.cursor()

    # ================================================================
    # 1. 客户信息表
    # ================================================================
    cursor.execute("""
        CREATE TABLE IF NOT EXISTS customer (
            customer_id        TEXT PRIMARY KEY,
            name               TEXT NOT NULL,
            customer_type      TEXT NOT NULL DEFAULT 'NATURAL_RETAIL',
            channel            TEXT NOT NULL DEFAULT 'MOBILE_BANKING',
            kyc_passed         INTEGER NOT NULL DEFAULT 1,
            aml_passed         INTEGER NOT NULL DEFAULT 1,
            agreements_signed  INTEGER NOT NULL DEFAULT 1,
            customer_category  TEXT NOT NULL DEFAULT 'UNRESTRICTED'
        )
    """)

    # ================================================================
    # 2. 风险评估表
    # ================================================================
    cursor.execute("""
        CREATE TABLE IF NOT EXISTS customer_risk_assessment (
            customer_id        TEXT PRIMARY KEY,
            risk_level         TEXT,
            risk_score         INTEGER,
            assessment_status  TEXT NOT NULL DEFAULT 'missing',
            age_range          TEXT,
            income_stability   TEXT,
            investment_exp     TEXT,
            loss_tolerance     TEXT,
            assessed_at        TEXT,
            expires_at         TEXT,
            FOREIGN KEY (customer_id) REFERENCES customer(customer_id)
        )
    """)

    # ================================================================
    # 3. 基金产品表
    # ================================================================
    cursor.execute("""
        CREATE TABLE IF NOT EXISTS fund_product (
            fund_code       TEXT PRIMARY KEY,
            fund_name       TEXT NOT NULL,
            fund_short_name TEXT,
            fund_type       TEXT NOT NULL DEFAULT 'PUBLIC',
            risk_level      TEXT NOT NULL,
            is_on_sale      INTEGER NOT NULL DEFAULT 1,
            sales_status    TEXT,
            min_amount       REAL NOT NULL DEFAULT 100,
            max_amount       REAL NOT NULL DEFAULT 10000000,
            increment_amount REAL NOT NULL DEFAULT 100,
            fee_rate         REAL NOT NULL DEFAULT 0.0015,
            nav              REAL,
            nav_date         TEXT,
            fund_manager     TEXT,
            currency         TEXT NOT NULL DEFAULT 'CNY'
        )
    """)

    # ================================================================
    # 4. 客户账户表
    # ================================================================
    cursor.execute("""
        CREATE TABLE IF NOT EXISTS customer_account (
            account_id     TEXT PRIMARY KEY,
            customer_id    TEXT NOT NULL,
            account_type   TEXT NOT NULL,
            account_label  TEXT NOT NULL,
            account_last4  TEXT NOT NULL,
            balance        REAL NOT NULL DEFAULT 0,
            currency       TEXT NOT NULL DEFAULT 'CNY',
            status         TEXT NOT NULL DEFAULT 'ACTIVE',
            is_default     INTEGER NOT NULL DEFAULT 0,
            FOREIGN KEY (customer_id) REFERENCES customer(customer_id)
        )
    """)

    # ================================================================
    # 5. 适当性规则表
    # ================================================================
    cursor.execute("""
        CREATE TABLE IF NOT EXISTS suitability_rule (
            customer_risk_level  TEXT NOT NULL,
            fund_risk_level      TEXT NOT NULL,
            result               TEXT NOT NULL,
            PRIMARY KEY (customer_risk_level, fund_risk_level)
        )
    """)

    # ================================================================
    # 插入测试数据
    # ================================================================

    # ─── 5 个客户 ───
    customers = [
        # (customer_id, name, type, channel, kyc, aml, agreements, category)
        ("沈砚", "沈砚", "NATURAL_RETAIL", "MOBILE_BANKING", 1, 1, 1, "UNRESTRICTED"),
        ("林秀芬", "林秀芬", "NATURAL_RETAIL", "MOBILE_BANKING", 1, 1, 1, "UNRESTRICTED"),
        ("黄志强", "黄志强", "NATURAL_RETAIL", "MOBILE_BANKING", 1, 1, 1, "UNRESTRICTED"),
        ("周晓薇", "周晓薇", "NATURAL_RETAIL", "MOBILE_BANKING", 1, 1, 0, "UNRESTRICTED"),  # 协议未签
        ("吴国栋", "吴国栋", "NATURAL_RETAIL", "MOBILE_BANKING", 1, 1, 1, "RESTRICTED"),    # 受限客户
    ]
    cursor.executemany("""
        INSERT INTO customer
        (customer_id, name, customer_type, channel, kyc_passed, aml_passed, agreements_signed, customer_category)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
    """, customers)

    # ─── 风险评估（全部初始 missing）───
    risk_init = [
        ("沈砚", None, None, "missing", None, None, None, None, None, None),
        ("林秀芬", None, None, "missing", None, None, None, None, None, None),
        ("黄志强", None, None, "missing", None, None, None, None, None, None),
        ("周晓薇", None, None, "missing", None, None, None, None, None, None),
        ("吴国栋", None, None, "missing", None, None, None, None, None, None),
    ]
    cursor.executemany("""
        INSERT INTO customer_risk_assessment
        (customer_id, risk_level, risk_score, assessment_status,
         age_range, income_stability, investment_exp, loss_tolerance,
         assessed_at, expires_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    """, risk_init)

    # ─── 基金产品（8 只，覆盖 R1-R4 + 停售 + 私募）───
    funds = [
        # (code, name, short, type, risk, on_sale, status, min, max, inc, fee, nav, nav_date, manager, currency)
        # R1 低风险
        ("001051", "华夏现金宝货币基金",     "华夏现金宝",   "PUBLIC",  "R1", 1, "正常申购",  100, 10000000, 100, 0.0012, 1.0234, "2026-08-07", "华夏基金", "CNY"),
        ("003171", "鹏华安盈增新货币A",      "鹏华安盈增",   "PUBLIC",  "R1", 1, "正常申购",  100, 5000000,  100, 0.0012, 1.0567, "2026-08-07", "鹏华基金", "CNY"),

        # R2 中低风险
        ("519066", "汇添富蓝筹稳健混合",     "汇添富蓝筹",   "PUBLIC",  "R2", 1, "正常申购",  100, 5000000,  100, 0.0012, 2.3456, "2026-08-07", "汇添富基金","CNY"),
        ("006327", "已停售债券基金A",        "停售债券A",    "PUBLIC",  "R2", 0, "暂停申购",  100, 5000000,  100, 0.0012, 1.1234, "2026-08-07", "测试基金",  "CNY"),

        # R3 中高风险
        ("005827", "易方达蓝筹精选混合",     "易方达蓝筹",   "PUBLIC",  "R3", 1, "正常申购",  100, 5000000,  100, 0.0015, 3.0123, "2026-08-07", "易方达基金","CNY"),
        ("002340", "华夏行业景气混合",       "华夏行业景气", "PUBLIC",  "R3", 1, "正常申购",  100, 3000000,  100, 0.0015, 2.5678, "2026-08-07", "华夏基金",  "CNY"),

        # R4 高风险
        ("161725", "招商中证白酒指数LOF",    "招商白酒",     "PUBLIC",  "R4", 1, "正常申购",  100, 5000000,  100, 0.0015, 1.8901, "2026-08-07", "招商基金",  "CNY"),
        ("004854", "广发中证白酒指数A",      "广发白酒",     "PUBLIC",  "R4", 1, "正常申购",  100, 5000000,  100, 0.0015, 2.1234, "2026-08-07", "广发基金",  "CNY"),

        # 私募（测试排除）
        ("P00001", "高净值专享私募1号",      "私募1号",      "PRIVATE", "R4", 1, "正常申购",  1000000, 10000000, 10000, 0.015, 1.0000, "2026-08-07", "专户理财",  "CNY"),
    ]
    cursor.executemany("""
        INSERT INTO fund_product
        (fund_code, fund_name, fund_short_name, fund_type, risk_level,
         is_on_sale, sales_status, min_amount, max_amount, increment_amount,
         fee_rate, nav, nav_date, fund_manager, currency)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    """, funds)

    # ─── 客户账户 ───
    accounts = [
        # 沈砚：2 个账户（默认 + 理财）
        ("ACC_SHEN_01", "沈砚", "DEBIT_CARD",     "尾号****1234 储蓄卡", "1234", 85300.50, "CNY", "ACTIVE", 1),
        ("ACC_SHEN_02", "沈砚", "WEALTH_ACCOUNT", "尾号****5678 理财户", "5678", 200000.00,"CNY", "ACTIVE", 0),

        # 林秀芬：1 个账户
        ("ACC_LIN_01",  "林秀芬", "DEBIT_CARD",     "尾号****4321 储蓄卡", "4321", 15200.00, "CNY", "ACTIVE", 1),

        # 黄志强：3 个账户（含一个余额低的）
        ("ACC_HUANG_01", "黄志强", "DEBIT_CARD",     "尾号****8888 储蓄卡", "8888", 350000.00,"CNY", "ACTIVE", 1),
        ("ACC_HUANG_02", "黄志强", "SAVINGS_PASSBOOK","尾号****9999 活期存折","9999", 50000.00, "CNY", "ACTIVE", 0),
        ("ACC_HUANG_03", "黄志强", "WEALTH_ACCOUNT", "尾号****7777 理财户", "7777", 1200000.00,"CNY","ACTIVE", 0),

        # 周晓薇：2 个账户（含一个余额不足的）
        ("ACC_ZHOU_01",  "周晓薇", "DEBIT_CARD",     "尾号****1111 储蓄卡", "1111", 3200.00,  "CNY", "ACTIVE", 1),
        ("ACC_ZHOU_02",  "周晓薇", "DEBIT_CARD",     "尾号****2222 储蓄卡", "2222", 80000.00, "CNY", "ACTIVE", 0),

        # 吴国栋：1 个账户
        ("ACC_WU_01",    "吴国栋", "DEBIT_CARD",     "尾号****3333 储蓄卡", "3333", 65000.00, "CNY", "ACTIVE", 1),
    ]
    cursor.executemany("""
        INSERT INTO customer_account
        (account_id, customer_id, account_type, account_label, account_last4,
         balance, currency, status, is_default)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
    """, accounts)

    # ─── 适当性规则 ───
    rules = [
        # (customer_risk_level, fund_risk_level, result)
        ("保守", "R1", "matched"),
        ("保守", "R2", "mismatched"),
        ("保守", "R3", "mismatched"),
        ("保守", "R4", "mismatched"),

        ("稳健", "R1", "matched"),
        ("稳健", "R2", "matched"),
        ("稳健", "R3", "mismatched"),
        ("稳健", "R4", "mismatched"),

        ("平衡", "R1", "matched"),
        ("平衡", "R2", "matched"),
        ("平衡", "R3", "matched"),
        ("平衡", "R4", "mismatched"),

        ("进取", "R1", "matched"),
        ("进取", "R2", "matched"),
        ("进取", "R3", "matched"),
        ("进取", "R4", "matched"),
    ]
    cursor.executemany("""
        INSERT INTO suitability_rule
        (customer_risk_level, fund_risk_level, result)
        VALUES (?, ?, ?)
    """, rules)

    conn.commit()

    # ================================================================
    # 验证输出
    # ================================================================
    print("=" * 60)
    print(f"数据库初始化完成: {DB_PATH}")
    print("=" * 60)

    print(f"\n📋 客户 ({cursor.execute('SELECT COUNT(*) FROM customer').fetchone()[0]} 人):")
    for row in cursor.execute("SELECT customer_id, name, kyc_passed, aml_passed, agreements_signed, customer_category FROM customer"):
        kyc = "✅" if row[2] else "❌"
        aml = "✅" if row[3] else "❌"
        agr = "✅" if row[4] else "❌"
        cat = row[5]
        print(f"  {row[0]:6s} ({row[1]})  KYC:{kyc} AML:{aml} 协议:{agr} 类别:{cat}")

    print(f"\n📊 风险评估 ({cursor.execute('SELECT COUNT(*) FROM customer_risk_assessment').fetchone()[0]} 人):")
    for row in cursor.execute("SELECT customer_id, assessment_status, risk_level FROM customer_risk_assessment"):
        print(f"  {row[0]:6s}  状态:{row[1]:8s}  等级:{row[2] or '—'}")

    print(f"\n📈 基金产品 ({cursor.execute('SELECT COUNT(*) FROM fund_product').fetchone()[0]} 只):")
    for row in cursor.execute("SELECT fund_code, fund_short_name, fund_type, risk_level, is_on_sale, min_amount, fee_rate FROM fund_product"):
        sale = "在售" if row[4] else "停售"
        print(f"  {row[0]:8s} {row[1]:12s} 类型:{row[2]:7s} 风险:{row[3]} {sale} 最低:{row[5]:>10.0f} 费率:{row[6]*100:.2f}%")

    print(f"\n💰 客户账户 ({cursor.execute('SELECT COUNT(*) FROM customer_account').fetchone()[0]} 个):")
    for row in cursor.execute("""
        SELECT ca.customer_id, c.name, ca.account_label, ca.balance, ca.is_default
        FROM customer_account ca JOIN customer c ON ca.customer_id = c.customer_id
        ORDER BY ca.customer_id, ca.is_default DESC
    """):
        default = " ⭐默认" if row[4] else ""
        print(f"  {row[0]:6s} ({row[1]})  {row[2]:24s} 余额:{row[3]:>12,.2f}{default}")

    print(f"\n📋 适当性规则 ({cursor.execute('SELECT COUNT(*) FROM suitability_rule').fetchone()[0]} 条):")
    print("  客户等级 → 可购买基金风险等级:")
    for level in ["保守", "稳健", "平衡", "进取"]:
        allowed = cursor.execute(
            "SELECT GROUP_CONCAT(fund_risk_level) FROM suitability_rule WHERE customer_risk_level=? AND result='matched'",
            (level,)
        ).fetchone()[0]
        print(f"  {level} → {allowed}")

    conn.close()
    print("\n✅ 初始化完成。可以用以下命令测试:")
    print('  echo \'{"customerId":"沈砚","params":{"fundNameOrCode":"招商白酒"}}\' | python scripts/wealth/FUND_PURCHASE/resolve_fund_product.py')


if __name__ == "__main__":
    init_db()
