// SPDX-License-Identifier: Apache-2.0
package io.github.benjakigor.dreamevacuumbeta;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Cuts the map picture into the rooms' real shapes. Pixels that hold floor, anything that is not the picture's
 * background, can only belong to a room whose bounding box they sit in. Where several boxes hold the pixel, the room
 * wins whose colour, sampled around its label, is closest, and, for rooms drawn alike, whose box the pixel sits most
 * centrally in. The result is a few hundred rectangles, so the card can draw and touch them.
 */
public final class MapMask {
    private MapMask() {}

    private static boolean floor(int argb, int bg) {
        int alpha = argb >>> 24;
        if (alpha < 40) return false;
        int bgAlpha = bg >>> 24;
        if (bgAlpha < 40) return true;
        int dr = ((argb >> 16) & 0xFF) - ((bg >> 16) & 0xFF);
        int dg = ((argb >> 8) & 0xFF) - ((bg >> 8) & 0xFF);
        int db = (argb & 0xFF) - (bg & 0xFF);
        return dr * dr + dg * dg + db * db > 18 * 18;
    }

    private static double distance(int a, int b) {
        int dr = ((a >> 16) & 0xFF) - ((b >> 16) & 0xFF), dg = ((a >> 8) & 0xFF) - ((b >> 8) & 0xFF), db = (a & 0xFF) - (b & 0xFF);
        return Math.sqrt(dr * dr + dg * dg + db * db);
    }

    /** The commonest floor colour on rings around the room's label, or -1. The label itself sits in the middle and is skipped. */
    static int sample(int[] argb, int width, int height, int bg, MapGeometry.Box room) {
        int base = Math.max(6, Math.min(width, height) / 60);
        Map<Integer, int[]> buckets = new HashMap<>();   // quantised colour -> {count, r, g, b}
        for (int ring = 1; ring <= 3; ring++) {
            for (int a = 0; a < 16; a++) {
                double angle = a * Math.PI / 8;
                int x = (int) Math.round(room.lx + Math.cos(angle) * base * ring);
                int y = (int) Math.round(room.ly + Math.sin(angle) * base * ring);
                if (x < 0 || y < 0 || x >= width || y >= height || !room.contains(x, y)) continue;
                int c = argb[y * width + x];
                if (!floor(c, bg)) continue;
                int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
                int[] bucket = buckets.computeIfAbsent(((r >> 4) << 8) | ((g >> 4) << 4) | (b >> 4), k -> new int[4]);
                bucket[0]++; bucket[1] += r; bucket[2] += g; bucket[3] += b;
            }
        }
        int[] best = null;
        for (int[] bucket : buckets.values()) if (best == null || bucket[0] > best[0]) best = bucket;
        if (best == null) return -1;
        return 0xFF000000 | ((best[1] / best[0]) << 16) | ((best[2] / best[0]) << 8) | (best[3] / best[0]);
    }

