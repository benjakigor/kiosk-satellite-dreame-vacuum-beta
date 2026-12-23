// SPDX-License-Identifier: Apache-2.0
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import io.github.benjakigor.dreamevacuumbeta.MapGeometry;

/** Checks the map maths with the numbers of a real Dreame camera. Run with {@code java -ea}. */
public final class MapGeometryTest {
    static Map<String, Object> point(int x, int y) {
        Map<String, Object> m = new HashMap<>();
        m.put("x", x);
        m.put("y", y);
        return m;
    }

    static Map<String, Object> calibration(int vx, int vy, int mx, int my) {
        Map<String, Object> m = new HashMap<>();
        m.put("vacuum", point(vx, vy));
        m.put("map", point(mx, my));
        return m;
    }

    static Map<String, Object> room(int id, String name, int x0, int y0, int x1, int y1) {
        Map<String, Object> r = new HashMap<>();
        r.put("room_id", id); r.put("name", name);
        r.put("x0", x0); r.put("y0", y0); r.put("x1", x1); r.put("y1", y1);
        return r;
    }

    public static void main(String[] unused) {
        byte[] png = new byte[24];
        int[] signature = {0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        for (int i = 0; i < 8; i++) png[i] = (byte) signature[i];
        png[18] = 0x02; png[19] = 0x58;   // width 600
        png[22] = 0x02; png[23] = (byte) 0xBC;   // height 700
        int[] size = MapGeometry.pngSize(png, 24);
        assert size != null && size[0] == 600 && size[1] == 700;
        assert MapGeometry.pngSize(new byte[24], 24) == null;
        assert MapGeometry.pngSize(png, 10) == null;

        Map<String, Object> rooms = new HashMap<>();
        rooms.put("1", room(1, "Kitchen", -1850, 800, 4200, 8800));
        rooms.put("2", room(2, "Bathroom", 3100, -450, 4750, 1400));
        Map<String, Object> attributes = new HashMap<>();
        attributes.put("rooms", rooms);
        attributes.put("calibration_points", Arrays.asList(calibration(0, 0, 357, 221), calibration(1000, 0, 317, 221), calibration(0, 1000, 357, 261)));
        Map<String, Object> data = MapGeometry.zones(attributes, 600, 700);
        assert data != null && Integer.valueOf(600).equals(data.get("w"));
        List<?> zones = (List<?>) data.get("rects");
        assert zones.size() == 2;
        // The kitchen box is the bigger one, so it comes first: x 189..431, y 253..573.
        Map<?, ?> kitchen = (Map<?, ?>) zones.get(0);
        assert Integer.valueOf(1).equals(kitchen.get("id")) : kitchen;
        assert Math.abs(((Number) kitchen.get("x")).doubleValue() - 189) < 0.2 : kitchen;
        assert Math.abs(((Number) kitchen.get("y")).doubleValue() - 253) < 0.2 : kitchen;
        assert Math.abs(((Number) kitchen.get("w")).doubleValue() - 242) < 0.2 : kitchen;
        assert Math.abs(((Number) kitchen.get("h")).doubleValue() - 320) < 0.2 : kitchen;

        // A map turned the other way (the vacuum x axis runs down the picture) keeps boxes inside the picture.
        attributes.put("calibration_points", Arrays.asList(calibration(0, 0, 100, 100), calibration(1000, 0, 100, 140), calibration(0, 1000, 60, 100)));
        data = MapGeometry.zones(attributes, 600, 700);
        assert data != null;
        for (Object z : (List<?>) data.get("rects")) {
            Map<?, ?> zone = (Map<?, ?>) z;
            assert ((Number) zone.get("x")).doubleValue() >= 0 && ((Number) zone.get("y")).doubleValue() >= 0;
            assert ((Number) zone.get("x")).doubleValue() + ((Number) zone.get("w")).doubleValue() <= 600.01;
        }

        // Missing calibration or rooms give no data instead of a wrong map.
        attributes.put("calibration_points", new ArrayList<Object>());
        assert MapGeometry.zones(attributes, 600, 700) == null;
        assert MapGeometry.zones(Collections.<String, Object>emptyMap(), 600, 700) == null;
        // The robot and the charger as text "(x, y, a = angle)" or as a map land where the calibration puts them.
        Map<String, Object> markerAttributes = new HashMap<>();
        markerAttributes.put("calibration_points", Arrays.asList(calibration(0, 0, 437, 434), calibration(1000, 0, 437, 354), calibration(0, 1000, 357, 434)));
        markerAttributes.put("vacuum_position", "(-3, -196, a = 271)");
        Map<String, Object> place = MapGeometry.marker(markerAttributes, "vacuum_position");
        assert place != null && ((Number) place.get("x")).intValue() == 453 && ((Number) place.get("y")).intValue() == 434 : place;
        Map<String, Object> asMap = new HashMap<>();
        asMap.put("x", -3); asMap.put("y", -196);
        markerAttributes.put("charger_position", asMap);
        assert MapGeometry.marker(markerAttributes, "charger_position") != null;
        markerAttributes.put("vacuum_position", "unknown");
        assert MapGeometry.marker(markerAttributes, "vacuum_position") == null;
        assert MapGeometry.marker(Collections.<String, Object>emptyMap(), "vacuum_position") == null;
        // The picture's place maps back to the vacuum's own units.
        double[] calib = MapGeometry.calibration(markerAttributes);
        double[] back = MapGeometry.toVacuum(calib, 437 + (-0.08) * (-196), 434 + (-0.08) * (-3));
        assert back != null && Math.abs(back[0] + 3) < 0.01 && Math.abs(back[1] + 196) < 0.01 : Arrays.toString(back);
        assert MapGeometry.toVacuum(null, 1, 1) == null;
        // Walls and zones as Home Assistant gives them (taken from the real camera).
        Map<String, Object> restrictedAttributes = new HashMap<>();
        restrictedAttributes.put("virtual_walls", Arrays.asList(Arrays.asList(3416, 2098, 3416, -1421)));
        restrictedAttributes.put("no_go_areas", Arrays.asList(Arrays.asList(-1918, -2315, 2, -2315, 2, -393, -1918, -393)));
        restrictedAttributes.put("no_mopping_areas", Arrays.asList(Arrays.asList(869, 2300, 2790, 2300, 2790, 4222, 869, 4222)));
        MapGeometry.Restricted restricted = MapGeometry.restricted(restrictedAttributes);
        assert restricted != null && restricted.walls.size() == 1 && restricted.nogo.size() == 1 && restricted.nomop.size() == 1;
        assert Arrays.equals(restricted.nogo.get(0), new long[] {-1918, -2315, 2, -393});
        assert Arrays.equals(restricted.nomop.get(0), new long[] {869, 2300, 2790, 4222});
        assert Arrays.equals(restricted.walls.get(0), new long[] {3416, 2098, 3416, -1421});
        // a tilted zone, or a missing list, means: do not write anything
        restrictedAttributes.put("no_go_areas", Arrays.asList(Arrays.asList(0, 0, 10, 5, 20, 20, 5, 15)));
        assert MapGeometry.restricted(restrictedAttributes) == null;
        restrictedAttributes.remove("no_go_areas");
        assert MapGeometry.restricted(restrictedAttributes) == null;
        // The same, as a template renders it.
        MapGeometry.Restricted fromText = MapGeometry.restricted(
                "[[3416, 2098, 3416, -1421]]|[[-1918, -2315, 2, -2315, 2, -393, -1918, -393]]|[[869, 2300, 2790, 2300, 2790, 4222, 869, 4222]]");
        assert fromText != null && fromText.walls.size() == 1 && fromText.nogo.size() == 1 && fromText.nomop.size() == 1;
        assert Arrays.equals(fromText.nogo.get(0), new long[] {-1918, -2315, 2, -393});
        MapGeometry.Restricted none = MapGeometry.restricted("[]|[]|[]");
        assert none != null && none.walls.isEmpty() && none.nogo.isEmpty() && none.nomop.isEmpty();
        assert MapGeometry.restricted("null|[]|[]") == null && MapGeometry.restricted("[]|[]") == null && MapGeometry.restricted("[[1,2]|[]|[]") == null;
        // As fields, the way the camera's own objects are sent when they are not lists.
        Map<String, Object> wallFields = new HashMap<>();
        wallFields.put("x0", 3416); wallFields.put("y0", 2098); wallFields.put("x1", 3416); wallFields.put("y1", -1421);
        Map<String, Object> zoneFields = new HashMap<>();
        int[] corners = {-1918, -2315, 2, -2315, 2, -393, -1918, -393};
        for (int i = 0; i < 4; i++) { zoneFields.put("x" + i, corners[2 * i]); zoneFields.put("y" + i, corners[2 * i + 1]); }
        zoneFields.put("angle", null);
        Map<String, Object> fieldAttributes = new HashMap<>();
        fieldAttributes.put("virtual_walls", Arrays.asList(wallFields));
        fieldAttributes.put("no_go_areas", Arrays.asList(zoneFields));
        fieldAttributes.put("no_mopping_areas", new java.util.ArrayList<Object>());
        MapGeometry.Restricted viaFields = MapGeometry.restricted(fieldAttributes);
        assert viaFields != null && viaFields.walls.size() == 1 && viaFields.nomop.isEmpty();
        assert Arrays.equals(viaFields.nogo.get(0), new long[] {-1918, -2315, 2, -393});
        assert Arrays.equals(viaFields.walls.get(0), new long[] {3416, 2098, 3416, -1421});
        zoneFields.put("angle", 30);
        assert MapGeometry.restricted(fieldAttributes) == null;
        System.out.println("MapGeometryTest OK");
    }
}
