// SPDX-License-Identifier: Apache-2.0
package io.github.benjakigor.dreamevacuumbeta;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import me.jxl.kiosk.plugins.KioskPlugin;
import me.jxl.kiosk.plugins.PluginHost;

/**
 * Keeps the rooms picked on the Dreame Vacuum card, so the card needs no Home Assistant helper.
 *
 * <p>The card runs the commands below through {@code ks://plugin/dreame-vacuum-beta/...} links. The picked rooms are
 * published as card data {@code dreame.sel}, a list of {@code entity|map|roomId} tokens that the card template reads.
 * The only Home Assistant calls the plugin makes are {@code dreame_vacuum.vacuum_clean_segment} and {@code vacuum.start} on
 * the vacuum it was given, and only after the arguments pass the checks below.
 */
public final class DreamePlugin implements KioskPlugin {
    private static final Pattern ENTITY = Pattern.compile("vacuum\\.[a-z0-9_]{1,60}");
    private static final Pattern ROOM = Pattern.compile("[0-9]{1,3}");
    private static final int MAX_TOKENS = 200;

    private static final Pattern BASE_URL = Pattern.compile("https?://[A-Za-z0-9.-]+(:[0-9]{1,5})?(/[A-Za-z0-9._/-]*)?");
    private static final Pattern PICTURE = Pattern.compile("/api/camera_proxy/camera\\.[a-z0-9_]+\\?[A-Za-z0-9=&._%-]*");

    private PluginHost host;
    private final Set<String> selected = new LinkedHashSet<>();
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private Map<String, Object> robot;      // the robot and the charger in picture pixels, null when unknown
    private Map<String, Object> charger;
    private MapGeometry.Restricted restricted;   // walls and zones the map holds now, null when unreadable
    private double[] calib;            // picture pixels per vacuum unit, for the zone view
    private volatile Runnable viewListener;   // set by the zone view while it is open, told when the data changes
    private String markerNote;           // what the camera gave for the robot position, shown by the debug view
    private boolean showMap;        // the person asked for the map while the vacuum is idle
    private int repeats = 1;        // cleaning times for the next run, 1 to 3
    private String vacuum = "";
    private String haUrl = "";
    private String camera;          // camera.<name>_map, watched for the room places
    private String signature;       // what the published map data was made from
    private long rev;                // grows when the map picture may have changed: the card adds it to the picture address so a cached copy is not shown
    private long revAt;
    private String picture;         // the map picture's path with its short-lived token, kept in memory only
    private Map<String, Object> mapData;
    private String hint;            // why the map cannot be touched yet, shown on the card
    private List<String> autoUrls;  // Home Assistant's own addresses, read once when no URL is set

    @Override public void start(PluginHost host, Map<String, Object> settings) {
        this.host = host;
        try {
            host.registerView("zones", new ZoneViewFactory(this, false));
            host.registerView("restricted", new ZoneViewFactory(this, true));
        } catch (Throwable ignored) {
            // an older Kiosk Satellite has no plugin views: the card still works
        }
        configure(settings);
        publish();
    }

    @Override public synchronized void configure(Map<String, Object> settings) {
        if (host == null) return;
        vacuum = text(settings, "vacuum");
        haUrl = text(settings, "haUrl");
        while (haUrl.endsWith("/")) haUrl = haUrl.substring(0, haUrl.length() - 1);
        configureAnnounce(settings);
        String wanted = ENTITY.matcher(vacuum).matches() ? "camera." + vacuum.substring("vacuum.".length()) + "_map" : null;
        if (wanted == null ? camera == null : wanted.equals(camera)) return;
        try {
            if (camera != null) host.unsubscribe("ha.entity." + camera);
            camera = wanted;
            signature = null;
            mapData = null;
            if (camera != null) host.subscribe("ha.entity." + camera);
            followRestricted();
        } catch (Throwable error) {
            host.status("Could not follow the map: " + error.getMessage(), true);
        }
        publish();
    }

    // ---- spoken announcements (the voice.speak capability) -----------------------------------------------------

    private boolean announceOn;
    private String sayDone = "", sayError = "", sayAssistant = "1";
    private int quietFrom = 22, quietTo = 7;
    private String announceFor;                    // the vacuum the announce subscription follows, null when none
    private String lastVacState;                   // null until the first report, which never speaks
    private String lastError = "";
    private boolean working, pendingDone;

    private static String setting(Map<String, Object> settings, String key, String fallback) {
        Object value = settings == null ? null : settings.get(key);
        return value instanceof String ? ((String) value).trim() : fallback;
    }

    private static int hour(Map<String, Object> settings, String key, int fallback) {
        Object value = settings == null ? null : settings.get(key);
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }

    private void configureAnnounce(Map<String, Object> settings) {
        announceOn = settings != null && Boolean.TRUE.equals(settings.get("announce"));
        sayDone = setting(settings, "say_done", "Cleaning finished.");
        sayError = setting(settings, "say_error", "The vacuum needs help: {error}.");
        sayAssistant = setting(settings, "assistant", "Assistant 1").endsWith("2") ? "2" : "1";
        quietFrom = hour(settings, "quiet_from", 22);
        quietTo = hour(settings, "quiet_to", 7);
        String wanted = announceOn && ENTITY.matcher(vacuum).matches() ? vacuum : null;
        if (wanted == null ? announceFor == null : wanted.equals(announceFor)) return;
        try { host.haUnsubscribe("announce"); } catch (Throwable ignored) { /* none yet */ }
        announceFor = wanted;
        lastVacState = null;
        lastError = "";
        working = false;
        pendingDone = false;
        if (wanted == null) return;
        String object = wanted.substring("vacuum.".length());
        Map<String, Object> message = new HashMap<>();
        message.put("type", "render_template");
        message.put("template", "{{ states('" + wanted + "') }}|{{ states('sensor." + object + "_error') }}|{{ states('sensor."
                + object + "_task_status') }}");
        try {
            host.haSubscribe("announce", message, (ok, data, error) -> {
                if (!ok) host.status("Could not follow the vacuum for announcements: " + error, true);
            });
        } catch (Throwable error) {
            host.status("Announcements need a newer Kiosk Satellite: " + error, true);
        }
    }

