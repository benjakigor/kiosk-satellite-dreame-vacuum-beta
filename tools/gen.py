import re
import json, sys
P = sys.argv[1]

def dump(name, obj):
    with open(f"{P}/{name}", "w", encoding="utf-8") as f:
        json.dump(obj, f, indent=2, ensure_ascii=False); f.write("\n")

ENT = {"entity_id": "=entity.id"}

def eid(domain, suffix):
    """Expression body (no leading =) building an entity id from the prefix setting."""
    return f"'{domain}.' + (config.prefix ?? 'l10s_pro') + '_{suffix}'"

def vac(service, **data):
    a = {"action": "perform-action", "perform_action": service, "target": ENT}
    if data: a["data"] = data
    return a

def btn(icon, label, tap, active=None, visible=None):
    b = {
        "type": "box", "flex": 1, "padding": [10, 6], "radius": 14,
        "fill": f"={active} ? alpha(skin.primary, 0.28) : skin.box" if active else "skin.box",
        "animate": 200, "tap": tap,
        "child": {"type": "column", "gap": 4, "align": "center", "children": [
            {"type": "icon", "icon": icon, "size": 26, "color": f"={active} ? skin.primary : skin.text" if active else "skin.text"},
            {"type": "text", "text": label, "size": "=size.state", "align": "center"},
        ]},
    }
    if visible: b["visible"] = visible
    return b

def chip(label_expr, selected_expr, tap, icon=None, hold=None):
    row = []
    if icon: row.append({"type": "icon", "icon": icon, "size": 20, "color": f"={selected_expr} ? skin.primary : skin.text"})
    row.append({"type": "text", "text": label_expr, "size": "=size.state", "color": f"={selected_expr} ? skin.primary : skin.text"})
    c = {
        "type": "box", "padding": [9, 14], "radius": 14, "animate": 200,
        "fill": f"={selected_expr} ? alpha(skin.primary, 0.28) : skin.box",
        "tap": tap,
        "child": {"type": "row", "gap": 8, "align": "center", "children": row},
    }
    if hold: c["hold"] = hold
    return c

def select_action(select_id_expr, option="=item"):
    return {"action": "perform-action", "perform_action": "select.select_option",
            "target": {"entity_id": "=" + select_id_expr}, "data": {"option": option}}

CAP = "upper(slice(item, 0, 1)) + slice(item, 1)"

# ---------------------------------------------------------------- main card
STATUS = ("=st == 'cleaning' ? 'Cleaning' : (st == 'docked' ? (bat < 100 ? 'Charging' : 'Docked') : "
          "(st == 'paused' ? 'Paused' : (st == 'returning' ? 'Returning to dock' : "
          "(st == 'idle' ? 'Idle' : (st == 'error' ? 'Error' : st)))))")

def key(rexpr):  # token for one room, as the plugin publishes it in data.dreame.sel
    return f"entity.id + '|' + mp + '|' + {rexpr}.id"

def plugin_cmd(cmd, tail="", confirm=None):
    a = {"action": "navigate",
         "navigation_path": "='ks://plugin/dreame-vacuum-beta/" + cmd + "/' + encode(entity.id) + '/' + encode(entity.attributes.selected_map)" + tail}
    if confirm: a["confirmation"] = {"text": confirm}
    return a

def clean_rooms(ids_expr, repeats=1):
    a = {"action": "perform-action", "perform_action": "dreame_vacuum.vacuum_clean_segment",
         "target": ENT, "data": {"segments": ids_expr, "repeats": repeats}}
    return a

room_direct = clean_rooms("=item.id")
room_direct["confirmation"] = {"text": "='Clean ' + item.name + ' now?'"}
room_direct_hold = clean_rooms("=item.id", 2)
room_direct_hold["confirmation"] = {"text": "='Clean ' + item.name + ' twice?'"}

room_hold_sel = clean_rooms("=item.id", "=data.dreame.repeats ?? 1")  # in selection mode a long press cleans just this room
room_hold_sel["confirmation"] = {"text": "='Clean only ' + item.name + ' now?'"}

sel_start = plugin_cmd("clean", "", "='Clean ' + nsel + ' selected room(s) ' + (data.dreame.repeats ?? 1) + ' time(s)?'")

ON_MAP = "contains(data.dreame.sel ?? [], entity.id + '|' + entity.attributes.selected_map + '|' + z.id)"
room_hold_map = clean_rooms("=z.id", "=data.dreame.repeats ?? 1")
room_hold_map["confirmation"] = {"text": "='Clean ' + z.name + ' now?'"}

