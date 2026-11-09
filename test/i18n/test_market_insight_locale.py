"""Market insight demo records: English set has no CJK, Chinese set stays verbatim."""
import importlib.util
import os
import re
import subprocess
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / 'scripts/seed/market_insight.py'
SPEC = importlib.util.spec_from_file_location('market_insight_seed', SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)

CJK = re.compile(r'[\u3400-\u9fff\uf900-\ufaff]')

CHINESE_ORIGINALS = [
    '当前A股市场整体震荡上行，沪深300指数月涨幅2.3%，消费与科技板块领涨。债券市场平稳，十年期国债收益率维持在2.65%附近。建议保持均衡配置，适度关注成长赛道。',
    '近期市场风格切换明显，大盘蓝筹相对抗跌，中小盘波动加大。货币基金七日年化维持在1.8%-2.0%区间，流动性管理工具收益稳定。建议控制仓位，分批布局。',
    '全球央行降息预期升温，黄金价格突破2400美元/盎司创历史新高。国内权益市场估值处于历史中低位，北向资金连续净流入。建议增配避险资产，逢低关注优质权益基金。',
]


class MarketInsightLocaleTest(unittest.TestCase):
    def test_chinese_records_stay_verbatim(self):
        self.assertEqual(MODULE.TEMPLATES, CHINESE_ORIGINALS)

    def test_english_records_have_no_cjk_and_keep_numbers(self):
        self.assertEqual(len(MODULE.TEMPLATES_EN), len(CHINESE_ORIGINALS))
        for record in MODULE.TEMPLATES_EN:
            self.assertIsNone(CJK.search(record), record)
        joined = ' '.join(MODULE.TEMPLATES_EN)
        for number in ('2.3%', '2.65%', '1.8%-2.0%', '2,400'):
            self.assertIn(number, joined)

    def test_locale_selects_matching_record_set(self):
        previous = os.environ.get(MODULE.LOCALE_ENV)
        try:
            os.environ[MODULE.LOCALE_ENV] = 'en-US'
            self.assertEqual(MODULE.select_templates(), MODULE.TEMPLATES_EN)
            os.environ[MODULE.LOCALE_ENV] = 'zh-CN'
            self.assertEqual(MODULE.select_templates(), MODULE.TEMPLATES)
            os.environ.pop(MODULE.LOCALE_ENV, None)
            self.assertEqual(MODULE.select_templates(), MODULE.TEMPLATES)
        finally:
            if previous is None:
                os.environ.pop(MODULE.LOCALE_ENV, None)
            else:
                os.environ[MODULE.LOCALE_ENV] = previous

    def test_cli_output_follows_locale(self):
        english = subprocess.run([sys.executable, str(SCRIPT)], capture_output=True, text=True,
                                 encoding='utf-8', timeout=30,
                                 env={**os.environ, 'APP_TURN_LOCALE': 'en-US', 'PYTHONUTF8': '1'})
        chinese = subprocess.run([sys.executable, str(SCRIPT)], capture_output=True, text=True,
                                 encoding='utf-8', timeout=30,
                                 env={**os.environ, 'APP_TURN_LOCALE': 'zh-CN', 'PYTHONUTF8': '1'})
        self.assertEqual(english.returncode, 0, english.stderr)
        self.assertEqual(chinese.returncode, 0, chinese.stderr)
        self.assertIn(english.stdout.strip(), MODULE.TEMPLATES_EN)
        self.assertIsNone(CJK.search(english.stdout))
        self.assertIn(chinese.stdout.strip(), CHINESE_ORIGINALS)


if __name__ == '__main__':
    unittest.main()