    private void takeAnnounce(Map<String, Object> payload) {
        if (payload == null || !"event".equals(payload.get("type"))) return;
        Object event = payload.get("event");
        Object result = event instanceof Map ? ((Map<?, ?>) event).get("result") : null;
        if (!(result instanceof String)) return;
        String[] part = ((String) result).split("\\|", -1);
        if (part.length < 3) return;
        String state = part[0], error = part[1], task = part[2];
        String say = null, sayErr = null;
        synchronized (this) {
            if (!announceOn) return;
            boolean first = lastVacState == null;
            lastVacState = state;
            if ("cleaning".equals(state) || "returning".equals(state) || "paused".equals(state)) {
                working = true;
                pendingDone = false;
            } else if (working && "docked".equals(state)) {
                working = false;
                pendingDone = true;
            } else if (working) {
                working = false;
            }
            if (pendingDone && "docked".equals(state) && "completed".equals(task)) {
                pendingDone = false;
                if (!first) say = sayDone;
            }
            boolean bad = !error.isEmpty() && !"no_error".equals(error) && !"unknown".equals(error) && !"unavailable".equals(error);
            if (!bad) {
                lastError = "";
            } else if (!error.equals(lastError)) {
                lastError = error;
                if (!first) sayErr = sayError.replace("{error}", error.replace('_', ' '));
            }
        }
        speak(say);
        speak(sayErr);
    }