def cap_chips(title, items_expr, id_expr, label_expr=None, icon_expr=None, visible=None):
    blk = {"type": "column", "gap": 6, "align": "start", "children": [
        {"type": "text", "text": title, "color": "skin.muted", "size": "=size.state"},
        {"type": "repeat", "items": items_expr, "direction": "wrap", "gap": 8,
         "template": chip(label_expr or "=" + CAP, f"item == state({id_expr})", select_action(id_expr),
                          icon_expr)},
    ]}
    if visible: blk["visible"] = visible
    return blk

MODE_LABEL = "=item == 'sweeping' ? 'Sweep' : (item == 'mopping' ? 'Mop' : (item == 'sweeping_and_mopping' ? 'Sweep & Mop' : " + CAP + "))"
MODE_ICON = "=item == 'sweeping' ? 'mdi:broom' : (item == 'mopping' ? 'mdi:water' : 'mdi:robot-vacuum')"

main = {
    "type": "column", "gap": 12,
    "tap": {"action": "none"}, "hold": {"action": "none"},
    "let": {
        "st": "=entity.state",
        "bat": "=round(entity.attributes.battery ?? 0)",
        "busy": "=entity.state == 'cleaning' || entity.state == 'returning'",
        "showmap": "=entity.state == 'cleaning' || entity.state == 'returning' || entity.state == 'paused'",
        "mp": "=entity.attributes.selected_map",
        "rooms": "=entity.attributes.rooms[entity.attributes.selected_map] ?? []",
        "floors": "=attr(" + eid("select", "selected_map") + ", 'options') ?? []",
        "here": "=find(rooms, r => r.id == entity.attributes.current_segment)",
        "mode": "=state(" + eid("select", "cleaning_mode") + ")",
        "selon": "=true",
        "sel": "=data.dreame.sel ?? []",
        "nsel": "=len(filter(rooms, r => contains(sel, " + key("r") + ")))",
    },
    "children": [
        {   # header: opens the popup
            "type": "row", "gap": 12, "align": "center", "tap": {"action": "popup"},
            "children": [
                {"type": "icon", "icon": "mdi:robot-vacuum", "size": 40,
                 "color": "=st == 'error' ? 'red' : (busy ? skin.primary : skin.muted)"},
                {"type": "column", "flex": 1, "align": "start", "gap": 2, "children": [
                    {"type": "text", "text": "=config.label ?? entity.name", "weight": "semibold", "size": "=size.name"},
                    {"type": "text", "color": "skin.muted", "size": "=size.state", "max_lines": 2,
                     "text": "=(" + STATUS[1:] + ") + (st == 'cleaning' && here != null ? ' · ' + here.name : '') + (st == 'cleaning' ? ' · ' + fixed(entity.attributes.cleaned_area ?? 0, 0) + ' m² · ' + fixed(entity.attributes.cleaning_time ?? 0, 0) + ' min' : '')"},
                ]},
                {"type": "icon", "icon": "=bat >= 95 ? 'mdi:battery' : (bat >= 70 ? 'mdi:battery-70' : (bat >= 40 ? 'mdi:battery-40' : (bat >= 15 ? 'mdi:battery-20' : 'mdi:battery-alert')))",
                 "color": "=bat < 15 ? 'red' : (bat < 30 ? 'amber' : skin.text)"},
                {"type": "text", "text": "=bat + '%'", "weight": "medium", "size": "=size.name"},
                {"type": "icon", "icon": "mdi:cog-outline", "size": 22, "color": "skin.muted"},
            ],
        },
        {   # error banner
            "type": "box", "visible": "=entity.attributes.has_error == true", "padding": [8, 12], "radius": 12,
            "fill": "=alpha('red', 0.2)",
            "child": {"type": "row", "gap": 8, "align": "center", "children": [
                {"type": "icon", "icon": "mdi:alert-circle-outline", "color": "red", "size": 20},
                {"type": "text", "text": "='Error: ' + (entity.attributes.error ?? '')", "color": "red", "size": "=size.state", "max_lines": 2, "flex": 1},
            ]},
        },
        {   # live map: the camera picture, a drawing of the rooms over it that takes touches, and a rotate button
            "type": "box", "radius": 14, "clip": True, "fill": "skin.box",
            "visible": "=config.show_map != false",
            "child": {"type": "stack", "height": "=config.map_height ?? 380", "children": [
                {"type": "image", "position": {"left": 0, "top": 0}, "width": "=(config.map_height ?? 380) * (data.dreame.map.w ?? 1) / (data.dreame.map.h ?? 1)", "height": "=config.map_height ?? 380",
                 "src": "=attr(" + eid("camera", "map") + ", 'entity_picture')", "fit": "contain",
                 "visible": "=config.show_picture != false || data.dreame.map == null"},
                {"type": "vector", "position": {"left": 0, "top": 0}, "width": "=(config.map_height ?? 380) * (data.dreame.map.w ?? 1) / (data.dreame.map.h ?? 1)", "height": "=config.map_height ?? 380", "fit": "contain",
                 "visible": "=config.map_select != false && data.dreame.map != null && data.dreame.map.vacuum == entity.id",
                 "view_box": "=[data.dreame.map.w ?? 100, data.dreame.map.h ?? 100]",
                 "ops": [
                     {"type": "repeat", "items": "=data.dreame.map.rects ?? []", "as": "z", "ops": [
                         {"type": "rect", "x": "=z.x", "y": "=z.y", "w": "=z.w", "h": "=z.h", "opacity": 0.55,
                          "fill": "=z.id % 6 == 0 ? 'red' : (z.id % 6 == 1 ? 'green' : (z.id % 6 == 2 ? 'blue' : (z.id % 6 == 3 ? 'amber' : (z.id % 6 == 4 ? 'purple' : 'cyan'))))",
                          "visible": "=config.debug == true || config.show_picture == false"},
                         {"type": "rect", "x": "=z.x", "y": "=z.y", "w": "=z.w", "h": "=z.h",
                          "fill": "=alpha(skin.primary, 0.42)", "visible": "=" + ON_MAP},
                         {"type": "hit", "x": "=z.x", "y": "=z.y", "w": "=z.w", "h": "=z.h",
                          "tap": plugin_cmd("toggle", " + '/' + z.id"), "hold": room_hold_map, "visible": "=!showmap"},
                     ]},
                     {"type": "rect", "x": 0, "y": 0, "w": "=data.dreame.map.w", "h": 2, "fill": "red", "visible": "=config.debug == true"},
                     {"type": "rect", "x": 0, "y": "=data.dreame.map.h - 2", "w": "=data.dreame.map.w", "h": 2, "fill": "red", "visible": "=config.debug == true"},
                     {"type": "rect", "x": 0, "y": 0, "w": 2, "h": "=data.dreame.map.h", "fill": "red", "visible": "=config.debug == true"},
                     {"type": "rect", "x": "=data.dreame.map.w - 2", "y": 0, "w": 2, "h": "=data.dreame.map.h", "fill": "red", "visible": "=config.debug == true"},
                     {"type": "repeat", "items": "=data.dreame.map.centers ?? []", "as": "z", "ops": [
                         {"type": "text", "x": "=z.cx", "y": "=z.cy", "text": "=config.debug == true ? z.id + ' ' + z.name : z.name", "size": "=data.dreame.map.fs * 1.4",
                          "align": "center", "baseline": "middle", "fill": "white", "visible": "=config.debug == true || config.show_picture == false"},
                         {"type": "icon", "cx": "=z.cx", "cy": "=z.cy", "size": "=data.dreame.map.fs * 1.8",
                          "icon": "mdi:check-circle", "fill": "skin.primary", "visible": "=" + ON_MAP},
                     ]},
                 ]},
                {"type": "box", "position": {"left": 8, "bottom": 8, "right": 8},
                 "visible": "=(config.map_select != false && data.dreame.hint != null && data.dreame.map == null) || config.debug == true",
                 "padding": [4, 8], "radius": 8, "fill": "=alpha(skin.card, 0.75)",
                 "child": {"type": "text", "text": "=config.debug == true ? (data.dreame.map.dbg ?? data.dreame.hint ?? 'no map data') + ' | ' + (data.dreame.mk ?? 'no position seen') : 'Map selection off: ' + data.dreame.hint", "size": "=size.state", "color": "skin.muted", "max_lines": 6}},
                {"type": "repeat", "items": "=floors", "direction": "row", "gap": 6, "position": {"left": 8, "top": 8},
                 "visible": "=len(floors) > 1 && !showmap",
                 "template": chip("=item", "item == mp", select_action(eid("select", "selected_map")), "mdi:layers-outline")},
                {"type": "box", "position": {"right": 8, "top": 8}, "padding": 8, "radius": 20, "visible": "=!showmap",
                 "fill": "=alpha(skin.card, 0.75)",
                 "tap": {"action": "perform-action", "perform_action": "select.select_option",
                         "target": {"entity_id": "=" + eid("select", "map_rotation")},
                         "data": {"option": "=str((num(state(" + eid("select", "map_rotation") + ")) + 90) % 360)"}},
                 "child": {"type": "icon", "icon": "mdi:rotate-right", "size": 22, "color": "skin.text"}},
            ]},
        },
        {   # controls
            "type": "row", "gap": 8, "children": [
                btn("mdi:play", "=st == 'paused' ? 'Resume' : 'Start'", vac("vacuum.start"), "st == 'cleaning'"),
                btn("mdi:pause", "Pause", vac("vacuum.pause"), "st == 'paused'"),
                btn("mdi:home-import-outline", "Dock", vac("vacuum.return_to_base"), "st == 'returning'"),
                btn("mdi:map-marker-radius", "Locate", vac("vacuum.locate")),
            ],
        },
        # cleaning settings, as on the app's home screen
        cap_chips("Cleaning mode", "=attr(" + eid("select", "cleaning_mode") + ", 'options') ?? []",
                  eid("select", "cleaning_mode"), MODE_LABEL, MODE_ICON),
        cap_chips("Suction power", "=attr(" + eid("select", "suction_level") + ", 'options') ?? []",
                  eid("select", "suction_level")),
        cap_chips("Water volume", "=attr(" + eid("select", "water_volume") + ", 'options') ?? []",
                  eid("select", "water_volume"), visible="=mode != 'sweeping'"),
        {"type": "column", "gap": 6, "align": "start", "children": [
            {"type": "text", "text": "Cleaning times", "color": "skin.muted", "size": "=size.state"},
            {"type": "repeat", "items": "=[1, 2, 3]", "direction": "wrap", "gap": 8,
             "template": chip("='×' + item", "item == (data.dreame.repeats ?? 1)", plugin_cmd("repeats", " + '/' + item"))},
        ]},
        {"type": "row", "gap": 8, "align": "center", "children": [
            {"type": "text", "color": "skin.muted", "size": "=size.state", "flex": 1, "align": "center",
             "text": "=showmap ? 'Cleaning progress' : 'Rooms · tap to select'"},
            {"type": "box", "visible": "=selon && st != 'cleaning' && st != 'paused' && st != 'returning'", "padding": [6, 12], "radius": 12, "fill": "skin.box",
             "tap": {"action": "navigate", "navigation_path": "ks://view/dreame-vacuum-beta/zones"},
             "child": {"type": "row", "gap": 6, "align": "center", "children": [
                 {"type": "icon", "icon": "mdi:map", "size": 18},
                 {"type": "text", "text": "Map and zones", "size": "=size.state"}]}},
            {"type": "box", "visible": "=selon && st != 'cleaning' && st != 'paused' && st != 'returning'", "padding": [6, 12], "radius": 12, "fill": "skin.box",
             "tap": {"action": "navigate", "navigation_path": "ks://view/dreame-vacuum-beta/restricted"},
             "child": {"type": "row", "gap": 6, "align": "center", "children": [
                 {"type": "icon", "icon": "mdi:map-marker-off", "size": 18},
                 {"type": "text", "text": "No-go zones", "size": "=size.state"}]}},
            {"type": "box", "visible": "=selon && nsel > 0 && !showmap", "padding": [6, 12], "radius": 12, "fill": "skin.box",
             "tap": plugin_cmd("clear"),
             "child": {"type": "row", "gap": 6, "align": "center", "children": [
                 {"type": "icon", "icon": "mdi:close-circle-outline", "size": 18},
                 {"type": "text", "text": "Clear", "size": "=size.state"}]}},
        ]},
        {   # rooms
            "type": "repeat", "items": "=rooms", "direction": "wrap", "gap": 8,
            "template": {
                "type": "box", "padding": [10, 14], "radius": 14, "animate": 200,
                "fill": "=(selon && contains(sel, " + key("item") + ")) ? alpha(skin.primary, 0.28) : (busy && entity.attributes.current_segment == item.id ? alpha(skin.primary, 0.14) : skin.box)",
                "tap": {**room_direct},
                "hold": {**room_direct_hold},
                "child": {"type": "row", "gap": 8, "align": "center", "children": [
                    {"type": "icon", "icon": "=(selon && contains(sel, " + key("item") + ")) ? 'mdi:check-circle' : (item.icon ?? 'mdi:door')", "size": 22,
                     "color": "=(selon && contains(sel, " + key("item") + ")) || (busy && entity.attributes.current_segment == item.id) ? skin.primary : skin.text"},
                    {"type": "text", "text": "=item.name"},
                ]},
            },
        },
        {"type": "text", "visible": "=len(rooms) == 0", "text": "No rooms on the selected map.", "color": "skin.muted"},
    ],
}

