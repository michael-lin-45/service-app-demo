#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
市场行情洞察脚本 — 供 WEALTH_MARKET_INSIGHT SKILL 调用
随机返回一种市场行情摘要（50-100字）
"""
import random
import sys

TEMPLATES = [
    "当前A股市场整体震荡上行，沪深300指数月涨幅2.3%，消费与科技板块领涨。债券市场平稳，十年期国债收益率维持在2.65%附近。建议保持均衡配置，适度关注成长赛道。",
    "近期市场风格切换明显，大盘蓝筹相对抗跌，中小盘波动加大。货币基金七日年化维持在1.8%-2.0%区间，流动性管理工具收益稳定。建议控制仓位，分批布局。",
    "全球央行降息预期升温，黄金价格突破2400美元/盎司创历史新高。国内权益市场估值处于历史中低位，北向资金连续净流入。建议增配避险资产，逢低关注优质权益基金。"
]

def main():
    result = random.choice(TEMPLATES)
    # 确保UTF-8输出
    sys.stdout.buffer.write(result.encode('utf-8'))
    sys.stdout.buffer.write(b'\n')

if __name__ == '__main__':
    main()
