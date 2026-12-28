# JorManager UI — Obsidian & Cyan Mission Control (`DESIGN.md`)

**Authoritative UI/UX Design Specification** for **JorManager** across:
- **Web Console (`vue/`):** Vue 3 + BootstrapVueNext + ApexCharts (`vue3-apexcharts`) + Pinia + Vue Router
- **Stitch Canvas & Loop:** Synchronized design-system specification (`stitch upload design DESIGN.md`)

---

## 1. Visual Theme, Atmosphere & Materiality

JorManager is a **dark-only Cardano stake pool operations console** built for clarity, fast scanning, and confident pool administration without unnecessary visual clutter or CLI-level jargon.

- **Obsidian & Cyan Aesthetic:** Grounded in a quiet obsidian canvas (`#080c14`) with navy surface panels (`#0f1624` → `#151e30` → `#1b273e`) and subtle `1px` slate edges so live numbers and trend lines remain in the foreground.
- **Subtle Top-Canvas Ambient Light:** Keep the faint cyan and indigo radial light at the top of the page canvas as part of JorManager's signature look; keep chart plot areas completely free of decoration.
- **Operational Clarity Over Visual Noise:** Interfaces should read like calm, approachable operational instruments—never busy walls of badges, redundant copy, or equal-weight widgets competing for attention.
- **Simple, Not Bland:** Anchor every screen with **one dominant visual focal point** (e.g., fleet health summary on Dashboard, node list on Nodes, peer map/table on Topology, host inventory on Hosts, block history on Blocks, balances & actions on Wallet).

---

## 2. Color Palette & Semantic Roles

Use **CSS custom properties (`--jm-*`) from `vue/src/App.css` only**—never hardcode arbitrary hex values in Vue templates or component stylesheets. **Use color strictly for meaning and clear hierarchy, never for decoration.**

### Surfaces & Borders
| Token | Value | Functional Role |
| :--- | :--- | :--- |
| `--jm-bg-canvas` | `#080c14` | Obsidian page canvas (with faint cyan/indigo radial top light) |
| `--jm-bg-surface` | `#0f1624` | Primary cards, panels, sticky header, modals |
| `--jm-bg-elevated` | `#151e30` | Elevated surfaces, table headers, popovers, secondary controls |
| `--jm-bg-hover` | `#1b273e` | Interactive row and control hover fill |
| `--jm-bg-input` | `#0b111d` | Recessed inputs, search fields, inset wells |
| `--jm-border-subtle` | `rgba(148, 163, 184, 0.14)` | Default `1px` card edges, table dividers, chart hairlines |
| `--jm-border-strong` | `rgba(148, 163, 184, 0.28)` | Stronger structural edges and secondary button outlines |
| `--jm-border-accent` | `rgba(56, 189, 248, 0.45)` | Active filter borders, focused or selected accents |

### Text Hierarchy
| Token | Value | Functional Role |
| :--- | :--- | :--- |
| `--jm-text-primary` | `#f1f5f9` | Snow — headings, primary values, host/node names |
| `--jm-text-secondary` | `#94a3b8` | Slate — supporting labels, standard table cells, concise metadata |
| `--jm-text-muted` | `#64748b` | Muted slate — tertiary detail, placeholders, inactive labels |

### Accents & Semantic States
| Token | Core Value | Soft Tint Token | Functional Role & Contrast Rule |
| :--- | :--- | :--- | :--- |
| `--jm-cyan` | `#38bdf8` | `--jm-cyan-soft` (`rgba(56, 189, 248, 0.14)`) | Primary CTA fill (pair with dark `#080c14` text for strong contrast), active nav/filter tint, links, `2px` focus rings |
| `--jm-indigo` | `#818cf8` | `--jm-indigo-soft` (`rgba(129, 140, 248, 0.15)`) | Chain-tip accent, secondary chart series |
| `--jm-emerald` | `#10b981` | `--jm-emerald-soft` (`rgba(16, 185, 129, 0.14)`) | Healthy, synced, active block producer, confirmed |
| `--jm-amber` | `#f59e0b` | `--jm-amber-soft` (`rgba(245, 158, 11, 0.14)`) | Warning, KES expiring soon, sync lag, pending reload |
| `--jm-rose` | `#f43f5e` | `--jm-rose-soft` (`rgba(244, 63, 94, 0.14)`) | **Actionable fault / danger only** — offline/stale node, expired KES, SSH host key mismatch, failed transaction, missed block |