def room_box():
    on = "contains(sel, " + key("item") + ")"
    return {
        "type": "box", "padding": [10, 14], "radius": 14, "animate": 200,
        "fill": f"=({on}) ? alpha(skin.primary, 0.28) : (busy && entity.attributes.current_segment == item.id ? alpha(skin.primary, 0.14) : skin.box)",
        "tap": plugin_cmd("toggle", " + '/' + item.id"),
        "child": {"type": "row", "gap": 8, "align": "center", "children": [
            {"type": "icon", "icon": f"=({on}) ? 'mdi:check-circle' : (item.icon ?? 'mdi:door')", "size": 22,
             "color": f"=({on}) || (busy && entity.attributes.current_segment == item.id) ? skin.primary : skin.text"},
            {"type": "text", "text": "=item.name"},
        ]},
    }

rooms_idx = next(i for i, c in enumerate(main["children"]) if c.get("type") == "repeat" and c.get("direction") == "wrap")
main["children"][rooms_idx]["template"] = room_box()
main["children"][rooms_idx]["direction"] = "column"   # rooms one under another

# layout: map on the left, controls and cleaning settings on the right
_ch = main["children"]
import copy
_popup_map = copy.deepcopy(_ch[2])
_map, _ctl = _ch[2], _ch[3]
_set = _ch[4:8]
_btns = _ctl["children"]
_map["flex"] = 1
_map["visible"] = "=config.show_map != false"
_pos = {"left": 0, "top": 0, "right": 0, "bottom": 0}
_primary = {"type": "stack", "flex": 2, "height": 76, "children": [
    {**btn("mdi:pause", "Pause", vac("vacuum.pause"), "st == 'cleaning'"),
     "position": _pos, "visible": "=st == 'cleaning'"},
    {**btn("mdi:play-circle-outline", "Resume", vac("vacuum.start")),
     "position": _pos, "visible": "=st == 'paused'"},
    {**btn("mdi:play", "=nsel > 0 ? 'Start ' + nsel + ' selected' : 'Start all rooms'", plugin_cmd("start")),
     "position": _pos, "visible": "=st != 'cleaning' && st != 'paused'"},
]}
for _b in _primary["children"]:
    _b.pop("flex")
