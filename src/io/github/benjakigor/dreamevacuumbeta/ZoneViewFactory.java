// SPDX-License-Identifier: Apache-2.0
package io.github.benjakigor.dreamevacuumbeta;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import me.jxl.kiosk.plugins.KsTheme;
import me.jxl.kiosk.plugins.KsViewContext;
import me.jxl.kiosk.plugins.KsViewHeader;
import me.jxl.kiosk.plugins.PluginViewFactory;

/**
 * The full-screen map: the camera's own picture and everything drawn over it share one transform, so a room you touch
 * and a zone you drag sit exactly where you see them. Rooms mode picks rooms, Zone mode drags one rectangle.
 */
final class ZoneViewFactory implements PluginViewFactory {
    private final DreamePlugin plugin;
    private final Handler main = new Handler(Looper.getMainLooper());
    private ExecutorService worker = Executors.newSingleThreadExecutor();

    private KsTheme theme;
    private MapCanvas canvas;
    private TextView modeButton, cleanButton, suctionButton, waterButton, clearButton, timesButton, startButton, note;
    private String mapName = "";
    private boolean zoneMode;
    private boolean shown;
    private long pictureAt;
    private boolean loading;
    private String cleanMode = "", suction = "", water = "";

    private final boolean restrictedOnly;   // the second view: only places no-go and no-mop zones
    private volatile long picRev = -1;   // the plugin's rev when the picture was last asked for
    private int tool;                // restricted view: 0 no-go, 1 no-mop, 2 wall, 3 remove
    private boolean confirmAll;      // the first tap on "Delete all" only asks
    private String lastMessage;      // what the plugin answered to the last add or remove, shown under the map
    private Context appContext;
    private KsViewContext viewContext;
    private String headerSig = "";

    ZoneViewFactory(DreamePlugin plugin, boolean restrictedOnly) {
        this.plugin = plugin;
        this.restrictedOnly = restrictedOnly;
        this.zoneMode = restrictedOnly;
    }

    /** Runs on the background thread; Kiosk Satellite reuses this factory after it destroyed a view, so a stopped thread is replaced. */
    private synchronized void run(Runnable task) {
        try {
            if (worker.isShutdown()) worker = Executors.newSingleThreadExecutor();
            worker.execute(task);
        } catch (Throwable ignored) {
            loading = false;
        }
    }

