// SPDX-License-Identifier: Apache-2.0
package io.github.benjakigor.dreamevacuumbeta;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Pure map maths: where each room of the Dreame map camera sits in the map picture, and the picture's size. */
public final class MapGeometry {
    private MapGeometry() {}

    /** One room's bounding box in picture pixels. */
    public static final class Box {
        public final int id;
        public final String name;
        public final double x, y, w, h;
        /** Where the picture puts the room's label, the best place to sample the room's colour. */
        public final double lx, ly;
        Box(int id, String name, double x, double y, double w, double h) {
            this(id, name, x, y, w, h, x + w / 2, y + h / 2);
        }
        Box(int id, String name, double x, double y, double w, double h, double lx, double ly) {
            this.id = id; this.name = name; this.x = x; this.y = y; this.w = w; this.h = h; this.lx = lx; this.ly = ly;
        }
        public double cx() { return x + w / 2; }
        public double cy() { return y + h / 2; }
        public boolean contains(int px, int py) { return px >= x && px < x + w && py >= y && py < y + h; }
    }

    /** Width and height of a PNG from its first 24 bytes, or null when the bytes are not a PNG. */
    public static int[] pngSize(byte[] head, int length) {
        if (length < 24) return null;
        int[] signature = {0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        for (int i = 0; i < 8; i++) if ((head[i] & 0xFF) != signature[i]) return null;
        int w = ((head[16] & 0xFF) << 24) | ((head[17] & 0xFF) << 16) | ((head[18] & 0xFF) << 8) | (head[19] & 0xFF);
        int h = ((head[20] & 0xFF) << 24) | ((head[21] & 0xFF) << 16) | ((head[22] & 0xFF) << 8) | (head[23] & 0xFF);
        return w > 0 && h > 0 && w <= 20000 && h <= 20000 ? new int[] {w, h} : null;
    }

    /** A text that changes whenever the picture's size or the room places can change. */
    public static String signature(Map<?, ?> attributes) {
        return attributes.get("map_id") + "|" + attributes.get("rotation") + "|" + attributes.get("calibration_points")
                + "|" + attributes.get("rooms");
    }

    private static double num(Object value) {
        return value instanceof Number ? ((Number) value).doubleValue() : Double.NaN;
    }

    private static double[] point(Object entry, String side) {
        Object part = entry instanceof Map ? ((Map<?, ?>) entry).get(side) : null;
        if (!(part instanceof Map)) return null;
        double x = num(((Map<?, ?>) part).get("x")), y = num(((Map<?, ?>) part).get("y"));
        return Double.isNaN(x) || Double.isNaN(y) ? null : new double[] {x, y};
    }

    /**
     * Each room's bounding box in picture pixels, or null when the camera attributes do not hold what the maths needs.
     * The picture's pixels follow the calibration points, a vacuum position (0, 0), (1000, 0) and (0, 1000) with their
     * places in the picture, so a rotated map works too.
     */
    public static List<Box> boxes(Map<?, ?> attributes, int width, int height) {
        Object calibration = attributes.get("calibration_points");
        Object rooms = attributes.get("rooms");
        if (!(calibration instanceof List) || ((List<?>) calibration).size() < 3 || !(rooms instanceof Map)) return null;
        double[] mo = null, mx = null, my = null;
        for (Object entry : (List<?>) calibration) {
            double[] v = point(entry, "vacuum"), m = point(entry, "map");
            if (v == null || m == null) continue;
            if (v[0] == 0 && v[1] == 0) mo = m;
            else if (v[0] == 1000 && v[1] == 0) mx = m;
            else if (v[0] == 0 && v[1] == 1000) my = m;
        }
        if (mo == null || mx == null || my == null) return null;
        // Picture pixels per vacuum unit along each vacuum axis.
        final double ax = (mx[0] - mo[0]) / 1000, ay = (mx[1] - mo[1]) / 1000;
        final double bx = (my[0] - mo[0]) / 1000, by = (my[1] - mo[1]) / 1000;
        final double ox = mo[0], oy = mo[1];
        List<Box> boxes = new ArrayList<>();
        for (Object value : ((Map<?, ?>) rooms).values()) {
            if (!(value instanceof Map)) continue;
            Map<?, ?> room = (Map<?, ?>) value;
            double x0 = num(room.get("x0")), y0 = num(room.get("y0")), x1 = num(room.get("x1")), y1 = num(room.get("y1"));
            double id = num(room.get("room_id"));
            if (Double.isNaN(x0) || Double.isNaN(y0) || Double.isNaN(x1) || Double.isNaN(y1) || Double.isNaN(id)) continue;
            double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
            for (double[] corner : new double[][] {{x0, y0}, {x1, y0}, {x0, y1}, {x1, y1}}) {
                double px = ox + ax * corner[0] + bx * corner[1];
                double py = oy + ay * corner[0] + by * corner[1];
                minX = Math.min(minX, px); maxX = Math.max(maxX, px);
                minY = Math.min(minY, py); maxY = Math.max(maxY, py);
            }
            minX = Math.max(0, minX); minY = Math.max(0, minY);
            maxX = Math.min(width, maxX); maxY = Math.min(height, maxY);
            if (maxX - minX < 4 || maxY - minY < 4) continue;
            Object name = room.get("name");
            double lvx = num(room.get("x")), lvy = num(room.get("y"));
            double lx = minX + (maxX - minX) / 2, ly = minY + (maxY - minY) / 2;
            if (!Double.isNaN(lvx) && !Double.isNaN(lvy)) {
                lx = ox + ax * lvx + bx * lvy;
                ly = oy + ay * lvx + by * lvy;
            }
            boxes.add(new Box((int) id, name instanceof String ? (String) name : "Room " + (int) id,
                    minX, minY, maxX - minX, maxY - minY, Math.min(width - 1, Math.max(0, lx)), Math.min(height - 1, Math.max(0, ly))));
        }
        return boxes.isEmpty() || boxes.size() > 60 ? null : boxes;
    }

    /** Picture pixels per vacuum unit: {originX, originY, ax, ay, bx, by}, or null without usable calibration points. */
    public static double[] calibration(Map<?, ?> attributes) {
        Object calibration = attributes.get("calibration_points");
        if (!(calibration instanceof List) || ((List<?>) calibration).size() < 3) return null;
        double[] mo = null, mx = null, my = null;
        for (Object entry : (List<?>) calibration) {
            double[] v = point(entry, "vacuum"), m = point(entry, "map");
            if (v == null || m == null) continue;
            if (v[0] == 0 && v[1] == 0) mo = m;
            else if (v[0] == 1000 && v[1] == 0) mx = m;
            else if (v[0] == 0 && v[1] == 1000) my = m;
        }
        if (mo == null || mx == null || my == null) return null;
        return new double[] {mo[0], mo[1], (mx[0] - mo[0]) / 1000, (mx[1] - mo[1]) / 1000,
                (my[0] - mo[0]) / 1000, (my[1] - mo[1]) / 1000};
    }

    /** Vacuum units {x, y} for a place in the picture, the reverse of {@link #calibration}; null when the axes are degenerate. */
    public static double[] toVacuum(double[] c, double u, double v) {
        if (c == null || c.length < 6) return null;
        double du = u - c[0], dv = v - c[1];
        double det = c[2] * c[5] - c[4] * c[3];
        if (Math.abs(det) < 1e-9) return null;
        return new double[] {(du * c[5] - c[4] * dv) / det, (c[2] * dv - c[3] * du) / det};
    }

    /** A position attribute such as {@code {x, y, a}} or the text {@code (-3, -196, a = 271)} as {x, y}, else null. */
    static double[] position(Object value) {
        if (value instanceof Map) {
            double x = num(((Map<?, ?>) value).get("x")), y = num(((Map<?, ?>) value).get("y"));
            return Double.isNaN(x) || Double.isNaN(y) ? null : new double[] {x, y};
        }
        if (value instanceof String) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\(\\s*(-?\\d+(?:\\.\\d+)?)\\s*,\\s*(-?\\d+(?:\\.\\d+)?)").matcher(((String) value).trim());
            if (m.find()) return new double[] {Double.parseDouble(m.group(1)), Double.parseDouble(m.group(2))};
        }
        return null;
    }

    /** The robot's or the charger's place in the picture as {x, y} with whole pixels, or null when it is unknown. */
    public static Map<String, Object> marker(Map<?, ?> attributes, String key) {
        double[] c = calibration(attributes);
        double[] p = position(attributes.get(key));
        if (c == null || p == null) return null;
        Map<String, Object> out = new HashMap<>();
        out.put("x", (int) Math.round(c[0] + c[2] * p[0] + c[4] * p[1]));
        out.put("y", (int) Math.round(c[1] + c[3] * p[0] + c[5] * p[1]));
        return out;
    }

    /** The card data when only the bounding boxes are known: one rectangle per room, biggest first. */
    public static Map<String, Object> zones(Map<?, ?> attributes, int width, int height) {
        List<Box> boxes = boxes(attributes, width, height);
        return boxes == null ? null : fromBoxes(boxes, width, height);
    }

    public static Map<String, Object> fromBoxes(List<Box> boxes, int width, int height) {
        List<Box> sorted = new ArrayList<>(boxes);
        // Biggest first, so a small room that sits inside a bigger room's box is drawn, and touched, on top.
        Collections.sort(sorted, new Comparator<Box>() {
            @Override public int compare(Box a, Box b) { return Double.compare(b.w * b.h, a.w * a.h); }
        });
        List<Object> rects = new ArrayList<>(), centers = new ArrayList<>();
        for (Box b : sorted) {
            rects.add(rect(b.id, b.x, b.y, b.w, b.h));
            centers.add(center(b.id, b.name, b.cx(), b.cy()));
        }
        return data(width, height, rects, centers);
    }

    public static Map<String, Object> rect(int id, double x, double y, double w, double h) {
        Map<String, Object> r = new HashMap<>();
        r.put("id", id); r.put("x", round(x)); r.put("y", round(y)); r.put("w", round(w)); r.put("h", round(h));
        return r;
    }

    public static Map<String, Object> center(int id, String name, double cx, double cy) {
        Map<String, Object> c = new HashMap<>();
        c.put("id", id); c.put("name", name); c.put("cx", round(cx)); c.put("cy", round(cy));
        return c;
    }

    public static Map<String, Object> data(int width, int height, List<Object> rects, List<Object> centers) {
        Map<String, Object> out = new HashMap<>();
        out.put("w", width);
        out.put("h", height);
        out.put("fs", Math.max(10, Math.min(width, height) / 25));
        out.put("rects", rects);
        out.put("centers", centers);
        return out;
    }

    static double round(double v) {
        return Math.round(v * 10) / 10.0;
    }

    /** The walls, no-go zones and no-mop zones a map holds, as whole numbers in vacuum units: walls and zones as {x0, y0, x1, y1}. */
    public static final class Restricted {
        public final List<long[]> walls = new ArrayList<>(), nogo = new ArrayList<>(), nomop = new ArrayList<>();

        /** What the three lists hold, to tell when they changed. */
        public String signature() {
            StringBuilder out = new StringBuilder();
            for (List<long[]> list : java.util.Arrays.asList(walls, nogo, nomop)) {
                for (long[] item : list) out.append(java.util.Arrays.toString(item));
                out.append('|');
            }
            return out.toString();
        }
    }

    /**
     * The camera's {@code virtual_walls}, {@code no_go_areas} and {@code no_mopping_areas}. Null unless all three are there and
     * every item is understood: a wall is four numbers, a zone is the four numbers of a rectangle or the eight of its corners when
     * that rectangle is not tilted. Anything else means the plugin cannot send the set back whole, so it must not write at all.
     */
    public static Restricted restricted(Map<?, ?> attributes) {
        Object walls = attributes.get("virtual_walls"), nogo = attributes.get("no_go_areas"), nomop = attributes.get("no_mopping_areas");
        if (!(walls instanceof List) || !(nogo instanceof List) || !(nomop instanceof List)) return null;
        if (((List<?>) walls).size() > 30 || ((List<?>) nogo).size() > 30 || ((List<?>) nomop).size() > 30) return null;
        Restricted out = new Restricted();
        for (Object item : (List<?>) walls) {
            double[] n = numbers(item);
            if (n == null || n.length != 4) return null;
            out.walls.add(new long[] {Math.round(n[0]), Math.round(n[1]), Math.round(n[2]), Math.round(n[3])});
        }
        for (Object item : (List<?>) nogo) {
            long[] zone = zone(item);
            if (zone == null) return null;
            out.nogo.add(zone);
        }
        for (Object item : (List<?>) nomop) {
            long[] zone = zone(item);
            if (zone == null) return null;
            out.nomop.add(zone);
        }
        return out;
    }

    private static final String[] CORNER_KEYS = {"x0", "y0", "x1", "y1", "x2", "y2", "x3", "y3"};

    /** A wall or zone as the camera sends it: a list of numbers, or its own fields x0, y0, x1, y1 and for a zone x2 .. y3 (and an angle). */
    private static double[] numbers(Object item) {
        if (item instanceof Map) {
            Map<?, ?> fields = (Map<?, ?>) item;
            Object angle = fields.get("angle");
            if (angle instanceof Number && ((Number) angle).doubleValue() != 0) return null;    // a tilted zone
            int count = fields.containsKey("x2") ? 8 : 4;
            double[] out = new double[count];
            for (int i = 0; i < count; i++) {
                out[i] = num(fields.get(CORNER_KEYS[i]));
                if (Double.isNaN(out[i]) || Double.isInfinite(out[i])) return null;
            }
            return out;
        }
        if (!(item instanceof List)) return null;
        List<?> list = (List<?>) item;
        double[] out = new double[list.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = num(list.get(i));
            if (Double.isNaN(out[i]) || Double.isInfinite(out[i])) return null;
        }
        return out;
    }

    private static long[] zone(Object item) {
        double[] n = numbers(item);
        if (n == null) return null;
        if (n.length == 4) {
            return new long[] {Math.round(Math.min(n[0], n[2])), Math.round(Math.min(n[1], n[3])),
                    Math.round(Math.max(n[0], n[2])), Math.round(Math.max(n[1], n[3]))};
        }
        if (n.length != 8) return null;
        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
        for (int i = 0; i < 8; i += 2) {
            minX = Math.min(minX, n[i]); maxX = Math.max(maxX, n[i]);
            minY = Math.min(minY, n[i + 1]); maxY = Math.max(maxY, n[i + 1]);
        }
        for (int i = 0; i < 8; i += 2) {      // every corner must sit on a corner of the box: the rectangle is not tilted
            if (n[i] != minX && n[i] != maxX) return null;
            if (n[i + 1] != minY && n[i + 1] != maxY) return null;
        }
        if (maxX - minX < 1 || maxY - minY < 1) return null;
        return new long[] {Math.round(minX), Math.round(minY), Math.round(maxX), Math.round(maxY)};
    }

    /**
     * Reads {@code walls|no-go|no-mop}, three JSON lists of lists of numbers as a template renders them with {@code tojson}
     * ({@code null} for a missing one), into the same attributes the camera has, for {@link #restricted(Map)}.
     */
    public static Restricted restricted(String text) {
        if (text == null || text.length() > 20000) return null;
        String[] parts = text.trim().split("\\|", -1);
        if (parts.length != 3) return null;
        Map<String, Object> attributes = new java.util.HashMap<>();
        String[] keys = {"virtual_walls", "no_go_areas", "no_mopping_areas"};
        for (int i = 0; i < 3; i++) {
            List<Object> list = numberLists(parts[i].trim());
            if (list == null) return null;
            attributes.put(keys[i], list);
        }
        return restricted(attributes);
    }

    /** {@code [[1, 2], [3, 4]]} or {@code []} as lists of numbers; null for anything else, including {@code null}. */
    static List<Object> numberLists(String text) {
        List<Object> out = new ArrayList<>();
        int depth = 0;
        List<Object> inner = null;
        int i = 0, n = text.length();
        while (i < n) {
            char ch = text.charAt(i);
            if (ch == '[') {
                depth++;
                if (depth == 2) inner = new ArrayList<>();
                else if (depth > 2) return null;
                i++;
            } else if (ch == ']') {
                if (depth == 2) { out.add(inner); inner = null; }
                depth--;
                if (depth < 0) return null;
                i++;
            } else if (ch == ',' || ch == ' ' || ch == '\n' || ch == '\t' || ch == '\r') {
                i++;
            } else if (ch == '-' || ch == '.' || (ch >= '0' && ch <= '9')) {
                int j = i + 1;
                while (j < n && "0123456789.eE+-".indexOf(text.charAt(j)) >= 0) j++;
                if (depth != 2) return null;
                try { inner.add(Double.valueOf(text.substring(i, j))); } catch (NumberFormatException error) { return null; }
                i = j;
            } else {
                return null;
            }
        }
        return depth == 0 && n > 0 ? out : null;
    }
}
