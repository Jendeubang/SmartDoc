import unittest
import sys
import os

sys.path.insert(0, os.path.dirname(__file__))
import run_thesis_benchmark as bench


class ThesisBenchmarkTest(unittest.TestCase):
    def test_retrieval_metrics_recall_and_mrr(self):
        # 4 queries: hit at rank 1, hit at rank 3, hit at rank 5, miss (None)
        m = bench.compute_retrieval_metrics([1, 3, 5, None])
        self.assertEqual(m["total"], 4)
        self.assertEqual(m["recall_at_1"], 25.0)
        self.assertEqual(m["recall_at_3"], 50.0)
        self.assertEqual(m["recall_at_5"], 75.0)
        self.assertAlmostEqual(m["mrr_at_5"], (1.0 + 1 / 3 + 1 / 5) / 4, places=4)

    def test_percentile_calculation(self):
        self.assertEqual(bench.percentile([10, 20, 30, 40, 50], 50), 30.0)
        self.assertAlmostEqual(bench.percentile([10, 20, 30, 40, 50], 95), 48.0, places=2)

    def test_first_matching_rank(self):
        hits = [
            {"content": "无关段落"},
            {"content": "员工入职满一年享有 5天 年假"},
        ]
        self.assertEqual(bench.first_matching_rank(hits, ["年假", "5天"]), 2)
        self.assertIsNone(bench.first_matching_rank(hits, ["报销上限"]))

    def test_markdown_report_contains_all_four_experiments(self):
        md = bench.render_markdown_report(
            [{"mode": "混合检索", "total": 6, "recall_at_1": 83.3, "recall_at_3": 100.0, "recall_at_5": 100.0, "mrr_at_5": 0.9167, "p50_ms": 42.1, "p95_ms": 88.5}],
            [{"id": "H02", "knowledge_base_id": "kb-sec", "expected_provider": "local", "actual_provider": "local", "model": "qwen2.5:3b", "latency_ms": 1820.0, "cost_cny": 0, "compliant": True}],
            [{"id": "S01", "description": "离职员工 403 拦截", "passed": True}],
            [{"id": "B01", "before_hit": False, "after_hit": True, "document_id": "doc-faq-1"}],
        )
        self.assertIn("实验一：检索消融对比", md)
        self.assertIn("实验二：混合部署路由", md)
        self.assertIn("实验三：企业权限与安全边界回归", md)
        self.assertIn("实验四：知识盲区纠偏沉淀 FAQ", md)
        self.assertIn("qwen2.5:3b", md)


if __name__ == "__main__":
    unittest.main()