> **Operator Safety Rule:** Reserve `--jm-rose` (`#f43f5e`) strictly for **actionable faults and destructive actions**. Never use rose for healthy/informational node roles (such as Relay counts), paused states, or neutral metadata. Whenever semantic color is displayed, pair it with a readable label—never rely on a colored dot alone.

---

## 3. Typography Rules & Copy Discipline

### Type Scale
- **UI Sans (`--jm-font-sans`):** `Inter` (system sans fallback) for headings, navigation, labels, buttons, dropdowns, and prose.
- **Telemetry Monospace (`--jm-font-mono`):** `JetBrains Mono` (system monospace fallback) with `font-variant-numeric: tabular-nums`.
- **Sizes & Weights:**
  - Page titles (`H1`): `1.45rem`, weight `700`, `-0.025em` tracking.
  - KPI labels: `0.74rem` uppercase, weight `600`, `0.06em` tracking.
  - KPI values: `1.55rem`, weight `700`, line-height `1.15`.
  - Supporting details: `0.78rem` (and `0.87rem` in slate only when a concise contextual line is genuinely needed).

### Copy Clarity Standards (Mandatory)
1. **Cut redundant subtitles and filler prose:** Do not add page subtitles that merely describe what the table, cards, or charts below already show (e.g., avoid *"Real-time Cardano node telemetry, KES readiness, and epoch progress"*). Delete walls of inline explanatory text.
2. **Tooltips for secondary context:** Put technical caveats, thresholds (e.g., KES rotation windows, slot math, SIGHUP reload notes), and keyboard hints inside tooltips—never inline as sublabels or helper paragraphs.
3. **Show each fact once per page:** Do not repeat the same datum (such as current epoch, connection/paused state, node counts, or sync state) simultaneously across the header, hero card, KPI tiles, and table banners.
4. **One label per form input:** Every form field gets a single plain, sentence-case `<label>`. Never add a helper sublabel underneath an input—reserve text below an input exclusively for active validation errors.
5. **Exact verb + object action labels:** Name the concrete action (`Add node`, `Rotate KES`, `Cast vote`, `Send ADA`, `Save host`, `Reload topology`)—never terse or vague labels (`Node`, `Vote`, `Submit`, `Confirm`, `Inspect`).
6. **No dot/pipe separator chains or cute phrasing:** Never join words with `·` or `|` in headers, eyebrows, or metadata strips (`A · B · C` or `A | B`). Avoid zero-padded numbers (`01`, `02`), marketing slogans, and `"X, not Y"` copy.
7. **Zero codebase or internal leaks:** Never expose library/framework names (`Bootstrap`, `BootstrapVueNext`, `ApexCharts`, `WebSTOMP`, `SockJS`, `Pinia`, `Vue Router`), raw route paths (`/nodes`, `/topology`), internal store identifiers, or raw CLI flags/jargon where plain operational wording works.
8. **Strict monospace scope:** Use `JetBrains Mono` **only** for literal machine values and tabular telemetry (epochs, slots, block heights, pool/tx hashes, bech32 addresses, IPs/ports, ADA amounts, timestamps, KES counts, versions). Menus, buttons, dropdowns, tabs, and prose always use `Inter`.

### Canonical Operator Vocabulary (One Term Per Concept)
Use one clear, approachable term consistently across every view, modal, wizard, and notification:

| Concept | Use This Term | Avoid |
| :--- | :--- | :--- |
| Block-producing node | **Block Producer** | Core/Pool, BP, producer box, core instance |
| Relay node | **Relay** | Relay box, peer server, edge node |
| Server running Cardano nodes | **Host** | Machine, SSH target, server node, box |
| Stake pool entity | **Stake Pool** | Pool record, SPO instance |
| Payment / stake address entry | **Wallet** | Wallet entry, keypair row, UTxO account |
| Peer configuration & reload | **Topology** / **Reload topology** | P2P mesh JSON, SIGHUP dirty nodes |
| Operational certificate key rotation | **KES Key** / **Rotate KES** | OpCert counter rotation, hot key rollover |
| Block production schedule & results | **Blocks** | Leader logs, forged/adopted ledger |

---

## 4. Visual Restraint & Component Stylings

### Signal-to-Noise Standards (Mandatory)
- **Delete unactionable metrics:** Never add a KPI tile, counter, timestamp, or summary bar unless an operator directly acts on it. If a metric cannot change a decision, remove it.
- **Exception-only badges:** Render status badges/pills **only** for conditions that require attention (`Stale`, `Out of Sync`, `KES Expiring`, `Disconnected`, `Offline`, `Key Mismatch`, `Pending Reload`) or non-zero actionable nav counts. Never render badges for normal/default states, static metadata, or zero counts.
- **Fewest borders possible — never nest borders:** Separate content with spacing (`8px` grid) and tonal surface stepping (`--jm-bg-canvas` → `--jm-bg-surface` → `--jm-bg-input`). Never wrap a bordered filter bar, table, or inset well inside an already-bordered card.
- **Colored left-border rule:**
  - **Allowed (sole exception):** Toast / alert notifications may use a semantic left accent bar.
  - **Banned everywhere else:** Never use a colored left border on cards, panels, callouts, table rows, or navigation items.
