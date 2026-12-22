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
}