# while it works only Pause/Resume and Dock (Stop while cleaning) react; everything else is hidden
_dock = {"type": "stack", "flex": 1, "height": 76, "children": [
    {**btn("mdi:stop", "Stop", vac("vacuum.stop")), "position": _pos, "visible": "=st == 'cleaning'"},
    {**_btns[2], "position": _pos, "visible": "=st != 'cleaning'"},
]}
for _b in _dock["children"]:
    _b.pop("flex")
def _greyed(block, flex=None, fill=False, height=76):
    # positioned children fill the stack, so they read left-aligned, but they give it no height: it gets an explicit one
    vis = block.get("visible")
    block = {**block, "position": _pos}
    block.pop("visible", None)
    veil = {"type": "box", "position": _pos, "radius": 14, "fill": "=alpha(skin.card, 0.6)",
            "tap": {"action": "none"}, "hold": {"action": "none"}, "visible": "=showmap"}
    out = {"type": "stack", "children": [block, veil]}
    if flex: out["flex"] = flex
    out["height"] = height
    if vis: out["visible"] = vis
    return out
_locate = _btns[3]; _locate.pop("flex")
_locate = _greyed(_locate, 1, True)
_set = [_greyed(_g, height=72) for _g in _set]
_right = {"type": "column", "flex": 1, "gap": 10, "align": "stretch", "children": [
    {"type": "row", "gap": 8, "children": [_primary, _dock, _locate]},
] + _set}
# the map is only on show while the vacuum works (or when asked for); otherwise the room list takes its place
_map["visible"] = "=config.show_map != false && showmap"
_map["child"] = {"type": "row", "justify": "center", "children": [_map["child"]]}
_floors_list = {
    "type": "repeat", "items": "=floors", "direction": "row", "gap": 8,
    "visible": "=len(floors) > 1 && !showmap",
    "template": chip("=item", "item == mp", select_action(eid("select", "selected_map")), "mdi:layers-outline"),
}
_rest = _ch[8:]
for _c in _rest:
    if _c.get("type") == "repeat" and _c.get("direction") == "column":
        _c["visible"] = "=!showmap"
