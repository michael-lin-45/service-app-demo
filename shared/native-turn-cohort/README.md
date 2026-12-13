# AGT-002 native APP run source

> **Retired as a data source (2026-12-12).** RUN-016 and AGT-002 now read a **Settled-Turn Push**:
> each bank stack closes a turn exactly once and posts `mbank_turn_outcome` with
> `(admitted_at, technical_outcome, inference_status)` to `POST /api/v1/business-events`. The platform
> buckets by `admitted_at` in its own database, so a bank restart no longer loses history, multiple
> replicas aggregate naturally, every governed window (5m/1h/24h/7d) is servable, and no
> `BANK_NATIVE_TURN_READ_TOKEN` / reverse `base-url` is required to produce a value. An empty window
> returns `NO_DATA` instead of `WAITING_SOURCE`.
>
> The reverse-pull roster below is **kept only for compatibility**: `NativeRunCohortQuery` answers
> solely for systems whose reader is still explicitly configured, and it is no longer the documented
> source for either metric. See
> `docs/plans/2026-12-12-AI洞察整体重构与受信任BFF事件打通改造清单.md` (WP-6) and the platform query
> `observability/backend/src/main/java/com/observability/metrics/SettledTurnCohortQuery.java`.
>
> **Admission is decoupled from the reverse-read token (2026-12-13, commit `dfd8b4b`).** A blank or
> short `BANK_NATIVE_TURN_READ_TOKEN` no longer disables `admitted()` / settlement — the outbound
> Settled-Turn Push authorizes with each stack's own ingest credential instead. The token now guards
> only the legacy `GET /internal/v1/native-turn-roster` endpoint (absent/short token ⇒ 404 there).
> Before this fix, both stacks silently emitted zero closed turns in real runs whenever the token
> was unconfigured, which kept AGT-002 at `NO_DATA` (E2E-04, 2026-12-13).

The bank process records each run where it accepts the APP turn and settles it at the producer's technical terminal. The observability backend reads the admitted runs and their terminal states in an authenticated snapshot. A run belongs to the five-minute bucket in which it was admitted, even when its terminal occurs later.

For the single-process Demo topology, set `BANK_NATIVE_TURN_READ_TOKEN` separately on each bank process. Use a distinct owner token of at least 32 characters per stack. Set the matching `observability.metrics.native-run-cohort.spring.read-token` and `observability.metrics.native-run-cohort.jiuwen.read-token` on the platform with the corresponding `*.base-url` values. Each URL must address the registered process directly over HTTPS or loopback HTTP. Jiuwen also uses its existing `workflow.bank.input-execution.observation-enabled` and `workflow.bank.server-turn-metrics.enabled` settings.

A missing owner, incomplete terminal coverage, or a window that extends beyond the roster's retention returns `WAITING_SOURCE`. The roster starts with the bank process and keeps up to 16,384 admissions. After a restart, windows that start before the new process return `WAITING_SOURCE`. Use the owner binding for a single bank process per system. Historical coverage across restarts and pooled coverage across replicas require a persistent shared owner roster.

RUN-016 uses the same authenticated roster and admission buckets. It counts each turn that entered model inference once, and counts an explicit provider context-limit rejection only for a failed terminal. Ordinary HTTP 400 responses, output-length finish reasons and turns that recover are excluded from the numerator. Older owner snapshots without inference evidence return `WAITING_SOURCE`. The rate is scoped to the bank system and producer.