    private boolean quietNow() {
        if (quietFrom == quietTo) return false;
        int h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY);
        return quietFrom < quietTo ? h >= quietFrom && h < quietTo : h >= quietFrom || h < quietTo;
    }

    /** Says a short message in the assistant's voice. Refusals (busy, alarm, call) are not worth a retry. */
    private void speak(String text) {
        if (text == null || text.isEmpty() || quietNow()) return;
        Map<String, Object> args = new HashMap<>();
        args.put("text", text.length() > 500 ? text.substring(0, 500) : text);
        args.put("assistant", sayAssistant);
        try {
            host.executeCommand("speak", args, (ok, data, error) -> {
                if (!ok) host.status("Announcement not spoken: " + error, false);
            });
        } catch (Throwable error) {
            host.status("Announcements need Kiosk Satellite 2026.12.41 or newer", true);
        }
    }

    /**
     * Follows the camera's walls, no-go and no-mop zones with a small template of Home Assistant's own, since the camera's whole
     * state is too big for the plugin to be given. The result is three lists in one line, and arrives again whenever they change.
     */
    private void followRestricted() {
        try { host.haUnsubscribe("restricted"); } catch (Throwable ignored) { /* none yet */ }
        if (camera == null) return;
        String entity = camera;
        Map<String, Object> message = new HashMap<>();
        message.put("type", "render_template");
        // the walls and zones are objects of the integration: tojson cannot write them, but printed they read [[x0, y0, x1, y1]]
        message.put("template", "{{ state_attr('" + entity + "', 'virtual_walls') }}|{{ state_attr('" + entity
                + "', 'no_go_areas') }}|{{ state_attr('" + entity + "', 'no_mopping_areas') }}");
        try {
            host.haSubscribe("restricted", message, (ok, data, error) -> {
                if (!ok) restrictedNote = "could not follow the walls and zones: " + error;
            });
        } catch (Throwable error) {
            restrictedNote = "could not follow the walls and zones: " + error;
        }
    }

    private static String text(Map<String, Object> settings, String key) {
        Object value = settings == null ? null : settings.get(key);
        return value instanceof String ? ((String) value).trim() : "";
    }

    @Override public void onEvent(String event, Map<String, Object> payload) {
        try {
            handleEvent(event, payload);
        } catch (Throwable error) {     // a camera update we cannot read must never take the plugin down
            try { host.status("Ignored an unreadable map update: " + error, true); } catch (Throwable ignored) { /* nothing more */ }
        }
    }

    private void takeRestricted(Map<String, Object> payload) {
        if (payload == null || !"event".equals(payload.get("type"))) return;
        Object event = payload.get("event");
        Object result = event instanceof Map ? ((Map<?, ?>) event).get("result") : null;
        if (!(result instanceof String)) return;
        MapGeometry.Restricted now = null;
        try { now = MapGeometry.restricted((String) result); } catch (Throwable ignored) { /* unreadable */ }
        String shown = ((String) result).length() > 80 ? ((String) result).substring(0, 80) : (String) result;
        restrictedNote = "template gave: " + shown;
        if (now == null) return;
        boolean changed;
        synchronized (this) {
            changed = restricted == null || !restricted.signature().equals(now.signature());
            restricted = now;
            if (changed) { rev++; revAt = System.currentTimeMillis(); }
        }
        if (changed) {
            publish();
            // the camera's picture is drawn a moment after its data changes: fetch it again twice
            Thread later = new Thread(() -> {
                try {
                    for (int wait : new int[] {4000, 8000}) {
                        Thread.sleep(wait);
                        synchronized (this) { rev++; revAt = System.currentTimeMillis(); }
                        publish();
                    }
                } catch (Throwable ignored) {
                    // stopping
                }
            });
            later.setDaemon(true);
            later.start();
        }
    }

    synchronized long rev() { return rev; }

    private void handleEvent(String event, Map<String, Object> payload) {
        if ("ks.ha.subscription.restricted".equals(event)) {
            takeRestricted(payload);
            return;
        }
        if ("ks.ha.subscription.announce".equals(event)) {
            takeAnnounce(payload);
            return;
        }
        String watched;
        synchronized (this) { watched = camera; }
        if (watched == null || payload == null || !("ks.ha.entity." + watched).equals(event)) return;
        Object attributes = payload.get("attributes");
        if (!(attributes instanceof Map) || ((Map<?, ?>) attributes).isEmpty()) {
            if ("too_large".equals(payload.get("status"))) host.status("The map camera's data is too large to read", true);
            return;
        }
        Map<?, ?> attrs = (Map<?, ?>) attributes;
        Object path = attrs.get("entity_picture");
        String sig = MapGeometry.signature(attrs);
        boolean moved0 = false;
        Map<String, Object> nowRobot = null, nowCharger = null;
        try {
            nowRobot = MapGeometry.marker(attrs, "vacuum_position");
            nowCharger = MapGeometry.marker(attrs, "charger_position");
        } catch (Throwable ignored) {
            // markers are optional
        }
        Object rawRobot = attrs.get("vacuum_position");
        String note = "robot " + (rawRobot == null ? "missing" : rawRobot.getClass().getSimpleName() + " " + String.valueOf(rawRobot))
                + " -> " + (nowRobot == null ? "no place" : nowRobot.get("x") + "," + nowRobot.get("y"));
        if (note.length() > 90) note = note.substring(0, 90);
        synchronized (this) {
            if (path instanceof String) {
                long t = System.currentTimeMillis();
                if (!path.equals(picture) || t - revAt > 15000) { rev++; revAt = t; moved0 = true; }
                picture = (String) path;
            }
            boolean moved = !note.equals(markerNote);
            markerNote = note;
            moved = moved || moved0 || !java.util.Objects.equals(robot, nowRobot) || !java.util.Objects.equals(charger, nowCharger);
            robot = nowRobot;
            charger = nowCharger;
            try { calib = MapGeometry.calibration(attrs); } catch (Throwable ignored) { calib = null; }
            MapGeometry.Restricted nowRestricted = null;
            try { nowRestricted = MapGeometry.restricted(attrs); } catch (Throwable ignored) { /* unreadable: nothing is written */ }
            moved = moved || !java.util.Objects.equals(restricted == null ? null : restricted.signature(),
                    nowRestricted == null ? null : nowRestricted.signature());
            if (nowRestricted != null) restricted = nowRestricted;      // never replace what is known with what could not be read
            if (sig.equals(signature)) {
                if (moved) publish();
                return;
            }
            signature = sig;
        }
        try {
            network.execute(() -> measure(attrs, sig));
        } catch (Throwable ignored) {
            // the plugin is stopping
        }
    }

    @Override public void stop() {
        try { host.unregisterView("zones"); host.unregisterView("restricted"); } catch (Throwable ignored) { /* no views on this Kiosk Satellite */ }
        network.shutdownNow();
    }

    /** Reads the map picture's size once per map, then publishes where the rooms are on it. */
    private void measure(Map<?, ?> attrs, String sig) {
        try {
            measureMap(attrs, sig);
        } catch (Throwable error) {     // runs on our own thread: nothing may escape, an Error would take the app down
            try {
                synchronized (this) {
                    if (!sig.equals(signature)) return;
                    mapData = null;
                    hint = "could not measure the map: " + error;
                    host.status("Map not touchable: " + hint, true);
                    publish();
                }
            } catch (Throwable ignored) {
                // nothing more can be done
            }
        }
    }

    private void measureMap(Map<?, ?> attrs, String sig) {
        byte[] image = null;
        String problem = null;
        try {
            String path;
            synchronized (this) { path = picture; }
            if (path == null || !PICTURE.matcher(path).matches()) {
                problem = "the map camera has no picture yet";
            } else {
                for (String base : bases()) {
                    try {
                        image = fetchImage(base, path);
                        break;
                    } catch (Exception error) {
                        problem = "could not read the map picture from " + base.replaceAll("^(https?://[^/]+).*$", "$1") + ": " + error.getMessage();
                    }
                }
                if (image == null && problem == null) problem = "Kiosk Satellite has no Home Assistant address, set one in the plugin settings";
            }
        } catch (Throwable error) {
            problem = String.valueOf(error.getMessage());
        }
        Map<String, Object> zones = null;
        if (image != null) {
            int[] size = MapGeometry.pngSize(image, image.length);
            List<MapGeometry.Box> boxes = size == null ? null : MapGeometry.boxes(attrs, size[0], size[1]);
            if (boxes == null) {
                problem = "the map camera has no room places";
            } else {
                try {
                    int[] pixels = size[0] * size[1] <= 4_000_000 ? decode(image, size[0], size[1]) : null;
                    zones = MapMask.build(pixels, size[0], size[1], boxes);
                } catch (Throwable error) {     // e.g. too little memory for the mask: use the rooms' boxes
                    try {
                        zones = MapGeometry.zones(attrs, size[0], size[1]);
                    } catch (Throwable again) {
                        zones = null;
                    }
                    if (zones == null) problem = "could not measure the map: " + error;
                }
            }
        }
        synchronized (this) {
            if (!sig.equals(signature)) return;     // a newer map arrived meanwhile
            if (zones == null) {
                mapData = null;
                hint = problem;
                host.status("Map not touchable: " + problem, true);
            } else {
                zones.put("vacuum", vacuum);
                addBounds(zones);
                mapData = zones;
                hint = null;
            }
            publish();
        }
    }

    /** Adds {@code bx, by, bw, bh}: the box around all rooms with a small margin, so the card can zoom in on the rooms. */
    static void addBounds(Map<String, Object> zones) {
        Object list = zones.get("rects");
        Object wo = zones.get("w"), ho = zones.get("h");
        if (!(list instanceof List) || !(wo instanceof Number) || !(ho instanceof Number)) return;
        double w = ((Number) wo).doubleValue(), h = ((Number) ho).doubleValue();
        double x0 = Double.MAX_VALUE, y0 = Double.MAX_VALUE, x1 = -1, y1 = -1;
        for (Object o : (List<?>) list) {
            if (!(o instanceof Map)) continue;
            Map<?, ?> r = (Map<?, ?>) o;
            if (!(r.get("x") instanceof Number) || !(r.get("y") instanceof Number)
                    || !(r.get("w") instanceof Number) || !(r.get("h") instanceof Number)) continue;
            double x = ((Number) r.get("x")).doubleValue(), y = ((Number) r.get("y")).doubleValue();
            x0 = Math.min(x0, x); y0 = Math.min(y0, y);
            x1 = Math.max(x1, x + ((Number) r.get("w")).doubleValue());
            y1 = Math.max(y1, y + ((Number) r.get("h")).doubleValue());
        }
        if (x1 <= x0 || y1 <= y0) return;
        double m = Math.max(x1 - x0, y1 - y0) * 0.06;
        x0 = Math.max(0, x0 - m); y0 = Math.max(0, y0 - m);
        x1 = Math.min(w, x1 + m); y1 = Math.min(h, y1 + m);
        int bx = (int) x0, by = (int) y0;
        zones.put("bx", bx); zones.put("by", by);
        // the same rooms moved to the corner of that box, for a drawing that shows only the rooms
        List<Object> shiftedRects = new ArrayList<>();
        for (Object o : (List<?>) list) {
            if (!(o instanceof Map)) continue;
            Map<?, ?> r = (Map<?, ?>) o;
            if (!(r.get("x") instanceof Number) || !(r.get("y") instanceof Number)) continue;
            Map<String, Object> c = new HashMap<>();
            for (Map.Entry<?, ?> e : r.entrySet()) c.put(String.valueOf(e.getKey()), e.getValue());
            c.put("x", ((Number) r.get("x")).intValue() - bx);
            c.put("y", ((Number) r.get("y")).intValue() - by);
            shiftedRects.add(c);
        }
        zones.put("prects", shiftedRects);
        Object centers = zones.get("centers");
        if (centers instanceof List) {
            List<Object> shiftedCenters = new ArrayList<>();
            for (Object o : (List<?>) centers) {
                if (!(o instanceof Map)) continue;
                Map<?, ?> r = (Map<?, ?>) o;
                if (!(r.get("cx") instanceof Number) || !(r.get("cy") instanceof Number)) continue;
                Map<String, Object> c = new HashMap<>();
                for (Map.Entry<?, ?> e : r.entrySet()) c.put(String.valueOf(e.getKey()), e.getValue());
                c.put("cx", ((Number) r.get("cx")).intValue() - bx);
                c.put("cy", ((Number) r.get("cy")).intValue() - by);
                shiftedCenters.add(c);
            }
            zones.put("pcenters", shiftedCenters);
        }
        zones.put("bw", (int) Math.ceil(x1 - x0)); zones.put("bh", (int) Math.ceil(y1 - y0));
    }

    /** The addresses to try: the one set in the settings, else the Home Assistant address Kiosk Satellite itself uses. */
    private List<String> bases() throws Exception {
        List<String> bases = new ArrayList<>();
        String set;
        synchronized (this) { set = haUrl; if (set.isEmpty() && autoUrls != null) bases.addAll(autoUrls); }
        if (!set.isEmpty()) {
            if (BASE_URL.matcher(set).matches()) bases.add(set);
            return bases;
        }
        if (!bases.isEmpty()) return bases;
        final List<String> found = new ArrayList<>();
        final CountDownLatch done = new CountDownLatch(1);
        host.executeCommand("getDashboardState", Collections.<String, Object>emptyMap(), (ok, data, error) -> {
            Object value = ok && data instanceof Map ? ((Map<?, ?>) data).get("homeAssistantUrl") : null;
            if (value instanceof String) {
                String url = ((String) value).trim();
                while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
                if (BASE_URL.matcher(url).matches()) {
                    found.add(url);
                    String origin = url.replaceAll("^(https?://[^/]+).*$", "$1");
                    if (!origin.equals(url)) found.add(origin);   // a configured address can carry a path
                }
            }
            done.countDown();
        });
        done.await(10, TimeUnit.SECONDS);
        synchronized (this) { autoUrls = new ArrayList<>(found); bases.addAll(found); }
        return bases;
    }

    /** The map picture's bytes: a PNG of at most 6 MB. */
    private byte[] fetchImage(String base, String path) throws Exception {
        if (!PICTURE.matcher(path).matches()) throw new IllegalArgumentException("unexpected map picture path");
        HttpURLConnection connection = (HttpURLConnection) new URL(base + path).openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(8000);
        connection.setRequestProperty("Accept", "image/png");
        try {
            if (connection.getResponseCode() != 200) throw new IllegalStateException("Home Assistant answered " + connection.getResponseCode());
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            try (InputStream in = connection.getInputStream()) {
                int n;
                while ((n = in.read(buffer)) >= 0) {
                    out.write(buffer, 0, n);
                    if (out.size() > 6_000_000) throw new IllegalStateException("the map picture is too large");
                }
            }
            byte[] bytes = out.toByteArray();
            if (MapGeometry.pngSize(bytes, bytes.length) == null) throw new IllegalStateException("the map picture is not a PNG");
            return bytes;
        } finally {
            connection.disconnect();
        }
    }

    /** The picture's pixels as ARGB, or null when it cannot be decoded (the card then uses the rooms' boxes). */
    private static int[] decode(byte[] png, int width, int height) {
        try {
            Bitmap bitmap = BitmapFactory.decodeByteArray(png, 0, png.length);
            if (bitmap == null || bitmap.getWidth() != width || bitmap.getHeight() != height) return null;
            int[] pixels = new int[width * height];
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
            bitmap.recycle();
            return pixels;
        } catch (Throwable error) {
            return null;
        }
    }

    @Override public void execute(String command, Map<String, Object> arguments) {
        try {
            List<String> args = args(arguments);
            if (args.size() < 2) return;
            String entity = args.get(0);
            String map = args.get(1);
            if (!ENTITY.matcher(entity).matches() || map.isEmpty() || map.length() > 64 || map.indexOf('|') >= 0) {
                host.status("Ignored a command with an invalid vacuum or map", true);
                return;
            }
            String prefix = entity + "|" + map + "|";
            switch (command) {
                case "toggle":
                    if (args.size() >= 3 && ROOM.matcher(args.get(2)).matches()) toggle(prefix + args.get(2));
                    break;
                case "clear":
                    clear(prefix);
                    break;
                case "all":
                    selectAll(entity, map, prefix);
                    break;
                case "clean":
                    clean(entity, prefix, args.size() >= 3 && args.get(2).matches("[1-3]") ? Integer.parseInt(args.get(2)) : currentRepeats());
                    break;
                case "repeats":
                    if (args.size() >= 3 && args.get(2).matches("[1-3]")) setRepeats(Integer.parseInt(args.get(2)));
                    break;
                case "start":
                    start(entity, map, prefix);
                    break;
                case "map":
                    toggleMap();
                    break;
                default:
                    break;
            }
        } catch (Throwable error) {
            host.status(String.valueOf(error.getMessage()), true);
        }
    }

    private static List<String> args(Map<String, Object> arguments) {
        List<String> out = new ArrayList<>();
        Object value = arguments == null ? null : arguments.get("args");
        if (value instanceof List) for (Object part : (List<?>) value) out.add(String.valueOf(part));
        return out;
    }

    private synchronized void toggleMap() {
        showMap = !showMap;
        publish();
    }

    private synchronized void toggle(String token) {
        if (!selected.remove(token) && selected.size() < MAX_TOKENS) selected.add(token);
        publish();
    }

    private synchronized void clear(String prefix) {
        removeWithPrefix(prefix);
        publish();
    }

    private void removeWithPrefix(String prefix) {
        List<String> drop = new ArrayList<>();
        for (String token : selected) if (token.startsWith(prefix)) drop.add(token);
        selected.removeAll(drop);
    }

    private synchronized List<Integer> picked(String prefix) {
        List<Integer> ids = new ArrayList<>();
        for (String token : selected) if (token.startsWith(prefix)) ids.add(Integer.parseInt(token.substring(prefix.length())));
        Collections.sort(ids);
        return ids;
    }

    private synchronized int currentRepeats() { return repeats; }

    private synchronized void setRepeats(int value) {
        repeats = value;
        publish();
    }

    /** Reads the vacuum's rooms for the map and hands their ids over. */
    private void roomIds(String entity, String map, Consumer<List<Integer>> then) {
        host.executeCommand("getHaEntityState", Collections.singletonMap("entityId", entity), (ok, data, error) -> {
            if (!ok || !(data instanceof Map)) {
                host.status("Could not read " + entity + ": " + error, true);
                return;
            }
            Object attributes = ((Map<?, ?>) data).get("attributes");
            Object rooms = attributes instanceof Map ? ((Map<?, ?>) attributes).get("rooms") : null;
            Object floor = rooms instanceof Map ? ((Map<?, ?>) rooms).get(map) : null;
            Iterable<?> entries = floor instanceof List ? (List<?>) floor
                    : floor instanceof Map ? ((Map<?, ?>) floor).values() : Collections.emptyList();
            List<Integer> ids = new ArrayList<>();
            for (Object entry : entries) {
                Object id = entry instanceof Map ? ((Map<?, ?>) entry).get("id") : null;
                if (id instanceof Number) ids.add(((Number) id).intValue());
            }
            then.accept(ids);
        });
    }

    private void selectAll(String entity, String map, String prefix) {
        roomIds(entity, map, ids -> {
            synchronized (DreamePlugin.this) {
                for (int id : ids) if (selected.size() < MAX_TOKENS) selected.add(prefix + id);
                publish();
            }
        });
    }

    /** Start: the picked rooms if there are any, else the whole map, as many times as set. */
    private void start(String entity, String map, String prefix) {
        if (!picked(prefix).isEmpty()) {
            clean(entity, prefix, currentRepeats());
            return;
        }
        int times = currentRepeats();
        if (times == 1) {
            Map<String, Object> message = new HashMap<>();
            message.put("type", "call_service");
            message.put("domain", "vacuum");
            message.put("service", "start");
            message.put("target", Collections.singletonMap("entity_id", entity));
            host.haCall(message, (ok, result, error) -> {
                if (!ok) host.status("Start failed: " + error, true);
            });
            return;
        }
        roomIds(entity, map, ids -> {
            if (!ids.isEmpty()) callClean(entity, ids, times, null);
        });
    }

    private void clean(String entity, String prefix, int times) {
        List<Integer> ids = picked(prefix);
        if (ids.isEmpty()) {
            host.status("No rooms selected", false);
            return;
        }
        callClean(entity, ids, times, prefix);
    }

    /** The one call the plugin makes to Home Assistant for cleaning. Clears the picked rooms with {@code clearPrefix} when it works. */
    private void callClean(String entity, List<Integer> ids, int times, String clearPrefix) {
        Map<String, Object> data = new HashMap<>();
        data.put("segments", new ArrayList<Object>(ids));
        data.put("repeats", times);
        Map<String, Object> message = new HashMap<>();
        message.put("type", "call_service");
        message.put("domain", "dreame_vacuum");
        message.put("service", "vacuum_clean_segment");
        message.put("service_data", data);
        message.put("target", Collections.singletonMap("entity_id", entity));
        host.haCall(message, (ok, result, error) -> {
            if (!ok) {
                host.status("Cleaning failed: " + error, true);
                return;
            }
            host.status("Cleaning " + ids.size() + " room(s)", false);
            if (clearPrefix == null) return;
            synchronized (DreamePlugin.this) {
                removeWithPrefix(clearPrefix);
                publish();
            }
        });
    }

    private synchronized void publish() {
        Runnable listener = viewListener;
        if (listener != null) {
            try { listener.run(); } catch (Throwable ignored) { /* the view is gone */ }
        }
        publishCard();
    }

    private synchronized void publishCard() {
        try {
            Map<String, Object> data = new HashMap<>();
            data.put("sel", new ArrayList<Object>(selected));
            data.put("repeats", repeats);
            data.put("showmap", showMap);
            data.put("rev", rev);
            if (markerNote != null) data.put("mk", markerNote);
            if (robot != null) data.put("robot", robot);
            if (charger != null) data.put("charger", charger);
            if (mapData != null) data.put("map", mapData);
            else if (hint != null) data.put("hint", hint.length() > 160 ? hint.substring(0, 160) : hint);
            host.publishCardData("dreame", data);
        } catch (Throwable error) {
            host.status(String.valueOf(error.getMessage()), true);
        }
    }

    // ---- what the full-screen map view uses -------------------------------------------------------------------

    /** A copy of what the view draws and the numbers it needs. */
    static final class Snapshot {
        String entity = "";
        int width, height;
        int bx, by, bw, bh;                 // the box around the rooms, in picture pixels
        List<Map<String, Object>> rects = new ArrayList<>();
        List<Map<String, Object>> centers = new ArrayList<>();
        Set<Integer> picked = new java.util.HashSet<>();   // of the map the view works on
        String map = "";
        int repeats = 1;
        int fontSize = 12;
        boolean ready;                       // the rooms are known
        boolean restrictedKnown;             // the walls and zones of the map could be read
        String restrictedNote = "";          // what the camera gave for them, when they could not be read
        MapGeometry.Restricted restricted;   // a copy of them, vacuum units
        double[] calib;                      // picture pixels per vacuum unit
        double robotX = Double.NaN, robotY = Double.NaN, chargerX = Double.NaN, chargerY = Double.NaN;   // picture pixels, from Home Assistant
    }

    void setViewListener(Runnable listener) { viewListener = listener; }

    @SuppressWarnings("unchecked")
    synchronized Snapshot snapshot(String map) {
        Snapshot s = new Snapshot();
        s.entity = vacuum;
        s.map = map == null ? "" : map;
        s.repeats = repeats;
        if (mapData != null && ENTITY.matcher(vacuum).matches() && vacuum.equals(mapData.get("vacuum"))) {
            s.width = num(mapData.get("w"));
            s.height = num(mapData.get("h"));
            s.bx = num(mapData.get("bx")); s.by = num(mapData.get("by"));
            s.bw = num(mapData.get("bw")) > 0 ? num(mapData.get("bw")) : s.width;
            s.bh = num(mapData.get("bh")) > 0 ? num(mapData.get("bh")) : s.height;
            s.fontSize = Math.max(8, num(mapData.get("fs")));
            Object rs = mapData.get("rects"), cs = mapData.get("centers");
            if (rs instanceof List) for (Object o : (List<?>) rs) if (o instanceof Map) s.rects.add((Map<String, Object>) o);
            if (cs instanceof List) for (Object o : (List<?>) cs) if (o instanceof Map) s.centers.add((Map<String, Object>) o);
            s.ready = s.width > 0 && s.height > 0 && !s.rects.isEmpty();
        }
        if (robot != null && robot.get("x") instanceof Number && robot.get("y") instanceof Number) {
            s.robotX = ((Number) robot.get("x")).doubleValue(); s.robotY = ((Number) robot.get("y")).doubleValue();
        }
        if (charger != null && charger.get("x") instanceof Number && charger.get("y") instanceof Number) {
            s.chargerX = ((Number) charger.get("x")).doubleValue(); s.chargerY = ((Number) charger.get("y")).doubleValue();
        }
        s.restrictedKnown = restricted != null;
        s.restrictedNote = restrictedNote;
        if (restricted != null) s.restricted = copyOf(restricted);
        s.calib = calib;
        String prefix = vacuum + "|" + s.map + "|";
        for (String token : selected) if (token.startsWith(prefix)) s.picked.add(Integer.parseInt(token.substring(prefix.length())));
        return s;
    }

    private static int num(Object value) { return value instanceof Number ? ((Number) value).intValue() : 0; }

    /** The map picture's bytes, read with the same safeguards as the measuring; null when it cannot be had. Blocks. */
    byte[] currentPicture() {
        try {
            String path;
            synchronized (this) { path = picture; }
            if (path == null || !PICTURE.matcher(path).matches()) return null;
            for (String base : bases()) {
                try {
                    return fetchImage(base, path);
                } catch (Exception ignored) {
                    // try the next address
                }
            }
        } catch (Throwable ignored) {
            // no picture: the view draws the rooms alone
        }
        return null;
    }

    /** The name of the map the vacuum has open (its selected_map attribute), or "" when unknown. Blocks. */
    String currentMapName() {
        final String entity;
        synchronized (this) { entity = vacuum; }
        if (!ENTITY.matcher(entity).matches()) return "";
        final String[] name = {""};
        final CountDownLatch done = new CountDownLatch(1);
        try {
            host.executeCommand("getHaEntityState", Collections.singletonMap("entityId", entity), (ok, data, error) -> {
                Object attributes = ok && data instanceof Map ? ((Map<?, ?>) data).get("attributes") : null;
                Object value = attributes instanceof Map ? ((Map<?, ?>) attributes).get("selected_map") : null;
                if (value instanceof String && ((String) value).length() <= 64 && ((String) value).indexOf('|') < 0) name[0] = (String) value;
                done.countDown();
            });
            done.await(5, TimeUnit.SECONDS);
        } catch (Throwable ignored) {
            // unknown map
        }
        return name[0];
    }

    void toggleRoom(String map, int id) {
        if (id < 1 || id > 999 || map.isEmpty() || map.length() > 64 || map.indexOf('|') >= 0) return;
        String entity;
        synchronized (this) { entity = vacuum; }
        if (ENTITY.matcher(entity).matches()) toggle(entity + "|" + map + "|" + id);
    }

    void clearRooms(String map) {
        String entity;
        synchronized (this) { entity = vacuum; }
        if (ENTITY.matcher(entity).matches() && !map.isEmpty() && map.indexOf('|') < 0) clear(entity + "|" + map + "|");
    }

    void startFromView(String map) {
        String entity;
        synchronized (this) { entity = vacuum; }
        if (ENTITY.matcher(entity).matches() && !map.isEmpty() && map.length() <= 64 && map.indexOf('|') < 0) {
            start(entity, map, entity + "|" + map + "|");
        }
    }

    void setCleaningTimes(int times) { if (times >= 1 && times <= 3) setRepeats(times); }

    /**
     * Cleans one rectangle given in picture pixels. It becomes vacuum units with the camera's own calibration, so the
     * rectangle lands where it was drawn. The one extra call the plugin makes to Home Assistant: dreame_vacuum.vacuum_clean_zone.
     */
    void cleanZone(double u0, double v0, double u1, double v1, int times) {
        String entity;
        double[] c;
        synchronized (this) { entity = vacuum; c = calib; }
        if (!ENTITY.matcher(entity).matches() || c == null || times < 1 || times > 3) {
            host.status("Zone cleaning is not ready yet", true);
            return;
        }
        double[] a = MapGeometry.toVacuum(c, u0, v0), b = MapGeometry.toVacuum(c, u1, v1);
        if (a == null || b == null) {
            host.status("Could not place the zone on the map", true);
            return;
        }
        long x0 = Math.round(Math.min(a[0], b[0])), x1 = Math.round(Math.max(a[0], b[0]));
        long y0 = Math.round(Math.min(a[1], b[1])), y1 = Math.round(Math.max(a[1], b[1]));
        if (x1 - x0 < 100 || y1 - y0 < 100 || Math.abs(x0) > 100000 || Math.abs(x1) > 100000
                || Math.abs(y0) > 100000 || Math.abs(y1) > 100000) {
            host.status("The zone is too small or outside the map", true);
            return;
        }
        List<Object> zone = new ArrayList<>();
        zone.add(x0); zone.add(y0); zone.add(x1); zone.add(y1);
        List<Object> zones = new ArrayList<>();
        zones.add(zone);
        Map<String, Object> data = new HashMap<>();
        data.put("zone", zones);
        data.put("repeats", times);
        Map<String, Object> message = new HashMap<>();
        message.put("type", "call_service");
        message.put("domain", "dreame_vacuum");
        message.put("service", "vacuum_clean_zone");
        message.put("service_data", data);
        message.put("target", Collections.singletonMap("entity_id", entity));
        host.haCall(message, (ok, result, error) ->
                host.status(ok ? "Cleaning the zone" : "Zone cleaning failed: " + error, !ok));
    }

    // ---- cleaning mode, suction and water, chosen in the view ----------------------------------------------------

    /** The current value and the options of one of the vacuum's select entities. */
    static final class Choice {
        String current = "";
        List<String> options = new ArrayList<>();
    }

    private static final Pattern SELECT_SUFFIX = Pattern.compile("cleaning_mode|suction_level|water_volume");

    private synchronized String selectEntity(String suffix) {
        if (!SELECT_SUFFIX.matcher(suffix).matches() || !ENTITY.matcher(vacuum).matches()) return null;
        return "select." + vacuum.substring("vacuum.".length()) + "_" + suffix;
    }

    /** Reads one select entity; null when unknown. Blocks, so never call it on the main thread. */
    Choice readSelect(String suffix) {
        final String entity = selectEntity(suffix);
        if (entity == null) return null;
        final Choice choice = new Choice();
        final CountDownLatch done = new CountDownLatch(1);
        try {
            host.executeCommand("getHaEntityState", Collections.singletonMap("entityId", entity), (ok, data, error) -> {
                try {
                    if (ok && data instanceof Map) {
                        Object state = ((Map<?, ?>) data).get("state");
                        if (state instanceof String && ((String) state).length() <= 64) choice.current = (String) state;
                        Object attributes = ((Map<?, ?>) data).get("attributes");
                        Object options = attributes instanceof Map ? ((Map<?, ?>) attributes).get("options") : null;
                        if (options instanceof List) {
                            for (Object o : (List<?>) options) {
                                if (o instanceof String && ((String) o).length() <= 64 && choice.options.size() < 20) choice.options.add((String) o);
                            }
                        }
                    }
                } finally {
                    done.countDown();
                }
            });
            done.await(5, TimeUnit.SECONDS);
        } catch (Throwable ignored) {
            return null;
        }
        return choice.options.isEmpty() ? null : choice;
    }

    /** Sets one select entity to an option it listed itself. Blocks. */
    void chooseOption(String suffix, String option) {
        String entity = selectEntity(suffix);
        Choice choice = entity == null ? null : readSelect(suffix);
        if (choice == null || !choice.options.contains(option)) return;
        String next = option;
        Map<String, Object> data = new HashMap<>();
        data.put("option", next);
        Map<String, Object> message = new HashMap<>();
        message.put("type", "call_service");
        message.put("domain", "select");
        message.put("service", "select_option");
        message.put("service_data", data);
        message.put("target", Collections.singletonMap("entity_id", entity));
        host.haCall(message, (ok, result, error) -> {
            if (!ok) host.status("Could not change " + suffix.replace('_', ' ') + ": " + error, true);
        });
    }

    private volatile String restrictedNote = "";

    String restrictedNote() { return restrictedNote; }

    private static String describe(Object value) {
        return value == null ? "missing" : value.getClass().getSimpleName() + (value instanceof java.util.Collection ? "(" + ((java.util.Collection<?>) value).size() + ")" : "");
    }

    /** Reads the camera's attributes straight from Home Assistant and takes the walls and zones from them. Blocks: never on the main thread. */
    void refreshRestricted() {
        final String entity;
        synchronized (this) { entity = camera; }
        if (entity == null) { restrictedNote = "no map camera"; return; }
        final Map<?, ?>[] holder = new Map<?, ?>[1];
        final CountDownLatch done = new CountDownLatch(1);
        try {
            host.executeCommand("getHaEntityState", Collections.singletonMap("entityId", entity), (ok, data, error) -> {
                try {
                    Object attributes = ok && data instanceof Map ? ((Map<?, ?>) data).get("attributes") : null;
                    if (attributes instanceof Map) holder[0] = (Map<?, ?>) attributes;
                    else restrictedNote = "Home Assistant gave no attributes" + (ok ? "" : ": " + error);
                } finally {
                    done.countDown();
                }
            });
            done.await(6, TimeUnit.SECONDS);
        } catch (Throwable error) {
            restrictedNote = "could not ask Home Assistant: " + error;
            return;
        }
        Map<?, ?> attrs = holder[0];
        if (attrs == null) return;
        restrictedNote = "virtual_walls " + describe(attrs.get("virtual_walls")) + ", no_go_areas " + describe(attrs.get("no_go_areas"))
                + ", no_mopping_areas " + describe(attrs.get("no_mopping_areas"));
        MapGeometry.Restricted now = null;
        try { now = MapGeometry.restricted(attrs); } catch (Throwable error) { restrictedNote += "; unreadable: " + error; }
        if (now == null && restrictedNote.indexOf("unreadable") < 0) restrictedNote += "; an item is not in a known shape";
        try { calib = MapGeometry.calibration(attrs) != null ? MapGeometry.calibration(attrs) : calib; } catch (Throwable ignored) { /* keep the old one */ }
        if (now != null) synchronized (this) { restricted = now; }
        publish();
    }

    static final int KIND_NOGO = 0, KIND_NOMOP = 1, KIND_WALL = 2;

    private void say(Consumer<String> report, String message, boolean error) {
        try { host.status(message, error); } catch (Throwable ignored) { /* no status page */ }
        if (report != null) {
            try { report.accept(message); } catch (Throwable ignored) { /* the view is gone */ }
        }
    }

    /**
     * Adds one no-go zone, no-mop zone or wall given in picture pixels. The service replaces everything the map holds, so the
     * walls and zones read from the camera are sent back with it; when they cannot be read whole, nothing is sent.
     */
    void addRestricted(int kind, double u0, double v0, double u1, double v1, Consumer<String> report) {
        String entity;
        double[] c;
        MapGeometry.Restricted current;
        synchronized (this) { entity = vacuum; c = calib; current = restricted; }
        if (!ENTITY.matcher(entity).matches() || c == null) {
            say(report, "The map is not ready yet", true);
            return;
        }
        if (current == null) {
            say(report, "The existing walls and zones cannot be read, so nothing was changed", true);
            return;
        }
        double[] a = MapGeometry.toVacuum(c, u0, v0), b = MapGeometry.toVacuum(c, u1, v1);
        if (a == null || b == null) {
            say(report, "Could not place it on the map", true);
            return;
        }
        long[] item;
        if (kind == KIND_WALL) {
            item = new long[] {Math.round(a[0]), Math.round(a[1]), Math.round(b[0]), Math.round(b[1])};
            if (Math.hypot(item[2] - item[0], item[3] - item[1]) < 100) {
                say(report, "The wall is too short", true);
                return;
            }
        } else {
            item = new long[] {Math.round(Math.min(a[0], b[0])), Math.round(Math.min(a[1], b[1])),
                    Math.round(Math.max(a[0], b[0])), Math.round(Math.max(a[1], b[1]))};
            if (item[2] - item[0] < 100 || item[3] - item[1] < 100) {
                say(report, "The zone is too small", true);
                return;
            }
        }
        for (long v : item) {
            if (Math.abs(v) > 100000) {
                say(report, "That is outside the map", true);
                return;
            }
        }
        if (current.walls.size() + current.nogo.size() + current.nomop.size() >= 30) {
            say(report, "Too many walls and zones on this map", true);
            return;
        }
        MapGeometry.Restricted next = copyOf(current);
        (kind == KIND_WALL ? next.walls : kind == KIND_NOMOP ? next.nomop : next.nogo).add(item);
        write(entity, next, kind == KIND_WALL ? "Wall added" : kind == KIND_NOMOP ? "No-mop zone added" : "No-go zone added", report);
    }

    /** Removes one wall or zone, or everything when {@code kind} is -1. Whatever stays is sent back. */
    void removeRestricted(int kind, int index, Consumer<String> report) {
        String entity;
        MapGeometry.Restricted current;
        synchronized (this) { entity = vacuum; current = restricted; }
        if (!ENTITY.matcher(entity).matches()) return;
        if (current == null) {
            say(report, "The existing walls and zones cannot be read, so nothing was changed", true);
            return;
        }
        MapGeometry.Restricted next = copyOf(current);
        if (kind < 0) {
            next.walls.clear(); next.nogo.clear(); next.nomop.clear();
        } else {
            List<long[]> list = kind == KIND_WALL ? next.walls : kind == KIND_NOMOP ? next.nomop : next.nogo;
            if (index < 0 || index >= list.size()) {
                say(report, "Pick a wall or zone first", true);
                return;
            }
            list.remove(index);
        }
        write(entity, next, kind < 0 ? "Everything removed" : "Removed", report);
    }

    private static MapGeometry.Restricted copyOf(MapGeometry.Restricted from) {
        MapGeometry.Restricted out = new MapGeometry.Restricted();
        out.walls.addAll(from.walls); out.nogo.addAll(from.nogo); out.nomop.addAll(from.nomop);
        return out;
    }

    private void write(String entity, MapGeometry.Restricted set, String done, Consumer<String> report) {
        List<Object> walls = new ArrayList<>(), zones = new ArrayList<>(), noMops = new ArrayList<>();
        for (long[] w : set.walls) walls.add(longs(w));
        for (long[] z : set.nogo) zones.add(longs(z));
        for (long[] z : set.nomop) noMops.add(longs(z));
        Map<String, Object> data = new HashMap<>();
        data.put("walls", walls);
        data.put("zones", zones);
        data.put("no_mops", noMops);
        Map<String, Object> message = new HashMap<>();
        message.put("type", "call_service");
        message.put("domain", "dreame_vacuum");
        message.put("service", "vacuum_set_restricted_zone");
        message.put("service_data", data);
        message.put("target", Collections.singletonMap("entity_id", entity));
        say(report, "Sending to the vacuum…", false);
        host.haCall(message, (ok, result, error) -> {
            if (ok) {
                synchronized (this) { restricted = set; rev++; revAt = System.currentTimeMillis(); }   // show the new set at once
                publish();
            }
            say(report, ok ? done : "Home Assistant refused: " + error, !ok);
        });
    }

    private static List<Object> longs(long[] values) {
        List<Object> out = new ArrayList<>();
        for (long v : values) out.add(v);
        return out;
    }
}
