# KhataVahi: remaining development and release gates

Audit refreshed: 18 November 2026. Source baseline: local `main` based on `2e29359`, with extensive uncommitted implementation and documentation changes. This remains a development and release plan, not proof of a release. Preserve all user work; see [IMPLEMENTATION_PROGRESS.md](IMPLEMENTATION_PROGRESS.md) for the last known build/test evidence and limitations.

## Architecture decisions

**Redis is not needed.** Room is already the ORM over SQLite. Room stores the offline ledger projection and durable pending mutations; it must not be cleared as disposable cache. Supabase PostgreSQL is authoritative for server-confirmed records, with PostgREST and reviewed transactional PostgreSQL functions as the backend boundary. No additional server ORM or custom backend service is justified by the current single-owner scope. Redis is also excluded by `AGENTS.md`.

Use Room query invalidation and Flow for local screen updates. Use the owner-scoped server change feed, version checks, tombstones and transactional reconciliation for cloud changes. TTL expiration is not a valid way to invalidate financial records or pending changes. Device cache cleanup must leave Room, outbox, upload envelopes, owner binding and sync checkpoints intact.

No review can guarantee zero errors. The release standard is exact accounting invariants, rejection at every trust boundary, atomic commit/rollback, durable retry, explicit conflict/error states, and demonstrated recovery.

## Current implementation gaps and release gates

Several items listed as missing in the 16 November review have since been implemented in the working tree. Treat those earlier descriptions as historical, not current. The state below is based on source/report evidence available on 18 November; runtime and production claims stay explicitly unverified.

| Priority | Area | Implemented extent | Remaining gate |
| --- | --- | --- | --- |
| P0 | Financial conflict recovery | Whole-bill rebase is implemented: checked aggregate revision, explicit digest-bound review, preserved operation identity, owner reason, stale/uncertain upload guards, transactional queue/resolve, and local payment/refund/allocation checks. | Complete adversarial races and receipt/rejection qualification against a running backend; no live owner environment exercised. |
| P0 | Legacy v1 transition | Typed definitive protocol rejection, frozen v1 envelope retention, owner-reviewed v2 converters for customer/tractor/work/payment, and farm-aware expense conversion with explicit settlement date. Candidate SQL retirement is `.sql.pending`. | Prove server rejection did not commit and exercise replacement receipts, rejection/retry, process death, and missing-history cases. Only then enable and test retirement. |
| P0 | Release signing identity | At the user's explicit request, alias `khatavahi-release` was generated in the previously empty local keystore; minified signed APK and certificate verify locally. | Securely back up the ignored key and prove same-key upgrade against any existing owner install before dispatch. This does not establish identity with a prior owner installation. No certificate/password is committed. |
| P0 | Full data recovery qualification | Encrypted bounded export and staged transactional restore passed an API 37 emulator synthetic-bill round-trip. | Test low-space/process-death/corruption/wrong password, restore into non-empty ledgers, pending/frozen requests, and owner recovery; establish independent backup. |
| P0 | Backend / RLS production posture | Ordered Supabase contract, canonical batch, farm and conflict snapshot SQL with isolated test scripts exists. | Rerun isolated suite on final candidate; verify all exposed tables/functions, owner A/B and anonymous roles, constraints and denied-state invariants. Production status/migrations/backup remain unknown until explicitly verified. |
| P1 | Room/Postgres/DTO consistency | Room schema v7, v1–v7 snapshots, explicit migration path, typed network DTOs, schema checks and Postgres migrations implemented. | Run migration matrix and exact contract vectors; review exported schemas in a committed candidate; exercise sync/hydration of each supported entity and unknown enum/precision boundaries. |
| P1 | Input and financial invariants | Repository-level validation, exact paise/scaled quantities, checked arithmetic and duplicate-action receipts implemented for core paths. | Exercise all entry points and boundary values; prove invalid writes change neither business rows, audit nor outbox; cover process death and retry. |
| P1 | Authentication | Encrypted session manager, owner preferences and offline local gate implemented. | Emulator tests for persistence, token refresh, interrupted sign-out, wrong owner and sync in flight; live account only after isolated gates. |
| P1 | Frontend and accessibility | Native screens, palette/spacing tokens, Gujarati/English resources, form state, draft/action scaffolding and reactive farm reference lists are in tree. | Verify actual workflows, contrast, curved insets, minimum touch/text sizes, TalkBack, large font, keyboard, rotation, theme/language and empty/error/conflict states on emulator. |
| P1 | End-to-end sync/recovery | Frozen grouped v2 requests, owner-scoped hydration cursors, adoption barrier and conflict/quarantine infrastructure are implemented. | Crash/network/server timeout/auth expiry, repeated replay, concurrent device writes, tombstones and new-device multi-page hydration have no final integrated runtime evidence. |

