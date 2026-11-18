# KhataVahi launch checklist

**Purpose:** take the current private Android project to a reviewable GitHub release candidate. This checklist does not dispatch the final APK; that handoff happens after the release gates pass.

**Baseline refreshed:** 18 November 2026. This checkout is local `main` based on `2e29359` with extensive uncommitted source and documentation work. It is not a clean release candidate. See [IMPLEMENTATION_PROGRESS.md](IMPLEMENTATION_PROGRESS.md) for the dated evidence ledger. A checked box means evidence exists for the stated baseline only; historical reports do not qualify later edits.

**Latest implementation update (18 Nov):** whole-bill rebase and owner-reviewed legacy converters are implemented and pass the integrated tests; API 37 emulator saved a synthetic farm bill and completed encrypted backup/restore; minified signed release assembly and APK signature verification pass with local alias `khatavahi-release`. No commit, GitHub release, production migration, or APK dispatch has occurred. See the evidence ledger for exact limits.

**Detailed development backlog:** [DEVELOPMENT_GAP_AUDIT.md](DEVELOPMENT_GAP_AUDIT.md) and its ten specialist reviews document implementation extent, concrete integrity/security defects, cache and sync behavior, recovery gaps, and frontend acceptance work. Complete its blocking gates before the final release steps below.

## 1. Baseline — where the project is today

### Repository and GitHub

- [x] Repository: `hrushi2501/KhataVahi`, remote `origin` points to `https://github.com/hrushi2501/KhataVahi.git`.
- [x] Current branch: local `main` at `2e29359` (historical branch/commit; current tree has uncommitted changes). Remote equality has not been refreshed in this turn.
- [ ] Preserve and review all current modified/untracked work before any commit. This includes prior user signing/build configuration changes, implementation source, migrations, schema exports, tests and project documentation. Never stage secrets, local databases, APKs or private records.
- [x] GitHub Actions workflow exists at `.github/workflows/android.yml`; its current uncommitted contents require review and a run on the exact candidate commit before release.
- [ ] No GitHub release/tag or APK dispatch is established by this baseline; a locally signed APK now exists but is not published or dispatched.

### Product and code

- [x] Native Android app, Kotlin/XML/ViewBinding, min SDK 26, target/compile SDK 36, version `1.0.0` / code `1`.
- [x] Current checkout contains Room schema v7, farm accounting screens/data paths, encrypted recovery code, adoption/conflict workflows and further security/sync changes. Presence does not imply complete qualification.
- [x] Room schema exports 1–7 and new Supabase migration/test files are present; review and intentional commit are outstanding.
- [x] Minified signed release APK assembled and signature verified locally; same-key upgrade on emulator and secure key backup remain outstanding.
- [x] Encrypted export/restore completed a synthetic farm-bill round-trip on API 37 emulator; wrong-password/corruption/low-space/process-death and live cloud reconciliation remain outstanding.
- [ ] Farm bills/allocations/seasons are now present in source and SQL. Confirm final first-release scope and complete their end-to-end qualification; crop income remains optional.

### Verification evidence available (historical; see progress ledger)

- [x] Existing debug unit-test report: 102 tests, 0 failures, 0 ignored. Report timestamp: 11 Nov 2026. This is a saved report, not a run against the present checkout.
- [x] Existing debug and release lint reports: each reports 83 warnings and 0 errors. Report timestamps: 11 Nov 2026. These are saved reports, not a run against the present checkout. Triage warnings by actual user/build risk; do not upgrade dependencies merely to silence version notices.
- [x] Latest 18 Nov integrated Android run passed 160 debug and 160 release unit tests with both lint tasks; minified signed release APK and API 37 synthetic farm-bill encrypted backup/restore scenario also passed. Same-key upgrade and remaining release gates are still open.
- [x] Full current-source debug/release tests and lint were rerun; signed release installed and opened on API 37. The emulator then produced System UI ANRs during inspection, so clean interactive release behavior is still unverified. No owner session was available for authenticated DB sync.
- [ ] Production migration state, production backup policy, full clean-device hydration, and production recovery remain unverified. The synthetic emulator bill backup/restore is not production recovery evidence.