    @Override public View create(Context context, KsTheme theme, KsViewContext viewContext) {
        this.theme = theme;
        this.appContext = context;
        this.viewContext = viewContext;
        headerSig = "";
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(theme.groundColor());
        int pad = theme.px(12);

        canvas = new MapCanvas(context);
        canvas.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(canvas);
        try { viewContext.claimTouch(canvas, true, true); } catch (Throwable ignored) { /* older host */ }

        note = new TextView(context);
        theme.styleText(note, 13, 400, "onSurfaceVariant");
        note.setGravity(Gravity.CENTER);
        note.setPadding(pad, pad / 2, pad, 0);
        root.addView(note, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout bar = new LinearLayout(context);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        bar.setPadding(pad, pad, pad, pad);
        LinearLayout options = new LinearLayout(context);
        options.setOrientation(LinearLayout.HORIZONTAL);
        options.setGravity(Gravity.CENTER);
        options.setPadding(pad, pad / 2, pad, 0);
        cleanButton = pill(context, options, false);
        suctionButton = pill(context, options, false);
        waterButton = pill(context, options, false);
        root.addView(options, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        cleanButton.setOnClickListener(v -> cycle("cleaning_mode"));
        suctionButton.setOnClickListener(v -> cycle("suction_level"));
        waterButton.setOnClickListener(v -> cycle("water_volume"));
        modeButton = pill(context, bar, false);
        clearButton = pill(context, bar, false);
        timesButton = pill(context, bar, false);
        startButton = pill(context, bar, true);
        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        bar.setVisibility(View.GONE);      // the shared header of Kiosk Satellite carries the tabs and actions; these pills only hold their state

        modeButton.setOnClickListener(v -> {
            if (restrictedOnly) {
                tool = (tool + 1) % 4;
                confirmAll = false;
                lastMessage = null;
                canvas.setTool(tool);
                refresh();
                return;
            }
            zoneMode = !zoneMode;
            canvas.setZoneMode(zoneMode);
            refresh();
        });
        clearButton.setOnClickListener(v -> {
            if (restrictedOnly) {
                if (tool < 3) {
                    canvas.resetShape();
                } else if (confirmAll) {
                    confirmAll = false;
                    run(() -> { plugin.refreshRestricted(); plugin.removeRestricted(-1, 0, report); });
                } else {
                    confirmAll = true;
                }
                refresh();
                return;
            }
            if (zoneMode) canvas.resetZone();
            else plugin.clearRooms(mapName);
            refresh();
        });
        timesButton.setOnClickListener(v -> {
            DreamePlugin.Snapshot s = plugin.snapshot(mapName);
            plugin.setCleaningTimes(s.repeats % 3 + 1);
        });
        startButton.setOnClickListener(v -> {
            if (restrictedOnly) {
                confirmAll = false;
                report.accept("Working…");
                if (tool == 3) {
                    final int[] picked = canvas.selected();
                    run(() -> { plugin.refreshRestricted(); plugin.removeRestricted(picked[0], picked[1], report); });
                } else if (tool == 2) {
                    final float[] line = canvas.line();
                    if (line != null) run(() -> { plugin.refreshRestricted(); plugin.addRestricted(DreamePlugin.KIND_WALL, line[0], line[1], line[2], line[3], report); });
                } else {
                    final RectF zone = canvas.zone();
                    final int kind = tool == 1 ? DreamePlugin.KIND_NOMOP : DreamePlugin.KIND_NOGO;
                    if (zone != null) run(() -> { plugin.refreshRestricted(); plugin.addRestricted(kind, zone.left, zone.top, zone.right, zone.bottom, report); });
                }
            } else if (zoneMode) {
                RectF zone = canvas.zone();
                if (zone == null) return;
                DreamePlugin.Snapshot s = plugin.snapshot(mapName);
                plugin.cleanZone(zone.left, zone.top, zone.right, zone.bottom, s.repeats);
            } else {
                plugin.startFromView(mapName);
            }
        });

        canvas.setListener(new MapCanvas.Listener() {
            @Override public void onRoomTapped(int id) {
                if (mapName.isEmpty()) return;
                plugin.toggleRoom(mapName, id);
            }
            @Override public void onZoneChanged() { refresh(); }
        });
        canvas.setStyle(theme);
        if (restrictedOnly) {
            canvas.setShowExisting(true);
            canvas.setTool(0);
            options.setVisibility(View.GONE);
            timesButton.setVisibility(View.GONE);
        }
        refresh();
        return root;
    }

    /** The plugin's answer to an add or remove: shown under the map and as a short message. Any thread. */
    private final java.util.function.Consumer<String> report = message -> main.post(() -> {
        lastMessage = message;
        try { if (appContext != null) Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) { /* no toast */ }
        if (canvas != null) refresh();
    });

    private TextView pill(Context context, LinearLayout bar, boolean filled) {
        TextView view = new TextView(context);
        theme.stylePill(view, filled);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(theme.px(4), 0, theme.px(4), 0);
        bar.addView(view, params);
        return view;
    }

    /** Redraws from the plugin's current numbers. Main thread. */
    private void refresh() {
        refreshBody();
        syncHeader();
    }

    private static final String[] TOOL_TABS = {"nogo", "nomop", "wall", "remove"};

    /** Mirrors the tool or mode and the buttons into the host's header bar. Only sends it when something changed. */
    private void syncHeader() {
        if (viewContext == null || canvas == null || startButton == null) return;
        try {
            KsViewHeader header = KsViewHeader.create();
            StringBuilder sig = new StringBuilder();
            if (restrictedOnly) {
                header.addTab("nogo", "No-go", "mdi:cancel").addTab("nomop", "No-mop", "mdi:water-off")
                        .addTab("wall", "Wall", "mdi:minus").addTab("remove", "Remove", "mdi:delete-outline")
                        .activeTab(TOOL_TABS[tool]);
                sig.append(tool);
            } else {
                header.addTab("rooms", "Rooms", "mdi:floor-plan").addTab("zone", "Zone", "mdi:vector-rectangle")
                        .activeTab(zoneMode ? "zone" : "rooms");
                sig.append(zoneMode);
            }
            String startText = String.valueOf(startButton.getText());
            header.addAction("start", startText, restrictedOnly ? (tool == 3 ? "mdi:delete" : "mdi:plus") : "mdi:play", true);
            sig.append('|').append(startText);
            if (clearButton.getVisibility() == View.VISIBLE) {
                String clearText = String.valueOf(clearButton.getText());
                header.addAction("clear", clearText, "mdi:close-circle-outline", false);
                sig.append('|').append(clearText);
            }
            if (!restrictedOnly) {
                String timesText = String.valueOf(timesButton.getText());
                header.addAction("times", timesText, "mdi:repeat", false);
                sig.append('|').append(timesText);
            }
            String next = sig.toString();
            if (next.equals(headerSig)) return;
            headerSig = next;
            viewContext.setHeader(header);
        } catch (Throwable ignored) {
            // an older host without the header calls: the view works without them
        }
    }

    @Override public void onTabSelected(View view, String tabId) {
        if (canvas == null || tabId == null) return;
        if (restrictedOnly) {
            for (int i = 0; i < TOOL_TABS.length; i++) {
                if (TOOL_TABS[i].equals(tabId)) {
                    tool = i;
                    confirmAll = false;
                    lastMessage = null;
                    canvas.setTool(tool);
                }
            }
        } else {
            zoneMode = "zone".equals(tabId);
            canvas.setZoneMode(zoneMode);
        }
        refresh();
    }

    @Override public void onAction(View view, String actionId) {
        if (canvas == null || actionId == null) return;
        if ("start".equals(actionId)) startButton.performClick();
        else if ("clear".equals(actionId)) clearButton.performClick();
        else if ("times".equals(actionId)) timesButton.performClick();
    }

    private void refreshBody() {
        if (canvas == null) return;
        DreamePlugin.Snapshot s = plugin.snapshot(mapName);
        canvas.setSnapshot(s);
        int n = s.picked.size();
        if (restrictedOnly) {
            canvas.setZoneColor(tool == 1 ? 0xFF3B82F6 : tool == 2 ? 0xFFD946EF : 0xFFEF4444);
            String[] names = {"No-go zone", "No-mop zone", "Wall", "Remove"};
            modeButton.setText("Tool: " + names[tool]);
            if (tool < 3) {
                clearButton.setText(tool == 2 ? "Reset wall" : "Reset zone");
                startButton.setText(tool == 0 ? "Add no-go zone" : tool == 1 ? "Add no-mop zone" : "Add wall");
            } else {
                clearButton.setText(confirmAll ? "Tap again: delete ALL" : "Delete all");
                int[] picked = canvas.selected();
                startButton.setText(picked[0] >= 0 ? "Delete selected" : "Tap an item first");
            }
            clearButton.setVisibility(View.VISIBLE);
            timesButton.setVisibility(View.GONE);
            startButton.setEnabled(true);
            String help;
            if (!s.ready) help = "Waiting for the map. Open the card once if this stays empty.";
            else if (!s.restrictedKnown) help = "The map's existing walls and zones cannot be read, so nothing can be changed safely. The camera gave: " + s.restrictedNote;
            else if (tool == 3) help = "Tap a wall or zone on the map to select it, then delete it. Everything the map holds is listed here, also what was drawn in the Dreame app.";
            else if (tool == 2) help = "Drag the two ends of the line, or drag the line to move it, then add it. Tool switches between no-go zone (red), no-mop zone (blue), wall (purple) and remove. Existing walls and zones are kept.";
            else help = "Drag the rectangle over the area and drag a corner to resize it, then add it. Tool switches between no-go zone (red), no-mop zone (blue), wall (purple) and remove. Existing walls and zones are kept.";
            note.setText(lastMessage == null ? help : lastMessage + "\n" + help);
            return;
        }
        modeButton.setText(zoneMode ? "Select: Zone" : "Select: Rooms");
        clearButton.setText(zoneMode ? "Reset zone" : "Clear");
        clearButton.setVisibility(zoneMode || n > 0 ? View.VISIBLE : View.GONE);
        timesButton.setText("×" + s.repeats);
        startButton.setText(zoneMode ? "Clean zone" : (n > 0 ? "Start " + n + " selected" : "Start all rooms"));
        cleanButton.setText("Mode: " + nice(cleanMode));
        suctionButton.setText("Suction: " + nice(suction));
        waterButton.setText("Water: " + nice(water));
        cleanButton.setVisibility(cleanMode.isEmpty() ? View.GONE : View.VISIBLE);
        suctionButton.setVisibility(suction.isEmpty() ? View.GONE : View.VISIBLE);
        waterButton.setVisibility(water.isEmpty() || "sweeping".equals(cleanMode) ? View.GONE : View.VISIBLE);
        startButton.setEnabled(s.ready || !zoneMode);
        if (!s.ready) note.setText("Waiting for the map. Open the card once if this stays empty.");
        else if (zoneMode) note.setText("Drag the rectangle to move it and drag a corner to resize it. Select: Rooms/Zone switches back to picking rooms. Tap Mode, Suction or Water to switch to the next option.");
        else if (mapName.isEmpty()) note.setText("The vacuum's map name is not known yet.");
        else note.setText("Tap rooms to select them. Select: Rooms/Zone switches between picking rooms and drawing an area to clean. Tap Mode, Suction or Water to switch to the next option.");
    }

    /** Called by the plugin from any thread whenever its data changed. */
    private final Runnable changed = () -> main.post(() -> {
        if (!shown) return;
        refresh();
        reloadPictureIfOld();
    });

    private void reloadPictureIfOld() {
        if (System.currentTimeMillis() - pictureAt > 8000 || plugin.rev() != picRev) loadPicture();
    }

    private static String nice(String value) {
        if (value == null || value.isEmpty()) return "?";
        return Character.toUpperCase(value.charAt(0)) + value.substring(1).replace('_', ' ');
    }

    /** Moves one of mode, suction or water to its next option, then reads all three back. */
    private void cycle(String suffix) {
        run(() -> {
            try {
                DreamePlugin.Choice choice = plugin.readSelect(suffix);
                if (choice != null) {
                    int at = choice.options.indexOf(choice.current);
                    plugin.chooseOption(suffix, choice.options.get((at + 1) % choice.options.size()));
                    Thread.sleep(700);
                }
            } catch (Throwable ignored) {
                // read back anyway
            }
            readChoices();
        });
    }

    /** Background thread: reads mode, suction and water, then redraws. */
    private void readChoices() {
        try {
            DreamePlugin.Choice a = plugin.readSelect("cleaning_mode");
            DreamePlugin.Choice b = plugin.readSelect("suction_level");
            DreamePlugin.Choice c = plugin.readSelect("water_volume");
            final String x = a == null ? "" : a.current, y = b == null ? "" : b.current, z = c == null ? "" : c.current;
            main.post(() -> {
                cleanMode = x; suction = y; water = z;
                if (shown) refresh();
            });
        } catch (Throwable ignored) {
            // the buttons stay hidden
        }
    }

    private void loadPicture() {
        if (loading) return;
        loading = true;
        picRev = plugin.rev();
        pictureAt = System.currentTimeMillis();
        run(() -> {
            Bitmap bitmap = null;
            String name = "";
            try {
                name = plugin.currentMapName();
                byte[] bytes = plugin.currentPicture();
                if (bytes != null) bitmap = decode(bytes);
            } catch (Throwable ignored) {
                // no picture: the rooms are drawn alone
            }
            readChoices();
            final Bitmap result = bitmap;
            final String mapNow = name;
            main.post(() -> {
                loading = false;
                if (!shown) return;
                if (!mapNow.isEmpty()) mapName = mapNow;
                canvas.setBitmap(result);
                refresh();
            });
        });
    }

    /** Decodes a PNG, halving it until it is at most about 2048 pixels, so a big map cannot run out of memory. */
    private static Bitmap decode(byte[] bytes) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
            int sample = 1;
            while (Math.max(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2;
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        } catch (Throwable error) {
            return null;
        }
    }

    @Override public void onShow(View view, List<String> args) {
        shown = true;
        loading = false;
        plugin.setViewListener(changed);
        pictureAt = 0;
        refresh();
        loadPicture();
        if (restrictedOnly) run(() -> { plugin.refreshRestricted(); main.post(() -> { if (shown && canvas != null) refresh(); }); });
    }

    @Override public void onHide(View view) {
        shown = false;
        plugin.setViewListener(null);
    }

    @Override public void onDestroy(View view) {
        shown = false;
        plugin.setViewListener(null);
        synchronized (this) { worker.shutdownNow(); }
        loading = false;
        canvas = null;
    }

    @Override public void onThemeChanged(View view, KsTheme newTheme) {
        theme = newTheme;
        if (view != null) view.setBackgroundColor(newTheme.groundColor());
        if (canvas != null) canvas.setStyle(newTheme);
    }

    // ------------------------------------------------------------------------------------------------------------

    /** Draws the map and takes the touches. All coordinates it keeps are picture pixels. */
    static final class MapCanvas extends View {
        interface Listener {
            void onRoomTapped(int id);
            void onZoneChanged();
        }

        private static final int DRAG_A = 3, DRAG_B = 4, DRAG_LINE = 5;

        private static final int DRAG_NONE = 0, DRAG_MOVE = 1, DRAG_CORNER = 2;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF dst = new RectF();
        private DreamePlugin.Snapshot snap = new DreamePlugin.Snapshot();
        private Bitmap bitmap;
        private Listener listener;
        private boolean zoneMode;
        private int zoneColor = 0;
        private boolean lineMode, pickMode, showExisting;
        private String restrictedSig = "";
        private float[] line;                  // wall tool: u0, v0, u1, v1 in picture pixels
        private int selKind = -1, selIndex = -1;   // the wall or zone picked for removal
        private RectF zone;                    // picture pixels
        private int drag = DRAG_NONE;
        private float anchorU, anchorV;        // the corner that stays put while another is dragged
        private float lastU, lastV;
        private float downX, downY;
        private boolean moved;
        private float scale = 1f, offX, offY;
        private int primary = 0xFF3B82F6, onSurface = 0xFF888888, surface = 0xFF222222;
        private Typeface face = Typeface.DEFAULT;
        private float density = 1f;

        MapCanvas(Context context) {
            super(context);
            density = context.getResources().getDisplayMetrics().density;
        }

        void setStyle(KsTheme theme) {
            try {
                primary = theme.color("primary");
                onSurface = theme.color("onSurface");
                surface = theme.color("surfaceContainerHigh");
                face = theme.typeface(600);
            } catch (Throwable ignored) {
                // keep the defaults
            }
            invalidate();
        }

        void setShowExisting(boolean on) { showExisting = on; invalidate(); }
        float[] line() { return line == null ? null : line.clone(); }
        int[] selected() { return new int[] {selKind, selIndex}; }

        /** 0 and 1 draw a rectangle, 2 a wall, 3 picks existing walls and zones. */
        void setTool(int tool) {
            zoneMode = tool <= 1;
            lineMode = tool == 2;
            pickMode = tool == 3;
            selKind = -1; selIndex = -1;
            if (zoneMode && zone == null) resetZone();
            if (lineMode && line == null) resetLine();
            invalidate();
        }

        void resetShape() { if (lineMode) resetLine(); else resetZone(); }

        void resetLine() {
            if (snap.bw <= 0 || snap.bh <= 0) { line = null; return; }
            float cu = snap.bx + snap.bw / 2f, cv = snap.by + snap.bh / 2f, half = snap.bw * 0.15f;
            line = new float[] {cu - half, cv, cu + half, cv};
            invalidate();
        }

        void setZoneColor(int color) { if (zoneColor != color) { zoneColor = color; invalidate(); } }
        void setListener(Listener listener) { this.listener = listener; }
        void setBitmap(Bitmap bitmap) { this.bitmap = bitmap; invalidate(); }
        RectF zone() { return zone == null ? null : new RectF(zone); }

        void setZoneMode(boolean on) {
            zoneMode = on;
            if (on && zone == null) resetZone();
            invalidate();
        }

        void setSnapshot(DreamePlugin.Snapshot s) {
            String sig = s.restricted == null ? "" : s.restricted.signature();
            if (!sig.equals(restrictedSig)) { restrictedSig = sig; selKind = -1; selIndex = -1; }   // what was picked may be gone
            snap = s;
            if (zoneMode && zone == null) resetZone();     // the rectangle appears as soon as the map is known
            if (lineMode && line == null) resetLine();
            invalidate();
        }

        void resetZone() {
            if (snap.bw <= 0 || snap.bh <= 0) { zone = null; return; }
            float w = snap.bw * 0.3f, h = snap.bh * 0.3f;
            float cx = snap.bx + snap.bw / 2f, cy = snap.by + snap.bh / 2f;
            zone = new RectF(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2);
            invalidate();
        }

        private void layoutMap() {
            if (snap.bw <= 0 || snap.bh <= 0) return;
            float pad = 12 * density;
            float aw = Math.max(1f, getWidth() - 2 * pad), ah = Math.max(1f, getHeight() - 2 * pad);
            scale = Math.min(aw / snap.bw, ah / snap.bh);
            offX = (getWidth() - snap.bw * scale) / 2f - snap.bx * scale;
            offY = (getHeight() - snap.bh * scale) / 2f - snap.by * scale;
        }

        private float sx(float u) { return offX + u * scale; }
        private float sy(float v) { return offY + v * scale; }
        private float pu(float x) { return (x - offX) / scale; }
        private float pv(float y) { return (y - offY) / scale; }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (!snap.ready) return;
            layoutMap();
            if (bitmap != null && snap.width > 0 && snap.height > 0) {
                dst.set(sx(0), sy(0), sx(snap.width), sy(snap.height));
                canvas.drawBitmap(bitmap, null, dst, null);
            }
            // selected rooms
            paint.setStyle(Paint.Style.FILL);
            for (Map<String, Object> r : snap.rects) {
                int id = intOf(r.get("id"));
                float x = floatOf(r.get("x")), y = floatOf(r.get("y")), w = floatOf(r.get("w")), h = floatOf(r.get("h"));
                boolean picked = snap.picked.contains(id);
                if (bitmap == null) {
                    paint.setColor(withAlpha(onSurface, picked ? 70 : 24));
                    canvas.drawRect(sx(x), sy(y), sx(x + w), sy(y + h), paint);
                } else if (picked) {
                    paint.setColor(withAlpha(primary, 70));
                    canvas.drawRect(sx(x), sy(y), sx(x + w), sy(y + h), paint);
                }
                if (picked) {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(2 * density);
                    paint.setColor(primary);
                    canvas.drawRect(sx(x), sy(y), sx(x + w), sy(y + h), paint);
                    paint.setStyle(Paint.Style.FILL);
                }
            }
            // names
            if (bitmap != null) {      // the picture already carries the room names
                drawMarkers(canvas);
                drawTools(canvas);
                return;
            }
            paint.setTypeface(face);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTextSize(Math.max(11f, snap.fontSize) * density * 0.9f);
            for (Map<String, Object> c : snap.centers) {
                Object name = c.get("name");
                if (!(name instanceof String)) continue;
                boolean picked = snap.picked.contains(intOf(c.get("id")));
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0xCC000000);
                float cx = sx(floatOf(c.get("cx"))), cy = sy(floatOf(c.get("cy")));
                canvas.drawText((picked ? "✓ " : "") + name, cx + 1, cy + 1, paint);
                paint.setColor(0xFFFFFFFF);
                canvas.drawText((picked ? "✓ " : "") + name, cx, cy, paint);
            }
            drawMarkers(canvas);
            drawTools(canvas);
        }

        private void drawTools(Canvas canvas) {
            if (showExisting) drawExisting(canvas);
            if (zoneMode && zone != null) drawZone(canvas);
            if (lineMode && line != null) drawLine(canvas);
        }

        /** Vacuum units to a place on the screen, through the camera's calibration; null without one. */
        private float[] screen(double x, double y) {
            double[] c = snap.calib;
            if (c == null) return null;
            return new float[] {sx((float) (c[0] + c[2] * x + c[4] * y)), sy((float) (c[1] + c[3] * x + c[5] * y))};
        }

        private Path outline(long[] z) {
            float[] a = screen(z[0], z[1]), b = screen(z[2], z[1]), c = screen(z[2], z[3]), d = screen(z[0], z[3]);
            if (a == null || b == null || c == null || d == null) return null;
            Path path = new Path();
            path.moveTo(a[0], a[1]); path.lineTo(b[0], b[1]); path.lineTo(c[0], c[1]); path.lineTo(d[0], d[1]); path.close();
            return path;
        }

        /** Every wall and zone the map holds, so they can be seen and picked, also those drawn in the Dreame app. */
        private void drawExisting(Canvas canvas) {
            if (snap.restricted == null || snap.calib == null) return;
            for (int kind = 0; kind < 3; kind++) {
                java.util.List<long[]> list = kind == 2 ? snap.restricted.walls : kind == 1 ? snap.restricted.nomop : snap.restricted.nogo;
                int color = kind == 1 ? 0xFF3B82F6 : kind == 2 ? 0xFFD946EF : 0xFFEF4444;
                for (int i = 0; i < list.size(); i++) {
                    boolean picked = pickMode && selKind == kind && selIndex == i;
                    if (bitmap != null && !picked) continue;   // the picture already shows them: drawing them again looks like a second copy
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth((picked ? 4 : 3) * density);
                    paint.setColor(picked ? 0xFFFFFFFF : color);
                    if (kind == 2) {
                        float[] a = screen(list.get(i)[0], list.get(i)[1]), b = screen(list.get(i)[2], list.get(i)[3]);
                        if (a != null && b != null) canvas.drawLine(a[0], a[1], b[0], b[1], paint);
                        if (picked && a != null && b != null) {
                            paint.setStrokeWidth(3 * density);
                            paint.setColor(color);
                            canvas.drawLine(a[0], a[1], b[0], b[1], paint);
                        }
                    } else {
                        Path path = outline(list.get(i));
                        if (path == null) continue;
                        paint.setStyle(Paint.Style.FILL);
                        paint.setColor(withAlpha(color, picked ? 60 : 40));
                        canvas.drawPath(path, paint);
                        paint.setStyle(Paint.Style.STROKE);
                        paint.setStrokeWidth((picked ? 3 : 2) * density);
                        paint.setColor(picked ? 0xFFFFFFFF : color);
                        canvas.drawPath(path, paint);
                    }
                }
            }
            paint.setStyle(Paint.Style.FILL);
        }

        private void drawLine(Canvas canvas) {
            int color = zoneColor != 0 ? zoneColor : primary;
            float x0 = sx(line[0]), y0 = sy(line[1]), x1 = sx(line[2]), y1 = sy(line[3]);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(4 * density);
            paint.setColor(color);
            canvas.drawLine(x0, y0, x1, y1, paint);
            float hr = 11 * density;
            for (float[] c : new float[][] {{x0, y0}, {x1, y1}}) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0xFFFFFFFF);
                canvas.drawCircle(c[0], c[1], hr, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setColor(color);
                canvas.drawCircle(c[0], c[1], hr, paint);
            }
            paint.setStyle(Paint.Style.FILL);
        }

