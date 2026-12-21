# Credit-mall carrier

`graph_app.py` is the LangGraph app: a sequence, a conditional edge with `path_map`, `Send`, `interrupt`, and a benefit subgraph. `build_app()` uses a checkpoint saver so `Command(resume=...)` can resume the interrupted turn. Fan-out results use reducers; the benefit subgraph returns only its own output, avoiding duplicate aggregation.

`chain_app.py` has a deterministic, real LangChain `RunnableSequence` counterpart (`build_chain()`). It has no graph node metadata. `run_chain()` remains a dependency-free control for the disabled-adapter contract.

From the repository root, with an isolated Python 3.11+ environment containing `adapters/langchain-py/requirements.lock` and `pytest`, run:

```powershell
python -m pytest adapters/langchain-py/tests -q
```

`test_live_langgraph.py` executes the locked LangGraph/LangChain SDK: topology expansion, recommendation, interrupt/resume, two parallel `Send` branches, and a real Runnable. `test_contracts.py` also runs without the SDK via `python adapters/langchain-py/tests/test_contracts.py`.

The real graph JSON marks conditional edges but does not retain the source `path_map`. Publish via `TopologyReporter.report_app(app, ..., conditional_routes=DECLARED_PATH_MAPS)`; missing or stale route declarations fail closed. This is a local port contract, not yet a Collector or platform UI E2E.

`BANK_LC_ENABLED=false` leaves the business call alone and records nothing.

LC-Q1 through LC-Q4 are not approved. This carrier does not add a catalog id, a RAG node, an OTLP logs choice, or LangGraph Server metrics. Current recorder, session, and topology components have no verified live connection to the platform, so these local tests do not sign off the 140-case LangChain acceptance.


## WP-10.2 应用自检

在应用独立导出根使用 `python test/split/suite.py run A-langchain`。依赖和平台侧配套检查见 test/split/A.json。原同仓适配器目录命令只执行平台检查。联合执行器须校验两端后另跑 joint.py --mall。真实实例、外部信号及授权回读单列。
