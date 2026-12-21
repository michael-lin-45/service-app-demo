#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
基金购买 Mock 数据库初始化
运行一次即可创建所有表和测试数据

使用:
    python scripts/wealth/db/init_db.py --output path/to/new-customer.db
"""

import sqlite3
import os
from datetime import datetime, timedelta

DB_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), "customer_risk.db")


def init_db(db_path=DB_PATH):
    db_path = os.fspath(db_path)
    if os.path.exists(db_path):
        os.remove(db_path)
        print(f"[init] 已删除旧数据库: {db_path}")

    conn = sqlite3.connect(db_path)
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

    # ─── 基金产品（基础 9 只，覆盖 R1-R4 + 停售 + 私募）───
    #     ⚠️ 另有 11 只「与 ProductCatalog 对齐」的基金在列表末尾 —— 见那里的说明。
    #     两者合计 20 只，缺一不可：产品目录推荐出去的名字必须能在本表里查到，
    #     否则用户点「买入」会拿到「未找到匹配的基金」。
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

        # ─── 与 ProductCatalog 对齐的基金（11 只）───
        # 背景：wealthFilter 推荐的产品名来自 ProductCatalog（Java 常量目录），
        #       而购买链路的 resolve_fund 只查本表。此前本表只有上面 9 只，
        #       产品目录里那 11 个 type="基金" 的产品在表里查无此名，
        #       于是「产品卡给出稳利宝稳健版 → 点买入 → 未找到匹配的基金」。
        # 约定：fund_name 必须与 ProductCatalog 里的 name **逐字一致**（LIKE 匹配靠它）；
        #       fund_code 沿用目录里的 code，两个数据源因此可按 code 关联；
        #       min_amount 与目录展示的 minInvest 一致；nav 取目录的 family 申购单价。
        # 守护：ProductCatalogInvariantTest 保证目录里的基金名不会漏登记，
        #       本列表则保证登记过的一定能买 —— 改目录时两边一起改。
        #
        # R1 低风险
        ("JJ-KJ-WJ",  "科技稳健债基",        "科技稳健债基",  "PUBLIC", "R1", 1, "正常申购",  100,  5000000,  100, 0.0012, 1.0000, "2026-08-07", "测试基金",  "CNY"),
        ("WLB-HB",    "稳利宝货币基金",      "稳利宝货币",    "PUBLIC", "R1", 1, "正常申购",  1,    5000000,    1, 0,      1.0000, "2026-08-07", "测试基金",  "CNY"),

        # R2 中低风险
        ("JJ-KJ-HH",  "科技稳健混合基金",    "科技稳健混合",  "PUBLIC", "R2", 1, "正常申购",  100,  5000000,  100, 0.0015, 1.0000, "2026-08-07", "测试基金",  "CNY"),
        ("JJ-XNY-WJ", "新能源稳健债基",      "新能源稳健债基","PUBLIC", "R2", 1, "正常申购",  100,  5000000,  100, 0.0012, 1.0000, "2026-08-07", "测试基金",  "CNY"),
        ("HTF-WJ",    "汇添富稳健债券",      "汇添富稳健",    "PUBLIC", "R2", 1, "正常申购",  100,  5000000,  100, 0.0012, 1.2500, "2026-08-07", "测试基金",  "CNY"),

        # R3 中风险
        ("JJ-HS300",  "沪深300指数基金",     "沪深300",       "PUBLIC", "R3", 1, "正常申购",  10,   5000000,   10, 0.005,  1.0000, "2026-08-07", "测试基金",  "CNY"),

        # R4 高风险
        ("JJ-KJ-CZ",  "科技成长基金",        "科技成长",      "PUBLIC", "R4", 1, "正常申购",  1000, 5000000,  100, 0.012,  1.0000, "2026-08-07", "测试基金",  "CNY"),
        ("JJ-XNY-JQ", "新能源进取基金",      "新能源进取",    "PUBLIC", "R4", 1, "正常申购",  1000, 5000000,  100, 0.01,   1.0000, "2026-08-07", "测试基金",  "CNY"),

        # R5 高风险
        ("JJ-NY-JX",  "能源精选基金",        "能源精选",      "PUBLIC", "R5", 1, "正常申购",  1000, 5000000,  100, 0.01,   1.0000, "2026-08-07", "测试基金",  "CNY"),
        ("JJ-CZ-YX",  "成长优选基金",        "成长优选",      "PUBLIC", "R5", 1, "正常申购",  1000, 5000000,  100, 0.012,  1.0000, "2026-08-07", "测试基金",  "CNY"),
        ("HTF-JX",    "汇添富精选混合",      "汇添富精选",    "PUBLIC", "R5", 1, "正常申购",  1000, 5000000,  100, 0.015,  1.2500, "2026-08-07", "测试基金",  "CNY"),

        # ─── 与 ProductCatalog 对齐的理财（16 只）───
        # 理财产品在业务上不是基金，但本表实际承担的是**「可申购产品表」**的角色
        # （resolve_fund 是通用的产品解析入口）。不补它们，wealthFilter 的
        # default（稳健）分支「全部」输出 3 个产品里有 2 个买不了 —— 而那条路
        # 正是稳健型客户最常走的。
        # 约定同基金：name 与目录逐字一致、min_amount 对齐目录展示的 minInvest、
        #            nav 取目录 family 单价（理财多为 1.0000 面值）。
        # ⚠️ 起购金额按目录原样落库：note 稳利宝稳健版起购 1 万，用 1000 元试买
        #    会被 validate_purchase 正确拦下（「最低购买金额 10000 元」），那是业务
        #    行为不是故障 —— 演示时金额要给到起购线以上。
        #
        # R1 低风险
        ("WL-KJ-WJ",   "科技蓝筹稳健债",        "科技蓝筹稳健债",   "PUBLIC", "R1", 1, "正常申购", 10000, 5000000, 100, 0,     1.0000, "2026-08-07", "测试基金", "CNY"),
        ("WL-XNY-WJ-BS", "新能源稳健理财（保守型）", "新能源稳健理财保守", "PUBLIC", "R1", 1, "正常申购", 10000, 5000000, 100, 0,     1.0000, "2026-08-07", "测试基金", "CNY"),
        ("AXB-DQ",     "安心宝定期",            "安心宝定期",       "PUBLIC", "R1", 1, "正常申购", 50000, 5000000, 100, 0,     1.0000, "2026-08-07", "测试基金", "CNY"),
        ("WLB-BB",     "稳利宝保本版",          "稳利宝保本",       "PUBLIC", "R1", 1, "正常申购", 10000, 5000000, 100, 0,     1.0000, "2026-08-07", "测试基金", "CNY"),
        ("GZ-NHG",     "国债逆回购",            "国债逆回购",       "PUBLIC", "R1", 1, "正常申购", 1000,  5000000, 100, 0,     1.0000, "2026-08-07", "测试基金", "CNY"),
        ("ZZY",        "朝朝盈",                "朝朝盈",           "PUBLIC", "R1", 1, "正常申购", 1,     5000000, 1,   0,     1.0000, "2026-08-07", "Demo 产品目录", "CNY"),
        ("TTL",        "天天利",                "天天利",           "PUBLIC", "R1", 1, "正常申购", 1,     5000000, 1,   0,     1.0000, "2026-08-07", "测试基金", "CNY"),
        ("AXB",        "安心宝",                "安心宝",           "PUBLIC", "R1", 1, "正常申购", 50000, 5000000, 100, 0,     1.0000, "2026-08-07", "测试基金", "CNY"),

        # R2 中低风险
        ("WL-KJ-HH",   "科技稳健混合理财",      "科技稳健混合理财", "PUBLIC", "R2", 1, "正常申购", 10000, 5000000, 100, 0,     1.0000, "2026-08-07", "测试基金", "CNY"),
        ("WL-XNY-WJ",  "新能源稳健理财",        "新能源稳健理财",   "PUBLIC", "R2", 1, "正常申购", 10000, 5000000, 100, 0,     1.0000, "2026-08-07", "测试基金", "CNY"),
        ("WLB-WJ",     "稳利宝稳健版",          "稳利宝稳健",       "PUBLIC", "R2", 1, "正常申购", 10000, 5000000, 100, 0,     1.0000, "2026-08-07", "测试基金", "CNY"),
        ("WLB",        "稳利宝",                "稳利宝",           "PUBLIC", "R2", 1, "正常申购", 10000, 5000000, 100, 0,     1.0000, "2026-08-07", "测试基金", "CNY"),

        # R3 中风险
        ("YX-A",       "优选理财组合A",         "优选理财组合A",    "PUBLIC", "R3", 1, "正常申购", 10000, 5000000, 100, 0.003, 1.0000, "2026-08-07", "测试基金", "CNY"),

        # R4 中高风险
        ("TLL-JJ",     "天天利进取版",          "天天利进取",       "PUBLIC", "R4", 1, "正常申购", 1,     5000000, 1,   0,     1.0000, "2026-08-07", "测试基金", "CNY"),

        # R5 高风险
        ("WL-KJ-JJ",   "科技主题理财进取版",    "科技主题理财进取", "PUBLIC", "R5", 1, "正常申购", 10000, 5000000, 100, 0,     1.0000, "2026-08-07", "测试基金", "CNY"),
        ("WL-XNY-JJ",  "新能源主题理财",        "新能源主题理财",   "PUBLIC", "R5", 1, "正常申购", 10000, 5000000, 100, 0,     1.0000, "2026-08-07", "测试基金", "CNY"),
        ("WL-YX-JJ",   "优选理财进取版",        "优选理财进取",     "PUBLIC", "R5", 1, "正常申购", 10000, 5000000, 100, 0,     1.0000, "2026-08-07", "测试基金", "CNY"),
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

        # R5 —— 此前规则表只到 R4。R5 产品（目录里的「进取版」「主题进取」等）
        # 查不到规则会被判成 unknown，而前端对 unknown 的文案是
        # 「暂时无法评估适当性，请稍后重试或联系客服」—— 那是**规则表缺列**，
        # 不是可重试故障，用户重试多少次都不会成功。
        # R5 是最高风险等级，按产品命名意图（进取版 / 激进）只对进取型开放。
        ("保守", "R5", "mismatched"),
        ("稳健", "R5", "mismatched"),
        ("平衡", "R5", "mismatched"),
        ("进取", "R5", "matched"),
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
    print(f"数据库初始化完成: {db_path}")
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
    import argparse
    from pathlib import Path

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, help="Build a new fixture without replacing a database")
    args = parser.parse_args()
    if args.output is None:
        init_db()
    else:
        if args.output.exists() or args.output.is_symlink():
            parser.error("Refusing to overwrite an existing database")
        init_db(args.output)
