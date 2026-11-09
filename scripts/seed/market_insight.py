#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
市场行情洞察脚本 — 供 WEALTH_MARKET_INSIGHT SKILL 调用
随机返回一种市场行情摘要（50-100字）

请求级 locale：Java 侧通过环境变量 APP_TURN_LOCALE 传入当前轮次语言。
英文轮读取英文演示记录；英文记录缺失时回落中文并在 Java 侧登记。
中文轮的 TEMPLATES 与历史输出逐字不变。
"""
import os
import random
import sys

TEMPLATES = [
    "当前A股市场整体震荡上行，沪深300指数月涨幅2.3%，消费与科技板块领涨。债券市场平稳，十年期国债收益率维持在2.65%附近。建议保持均衡配置，适度关注成长赛道。",
    "近期市场风格切换明显，大盘蓝筹相对抗跌，中小盘波动加大。货币基金七日年化维持在1.8%-2.0%区间，流动性管理工具收益稳定。建议控制仓位，分批布局。",
    "全球央行降息预期升温，黄金价格突破2400美元/盎司创历史新高。国内权益市场估值处于历史中低位，北向资金连续净流入。建议增配避险资产，逢低关注优质权益基金。"
]

# English demo records: same indicators and numbers as TEMPLATES, descriptive text in English.
TEMPLATES_EN = [
    "China A-shares are broadly range-bound with a mild uptrend: the CSI 300 gained 2.3% over the month, led by consumer and technology sectors. "
    "The bond market is stable, with the 10-year government bond yield holding near 2.65%. Keep a balanced allocation and selectively watch growth themes.",
    "Market style has rotated noticeably: large-cap blue chips have been relatively resilient while small- and mid-cap volatility increased. "
    "Money-market funds yield 1.8%-2.0% on a 7-day annualized basis, and liquidity tools remain stable. Keep position sizing disciplined and build exposure in batches.",
    "Expectations of global central-bank rate cuts are rising, and gold has broken above USD 2,400/oz to a record high. "
    "Domestic equity valuations remain in the lower half of their historical range, with sustained net inflows from northbound funds. Add defensive assets and accumulate quality equity funds on dips."
]

LOCALE_ENV = 'APP_TURN_LOCALE'


def is_english_request():
    locale = os.environ.get(LOCALE_ENV, '').strip().lower()
    return locale.startswith('en')


def select_templates():
    """English request -> English demo records; missing variant falls back to the Chinese set."""
    if is_english_request() and TEMPLATES_EN:
        return TEMPLATES_EN
    return TEMPLATES


def main():
    result = random.choice(select_templates())
    # 确保UTF-8输出
    sys.stdout.buffer.write(result.encode('utf-8'))
    sys.stdout.buffer.write(b'\n')

if __name__ == '__main__':
    main()
