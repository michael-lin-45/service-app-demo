"""A negative oracle must never grant semantic PASS from unrelated codes or the word Note."""
import unittest
from probe_orchestration_sse_language import check_summary, check_account_currency
from probe_model_language import language_screen


class SummaryOracleTest(unittest.TestCase):
    def test_short_chinese_machine_enum_is_not_an_english_corpus_pass(self):
        text='The generated summary could not be verified. Recorded results are shown below. ' + 'Account total CNY328650.00. '*20 + 'WEALTH_RECOMMEND: riskLevel=稳健'
        self.assertEqual(language_screen(text)['status'], 'FAIL')

    def test_market_dollar_fact_does_not_change_account_cny(self):
        check_account_currency('Gold reached $2,400/oz in the demo snapshot. Account total assets: CNY 328,650.00; available: CNY 78,650.00.')

    def test_relabelling_actual_account_amount_is_still_rejected(self):
        with self.assertRaises(AssertionError):
            check_account_currency('Gold is USD 2400. Account total assets: $328,650.00; available: CNY 78,650.00.')

    def test_catalog_code_not_in_this_actual_recommendation_cannot_pass(self):
        with self.assertRaises(AssertionError):
            check_summary('Alternative: WLB-WJ.', 'Recommended HTF-WJ.', ['WLB-WJ', 'HTF-WJ'])

    def test_note_does_not_make_a_contradiction_pass(self):
        result = check_summary('No dedicated new-energy product matches. Alternative: WLB-WJ.',
                               'Recommended a matching new-energy product WLB-WJ. Note: balance CNY 78650.', ['WLB-WJ'])
        self.assertEqual(result['status'], 'REVIEW_REQUIRED')

    def test_other_negative_wording_and_honest_alternative_both_require_semantic_review(self):
        for summary in ['Recommended a matching new-energy product WLB-WJ.',
                        'No new-energy products are available. A broader alternative is WLB-WJ.']:
            result = check_summary('No new-energy products are available. Alternative: WLB-WJ.', summary, ['WLB-WJ'])
            self.assertEqual(result['status'], 'REVIEW_REQUIRED')


if __name__ == '__main__':
    unittest.main()
