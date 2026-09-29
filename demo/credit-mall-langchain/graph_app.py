"""Credit-mall LangGraph carrier.

Five shapes: sequence, conditional edge with path_map, Send fan-out, interrupt, subgraph.
LangGraph is imported only when build_app() runs.
"""

from __future__ import annotations

import operator
from typing import Annotated, TypedDict


class CreditState(TypedDict, total=False):
    points: int
    cost: int
    skus: list[str]
    order_id: str
    sku: str
    decision: str
    confirmed: bool
    comparisons: Annotated[list[str], operator.add]
    benefits: Annotated[list[str], operator.add]


class BenefitOutput(TypedDict, total=False):
    benefits: list[str]

CANARY_PHONE = "13812345678"
CANARY_NATIONAL_ID = "110101199001011234"
CANARY_CARD = "6222021234567890"
CANARY_ORDER = "2026092200123456789"
CANARY_NAME = "张三"

PATH_MAP_POINTS = {"redeem": "redeem", "recommend": "recommend"}
PATH_MAP_FANOUT = {"compare": "compare"}
DECLARED_PATH_MAPS = {"gate": PATH_MAP_POINTS, "redeem": PATH_MAP_FANOUT}


def invoke_metadata(session_id: str, user_id: str, turn_id: str) -> dict:
    return {"session_id": session_id, "user_id": user_id, "turn_id": turn_id}


def route_points(state: dict) -> str:
    points = int(state.get("points") or 0)
    cost = int(state.get("cost") or 0)
    return "redeem" if points >= cost else "recommend"


def fanout(state: dict):
    from langgraph.types import Send

    return [Send("compare", {"sku": sku, "order_id": state.get("order_id")}) for sku in state.get("skus") or []]


def confirm(state: dict):
    from langgraph.types import interrupt

    return {"confirmed": bool(interrupt({"order_id": state.get("order_id"), "ask": "confirm redeem"}))}


def compare(state: CreditState) -> CreditState:
    return {"comparisons": [state["sku"]]}


def benefit(state: CreditState) -> CreditState:
    return {"benefits": list(state.get("comparisons") or [])}


def build_benefit_subgraph():
    from langgraph.graph import END, START, StateGraph

    graph = StateGraph(CreditState, output_schema=BenefitOutput)
    graph.add_node("benefit", benefit)
    graph.add_edge(START, "benefit")
    graph.add_edge("benefit", END)
    return graph.compile()


def build_app():
    from langgraph.checkpoint.memory import InMemorySaver
    from langgraph.graph import END, START, StateGraph

    graph = StateGraph(CreditState)
    graph.add_node("balance", lambda state: {"comparisons": [], "benefits": []})
    graph.add_node("gate", lambda state: {"decision": route_points(state)})
    graph.add_node("redeem", confirm)
    graph.add_node("recommend", lambda state: {"decision": "recommend"})
    graph.add_node("compare", compare)
    graph.add_node("benefits", build_benefit_subgraph())
    graph.add_edge(START, "balance")
    graph.add_edge("balance", "gate")
    graph.add_conditional_edges("gate", route_points, path_map=PATH_MAP_POINTS)
    graph.add_conditional_edges("redeem", fanout, path_map=PATH_MAP_FANOUT)
    graph.add_edge("compare", "benefits")
    graph.add_edge("recommend", END)
    graph.add_edge("benefits", END)
    return graph.compile(checkpointer=InMemorySaver())


DECLARED_EDGES = [
    {"source": "START", "target": "balance", "conditional": False},
    {"source": "balance", "target": "gate", "conditional": False},
    {
        "source": "gate",
        "target": "redeem",
        "conditional": True,
        "path_map": PATH_MAP_POINTS,
    },
    {
        "source": "gate",
        "target": "recommend",
        "conditional": True,
        "path_map": PATH_MAP_POINTS,
    },
    {
        "source": "redeem",
        "target": "compare",
        "conditional": True,
        "path_map": PATH_MAP_FANOUT,
    },
    {"source": "compare", "target": "benefits", "conditional": False},
    {"source": "benefits", "target": "benefit", "conditional": False, "subgraph": True},
    {"source": "recommend", "target": "END", "conditional": False},
]

TOPOLOGY = {
    "graph_id": "credit-mall",
    "nodes": ["balance", "gate", "redeem", "recommend", "compare", "benefits", "benefit"],
    "edges": DECLARED_EDGES,
}
