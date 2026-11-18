# Architecture, performance and audit sanity review

16 November 2026. Tenth specialist review. Read the preceding specialist reports and selectively checked source. Static inspection only; no fresh build, tests, benchmarks, hosted SQL or device verification. Paths starting with `domain/`, `presentation/` or `data/` are relative to `app/src/main/java/com/farmeraccounts/`.

## Architectural extent and decisions

| Concern | Current extent | Decision |
| --- | --- | --- |
| Local ORM | Implemented: Room entities, DAOs, exported schemas and registered migrations | Room is the ORM over SQLite. Adding a second ORM does not improve cross-store consistency. |
| Backend boundary | Implemented: explicit DTO mappings, Supabase API and PostgreSQL conditional-mutation RPC | Keep server invariants in reviewed constraints/triggers/functions and client invariants in repositories. No custom server or backend ORM is required for this scope. |
| Durable offline writes | Implemented in repository transactions with outbox | Treat Room as durable financial working state, including unconfirmed intent; do not erase it through cache invalidation. |
| Redis | Absent, unnecessary and prohibited by AGENTS.md | Use Room invalidation/Flow locally and the PostgreSQL feed/version/receipt protocol remotely. Redis cannot repair missing financial constraints or conflict workflows. |
| Dependency scheduling | Implemented bounded upload ranking (`data/local/db/dao/OutboxDao.kt:22–37`) and hydration request batches (`data/sync/CloudHydrationManager.kt:362–368,454–456`) | Preserve ordering and bounded work. Extend atomic grouping for the planned multi-row farm bill contract. |
| Financial consistency | Partial | Local transaction atomicity does not make independent aggregate reads a snapshot, nor make local and remote constraints identical. Resolve these contracts before cosmetic changes. |

## Additional performance development list

- [ ] **P1 PERF-01 — Replace repeated per-customer totals with a measured aggregate query/snapshot.** Dashboard iterates customers and performs two per-customer repository queries (`domain/usecase/CalculateDashboardTotalsUseCase.kt:17–24`), followed by three independent totals reads (`:33–35`). Customer list calculates each filtered balance separately (`presentation/customers/CustomerListViewModel.kt:47–57`). This is an N+1 query shape, not evidence of current slowness. Use one grouped projection with work/payment aggregates kept separate before joining, so joining two many-row tables cannot multiply sums. Acceptance: exact matching balances on customers with multiple work and payment rows, one consistent read boundary, and recorded query count/latency on a representative large ledger.
- [ ] **P1 PERF-02 — Bound list/history loading when scale evidence warrants it.** Customer DAO exposes full active lists (`data/local/db/dao/CustomerDao.kt:36–40`); customer search loads that list and filters it in Kotlin (`CustomerListViewModel.kt:48–52`). This is reasonable for a small private ledger but has no established maximum or benchmark. Decide supported ledger size, measure cold load/search/scroll/large Gujarati data and memory use, then add focused SQL search/keyset paging only where needed. Do not add Redis or a general cache framework for an unmeasured issue.
- [ ] **P2 PERF-03 — Inspect queue query plans before adding indexes.** Dependency ranking uses correlated entity/deletion/revision lookups (`OutboxDao.kt:23–35`), while the outbox entity declares status and creation-time indexes (`data/local/db/entity/OutboxEntity.kt:12–17`). With a large offline backlog, measure SQLite EXPLAIN/query time and consider an entity/type/status index aligned with actual predicates. `UPPER(entity_type)` may prevent straightforward use of a plain text index; normalize entity codes as part of a reviewed migration if justified. Acceptance: large-backlog bounded passes preserve parent-first ordering and responsive UI without weakening durability.

## Findings that must remain qualified

- Cursor stored after Room commit is **non-atomic but favors safe replay**; it is not by itself proof of skipped records or data loss. Either co-locate cursor/state with row changes or prove replay under interruption.
- `INSERT OR REPLACE` helpers are a **latent API risk** where unused. Do not describe them as a proven active loss of financial records without a call path.
- SDK token encryption is **unverified**, not proven plaintext merely because explicit app Keystore wiring is absent. Inspect the pinned SDK before changing persistence.
- Microsecond-to-millisecond timestamp conversion is a **precision contract issue**. Revisions, not device timestamps, drive conditional writes; do not claim false conflicts are proven without a reproducing path.
- Source SQL can demonstrate intended RLS/RPC controls and reveal missing invariants. It does not establish that production is currently missing those controls; compare the deployed final schema separately.
- Historical live QA documents provide meaningful evidence for their stated paths. Missing full clean-install UI restoration does not mean no hydration has ever been tested.
- “Implemented” describes code extent; it is not a reliability percentage. “No chance of errors” cannot be certified by any architecture. Require invariant, failure and recovery evidence instead.

## Dependency order for development

1. Freeze the field/accounting contract; align ACRE and validation; define server canonical correction history and active-parent rules.
2. Implement those boundaries and non-destructive local/server migrations together; verify rollback and direct-API bypass cases.
3. Complete conflicts, failed-dependency isolation, first cloud adoption and durable hydration completeness/checkpoints.
4. Implement accepted farm bill/settlement/allocation scope as one coordinated local/server/recovery contract; preserve legacy provenance.
5. Implement independent encrypted backup/restore with exact pending-request reconciliation; verify crash boundaries and full clean-device recovery.
6. Resolve auth lifecycle, frontend loading/draft/error/accessibility issues; apply minimal palette/spacing/geometry and limited glass effect with opaque fallback.
7. Complete current debug/release checks, isolated SQL/RLS/concurrency and exact signed-artifact runtime evidence before GitHub release and owner handoff.

Security/auth fixes may proceed alongside invariant work when independent. Performance optimization remains evidence-led; avoid a rewrite, new infrastructure or unnecessary abstraction.