_left = {"type": "column", "flex": 1, "gap": 12, "align": "stretch", "children": [_map, _floors_list] + _rest}
_split = {"type": "row", "gap": 12, "align": "start", "children": [_left, _right]}
main["children"] = _ch[:2] + [_split]
dump("assets/cards/vacuum.json", main)

# ---------------------------------------------------------------- popup
def consumable(icon, label, key_, button_suffix):
    reset = {"action": "perform-action", "perform_action": "button.press",
             "target": {"entity_id": "=" + eid("button", button_suffix)},
             "confirmation": {"text": f"Reset the {label.lower()} counter? Only after replacing or cleaning it."}}
    return {
        "type": "row", "gap": 12, "align": "center", "hold": reset,
        "let": {"v": f"=round(entity.attributes.{key_}_left ?? 0)", "h": f"=entity.attributes.{key_}_time_left ?? 0",
                "c": "=v < 15 ? 'red' : (v < 30 ? 'amber' : 'green')"},
        "children": [
            {"type": "icon", "icon": icon, "size": 24, "color": "=c"},
            {"type": "column", "flex": 1, "gap": 4, "align": "stretch", "children": [
                {"type": "text", "text": f"='{label} · ' + h + ' h left'", "size": "=size.state"},
                {"type": "progress", "value": "=v / 100", "color": "=c", "track": "=alpha(skin.muted, 0.2)", "height": 6, "radius": 3, "animate": 400},
            ]},
            {"type": "text", "text": "=v + '%'", "weight": "medium"},
        ],
    }