P0/P1 are current release priority labels, not a claim that the code is wholly missing. Review detailed module reports below and the evidence ledger in `IMPLEMENTATION_PROGRESS.md` before changing status.

## Release blockers to close in sequence

1. Whole-bill conflict rebase and owner-reviewed conversion for all supported v1 frozen types are implemented. Complete adversarial stale/race/refund tests and server rejection/receipt qualification; leave the retirement migration pending until proven safe.
2. Run exact-candidate local and isolated PostgreSQL verification after integration; inspect compiler warnings and lint.
3. Complete emulator business workflows, bilingual/theme/accessibility and crash/recovery scenarios without connecting the Redmi during development.
4. Securely back up the generated signing key and verify fresh install plus any required same-key upgrade before dispatch.
5. Establish current production schema, RLS, backup and recovery evidence before any production migration; production change remains separate from local implementation.
6. Review and commit the intended source, migration and schema files; require CI on the candidate commit; then handle private GitHub release and owner dispatch as explicit final stages.

## Implementation extent by area

| Area | Extent today | What completes it |
| --- | --- | --- |
| Offline local writes | Transactional business outbox, immutable operations, bounded validation and durable action receipts are implemented | Every failure/boundary path and process-death retry must pass integrated tests |
| Room ORM / SQLite | Schema v7, exported schema history and non-destructive migrations are implemented | Full upgrade matrix and committed schema exports; exact sync contract and runtime upgrade evidence |
| PostgreSQL backend | RPC, constraints, RLS, canonical batches, farm tables, versioned feed and reviewed snapshots exist | Exact-candidate isolated authorization/concurrency tests and production state evidence |
| Sync and invalidation | Grouped frozen requests, idempotent replay, hydration inbox/cursors, tombstones and adoption barrier exist; whole-bill rebase and legacy conversions are implemented | Adversarial stale/race/replay/refund checks and fault/concurrency/new-device runtime qualification |
| Authentication | Encrypted session manager, owner binding and local offline gate exist | Emulator token/session/sign-out/wrong-owner behavior and live RLS checks |
| Validation and financial math | Integer paise/scaled quantities, checked operations, repository guards and action identity exist | Full input fuzz/boundary/business scenario matrix; invalid-write rollback proof |
| Independent recovery | Encrypted export and staged transactional restore exist | Provider, fault-injection, pending request preservation and emulator round-trip |
| Expanded own-farm accounting | Local and SQL bills, allocations, settlements, fields/seasons and summaries exist | Complete cloud round-trip, review corrections/refunds and reporting/sign-off |
| Visual design | Palette, spacing, radius-inset guidance and subtle native header treatment exist | Emulator visual/accessibility verification at relevant font sizes and states |
| Frontend state | Reactive references, loading/error paths, drafts/action scaffolding and farm screens exist | Lifecycle/process recreation and full user workflow verification |
| Verification/release | 18 Nov integrated tree passed 160 debug and 160 release unit tests, both lint tasks, minified signed assembly and APK signature verification; emulator financial encrypted backup/restore passed | Re-run exact candidate CI, isolated SQL after any SQL edits, same-key upgrade, remaining Android fault/accessibility scenarios and release traceability |

## Frontend development specification

- [ ] Preserve the native XML/Material stack and forest-green identity. Proposed Light palette: canvas `#F6F8F3`, surface `#FFFFFF`, text `#1A1C19`, primary `#1B5E20`; proposed Dark: canvas `#121411`, surface `#1A1C19`, text `#E1E3DF`, primary `#81C784`. These are proposals requiring contrast measurements.
- [ ] Standardize screen/card interior at 16dp, group gap 24dp, field gap 16dp and label gap 8dp; use semantic styles rather than unrelated repeated literals.
- [ ] For concentric curved divisions use `innerRadius = max(0, outerRadius − padding)`, accounting for actual boundary inset/stroke. Example: outer24 / padding12 / inner12; outer24 / padding16 / inner8. Apply only to actual nested rounded surfaces.
- [ ] Use minimum 56dp growing controls, important body/status text ≥18sp and large amounts. Stack dashboard metrics when narrow width or enlarged Gujarati text cannot fit. Qualify 200% fonts, keyboard and insets.
- [ ] Add one restrained native glass-like header accent with tint/edge/low elevation and opaque fallback. Keep amounts, inputs, errors and ledger rows opaque. Avoid a blur dependency, gradients and decorative animation.
- [ ] Refresh payment-work choices reactively; revalidate selected customer/tractor/work when reference lists change; present reference loading/error/retry distinctly.
- [ ] Preserve drafts or warn on tab navigation, qualify success-event delivery across stop/restart/process death, and provide recoverable form errors. Keep the repository authoritative for final relationship validation.
- [ ] Capture Gujarati and English separately, both themes, TalkBack and error/conflict/hydration states on emulator; source review does not certify appearance or sunlight readability.

