# Sync, cache and invalidation audit

16 November 2026. Static source review only; no fresh test or backend execution. Status describes implementation extent, not a reliability percentage.

## Existing implementation

| Area | Extent and source evidence |
| --- | --- |
| Durable offline data | Implemented: Room drives repository Flows; active work queries exclude tombstones (`data/local/db/dao/WorkEntryDao.kt:30–58`). It is a durable working projection and pending ledger, not a disposable cache. |
| UI invalidation | Implemented for customer/work/payment ledger screens: `data/local/db/LedgerInvalidations.kt:10–17`; wired in `presentation/base/ViewModelFactory.kt:45,57`. Home observes customer/work/payment/expense Flows (`presentation/home/HomeViewModel.kt:63–68`). |
| Upload identity and replay | Implemented: persisted frozen upload envelopes, request IDs, expected server revision (`data/sync/OutboxSyncProcessor.kt:157–189`), server receipt request check and transactional acknowledgement (`192–205`). Later outbox sequence IDs are not acknowledged accidentally. |
| Queue recovery/dependencies | Implemented: recover interrupted statuses and preserve uncertain envelopes (`OutboxSyncProcessor.kt:48–86`); dependency-ranked bounded queue (`data/local/db/dao/OutboxDao.kt:22–37`). |
| Remote invalidation | Implemented: owner-scoped ordered change feed, dependency closure and transactional reconciliation (`data/sync/CloudHydrationManager.kt:65–168`). Remote tombstones replace active local projections, retain a local audit snapshot and mark pending work failed (`262–338`, `371–389`). |
| Cursor safety | Partial: conflict-aware cursor advancement exists, but cursor is saved in DataStore after the Room commit (`CloudHydrationManager.kt:348–351`). A crash between these steps replays a page, rather than skipping it. Replay safety must be qualified. |
| Work scheduling | Implemented: mutex, debounce and pending sequence observation (`data/sync/SyncManager.kt:50–101`), network-constrained WorkManager, exponential retry, continuation requeue (`data/sync/SyncWorker.kt:21–84`). Periodic safety sweep is **6 hours**, not 15 minutes (`57`). |
| Freshness reporting | Partial: throttled pulls, unfinished/conflict flags and confirmed timestamps exist (`SyncManager.kt:165–187`; `data/sync/SyncRunPreferences.kt:15–19,55–68`). No explicit durable hydration lifecycle or complete-ledger UI gate exists. |

All source paths above are relative to `app/src/main/java/com/farmeraccounts/`.

## Remaining development tasks

### P0 — complete conflict recovery

- [ ] Add an explicit conflict repository and review/resolution workflow. Current hydration stops before its first conflicting event (`CloudHydrationManager.kt:243–257,350–358`), and sync reports “Cloud changes need review” (`SyncManager.kt:173–183`). Settings reduces this to a generic attention string (`presentation/settings/SettingsFragment.kt:195–210`); no conflict resolution controls were found in presentation source. Persist local and remote candidates, explain the choice, require a reason, and resolve with revision checking and audit history. Do not silently discard pending edits.
- [ ] Avoid one rejected entity globally stopping unrelated uploads indefinitely. `OutboxSyncProcessor.kt:88–90` returns before any pending upload if any failed row exists. Preserve dependency blocking while allowing independent valid mutations to proceed; surface blocked counts and affected rows.
- [ ] Add acceptance cases: concurrent edits from two installations, remote delete with local edit, user correction after rejected upload, multiple independent customers with one poisoned mutation, and restart during conflict resolution. All preserved financial history and eventual queue/cursor progress must be asserted.

### P0 — qualify full hydration and first owner binding

- [ ] Introduce durable `NOT_STARTED / IN_PROGRESS / COMPLETE / FAILED` hydration state and distinguish partial history from complete totals. Current page commits immediately publish Room rows (`CloudHydrationManager.kt:168–348`); only global sync status says downloading. A home screen can show partial historical totals while restoration continues.
- [ ] Define reconciliation for an existing offline ledger on first login when the cloud already contains data. Current sync binds owner, enrolls seeds, and **pushes before pulling** (`SyncManager.kt:129–139`). Prove explicit adoption rather than assuming that upload-first is safe for every existing-cloud case. Never replace unsynced local records during adoption.
- [ ] Exercise more than one cloud page, interruption after each dependency stage, local entry during restore, server edits while pages are loading, missing referenced rows and a full fresh-install login. Assert complete counts, exact totals and relationships; report completeness only after catch-up.

### P1 — make checkpoint and snapshot behavior explicit

- [ ] Prefer storing hydration cursor/state in Room in the same transaction as applied rows. If retaining DataStore, specify intentional at-least-once replay and prove repeated page application has no audit duplication, outbox loss or backward revision movement. Crash-inject after Room commit and before cursor persistence.
- [ ] Obtain dashboard totals and recent activity from one consistent Room snapshot. Home combines streams and then independently re-reads totals (`HomeViewModel.kt:63–109`); totals use independent `.first()` reads (`domain/usecase/CalculateDashboardTotalsUseCase.kt:33–35`). Atomic writes alone do not ensure multi-query readers observe one version. Verify concurrent work/payment updates never display mismatched totals.
- [ ] Define tombstone cascade behavior for child projections and reports. Work DAO only filters its own `is_deleted` flag (`WorkEntryDao.kt:36–58`); verify remote parent deletion and historical children cannot leave invalid active summaries, and that server rules actually prohibit the inconsistent state.

### P1 — operational clarity and bounded work

- [ ] Expose separate upload, pull/hydration, conflict and last-server-confirmed states. Preserve the simple farmer-facing wording, but provide an actionable review screen. A saved-online label should remain tied to actual receipts and complete pull state, not just an old timestamp.
- [ ] Document the real freshness budget: 30-minute ordinary pull throttle, foreground pulls after 10 seconds (`SyncRunPreferences.kt:15–19`), 6-hour periodic worker (`SyncWorker.kt:57`). Check owner expectations before changing these; WorkManager timing is not exact.
- [ ] Qualify save-during-worker-exit, process death, disconnected/reconnected network, force-stop/reopen and repeated enqueue bursts. Current continuation and pending recheck are present (`SyncWorker.kt:29–36`), but a per-instance mutex assumes one application container (`SyncManager.kt:50`). Ensure future code cannot instantiate independent production coordinators.
- [ ] Remove stale comments that imply immutable payloads/receipts are absent (`OutboxSyncProcessor.kt:116–117`) and reconcile older design documentation with actual implementation.

## Redis decision

Do not add Redis. The current app needs durable local Room state, bounded server change-feed reconciliation and explicit invalidation/conflict handling. Redis would not fix these correctness gaps, would introduce another stale copy and deployment dependency, and is explicitly prohibited by AGENTS.md. No cache TTL should delete the ledger, pending outbox, authentication ownership binding or audit history. Any future disposable derived cache must state its key, owner scope, source revision, invalidation trigger and rebuild procedure.