def switch_row(icon, label_expr, suffix):
    sid = eid("switch", suffix)
    return {
        "type": "row", "gap": 12, "align": "center",
        "children": [
            {"type": "icon", "icon": icon, "size": 22, "color": f"=state({sid}) ? skin.primary : skin.muted"},
            {"type": "text", "text": label_expr, "flex": 1, "size": "=size.state"},
            {"type": "toggle", "value": f"=state({sid})",
             "on_change": {"action": "perform-action", "perform_action": "switch.toggle", "target": {"entity_id": "=" + sid}}},
        ],
    }

_big = json.loads(json.dumps(_popup_map).replace("(config.map_height ?? 380)", "(config.map_height ?? 380) * 1.1").replace('"=config.map_height ?? 380"', '"=(config.map_height ?? 380) * 1.1"'))
_big["visible"] = "=config.show_map != false"
def _fill(n):
    if isinstance(n, dict):
        if n.get("type") in ("image", "vector") and n.get("fit") == "contain":
            n["fit"] = "fill"
        for v in n.values(): _fill(v)
    elif isinstance(n, list):
        for v in n: _fill(v)
_fill(_big)
# in the popup the rooms are drawn by the plugin alone (no camera picture), so what you see is what you touch
_big = json.loads(json.dumps(_big)
    .replace("config.debug == true || config.show_picture == false", "true")
    .replace("config.show_picture != false || data.dreame.map == null", "data.dreame.map == null"))
# crop to the rooms: the plugin publishes the rooms moved to the corner of their box (prects, pcenters, bw, bh)
_bigtxt = json.dumps(_big).replace("data.dreame.map.rects", "data.dreame.map.prects").replace("data.dreame.map.centers", "data.dreame.map.pcenters")
_bigtxt = re.sub(r"data\.dreame\.map\.w\b", "data.dreame.map.bw", _bigtxt)
_bigtxt = re.sub(r"data\.dreame\.map\.h\b", "data.dreame.map.bh", _bigtxt)
_big = json.loads(_bigtxt)
# the popup drawing gets its own size (setting popup_map, default 560) and sits in the middle
_ptxt = json.dumps(_big).replace("(config.map_height ?? 380) * 1.1", "(config.popup_map ?? 400)")
_big = json.loads(_ptxt)
def _size(n):
    if isinstance(n, dict):
        if n.get("type") == "vector":
            n["position"] = {"left": 0, "top": 0, "right": 0, "bottom": 0}
            n.pop("width", None); n.pop("height", None)
            n["fit"] = "contain"
        if n.get("type") == "image":
            n["position"] = {"left": 0, "top": 0, "right": 0, "bottom": 0}
            n.pop("width", None); n.pop("height", None)
            n["fit"] = "contain"
        if n.get("type") == "stack" and n.get("height"):
            n["width"] = "=(config.popup_map ?? 400) * (data.dreame.map.bw ?? 1) / (data.dreame.map.bh ?? 1)"
        for v in n.values(): _size(v)
    elif isinstance(n, list):
        for v in n: _size(v)
