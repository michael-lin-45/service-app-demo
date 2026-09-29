"""Plain LangChain Runnable counterpart; no LangGraph node metadata is emitted."""

from __future__ import annotations


def run_chain(question: str, metadata: dict) -> dict:
    balance = "points"
    answer = f"{balance}:{question}"
    return {"answer": answer, "metadata": dict(metadata or {})}


def build_chain():
    """Build a real, deterministic RunnableSequence for the no-graph control."""
    from langchain_core.runnables import RunnableLambda

    prepare = RunnableLambda(lambda request: str(request["question"])).with_config(
        run_name="credit_mall_question"
    )
    answer = RunnableLambda(lambda question: {"answer": f"points:{question}"}).with_config(
        run_name="credit_mall_answer"
    )
    return prepare | answer
