# Native Android visual design audit

16 November 2026. XML/token source review only. No emulator screenshots or contrast measurements were produced. Proposed values below are a development specification, not implemented UI or a rendered design approval.

## Current extent

| Area | Status | Evidence and extent |
| --- | --- | --- |
| Minimal native shell | Implemented | `app/src/main/res/layout/activity_main.xml:9–44`: toolbar, content container, four-tab bottom navigation and separators. No web/Compose layer is needed. |
| Light/dark palette | Implemented baseline | `values/colors.xml:4–33` has forest green, white surfaces, dark text and semantic expense red; `values-night/colors.xml:4–33` supplies corresponding dark values. `values/themes.xml:4–30` and night theme wire Material colors/system bars. Runtime persistence is covered by other audit lanes. |
| Spacing/touch/text tokens | Implemented, uneven use | `values/dimens.xml:4–26`: 56dp controls, 18sp body, 32sp amounts, 4/8/16/24/32dp spacing, single 12dp radius. 14sp captions and 16sp secondary text remain. |
| Dashboard hierarchy | Partial | `layout/fragment_home.xml:54–99` prominently displays outstanding balance at 32sp. Metric cards `:101–171` use two columns, 8dp internal padding and important labels at 14sp; this needs large-font/small-screen qualification. |
| Screen gutters | Partial consistency | Home uses 16dp (`fragment_home.xml:14`); expense form uses 24dp (`fragment_record_expense.xml:13`). This may be deliberate, but no shared screen/form gutter policy distinguishes the cases. |
| Forms | Implemented baseline, accessibility qualification incomplete | Expense dropdowns and amounts use 56dp fixed heights and 18sp+ text (`fragment_record_expense.xml:37–43,60–66,83–90`). Fixed height can clip enlarged Gujarati glyphs; prefer minHeight with wrap_content after runtime checks. |
| Nested curved geometry | Missing explicit rule | `dimens.xml:25` exposes one 12dp radius for cards/buttons/input boxes; no paired outer/inner inset geometry tokens. Current home cards mostly contain unrounded LinearLayouts, so absence of inner radius is not itself a geometry defect. |
| Glass treatment | Missing | No blur/RenderEffect/glass implementation found in main source/resources. Current opaque surfaces are appropriate for readable accounting; a restrained decorative treatment is proposed below. |
| Insets | Implemented source path | `presentation/main/MainActivity.kt:35–42` applies system/keyboard padding and bar icon appearance. Verify with gesture navigation, three-button navigation and keyboard on emulator. |

Resource paths in the table are under `app/src/main/res/` unless otherwise specified.

## Proposed minimal visual system

Retain the existing forest-green identity and reduce competing emphasis. Use one filled primary action per form; secondary actions outlined/text; reserve red for destructive/error/expense semantics. Keep transaction rows, financial totals, inputs and validation messages opaque and easy to scan.

| Token | Proposed Light | Proposed Dark | Role |
| --- | --- | --- | --- |
| Background | `#F6F8F3` | `#121411` | Quiet canvas |
| Surface | `#FFFFFF` | `#1A1C19` | Ledger, forms, amount cards |
| Surface alternate | `#EDF3E9` | `#242922` | Grouping only |
| Primary / text on primary | `#1B5E20` / `#FFFFFF` | `#81C784` / `#00390F` | Main action/selection |
| Primary text | `#1A1C19` | `#E1E3DF` | Body and amounts |
| Secondary text | `#494E46` | `#C4C7BF` | Supporting information; stronger dark secondary proposed |
| Outline | `#7A8475` | `#899383` | Important control boundaries; validate contrast |
| Error / pending | `#B3261E` / `#795500` | `#FFB4AB` / `#E6C46A` | Error and pending status, always with text/icon |

These values require measured contrast and runtime review; a hex palette alone does not prove sunlight readability. Body/action/important status text stays at least 18sp, amounts 28–32sp, headings 22–24sp. 14–16sp is limited to truly nonessential supporting content. Do not shrink important text to fit two columns; stack cards at narrow usable widths or large font settings.

Spacing: screen gutter 16dp; group gap 24dp; card interior 16dp; field gap 16dp; label-to-value 8dp; list row vertical interior 12–16dp. Interactive controls use minHeight 56dp, allowing content to grow. Use explicit semantic styles rather than repeated literal radius/spacing on each field.

### Curved divisions

For truly concentric rounded containers, define `innerRadius = max(0dp, outerRadius − inset)` where inset is the actual geometric distance between the two rounded boundaries, including relevant border widths. Example: an outer 24dp rounded panel with 12dp uniform inset contains a 12dp rounded inner panel. With 16dp inset it contains an 8dp inner panel. A 12dp outer radius with 16dp inset correctly yields zero inner radius; do not force another 12dp rounded box inside it.

Apply the formula only when two rounded shapes share a center and consistent inset. Ordinary text, stacked rows, input boxes and unrelated cards are not concentric boundaries and do not need invented inner radii. For uneven padding, compute each corner from its adjacent offsets or avoid a nested rounded fill. Define paired radius/inset tokens for each actual nested component; do not apply one global corner radius everywhere.

### Restrained glass

Use a single optional surface treatment on the toolbar or a small nonfinancial decorative header: pale green/white translucent fill, thin edge and very low elevation. Keep readable opaque text backgrounds and a fully opaque fallback. Avoid live blur behind scrolling ledgers, overlays across amounts, translucent input/error states, gradients and animation. A convincing subtle tinted surface can be implemented with native Material/XML without adding a blur library.

If real system blur is later chosen, gate by supported API/device capability and provide opaque fallback; blur availability and power behavior vary. The current app supports API26, so blur cannot be a required rendering path. This planning audit does not authorize adding an unnecessary dependency.

## Remaining development and acceptance

- [ ] **P1 UI-01 — Unify tokens and component styles.** Introduce screen/card/form spacing and paired geometry tokens; migrate home/forms/history/settings coherently. Acceptance: the same component has consistent padding, radius, stroke and text in both languages/themes.
- [ ] **P1 UI-02 — Remove clipping risks.** Replace fixed text-control heights with growing controls where required; qualify 200% font/display size, Gujarati names, large negative/positive balances, keyboard and narrow width. Acceptance: no clipped amount/label, hidden error or unreachable Save action; touch area ≥56dp.
- [ ] **P1 UI-03 — Rework dashboard density.** Prioritize outstanding, collections and pending sync; qualify stacked metric layout. Acceptance: amounts remain readable without truncation and labels remain ≥18sp when important.
- [ ] **P1 UI-04 — Measure accessibility.** Measure actual composed foreground/background contrast, control boundaries and TalkBack order/labels; test color-blind interpretation. Acceptance: financial state is never communicated only by color; Light default and Dark toggle remain explicit and persistent.
- [ ] **P2 UI-05 — Apply restrained glass treatment.** Add one native decorative surface after functional QA. Acceptance: readable on opaque fallback, no financial-content transparency, no dependency/animation, no added scroll jank, approved in Light/Dark screenshots.
- [ ] **P1 UI-06 — Record before/after emulator evidence.** Cover home, work, customer detail, payment, expense, history, settings and error/conflict/hydration states in Gujarati and English separately. Source inspection cannot establish visual quality, physical sunlight or actual device performance.

Security, financial invariants and recovery gates take precedence over decorative changes. No application files changed and no tests were run in this audit.
