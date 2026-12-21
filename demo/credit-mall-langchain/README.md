# Credit-mall carrier

`graph_app.py` is the LangGraph app: a sequence, a conditional edge with `path_map`, `Send`, `interrupt`, and a benefit subgraph. `build_app()` uses a checkpoint saver so `Command(resume=...)` can resume the interrupted turn. Fan-out results use reducers; the benefit subgraph returns only its own output, avoiding duplicate aggregation.

`chain_app.py` has a deterministic, real LangChain `RunnableSequence` counterpart (`build_chain()`). It has no graph node metadata. `run_chain()` remains a dependency-free control for the disabled-adapter contract.

Install the application lock in this directory and pytest in an isolated Python 3.11+ environment. Run `python test/split/suite.py run A-langchain` from the application export root. `tests/test_graph.py` covers topology expansion, recommendation, interrupt/resume, parallel Send branches and a real Runnable. The platform suite P-langchain checks callbacks. The joint suite checks publication against this graph after verifying both exports.

The real graph JSON marks conditional edges but does not retain the source `path_map`. Publish via `TopologyReporter.report_app(app, ..., conditional_routes=DECLARED_PATH_MAPS)`; missing or stale route declarations fail closed. This is a local port contract, not yet a Collector or platform UI E2E.

`BANK_LC_ENABLED=false` leaves the business call alone and records nothing.

LC-Q1 through LC-Q4 are not approved. This carrier does not add a catalog id, a RAG node, an OTLP logs choice, or LangGraph Server metrics. Current recorder, session, and topology components have no verified live connection to the platform, so these local tests do not sign off the 140-case LangChain acceptance.
