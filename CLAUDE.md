# Notes for working on this repository

This is the **beta / development copy** of Dreame Vacuum Card. The released plugin lives in
`benjakigor/kiosk-satellite-dreame-vacuum` and must not be changed until the owner says so.

What differs from the release, so the two install side by side on one kiosk:

- plugin id `dreame-vacuum-beta`, name "Dreame Vacuum Card Beta", card name "Dreame Vacuum Beta"
- card key `vacuum-beta` (the release uses `vacuum`)
- Java package and entry class `io.github.benjakigor.dreamevacuumbeta` (the release uses `...dreamevacuum`)
- `ks://plugin/dreame-vacuum-beta/...` command links, CI artifact `dreame-vacuum-beta-ci`
- README says this is a beta and is not submitted to Community Plugins

Keep these when porting changes between the repositories. Using the release's package or card key made Kiosk Satellite
refuse the install ("already installed").

Workflow: edit `tools/gen.py` (it writes the card JSON and the manifest), run `python3 tools/gen.py .` and
`python3 tools/test.py`, push to `main`; CI releases when the manifest version is new.
Nothing sensitive goes in this public repository: no tokens, addresses or credentials.

Beta 0.12.0: full-screen view `ks://view/dreame-vacuum-beta/zones` (`ZoneViewFactory`, needs Kiosk Satellite 2026.12.29).
It draws the camera picture and the overlay on one canvas, so rooms and the zone line up exactly. Rooms mode picks rooms,
Zone mode drags one rectangle (corner handles) and calls `dreame_vacuum.vacuum_clean_zone` with vacuum units converted
through the camera calibration (`MapGeometry.toVacuum`). No-go zones are not done yet (`vacuum_set_restricted_zone`
replaces the whole set; field names must be verified first). The card's "Map and zones" button opens the view.

Beta 0.12.1: the view also has Mode / Suction / Water pills (tap opens a list of the options of select.<vacuum>_cleaning_mode, _suction_level, _water_volume).

Beta 0.12.2: rooms on the card are a column; onEvent catches Throwable (a camera update after cleaning ended took the plugin down).

Beta 0.12.3: no duplicate room names in the view (picture has them), no long-press clean on rooms, Locate button same height, right column left-aligned.

Beta 0.12.4: ZoneViewFactory reuses/recreates its worker thread (KS reuses the factory after destroying a view; a shut-down executor made the view fail with RejectedExecutionException).

Beta 0.12.5: view draws robot (red ring) and charger (green ring) from Home Assistant's positions; pills show a down arrow; short instruction under the map.

Beta 0.12.6: setting groups in the card's right column are un-positioned stack children with fill:true (positioned children gave the stack no height, so only the first group showed).

Beta 0.12.7: card setting groups are full-size positioned stack children with explicit height 72 (left aligned); view's map button is "Select: Rooms/Zone" with an instruction line.

Beta 0.12.8: view's Mode/Suction/Water pills cycle on tap (no list); Zone mode has the one rectangle only, no drawing new ones.

Beta 0.13.0: second view `ks://view/dreame-vacuum-beta/restricted` ("No-go zones", card button) adds a no-go or no-mop zone with
`dreame_vacuum.vacuum_set_restricted_zone` (fields `walls`, `zones` (no-go), `no_mops`; the key names are inferred from the
Tasshack docs, not confirmed). The service replaces the whole set, so the plugin re-sends what the camera holds
(`virtual_walls` as [x0,y0,x1,y1], `no_go_areas` and `no_mopping_areas` as 8 corner numbers, sent back as [x0,y0,x1,y1])
and writes nothing when `MapGeometry.restricted` cannot read all of it. Deleting zones is not done yet.

Beta 0.14.0: the "No-go zones" view has tools No-go / No-mop / Wall (two-handle line) / Remove. It draws every wall and zone the camera lists
(also those made in the Dreame app), tapping one selects it, "Delete selected" and a two-tap "Delete all" resend the rest. The plugin's answer
(or Home Assistant's refusal) shows under the map and as a toast; the plugin status page alone was too hidden.

Beta 0.14.1: the no-go view reads the camera's walls/zones itself from Home Assistant (getHaEntityState) on show and before every add/remove (the event payload apparently lacked them); buttons are never disabled, they answer with a message; the view shows what the camera gave when it cannot read them.

Beta 0.14.2: walls/zones come from a render_template subscription (host.haSubscribe key "restricted", result "walls|nogo|nomop" as tojson); the camera's whole state is over KS's 30 KB limit so neither events nor getHaEntityState carry them. Known data is never overwritten by an unreadable update.

Beta 0.14.3: the camera's walls and zones are objects of the Dreame integration (as_dict gives {x0,y0,x1,y1} for a wall, {x0..y3, angle} for a zone; tojson cannot write them, printed they read [[...]]). MapGeometry.numbers accepts lists and these field maps; the template prints them plainly.

Beta 0.14.4: no-go view draws existing walls/zones only when picked while the camera picture is shown (the picture draws them already).

Beta 0.14.5: the popup (header tap) no longer has a map, only consumables, settings and totals; the popup_map setting and its drawing code are gone.

Beta 0.14.6: "Map and zones" and "No-go zones" are two equal buttons (same style as Start/Dock/Locate) in a row above the floor chips on the card's left side; hidden while cleaning.

Beta 0.14.7: card map picture address gets '&v=<rev>' (data.dreame.rev grows when walls/zones change and at most every 15 s on camera events) so Kiosk Satellite does not show a cached picture after a zone was removed in the Dreame app.

Beta 0.14.8 (0.14.11 fixes its build): after a zone change the picture is refetched 4 s and 12 s later (HA draws the image after the data changes); the view reloads the picture whenever the rev changes; after a successful add/remove the plugin shows the new set at once; selected-item highlight is thinner in the no-go view.

Roadmap: see ROADMAP.md (ideas from Kiosk Satellite 2026.12.45, not built yet).

Beta 0.15.0 (roadmap items 1-4): card header shows "cleaned N d ago" (hours_since/days_since of sensor.<prefix>_cleaning_history, empty on KS < 2026.12.45), card setting "Sort rooms A to Z" (sort(), falls back to Dreame order), consumable colours blend red-amber-green with mix(). Plugin setting group "Announcements" (capability voice.speak, minAppVersion 2026.12.41): DreamePlugin follows `states(vacuum)|states(sensor.<obj>_error)|states(sensor.<obj>_task_status)` through haSubscribe key "announce" and calls the host command `speak` when a clean finishes (docked + task completed) or a new error appears; first report is silent, quiet hours default 22-07; {error} in the message. Both views now use KS's header (ZoneViewFactory.syncHeader: tabs Rooms/Zone or No-go/No-mop/Wall/Remove, actions start/clear/times); the old pill bar is hidden and only holds state. Header code compiles only in CI.