- **Single pulsing-indicator exception:** Ban pulsing/animated dots everywhere **except** a single designated live-telemetry/connection status exception where motion communicates active live status or an urgent connection alert.
- **Clean empty states & progressive disclosure:** Hide sections and actions that do not apply to the current fleet (e.g., hide pool-only actions when no Block Producer exists). Show an empty state with a single primary CTA only when the user can create the missing resource. Collapse verbose lists, cryptographic keys, or detailed logs behind `"Show more"` or expandable details instead of dumping everything upfront.

### Core Component Specifications

1. **Header & Navigation**
   - Keep the sticky translucent header with brand, route navigation, and compact epoch indicator. Highlight the current route with a cyan tint.
   - Show numeric nav badges **only** for live actionable queues (e.g., SSH host key mismatches > 0, nodes pending topology reload > 0).
   - Use the mobile navigation toggle at `960px` and below. Preserve the visible `2px` cyan `:focus-visible` outline with `2px` offset.

2. **Buttons & Action Groups**
   - **One filled primary button per view:** `--jm-cyan` fill with dark `#080c14` SemiBold text, `8px` radius, exact verb + object label.
   - **Secondary button:** `--jm-bg-elevated` fill, `--jm-text-primary` text, `1px solid var(--jm-border-strong)`, `8px` radius.
   - **Ghost / utility button:** Transparent fill, `--jm-text-secondary` text, `--jm-bg-hover` on hover.
   - Sibling buttons in a toolbar, page header, or modal MUST share the exact same height and vertical alignment. Let action groups wrap cleanly instead of squeezing labels.

3. **Cards, Surfaces & KPI Tiles**
   - Use `16px` corners and a subtle `1px` edge (`--jm-border-subtle`) on cards, `12px` on inset panels, and `8px` on compact filter buttons. Active filters use a cyan tint and `--jm-border-accent` border.
   - **KPI Cards:** Keep KPI cards pairing an uppercase label and tinted icon tile above a dominant tabular value and concise supporting footer (only when actionable). Show unavailable readings as a dash (`—`) or `Awaiting telemetry`, never a measured zero.
   - Avoid wrapping full-width data tables or filter strips inside redundant bordered cards when canvas background + hairline dividers suffice.

4. **Epoch Progress Gauge**
   - Put epoch progress inside the circular gauge with the countdown and slot count beneath it. Avoid repeating the same epoch/slot readout elsewhere on the Dashboard.

5. **Forms & Inputs**
   - Recessed `--jm-bg-input` (`#0b111d`) fill, `1px solid var(--jm-border-subtle)` (`--jm-cyan` on focus, `--jm-rose` when invalid), `8px` radius.
   - Single plain sentence-case `<label>` above the input; show text below the input only for active validation errors.

6. **Tables & Lists**
   - Right-align tabular `JetBrains Mono` numeric columns; highlight only abnormal or exception cells.
   - When a row drills into detail, make the full row clickable with a visible pre-hover navigation cue (e.g., subtle trailing chevron or linked primary name + `--jm-bg-hover` hover fill).
   - Avoid crowding table rows with many competing action buttons—keep at most one primary row action visible and group secondary actions cleanly in an overflow menu or detail view/drawer.

7. **Telemetry Charts (ApexCharts)**
   - Keep chart plot areas free of background decoration. Place compact inline legends next to the chart title and keep units clearly visible.
   - Label telemetry plots by plain measurement: block height, KES days remaining, incoming and outgoing peers, and transactions processed.
   - Always render isolated single data points visibly so a lone telemetry reading before an outage is never invisible.

8. **Notifications & Toasts**
   - Auto-dismiss routine feedback: `success` `4000 ms`, `info` `4500 ms`, `warn` `7000 ms`.
   - Make `error` notifications **sticky (manual dismiss)** so critical failures (failed transactions, KES rotation errors, lost connections, SSH errors) are never missed.

---

## 5. Spatial Layout, Interaction & Behavior Rules

