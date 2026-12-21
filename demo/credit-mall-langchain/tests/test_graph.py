"""Application routes and resume with the locked SDK."""
import ast
import sys
import unittest
from pathlib import Path

DEMO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(DEMO))


class GraphShapeTest(unittest.TestCase):
    def test_conditional_routes_and_chain_shape(self):
        source = (DEMO / "graph_app.py").read_text(encoding="utf-8")
        tree = ast.parse(source)
        conditional = 0
        for node in ast.walk(tree):
            if isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute) and node.func.attr == "add_conditional_edges":
                conditional += 1
                self.assertTrue(any(kw.arg == "path_map" for kw in node.keywords))
        self.assertGreaterEqual(conditional, 2)
        self.assertIn("Send(", source)
        self.assertIn("interrupt(", source)
        self.assertIn("build_benefit_subgraph", source)
        chain_source = (DEMO / "chain_app.py").read_text(encoding="utf-8")
        self.assertNotIn("StateGraph", chain_source)
        self.assertNotIn("add_conditional_edges", chain_source)


def test_graph_topology_and_recommendation_run_with_pinned_langgraph():
    from graph_app import build_app

    app = build_app()
    topology = app.get_graph(xray=True).to_json()
    assert topology["nodes"]
    assert topology["edges"]

    result = app.invoke(
        {"points": 10, "cost": 20, "skus": ["sku-1"], "order_id": "order-1"},
        {"configurable": {"thread_id": "recommend-1"}, "metadata": {"session_id": "biz-1"}},
    )
    assert result["decision"] == "recommend"
    assert result["comparisons"] == []


def test_interrupt_resume_preserves_send_fanout_without_losing_updates():
    from langgraph.types import Command

    from graph_app import build_app

    app = build_app()
    config = {"configurable": {"thread_id": "redeem-1"}, "metadata": {"session_id": "biz-2"}}
    paused = app.invoke(
        {"points": 100, "cost": 20, "skus": ["sku-1", "sku-2"], "order_id": "order-2"},
        config,
    )
    assert paused["__interrupt__"]

    completed = app.invoke(Command(resume=True), config)
    assert completed["confirmed"] is True
    assert sorted(completed["comparisons"]) == ["sku-1", "sku-2"]
    assert sorted(completed["benefits"]) == ["sku-1", "sku-2"]


def test_plain_chain_counterpart_is_a_real_langchain_runnable():
    from langchain_core.runnables import Runnable
    from chain_app import build_chain

    chain = build_chain()
    assert isinstance(chain, Runnable)
    result = chain.invoke(
        {"question": "积分余额"},
        config={"metadata": {"session_id": "biz-plain", "user_id": "u1", "turn_id": "t1"}},
    )
    assert result["answer"] == "points:积分余额"
