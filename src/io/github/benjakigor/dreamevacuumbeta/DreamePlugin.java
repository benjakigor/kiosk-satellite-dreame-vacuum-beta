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
    private String markerNote;           // what the camera gave for the robot position, shown by the debug view
    private boolean showMap;        // the person asked for the map while the vacuum is idle
    private int repeats = 1;        // cleaning times for the next run, 1 to 3
    private String vacuum = "";
    private String haUrl = "";
    private String camera;          // camera.<name>_map, watched for the room places
    private String signature;       // what the published map data was made from
    private String picture;         // the map picture's path with its short-lived token, kept in memory only
    private Map<String, Object> mapData;
    private String hint;            // why the map cannot be touched yet, shown on the card
    private List<String> autoUrls;  // Home Assistant's own addresses, read once when no URL is set

    @Override public void start(PluginHost host, Map<String, Object> settings) {
        this.host = host;
        configure(settings);
        publish();
    }

    @Override public synchronized void configure(Map<String, Object> settings) {
        if (host == null) return;
        vacuum = text(settings, "vacuum");
        haUrl = text(settings, "haUrl");
        while (haUrl.endsWith("/")) haUrl = haUrl.substring(0, haUrl.length() - 1);
        String wanted = ENTITY.matcher(vacuum).matches() ? "camera." + vacuum.substring("vacuum.".length()) + "_map" : null;
        if (wanted == null ? camera == null : wanted.equals(camera)) return;
        try {
            if (camera != null) host.unsubscribe("ha.entity." + camera);
            camera = wanted;
            signature = null;
            mapData = null;
            if (camera != null) host.subscribe("ha.entity." + camera);
        } catch (Throwable error) {
            host.status("Could not follow the map: " + error.getMessage(), true);
        }
        publish();
    }

    private static String text(Map<String, Object> settings, String key) {
        Object value = settings == null ? null : settings.get(key);
        return value instanceof String ? ((String) value).trim() : "";
    }

    @Override public void onEvent(String event, Map<String, Object> payload) {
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
            if (path instanceof String) picture = (String) path;
            boolean moved = !note.equals(markerNote);
            markerNote = note;
            moved = moved || !java.util.Objects.equals(robot, nowRobot) || !java.util.Objects.equals(charger, nowCharger);
            robot = nowRobot;
            charger = nowCharger;
            if (sig.equals(signature)) {
                if (moved) publish();
                return;
            }
            signature = sig;
        }
        network.execute(() -> measure(attrs, sig));
    }

    @Override public void stop() { network.shutdownNow(); }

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
        try {
            Map<String, Object> data = new HashMap<>();
            data.put("sel", new ArrayList<Object>(selected));
            data.put("repeats", repeats);
            data.put("showmap", showMap);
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
}
