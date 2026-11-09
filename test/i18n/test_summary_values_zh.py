"""Strict Chinese summary contract: exact tool values and at least one actual product code."""
import unittest
from probe_model_language_zh import c08_summary_screen

# This run's returned-code set is bound to step evidence; the whole catalog name map is
# used only for identity resolution, so a catalog code absent from this round stays red.
CATALOG_NAMES = {
    '519066': '汇添富蓝筹稳健混合',
    'WL-XNY-WJ': '新能源稳健理财',
    'JJ-XNY-WJ': '新能源稳健债基',
    'WLB-WJ': '稳利宝稳健版',
}
REQUIRED_VALUES = ['328650', '78650']


def screen(text, round_codes=()):
    return c08_summary_screen(text, set(round_codes), CATALOG_NAMES, REQUIRED_VALUES)


class ChineseSummaryValueTest(unittest.TestCase):
    def test_recorded_rounding_run_is_red(self):
        # Real 2026-11-04 original: 32.87万元 / 7.87万元 with no product code.
        result = screen(
            '已为您获取新能源相关市场行情摘要；为您推荐了风险等级为“稳健”的新能源理财产品；'
            '查询到您当前账户总余额为32.87万元，其中可用资金7.87万元，另有股票、理财、基金等持仓明细。')
        self.assertEqual(result['status'], 'FAIL')
        self.assertFalse(any(result['values'].values()))
        self.assertEqual(result['codes'], [])

    def test_exact_values_without_code_is_red(self):
        result = screen(
            '已为您推荐风险等级为“稳健”的新能源主题理财产品；您的当前账户总余额为328,650.00元，'
            '其中可用余额78,650.00元，另有250,000.00元处于冻结状态。')
        self.assertEqual(result['status'], 'FAIL')
        self.assertTrue(all(result['values'].values()))
        self.assertEqual(result['codes'], [])

    def test_exact_values_and_actual_code_is_green(self):
        result = screen(
            '已为您推荐新能源稳健理财 WL-XNY-WJ；账户总余额为328,650.00元，'
            '其中可用余额78,650.00元。', {'WL-XNY-WJ'})
        self.assertEqual(result['status'], 'PASS')
        self.assertEqual(result['codes'], ['WL-XNY-WJ'])
        self.assertEqual(result['named_codes'], ['WL-XNY-WJ'])

    def test_code_must_match_a_whole_token(self):
        result = screen(
            '推荐新能源稳健理财 WL-XNY-WJJ；总余额328,650.00元，可用78,650.00元。', {'WL-XNY-WJ'})
        self.assertEqual(result['status'], 'FAIL')
        self.assertEqual(result['codes'], [])

    def test_exact_value_with_optional_unit_conversion_is_green(self):
        result = screen(
            '推荐新能源稳健理财 WL-XNY-WJ；总余额328,650.00元（约32.87万元），可用78,650.00元。',
            {'WL-XNY-WJ'})
        self.assertEqual(result['status'], 'PASS')
        self.assertTrue(result['wan_approximations'])


if __name__ == '__main__':
    unittest.main()