_size(_big)
# the drawing is scaled by the card's own arithmetic, not by view_box, so size = setting
def _markers(n):
    if isinstance(n, dict):
        if n.get("type") == "vector":
            sh = lambda k: f"=(data.dreame.{k}.x - (data.dreame.map.bx ?? 0))"
            sv = lambda k: f"=(data.dreame.{k}.y - (data.dreame.map.by ?? 0))"
            on = lambda k: f"=data.dreame.{k} != null && data.dreame.map.vacuum == entity.id"
            n["ops"] += [
                {"type": "icon", "cx": sh("charger"), "cy": sv("charger"), "size": "=data.dreame.map.fs * 2.2",
                 "icon": "mdi:home-lightning-bolt", "fill": "amber", "visible": on("charger")},
                {"type": "circle", "cx": sh("robot"), "cy": sv("robot"), "r": "=data.dreame.map.fs * 1.5",
                 "fill": "white", "visible": on("robot")},
                {"type": "icon", "cx": sh("robot"), "cy": sv("robot"), "size": "=data.dreame.map.fs * 2.4",
                 "icon": "mdi:robot-vacuum", "fill": "skin.primary", "visible": on("robot")},
            ]
            return
        for v in n.values(): _markers(v)
    elif isinstance(n, list):
        for v in n: _markers(v)
_markers(_big)
_K = "((config.popup_map ?? 400) / (data.dreame.map.bh ?? 1))"
def _sc(v):
    if isinstance(v, str) and v.startswith("="):
        return "=(" + v[1:] + ") * " + _K
    return "=" + str(v) + " * " + _K
def _scale_ops(ops):
    for op in ops:
        if op.get("type") == "repeat":
            _scale_ops(op["ops"]); continue
        for k in ("x", "y", "w", "h", "cx", "cy", "r", "size"):
            if k in op: op[k] = _sc(op[k])
def _scale(n):
    if isinstance(n, dict):
        if n.get("type") == "vector":
            n.pop("view_box", None)
            _scale_ops(n["ops"])
            return
        for v in n.values(): _scale(v)
    elif isinstance(n, list):
        for v in n: _scale(v)
_scale(_big)
_big["child"] = {"type": "row", "justify": "center", "children": [_big["child"]]}
popup = {
    "type": "column", "gap": 14,
    "let": dict(main["let"]),
    "children": [
        {"type": "text", "text": "Map · tap rooms to select", "weight": "semibold"},
        _big,
        {"type": "text", "text": "Consumables · long press to reset", "weight": "semibold"},
        consumable("mdi:brush", "Main brush", "main_brush", "reset_main_brush"),
        consumable("mdi:broom", "Side brush", "side_brush", "reset_side_brush"),
        consumable("mdi:air-filter", "Filter", "filter", "reset_filter"),
        consumable("mdi:water-outline", "Mop pad", "mop_pad", "reset_mop_pad"),
        consumable("mdi:eye-outline", "Sensors", "sensor_dirty", "reset_sensor"),
        {"type": "text", "text": "Settings", "weight": "semibold"},
        switch_row("mdi:rug", "Carpet boost", "carpet_boost"),
        switch_row("mdi:eye-check-outline", "Carpet recognition", "carpet_recognition"),
        switch_row("mdi:rug", "Carpet avoidance", "carpet_avoidance"),
        switch_row("mdi:cone", "Obstacle avoidance", "obstacle_avoidance"),
        switch_row("mdi:water-sync", "Tight mopping", "tight_mopping"),
        switch_row("mdi:play-pause", "Resume cleaning after charging", "resume_cleaning"),
        switch_row("mdi:tune-variant", "Customized cleaning (per-room settings)", "customized_cleaning"),
        switch_row("mdi:sort-numeric-ascending", "Cleaning sequence", "cleaning_sequence"),
        switch_row("mdi:layers-triple-outline", "Multi-floor map", "multi_floor_map"),
        switch_row("mdi:moon-waning-crescent",
                   "='Do not disturb · ' + slice(state(" + eid("time", "dnd_start") + ") ?? '--', 0, 5) + ' - ' + slice(state(" + eid("time", "dnd_end") + ") ?? '--', 0, 5)", "dnd"),
        switch_row("mdi:lock-outline", "Child lock", "child_lock"),
        {"type": "row", "gap": 12, "align": "center", "children": [
            {"type": "icon", "icon": "mdi:volume-high", "size": 22, "color": "skin.muted"},
            {"type": "text", "text": "='Voice volume · ' + (state(" + eid("number", "volume") + ") ?? 0) + '%'", "size": "=size.state", "flex": 1},
        ]},
        {"type": "slider", "min": 0, "max": 100, "step": 5, "value": "=num(state(" + eid("number", "volume") + ") ?? 0)",
         "on_change": {"action": "perform-action", "perform_action": "number.set_value",
                       "target": {"entity_id": "=" + eid("number", "volume")}, "data": {"value": "=value"}}},
        {"type": "text", "color": "skin.muted", "size": "=size.state",
         "text": "='Total ' + fixed(entity.attributes.total_cleaned_area ?? 0, 0) + ' m² · ' + (entity.attributes.cleaning_count ?? 0) + ' cleanings · last ' + ago(state(" + eid("sensor", "cleaning_history") + ")) + ' · firmware ' + (entity.attributes.firmware_version ?? '?')"},
    ],
}
dump("assets/cards/vacuum-details.json", popup)

