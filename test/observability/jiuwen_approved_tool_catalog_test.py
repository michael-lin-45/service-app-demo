"""User-approved GM01 count definition; existing metrics may not drift."""
import hashlib
import json
from pathlib import Path
import unittest
import yaml

ROOT = Path(__file__).resolve().parents[2]
CATALOG = ROOT/'demo/mobile-bank-spring-ai/src/main/resources/observability/metric-catalog-v1.yaml'
BASELINE = ROOT/'docs/tests/observability/evidence/jiuwen-r37-gm01-catalog-review-1031/allocation-baseline.json'


class ApprovedToolCatalogTest(unittest.TestCase):
    def setUp(self):
        self.catalog = yaml.safe_load(CATALOG.read_text(encoding='utf-8'))
        self.rows = {row['id']: row for row in self.catalog['metrics']}
        self.baseline = json.loads(BASELINE.read_text(encoding='utf-8'))

    def test_exactly_one_approved_new_id_and_all_existing_semantics_preserved(self):
        self.assertEqual(97, self.catalog['metric_count'])
        self.assertEqual(97, len(self.catalog['metrics']))
        self.assertEqual(set(self.baseline['existing']) | {'AGT-020'}, set(self.rows))
        self.assertNotIn('AGT-020', self.baseline['existing'])
        for metric_id, expected in self.baseline['existing'].items():
            actual = hashlib.sha256(json.dumps(self.rows[metric_id], sort_keys=True,
                ensure_ascii=False, separators=(',', ':')).encode()).hexdigest()
            self.assertEqual(expected, actual, metric_id)

    def test_count_definition_stays_waiting_until_real_meter_pipeline_is_verified(self):
        self.assertTrue('AGT-020' in self.rows, 'Approved tool count definition must exist')
        row = self.rows['AGT-020']
        for name, expected in [('semantic_type','COUNT'), ('instrument','COUNTER'), ('unit','{call}'),
                               ('status','WAITING_SOURCE')]:
            self.assertEqual(expected, row[name], name)
        self.assertEqual(['tool_name'], row['allowed_tags'])
        self.assertFalse(row['derived_formula'])
        self.assertFalse(row['derived_source_ids'])
        self.assertEqual([], row['buckets_ms'])
        self.assertEqual('ai.agent.tool.execution.count', row['canonical_name'])
        self.assertEqual('WAITING_SOURCE', row['target_status'])

    def test_workbook_hash_matches_exact_generated_source(self):
        workbook = ROOT/'docs/specs'/self.catalog['source_workbook']
        self.assertEqual(self.catalog['source_sha256'], hashlib.sha256(workbook.read_bytes()).hexdigest())


if __name__ == '__main__':
    unittest.main()