- **Strict `8px` Spacing Grid & Proximity:** Use `8px` spacing increments (`4px` micro-gaps only inside tight chips/icons). Keep related elements close (`8px–12px`) and separate distinct groups with larger breaks (`24px–32px`).
- **Page Container & Responsive Breakpoints:** Center the main area at a maximum of `1420px` with `1.5rem` desktop side padding. On the Dashboard at desktop width, place the `320px` epoch panel beside a two-column fleet KPI grid with two chart columns below. Stack the hero and chart columns at `1080px` and below; stack the KPIs at `640px` and below.
- **One Dominant Focal Point Per View:** Every screen has one clear visual hierarchy leader—never compete for attention with equal-weight stacked widgets.
- **Above-the-Fold on a 14-Inch Laptop (`1280×800` / `1440×900`):** Keep header chrome and page titles compact so the primary working element of each route is immediately visible above the fold.
- **Control Proximity:** Place every control directly next to the element it mutates (e.g., time-range selector on the chart header, node actions on the node row/header, topology reload next to the pending topology view).
- **Exact Alignment & Zero Layout Shift:** Align edges cleanly across columns and toolbars. Reserve fixed dimensions for loading, hover, active, and selected states—**never change `font-weight` on hover or selection** (it shifts text width).
- **Single Layout-Matched Loading Skeleton:** Render one skeleton matching the exact final layout geometry. Never chain sequential skeletons or flash an empty state before initial data loads.
- **Never Nest Modals:** Do not stack a modal on top of another modal. For multi-step flows or spending-password confirmations, use an inline step within the modal/wizard, a slide-over drawer, or a dedicated view.
- **URL-Persisted View State:** Persist active tabs, role/health filters, search queries, and sort order in `vue-router` query parameters so operator views survive refresh and can be bookmarked.

---

## 6. Agent & Stitch Design Workflow

### Before Coding Major Views or Redesigns
1. **Explore ~3 Structurally Different Options First:** Before writing Vue code for any major new screen or redesign, explore ~3 structurally distinct layout options (e.g., in Stitch Canvas) and get user alignment first.
2. **Self-Critique & Delete Before Presenting:** Before finishing any UI task, audit the rendered screen against Sections 1–5 and **delete** unnecessary text, redundant subtitles, nested borders, low-value metrics, and non-exception badges.
3. **Clean Up Zombie Code:** Whenever UI elements, filters, or panels are removed, delete their unused stores, API bindings, CSS rules, and tests in the same change.
4. **Keep Stitch Synced:** After major UI milestones or `DESIGN.md` updates, re-capture real running routes (`stitch capture browser`) and upload this file (`stitch upload design DESIGN.md`) so Stitch references stay aligned with the live app.

### Guidance for Stitch
- **Atmosphere keywords:** Obsidian & cyan dark-only Cardano operations console, quiet `#080c14` canvas with faint cyan/indigo top radial light, navy `#0f1624` cards with subtle `1px` slate edges, Inter UI typography, tabular JetBrains Mono telemetry, calm high-signal layout.
- **Canonical colors:** Obsidian canvas `#080c14`, panel `#0f1624`, elevated `#151e30`, hover `#1b273e`, inset `#0b111d`, snow `#f1f5f9`, slate `#94a3b8`, muted slate `#64748b`, cyan `#38bdf8`, indigo `#818cf8`, emerald `#10b981`, amber `#f59e0b`, rose `#f43f5e` (faults only).
- **View prompts:**
  - *Dashboard:* Lead with the `320px` circular epoch gauge beside a two-column fleet KPI grid (with tinted icon tiles) covering active fleet, chain tip, KES readiness, and peers, followed by two clean telemetry chart columns with visible units and inline legends. Use the captured Mission Control dashboard as the visual reference, not a light-theme template.
  - *Nodes / Hosts / Topology / Blocks / Wallet:* Retain the sticky translucent header and typography; pair a compact title + single primary cyan CTA (`Add node`, `Add host`, `Send ADA`, etc.) directly above an inline URL-synced filter bar and a full-width, uncluttered table or visual workspace with exception-only status badges and grouped secondary row actions.
  - *Drill-downs:* Put node trends on a navy `#0f1624` panel with visible units, inline legend, and isolated single-point rendering.
- **Negative constraints for Stitch generation:** No light-theme templates, no redundant page subtitles describing the screen below, no nested bordered boxes inside bordered cards, no colored left borders on cards/rows/nav, no badges for healthy/default states or zero counts, no rose/danger styling on healthy Relay labels, no multi-dot/pipe eyebrow chains (`A · B · C`), no crowded per-row button clusters, no stacked modals, and no internal library names or raw CLI jargon in user-facing copy.