        /** Picks the wall or zone under a touch, walls first; a touch on nothing clears the pick. */
        private void pickAt(float x, float y) {
            selKind = -1; selIndex = -1;
            if (snap.restricted == null || snap.calib == null) return;
            float slop = 22 * density;
            for (int i = 0; i < snap.restricted.walls.size(); i++) {
                long[] w = snap.restricted.walls.get(i);
                float[] a = screen(w[0], w[1]), b = screen(w[2], w[3]);
                if (a != null && b != null && distanceToSegment(x, y, a[0], a[1], b[0], b[1]) <= slop) { selKind = 2; selIndex = i; return; }
            }
            for (int kind = 0; kind < 2; kind++) {
                java.util.List<long[]> list = kind == 1 ? snap.restricted.nomop : snap.restricted.nogo;
                for (int i = list.size() - 1; i >= 0; i--) {
                    Path path = outline(list.get(i));
                    if (path == null) continue;
                    android.graphics.RectF box = new android.graphics.RectF();
                    path.computeBounds(box, true);
                    if (box.contains(x, y)) { selKind = kind; selIndex = i; return; }   // a tilted map still gives a box that is close
                }
            }
        }

        private static float distanceToSegment(float px, float py, float ax, float ay, float bx, float by) {
            float dx = bx - ax, dy = by - ay, len2 = dx * dx + dy * dy;
            float t = len2 == 0 ? 0 : Math.max(0, Math.min(1, ((px - ax) * dx + (py - ay) * dy) / len2));
            float cx = ax + t * dx - px, cy = ay + t * dy - py;
            return (float) Math.sqrt(cx * cx + cy * cy);
        }