## Development order and completion gates

Measure representative large-ledger behavior before optimizing: dashboard currently makes repeated per-customer aggregate queries, customer search loads full lists, and queue ranking needs query-plan review for large backlogs. Prefer grouped snapshot queries and targeted indexes/paging where measurement supports them. Aggregate work and payments separately before joining to prevent multiplied sums. These are scaling concerns, not proven current latency defects; see the architecture review.

1. **Close recovery blockers:** adversarially qualify the implemented whole-bill rebase and owner-reviewed v1 conversion/replay paths; only then consider the pending retirement gate.
2. **Freeze and verify contracts:** inspect Room v7, exported snapshots, DTO mappings and exact SQL; run upgrade and isolated auth/constraint/replay/concurrency suites.
3. **Qualify product behavior:** run representative farm/customer/payment scenarios, cross-check cash versus cost, audit history, refunds, duplicate retry and offline data retention.
4. **Qualify recovery and auth:** validate encrypted export/restore, pending request identity, adoption, wrong-owner login and session transitions on emulator and isolated backend.
5. **Qualify presentation:** run Gujarati/English, Light/Dark, TalkBack, large font, keyboard, rotation, narrow viewport, loading/error and conflict screens.
6. **Exact-candidate verification:** compile, unit/database tests, lint/warning triage, backend SQL suite and CI on the exact candidate source commit.
7. **Sign and release:** confirm existing key/certificate, same-key upgrade and artifact hash; follow [LAUNCH_CHECKLIST.md](LAUNCH_CHECKLIST.md) for reviewed GitHub source release and then owner dispatch.

## Ten specialist reviews

| Review | Detailed findings and acceptance work |
| --- | --- |
| 1 Security | [Auth, RLS and security](docs/audit-security.md) |
| 2 Validation | [Input and financial math](docs/audit-validation.md) |
| 3 Database consistency | [Room / SQLite / DTO / PostgreSQL](docs/audit-consistency.md) |
| 4 Sync and cache | [Invalidation, hydration, conflicts](docs/audit-sync-cache.md) |
| 5 Backend logic | [RPC, transactions and concurrency](docs/audit-backend.md) |
| 6 Recovery and farm scope | [Backup, retention and expanded expenses](docs/audit-recovery.md) |
| 7 Visual design | [Palette, padding, radius and glass](docs/audit-ui-design.md) |
| 8 Frontend state | [Lifecycle, forms and navigation](docs/audit-frontend-state.md) |
| 9 Verification | [Tests, CI and signed release](docs/audit-verification.md) |
| 10 Architecture | [Architecture and final sanity review](docs/audit-architecture.md) |

## Evidence rules

Use **implemented**, **partial**, **missing**, or **unverified** rather than invented completion percentages. A source path proves code exists. A test source proves intended coverage. A dated passing report proves only the tested revision/environment. A production claim requires current deployment evidence.

The saved Nov 11 report contains 102 passing debug unit tests; saved debug/release lint reports each contain 83 warnings and zero errors. Historical QA in `docs/qa/2026-11-11-live-sync-workflow.md` and `2026-11-11-deletion-and-recovery.md` records live paths and explicit limits. These are valuable historical evidence, not a new test run. Full UI reinstall/restore, multi-device conflicts, long-offline auth, independent backup and older-device QA remain separate gates.

## Research references

Android recommends a persistent local source for offline UI and durable queued work: [offline-first data layer](https://developer.android.com/topic/architecture/data-layer/offline-first). Supabase describes the cloud trust boundaries in [row level security](https://supabase.com/docs/guides/database/postgres/row-level-security) and [database functions](https://supabase.com/docs/guides/database/functions). Device blur support varies; visual effects need a readable fallback: [Android Window API](https://developer.android.com/reference/android/view/Window).
