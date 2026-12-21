// SPDX-License-Identifier: Apache-2.0
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import io.github.benjakigor.dreamevacuumbeta.MapGeometry;
import io.github.benjakigor.dreamevacuumbeta.MapMask;

/** Cuts a made-up L-shaped map, whose two rooms' boxes overlap, into rooms. Run with {@code java -ea}. */
public final class MapMaskTest {
    static MapGeometry.Box box(int id, double x, double y, double w, double h) {
        try {
            java.lang.reflect.Constructor<MapGeometry.Box> c = MapGeometry.Box.class.getDeclaredConstructor(int.class, String.class, double.class, double.class, double.class, double.class);
            c.setAccessible(true);
            return c.newInstance(id, "Room " + id, x, y, w, h);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static MapGeometry.Box box(int id, double x, double y, double w, double h, double lx, double ly) {
        try {
            java.lang.reflect.Constructor<MapGeometry.Box> c = MapGeometry.Box.class.getDeclaredConstructor(int.class, String.class, double.class, double.class, double.class, double.class, double.class, double.class);
            c.setAccessible(true);
            return c.newInstance(id, "Room " + id, x, y, w, h, lx, ly);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static boolean covered(List<?> rects, int id, int px, int py) {
        for (Object o : rects) {
            Map<?, ?> r = (Map<?, ?>) o;
            if (((Number) r.get("id")).intValue() != id) continue;
            double x = ((Number) r.get("x")).doubleValue(), y = ((Number) r.get("y")).doubleValue();
            double w = ((Number) r.get("w")).doubleValue(), h = ((Number) r.get("h")).doubleValue();
            if (px >= x && px < x + w && py >= y && py < y + h) return true;
        }
        return false;
    }

    public static void main(String[] unused) {
        int w = 160, h = 120;
        int[] pixels = new int[w * h];                     // transparent background
        int floor = 0xFF3366CC;
        // Room 1 is an L: the whole top strip (y 10..40) and a leg on the left (x 10..50, y 40..110).
        for (int y = 10; y < 40; y++) for (int x = 10; x < 150; x++) pixels[y * w + x] = floor;
        for (int y = 40; y < 110; y++) for (int x = 10; x < 50; x++) pixels[y * w + x] = floor;
        // Room 2 sits in the notch of the L, so room 1's box covers it too.
        for (int y = 40; y < 110; y++) for (int x = 50; x < 150; x++) pixels[y * w + x] = floor;
        // Boxes: room 1 spans the whole map, room 2 only the notch.
        List<MapGeometry.Box> boxes = Arrays.asList(box(1, 10, 10, 140, 100), box(2, 50, 40, 100, 70));
        Map<String, Object> data = MapMask.build(pixels, w, h, boxes);
        List<?> rects = (List<?>) data.get("rects");
        assert rects.size() < 300 : rects.size();
        assert covered(rects, 1, 100, 20) : "top strip belongs to room 1";
        assert covered(rects, 1, 25, 80) : "left leg belongs to room 1";
        assert covered(rects, 2, 100, 80) : "the notch belongs to room 2";
        assert !covered(rects, 1, 100, 80) : "room 1 must not cover the notch";
        assert !covered(rects, 1, 5, 5) && !covered(rects, 2, 155, 115) : "background stays uncovered";

        // Colour decides where boxes disagree: room 1's box is huge and its centre is in the middle of the map,
        // but the bottom-right quarter is drawn in room 2's colour.
        int red = 0xFFCC3333, green = 0xFF33CC33;
        int[] two = new int[w * h];
        for (int y = 10; y < 110; y++) for (int x = 10; x < 150; x++) two[y * w + x] = (x >= 80 && y >= 60) ? green : red;
        List<MapGeometry.Box> shared = Arrays.asList(box(1, 10, 10, 140, 100, 30, 30), box(2, 60, 40, 90, 70, 120, 90));
        Map<String, Object> coloured = MapMask.build(two, w, h, shared);
        List<?> parts = (List<?>) coloured.get("rects");
        assert covered(parts, 2, 110, 85) : "the green quarter belongs to room 2";
        assert covered(parts, 1, 30, 30) && !covered(parts, 2, 30, 30) : "the red part belongs to room 1";
        assert !covered(parts, 1, 110, 85) : "room 1 must not take the green quarter";

        // Without floor in the picture the boxes themselves are used, so rooms stay selectable.
        Map<String, Object> fallback = MapMask.build(new int[w * h], w, h, boxes);
        assert ((List<?>) fallback.get("rects")).size() == 2;
        assert ((List<?>) fallback.get("centers")).size() == 2;
        System.out.println("MapMaskTest OK");
    }
}