        /** Rings where Home Assistant says the robot and its charger are, so they show even when the picture is older. */
        private void drawMarkers(Canvas canvas) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(3 * density);
            if (!Double.isNaN(snap.chargerX)) {
                paint.setColor(0xFF22C55E);
                canvas.drawCircle(sx((float) snap.chargerX), sy((float) snap.chargerY), 9 * density, paint);
            }
            if (!Double.isNaN(snap.robotX)) {
                paint.setColor(0xFFFFFFFF);
                canvas.drawCircle(sx((float) snap.robotX), sy((float) snap.robotY), 13 * density, paint);
                paint.setColor(0xFFEF4444);
                canvas.drawCircle(sx((float) snap.robotX), sy((float) snap.robotY), 10 * density, paint);
            }
            paint.setStyle(Paint.Style.FILL);
        }

        private void drawZone(Canvas canvas) {
            float l = sx(zone.left), t = sy(zone.top), r = sx(zone.right), b = sy(zone.bottom);
            int color = zoneColor != 0 ? zoneColor : primary;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(withAlpha(color, 60));
            canvas.drawRect(l, t, r, b, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(3 * density);
            paint.setColor(color);
            canvas.drawRect(l, t, r, b, paint);
            float hr = 11 * density;
            float[][] corners = {{l, t}, {r, t}, {l, b}, {r, b}};
            for (float[] c : corners) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0xFFFFFFFF);
                canvas.drawCircle(c[0], c[1], hr, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setColor(color);
                canvas.drawCircle(c[0], c[1], hr, paint);
            }
            paint.setStyle(Paint.Style.FILL);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!snap.ready) return false;
            layoutMap();
            float x = e.getX(), y = e.getY();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                    downX = x; downY = y; moved = false; drag = DRAG_NONE;
                    if (zoneMode) startZoneDrag(x, y);
                    if (lineMode) startLineDrag(x, y);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (Math.abs(x - downX) > 6 * density || Math.abs(y - downY) > 6 * density) moved = true;
                    if (zoneMode && drag != DRAG_NONE) dragTo(x, y);
                    if (lineMode && drag != DRAG_NONE) dragLine(x, y);
                    return true;
                case MotionEvent.ACTION_UP:
                    if (pickMode && !moved) { pickAt(x, y); if (listener != null) listener.onZoneChanged(); invalidate(); }
                    else if (!zoneMode && !lineMode && !moved) tapRoom(pu(x), pv(y));
                    if (lineMode && drag != DRAG_NONE && listener != null) listener.onZoneChanged();
                    if (zoneMode && drag != DRAG_NONE) finishZone();
                    drag = DRAG_NONE;
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    drag = DRAG_NONE;
                    return true;
                default:
                    return true;
            }
        }

        private void startLineDrag(float x, float y) {
            if (line == null) return;
            float slop = 30 * density;
            float[] a = {sx(line[0]), sy(line[1])}, b = {sx(line[2]), sy(line[3])};
            if (Math.hypot(a[0] - x, a[1] - y) <= slop) drag = DRAG_A;
            else if (Math.hypot(b[0] - x, b[1] - y) <= slop) drag = DRAG_B;
            else if (distanceToSegment(x, y, a[0], a[1], b[0], b[1]) <= slop) { drag = DRAG_LINE; lastU = pu(x); lastV = pv(y); }
        }

        private void dragLine(float x, float y) {
            float u = pu(x), v = pv(y);
            if (drag == DRAG_A) { line[0] = clampU(u); line[1] = clampV(v); }
            else if (drag == DRAG_B) { line[2] = clampU(u); line[3] = clampV(v); }
            else if (drag == DRAG_LINE) {
                float du = u - lastU, dv = v - lastV;
                float minU = Math.min(line[0], line[2]), maxU = Math.max(line[0], line[2]);
                float minV = Math.min(line[1], line[3]), maxV = Math.max(line[1], line[3]);
                du = Math.max(snap.bx - minU, Math.min(snap.bx + snap.bw - maxU, du));
                dv = Math.max(snap.by - minV, Math.min(snap.by + snap.bh - maxV, dv));
                line[0] += du; line[2] += du; line[1] += dv; line[3] += dv;
                lastU = u; lastV = v;
            }
            invalidate();
        }

        private void startZoneDrag(float x, float y) {
            float u = pu(x), v = pv(y);
            if (zone != null) {
                float slop = 30 * density;
                float[][] corners = {{zone.left, zone.top}, {zone.right, zone.top}, {zone.left, zone.bottom}, {zone.right, zone.bottom}};
                float[][] opposite = {{zone.right, zone.bottom}, {zone.left, zone.bottom}, {zone.right, zone.top}, {zone.left, zone.top}};
                for (int i = 0; i < 4; i++) {
                    float dx = sx(corners[i][0]) - x, dy = sy(corners[i][1]) - y;
                    if (dx * dx + dy * dy <= slop * slop) {
                        drag = DRAG_CORNER;
                        anchorU = opposite[i][0]; anchorV = opposite[i][1];
                        return;
                    }
                }
                if (zone.contains(u, v)) {
                    drag = DRAG_MOVE;
                    lastU = u; lastV = v;
                    return;
                }
            }
            // outside the rectangle nothing happens: there is only the one, which Zone mode shows
        }

        private void dragTo(float x, float y) {
            float u = pu(x), v = pv(y);
            if (drag == DRAG_CORNER) {
                float cu = clampU(u), cv = clampV(v);
                zone = new RectF(Math.min(anchorU, cu), Math.min(anchorV, cv), Math.max(anchorU, cu), Math.max(anchorV, cv));
            } else if (drag == DRAG_MOVE && zone != null) {
                float du = u - lastU, dv = v - lastV;
                float minU = snap.bx, maxU = snap.bx + snap.bw, minV = snap.by, maxV = snap.by + snap.bh;
                du = Math.max(minU - zone.left, Math.min(maxU - zone.right, du));
                dv = Math.max(minV - zone.top, Math.min(maxV - zone.bottom, dv));
                zone.offset(du, dv);
                lastU = u; lastV = v;
            }
            invalidate();
        }

        private void finishZone() {
            // a rectangle too small to be on purpose (a plain tap) goes back to the default one
            if (zone != null && (zone.width() < 12 || zone.height() < 12)) resetZone();
            if (listener != null) listener.onZoneChanged();
            invalidate();
        }

        private float clampU(float u) { return Math.max(snap.bx, Math.min(snap.bx + snap.bw, u)); }
        private float clampV(float v) { return Math.max(snap.by, Math.min(snap.by + snap.bh, v)); }

        /** The room under the touch; of several overlapping boxes, the one whose centre is nearest. */
        private void tapRoom(float u, float v) {
            int best = -1;
            double bestDistance = Double.MAX_VALUE;
            for (Map<String, Object> r : snap.rects) {
                float x = floatOf(r.get("x")), y = floatOf(r.get("y")), w = floatOf(r.get("w")), h = floatOf(r.get("h"));
                if (u < x || u > x + w || v < y || v > y + h) continue;
                double dx = u - (x + w / 2.0), dy = v - (y + h / 2.0);
                double d = dx * dx + dy * dy;
                if (d < bestDistance) { bestDistance = d; best = intOf(r.get("id")); }
            }
            if (best > 0 && listener != null) listener.onRoomTapped(best);
        }

        private static int intOf(Object o) { return o instanceof Number ? ((Number) o).intValue() : -1; }
        private static float floatOf(Object o) { return o instanceof Number ? ((Number) o).floatValue() : 0f; }
        private static int withAlpha(int color, int alpha) { return (color & 0x00FFFFFF) | (alpha << 24); }
    }
}