## 2. Research and scope-freeze checklist

Record decisions and evidence in the project docs before implementation. Resolve each unknown with the owner and authoritative project/vendor documentation as relevant.

- [ ] **Define the launch:** private GitHub source release and private signed APK handoff are the target; explicitly decide whether own-farm spending, partial/unpaid expenses, allocations/seasons and independent encrypted backup/restore are required before the first handoff. Keep crop income optional unless specifically approved.
- [ ] **Reconcile project docs:** compare README, `DEVELOPMENT_PLAN.md`, `OWN_FARM_PLAN.md`, `PROJECT_STATUS.md` and actual code; correct stale claims only after checking code/tests. Establish one accepted scope and status source.
- [ ] **Financial workflow:** confirm local business conventions with the owner: accepted work types/units and precision, zero-rate work, dates and reporting periods, payment/advance behavior, expense settlement and correction rules. Do not infer land conversions.
- [ ] **Data recovery:** decide and document what survives app loss, the backup format/password ownership, restore behavior for non-empty ledgers, and how pending outbox changes are treated. If backup/restore is launch scope, research a reviewed standard encryption format and test failure/recovery cases.
- [ ] **Cloud and security:** identify the real project versus isolated test backend; verify owner provisioning, auth/session persistence, RLS for every exposed table, cross-owner foreign-key rejection, migration order, tombstones, mutation receipts, conflict policy, and backup/restore responsibility. Do not run test fixtures against production.
- [ ] **Sync behavior:** document expected behavior for offline saves, duplicate submits, app force-stop/reopen, network loss, expired auth, retry, sign-out/sign-in, pending changes during remote deletion, interrupted hydration and a clean second device. Confirm the UI only says backed up after server confirmation.
- [ ] **Android support and UX:** inspect current device/API support needs; retain Gujarati and simple English, sunlight readability, large controls/text, Light default and explicit persistent Dark mode. Validate forms, accessibility, rotation, keyboard overlap and small screens on approved emulators. Keep the Redmi disconnected during development and QA.
- [ ] **Build and dependencies:** verify the checked-in Gradle/JDK/AGP/Kotlin/Supabase/Ktor combination against official compatibility requirements. Review the latest target SDK requirement if pursuing Google Play; this checklist assumes private distribution and does not promise Play eligibility.
- [ ] **Release identity:** decide the durable signing-key custodian and secure backup procedure, versioning/tag format, GitHub repository visibility, and whether the GitHub release contains source only or also the APK. Never commit keystore/passwords or privileged Supabase credentials.
- [ ] **Backend operations:** confirm current Supabase plan limits, pause behavior, database backup/restore options, region and owner recovery path. Record a practical availability/recovery plan that does not rely on unsupported assumptions.
- [ ] **Acceptance evidence:** define a short business-led scenario list and evidence format for totals, migrations, sync and restore; identify what requires an emulator, isolated backend or owner review.

**Research gate:** scope and accounting conventions are written down; discrepancies across docs are reconciled; test and production environments are unambiguous; backup, signing and release ownership are decided. Whole-bill rebase and v1 conversion are implemented; their adversarial/backend acceptance evidence and the broader recovery/UX qualification remain open. No implementation is called launch-ready while those gates are open.

## 3. Implementation and verification checklist