    /** The card data, or the bounding-box data when the picture holds no floor inside the boxes. */
    public static Map<String, Object> build(int[] argb, int width, int height, List<MapGeometry.Box> boxes) {
        if (argb == null || argb.length < width * height || boxes.isEmpty()) return MapGeometry.fromBoxes(boxes, width, height);
        final int bg = argb[0];
        final int n = boxes.size();
        final byte[] owner = new byte[width * height];   // 0 = none, else box index + 1 (at most 60 boxes)
        long[] sumX = new long[n], sumY = new long[n], count = new long[n];
        final int[] colour = new int[n];     // each room's own floor colour, or -1 when none could be sampled
        for (int i = 0; i < n; i++) colour[i] = sample(argb, width, height, bg, boxes.get(i));
        long floorPixels = 0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (!floor(argb[y * width + x], bg)) continue;
                int best = -1;
                double bestDistance = Double.MAX_VALUE;
                for (int i = 0; i < n; i++) {
                    MapGeometry.Box b = boxes.get(i);
                    if (!b.contains(x, y)) continue;
                    double d = Math.max(Math.abs(x - b.cx()) / (b.w / 2), Math.abs(y - b.cy()) / (b.h / 2));
                    if (colour[i] != -1) d += distance(argb[y * width + x], colour[i]) / 32.0;
                    if (d < bestDistance) { bestDistance = d; best = i; }
                }
                if (best < 0) continue;
                owner[y * width + x] = (byte) (best + 1);
                sumX[best] += x; sumY[best] += y; count[best]++;
                floorPixels++;
            }
        }
        if (floorPixels < 200) return MapGeometry.fromBoxes(boxes, width, height);

        int cell = Math.max(3, Math.round(Math.max(width, height) / 80f));
        List<int[]> rects = cells(owner, width, height, cell, n);
        while (rects.size() > 600) {
            cell *= 2;
            rects = cells(owner, width, height, cell, n);
        }
        List<Object> outRects = new ArrayList<>(), centers = new ArrayList<>();
        boolean[] seen = new boolean[n];
        for (int[] r : rects) {
            outRects.add(MapGeometry.rect(boxes.get(r[4]).id, r[0], r[1], r[2], r[3]));
            seen[r[4]] = true;
        }
        for (int i = 0; i < n; i++) {
            MapGeometry.Box b = boxes.get(i);
            if (!seen[i]) outRects.add(0, MapGeometry.rect(b.id, b.x, b.y, b.w, b.h));   // a room with no floor stays selectable
            double cx = count[i] > 0 ? (double) sumX[i] / count[i] : b.cx();
            double cy = count[i] > 0 ? (double) sumY[i] / count[i] : b.cy();
            centers.add(MapGeometry.center(b.id, b.name, cx, cy));
        }
        Map<String, Object> out = MapGeometry.data(width, height, outRects, centers);
        // A line for the card's debug view: what the maths saw, so a wrong shape can be told from a wrong place.
        StringBuilder dbg = new StringBuilder(width + "x" + height + " bg=" + hex(bg) + " floor=" + floorPixels + " cell=" + cell);
        for (int i = 0; i < n; i++) {
            MapGeometry.Box b = boxes.get(i);
            dbg.append(" | ").append(b.id).append(' ').append(b.name).append(' ').append(colour[i] == -1 ? "no colour" : hex(colour[i]))
               .append(" n=").append(count[i]).append(" box=").append((int) b.x).append(',').append((int) b.y).append(',')
               .append((int) b.w).append(',').append((int) b.h);
        }
        out.put("dbg", dbg.length() > 900 ? dbg.substring(0, 900) : dbg.toString());
        return out;
    }

    private static String hex(int argb) {
        return String.format("#%08X", argb);
    }

    /** Squares of the grid, each to the room that owns most of its floor, joined into runs and then into blocks: {x, y, w, h, box}. */
    static List<int[]> cells(byte[] owner, int width, int height, int cell, int n) {
        int cols = (width + cell - 1) / cell, rows = (height + cell - 1) / cell;
        List<int[]> done = new ArrayList<>();
        Map<Long, int[]> open = new HashMap<>();   // (box, x0, x1) -> block that can still grow downwards
        for (int row = 0; row < rows; row++) {
            int[] now = new int[cols];
            for (int col = 0; col < cols; col++) {
                int[] tally = new int[n + 1];
                int x1 = Math.min(width, (col + 1) * cell), y1 = Math.min(height, (row + 1) * cell);
                for (int y = row * cell; y < y1; y++) for (int x = col * cell; x < x1; x++) tally[owner[y * width + x] & 0xFF]++;
                int best = 0;
                for (int i = 1; i <= n; i++) if (tally[i] > (best == 0 ? 0 : tally[best])) best = i;
                int area = (x1 - col * cell) * (y1 - row * cell);
                now[col] = best > 0 && tally[best] * 4 >= area ? best : 0;
            }
            Map<Long, int[]> next = new HashMap<>();
            for (int col = 0; col < cols; ) {
                if (now[col] == 0) { col++; continue; }
                int start = col;
                while (col < cols && now[col] == now[start]) col++;
                long key = ((long) now[start] << 40) | ((long) start << 20) | col;
                int[] block = open.remove(key);
                int x = start * cell, w = Math.min(width, col * cell) - x;
                if (block == null) block = new int[] {x, row * cell, w, 0, now[start] - 1};
                block[3] = Math.min(height, (row + 1) * cell) - block[1];
                next.put(key, block);
            }
            done.addAll(open.values());   // blocks that did not continue are finished
            open = next;
        }
        done.addAll(open.values());
        return done;
    }
}