manifest = {
    "schemaVersion": 1, "apiVersion": 1, "id": "dreame-vacuum-beta", "name": "Dreame Vacuum Card Beta",
    "version": "0.14.4", "icon": "icon.png", "minAndroidSdk": 24, "minAppVersion": "2026.12.29",
    "description": "Native dashboard card for Dreame robot vacuums (Tasshack dreame_vacuum integration), modelled on the Dreame app: live map, status, controls, cleaning mode, suction, water, rooms per floor with multi-room selection (kept by the plugin, no helpers), consumables and settings.",
    "author": "benjakigor", "license": "Apache-2.0",
    "entryClass": "io.github.benjakigor.dreamevacuumbeta.DreamePlugin",
    "capabilities": ["dashboard.card", "host.read", "ha", "view"],
    "views": [{"key": "zones", "title": "Vacuum map", "icon": "mdi:map", "layout": "standard", "quickControls": True},
              {"key": "restricted", "title": "No-go zones", "icon": "mdi:map-marker-off", "layout": "standard", "quickControls": True}],
    "settings": [
        {"key": "vacuum", "type": "entity", "title": "Vacuum", "default": "vacuum.l10s_pro", "domains": ["vacuum"],
         "description": "The Dreame vacuum. Its map camera is camera.<name>_map, used to select rooms on the map."},
        {"key": "haUrl", "type": "string", "title": "Home Assistant URL", "default": "",
         "description": "Optional. Leave empty to use the Home Assistant address Kiosk Satellite already has. Used to download the map camera's picture when the map changes, to find the rooms' shapes for touching. Nothing else is fetched."},
    ],
    "commands": [
        {"id": "toggle", "title": "Toggle room selection"}, {"id": "all", "title": "Select all rooms"},
        {"id": "clear", "title": "Clear room selection"}, {"id": "clean", "title": "Clean selected rooms"},
        {"id": "start", "title": "Start cleaning"}, {"id": "map", "title": "Show or hide the map"}, {"id": "repeats", "title": "Set cleaning times"}],
    "dashboard": {"cards": [{
        "key": "vacuum-beta", "name": "Dreame Vacuum Beta",
        "description": "Status, controls, mode, suction, water, rooms per floor and settings.",
        "icon": "mdi:robot-vacuum", "group": "controls",
        "template": "cards/vacuum.json",
        "size": {"columns": 12, "rows": "auto"},
        "popup": {"template": "cards/vacuum-details.json", "name": "Vacuum", "icon": "mdi:robot-vacuum"},
        "settings": [
            {"key": "entity", "type": "entity", "name": "Vacuum", "domains": ["vacuum"], "default": "vacuum.l10s_pro"},
            {"key": "label", "type": "text", "name": "Label", "placeholder": "From the entity"},
            {"key": "prefix", "type": "text", "name": "Entity prefix", "default": "l10s_pro",
             "placeholder": "Object id of the vacuum, e.g. l10s_pro"},
            {"key": "show_map", "type": "switch", "name": "Show map", "default": True},
            {"key": "map_select", "type": "switch", "name": "Select rooms on the map", "default": True},
            {"key": "popup_map", "type": "number", "name": "Big map height (popup)", "min": 200, "max": 900, "step": 20, "default": 400},
            {"key": "show_picture", "type": "switch", "name": "Show camera picture", "default": True},
            {"key": "debug", "type": "switch", "name": "Debug: colour every room", "default": False},
            {"key": "map_height", "type": "number", "name": "Map height (set while cleaning)", "min": 120, "max": 900, "step": 20, "default": 400},
        ],
    }]},
}
dump("kiosk-satellite-plugin.json", manifest)