- [ ] Update the baseline with a fresh Git status, branch/commit, test/lint/build evidence and outstanding risks before implementation.
- [ ] Implement only the scope accepted in the research gate. Keep integer paise/scaled quantities, transactional local writes, durable outbox, idempotent server confirmation, audit history, soft deletion and non-destructive Room migrations intact.
- [ ] For each implementation phase, run and record Gradle compilation, unit tests, Android lint, warning review and relevant manual emulator checks as required by `AGENTS.md`.
- [ ] Add/complete Room migration and database tests for upgrades from every supported schema; prove existing totals and relationships survive.
- [ ] If expanded farm expenses are in launch scope: verify legacy expense migration, paid/part-paid/unpaid bills, allocations, settlements, refunds/corrections and reports without double-counting cash or costs.
- [ ] If independent backup is in launch scope: implement encrypted export and staged restore; verify counts, relationships, totals, audit/tombstone history; reject wrong password, corruption, unsupported schema and unsafe overwrite without changing the existing ledger.
- [ ] Verify cloud contract and migrations on an isolated Supabase backend, including RLS/owner isolation, dependency order, replay, interruption, retries, conflicts, tombstones and multi-page clean-device hydration.
- [ ] Review and apply production migrations only after isolated tests, backup planning and explicit owner authorization; record production schema/version and result.
- [ ] Complete bilingual workflow and accessibility review on approved emulators (offline and online, small screen, large font, keyboard, rotation/process recreation, theme/language persistence, sharing).
- [ ] Verify real Supabase behavior with the owner account only after isolated-backend gates; record evidence without exposing tokens or personal financial data.
- [ ] Resolve or explicitly accept all release-impacting lint/compiler warnings; record known low-risk warnings and rationale.
- [ ] Locally build and verify minified signed APK: **done** on 18 Nov; still verify fresh install and same-signing-key upgrade on emulator, authentication, local entry, sync, migrations, share and recovery paths applicable to scope.
- [ ] Inspect the exact APK: package/version/minSdk/targetSdk, signature, `debuggable=false`, configured endpoint, absence of privileged keys/secrets, and reproducible mapping/source revision records. Record SHA-256 and signing certificate fingerprint privately.

## 4. Final GitHub launch checklist

- [ ] Start from a clean, up-to-date `main`; preserve, review and intentionally commit the baseline working-tree changes. Do not include local credentials, keystores, generated secrets or private financial data.
- [ ] Check `.gitignore` and inspect the complete staged diff and repository history for secrets, local databases, exports, build outputs and personal data.
- [ ] Ensure README and release notes accurately state included features, offline/cloud behavior, known limitations, recovery instructions, supported Android versions and the private distribution model.
- [ ] Confirm SQL migrations are ordered, reviewed, replay-tested on isolated Supabase and match the production schema decision; include no destructive/unreviewed SQL.
- [ ] Open a pull request for release changes; require the GitHub Actions checks to pass on the exact candidate commit and review the final diff.
- [ ] Merge only the reviewed candidate; verify `main` points to that commit and CI is green after merge.
- [ ] Create an annotated version tag from the verified `main` commit; confirm the tag points to the same source revision used to build the APK.
- [ ] Create a **private** GitHub Release with concise release notes and traceability to source commit, schema/migration versions and QA record. Include the signed APK only if repository visibility, asset access and APK privacy have been deliberately confirmed; otherwise deliver it through the separately selected private channel.
- [ ] Verify release page and downloadable assets from an authorized account; confirm no secrets or unintended data are exposed.
- [ ] Archive release evidence: APK SHA-256, signing certificate fingerprint, mapping file, dependency versions, source commit/tag, migration versions, build/test/lint outputs, emulator/backend/restore QA notes and recovery guide.

**GitHub launch gate:** verified source commit, reviewed diff, passing CI, approved backend state, matching signed artifact and private release access are all traceable. An APK upload is not the owner handoff.

## 5. Final app dispatch — after GitHub launch

- [ ] Prepare the final Gujarati + simple English install, sign-in, sync-status, backup and recovery guide for the agreed scope.
- [ ] Deliver the exact verified APK and its version/hash through the private channel selected by the owner; provide the matching release notes and recovery guide.
- [ ] Owner confirms installation and first-run/account recovery. Install on the Redmi only as the final owner handoff, not during development/QA.
- [ ] Record handoff date, APK hash/version, source tag, confirmed backup/recovery state and any remaining accepted limitations. Do not claim success for steps without evidence.
