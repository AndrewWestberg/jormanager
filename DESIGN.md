# JorManager UI — Obsidian & Cyan Mission Control

## Visual theme
A dark-only Cardano operations console. The quiet navy background and thin panel edges keep live numbers and trend lines in the foreground. Use faint cyan and indigo radial light at the top of the canvas; keep the chart area free of decoration.

## Palette
| Role | Color | Use |
|---|---|---|
| Obsidian canvas | `#080c14` | Page background |
| Panel / elevated / hover | `#0f1624` / `#151e30` / `#1b273e` | Cards, headers, interactive surfaces |
| Inset | `#0b111d` | Inputs and recessed panels |
| Snow / slate / muted slate | `#f1f5f9` / `#94a3b8` / `#64748b` | Values, explanatory text, tertiary detail |
| Sky / indigo | `#38bdf8` / `#818cf8` | Active controls and links / chain-tip accent |
| Emerald / amber / rose | `#10b981` / `#f59e0b` / `#f43f5e` | Healthy, warning, danger; role badges also distinguish core from relay by name |

Use slate at 14% opacity for dividers and 28% for stronger edges. Pair semantic color with a readable label, not a dot alone.

## Typography
Inter (system sans fallback) for headings, labels and prose. JetBrains Mono (system monospace fallback) with tabular figures for epochs, slots, counts and time. Page titles: 1.45rem, weight 700, −0.025em tracking; subtitles: 0.87rem in slate. KPI labels: 0.74rem uppercase, weight 600, 0.06em tracking. Values: 1.55rem, weight 700, line height 1.15; supporting details: 0.78rem.

## Components
- Keep the sticky translucent header with brand, route navigation and compact epoch indicator. Show the current route with a cyan tint. Use the mobile navigation toggle at 960px and below.
- Use 16px corners and a subtle 1px edge on cards, 12px on inset panels and 8px on compact filter buttons. Active filters have a cyan tint and border. Keep the visible 2px cyan keyboard-focus outline with 2px offset.
- KPI cards pair an uppercase label and tinted icon tile above a dominant value and short explanatory footer. Use small tinted pills for named states. Show unavailable readings as a dash or an awaiting-telemetry label, not a measured zero.
- Put epoch progress inside a circular gauge; show the countdown and slot count beneath it. Label telemetry plots by measurement: block height, KES days remaining, incoming and outgoing peers, and transactions processed.

## Layout
Center the main area at a maximum of 1420px with 1.5rem desktop side padding. At desktop width, place the 320px epoch panel beside a two-column fleet KPI grid. Use two chart columns below. At 1080px and below stack the hero and chart columns; at 640px and below stack the KPIs too. Let action groups wrap instead of squeezing their labels.

## Guidance for Stitch
For a fleet summary, lead with epoch time remaining, then active fleet, chain tip, KES readiness and network peers. For a drill-down, retain the same header and typography; put the node trend on a navy panel and keep its units and legend visible. Use the captured Mission Control dashboard as the visual reference, not a light-theme template.
