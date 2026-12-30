# Roadmap (beta)

Status 2026-12-30: items 1 to 4 are built in beta 0.15.0 and wait for a test on a kiosk. Note: the time functions and `sort` need Kiosk Satellite 2026.12.45 or later and give nothing on older releases, so the card leaves those parts out there.

Ideas found by reading Kiosk Satellite 2026.12.45 and the plugin SDK docs on 2026-12-30. Nothing here is built yet.
Order is by value and risk. Everything is developed in this beta repository first and ported to the release only after testing on a kiosk.

## 1. Last cleaning and colored consumables on the card (small, safe)

- "Last cleaned 6 d ago" from the integration's cleaning history sensor (`sensor.<prefix>_cleaning_history`, a timestamp), using the new template functions `hours_since` / `days_since`.
- Consumable bars colored green, amber and red with a multi-stop gradient (3+ colors are now allowed on `box` and `vector` fills).
- Rooms and similar lists ordered with the new `sort(list, x => key)`.
- Needs Kiosk Satellite 2026.12.45 or later for `hours_since`, `days_since` and `sort`; on older releases they give null and the card shows nothing extra.

## 2. Per-role access to the views (no code)

- Kiosk Satellite lets each role allow or deny each plugin view under Settings > Users & Roles. Document in the README that "No-go zones" is best kept for admins only.

## 3. Voice announcements (medium)

- Optional spoken messages in the assistant's voice through the `voice.speak` capability: cleaning finished, vacuum stuck, water tank empty, dust bin full.
- One switch per message in the plugin settings; no Home Assistant automations or helpers.
- Speech is refused while the assistant is busy or an alarm rings, so a missed message is acceptable.
- Needs `minAppVersion` 2026.12.41 or newer. Check the exact wording and limits (500 characters) in `docs/ks-api.md`, "Speak with the assistant".

## 4. Use Kiosk Satellite's own view header (larger, device-tested only)

- Replace the toolbar buttons of both full-screen views with the shared header: tabs (Rooms / Zone, and No-go / No-mop / Wall / Remove) and up to three actions (Start or Add, Reset, Delete). On narrow portrait screens the primary action becomes a floating button.
- Same look as the built-in views and more room for the map. Uses `KsViewHeader` and `viewContext.setHeader`.
- The Android view code cannot be compiled locally (no Android SDK), so it is checked by CI and on a real tablet only.

## Not planned

- Fleet-sync exclusion of plugin settings, `applicationContext`, update state and setup links: nothing in this plugin needs them.
- The map camera still exceeds the 30 KB entity limit, so the `render_template` subscription for walls and zones stays.
