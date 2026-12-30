// SPDX-License-Identifier: Apache-2.0
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import io.github.benjakigor.dreamevacuumbeta.DreamePlugin;
import me.jxl.kiosk.plugins.PluginHost;

/** Runs the plugin against a recording host, with no device. Run with {@code java -ea}. */
public final class DreamePluginTest {
    static List<String> published = new ArrayList<>();
    static List<Map<String, Object>> calls = new ArrayList<>();
    static PluginHost.CommandCallback pendingCall;
    static Object stateReply;
    static List<String> spoken = new ArrayList<>();

    static PluginHost host() {
        return (PluginHost) Proxy.newProxyInstance(PluginHost.class.getClassLoader(), new Class<?>[] {PluginHost.class}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "publishCardData":
                    @SuppressWarnings("unchecked") Map<String, Object> data = (Map<String, Object>) args[1];
                    published = new ArrayList<>();
                    for (Object token : (List<?>) data.get("sel")) published.add((String) token);
                    return null;
                case "haCall":
                    @SuppressWarnings("unchecked") Map<String, Object> message = (Map<String, Object>) args[0];
                    calls.add(message);
                    pendingCall = (PluginHost.CommandCallback) args[1];
                    return null;
                case "executeCommand":
                    if ("speak".equals(args[0])) {
                        spoken.add((String) ((Map<?, ?>) args[1]).get("text"));
                        ((PluginHost.CommandCallback) args[2]).onResult(true, null, null);
                        return null;
                    }
                    ((PluginHost.CommandCallback) args[2]).onResult(true, stateReply, null);
                    return null;
                default:
                    return null;
            }
        });
    }

    static Map<String, Object> report(String text) {
        Map<String, Object> event = new HashMap<>();
        event.put("result", text);
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "event");
        payload.put("event", event);
        return payload;
    }

    static Map<String, Object> args(String... parts) {
        return Collections.singletonMap("args", Arrays.asList(parts));
    }

    public static void main(String[] unused) throws Exception {
        DreamePlugin plugin = new DreamePlugin();
        plugin.start(host(), new HashMap<String, Object>());
        assert published.isEmpty();

        plugin.execute("toggle", args("vacuum.l10s_pro", "Groundfloor", "1"));
        assert published.equals(Arrays.asList("vacuum.l10s_pro|Groundfloor|1")) : published;
        plugin.execute("toggle", args("vacuum.l10s_pro", "Groundfloor", "1"));
        assert published.isEmpty() : published;

        // Arguments that do not look like a vacuum, a map or a room are ignored.
        plugin.execute("toggle", args("light.kitchen", "Groundfloor", "1"));
        plugin.execute("toggle", args("vacuum.l10s_pro", "Ground|floor", "1"));
        plugin.execute("toggle", args("vacuum.l10s_pro", "Groundfloor", "x"));
        plugin.execute("toggle", args("vacuum.l10s_pro"));
        plugin.execute("unknown", args("vacuum.l10s_pro", "Groundfloor"));
        assert published.isEmpty() : published;

        // Clean the picked rooms of the current floor only, twice, then clear them.
        plugin.execute("toggle", args("vacuum.l10s_pro", "Groundfloor", "3"));
        plugin.execute("toggle", args("vacuum.l10s_pro", "Groundfloor", "1"));
        plugin.execute("toggle", args("vacuum.l10s_pro", "Firstfloor", "2"));
        plugin.execute("clean", args("vacuum.l10s_pro", "Groundfloor", "2"));
        assert calls.size() == 1;
        Map<String, Object> call = calls.get(0);
        assert "call_service".equals(call.get("type")) && "dreame_vacuum".equals(call.get("domain")) && "vacuum_clean_segment".equals(call.get("service"));
        @SuppressWarnings("unchecked") Map<String, Object> data = (Map<String, Object>) call.get("service_data");
        assert Arrays.asList(1, 3).equals(data.get("segments")) : data;
        assert Integer.valueOf(2).equals(data.get("repeats"));
        assert Collections.singletonMap("entity_id", "vacuum.l10s_pro").equals(call.get("target"));
        assert published.size() == 3;
        pendingCall.onResult(true, null, null);
        assert published.equals(Arrays.asList("vacuum.l10s_pro|Firstfloor|2")) : published;

        // A failed call keeps the selection.
        plugin.execute("toggle", args("vacuum.l10s_pro", "Groundfloor", "5"));
        plugin.execute("clean", args("vacuum.l10s_pro", "Groundfloor"));
        pendingCall.onResult(false, null, "unreachable: no answer");
        assert published.contains("vacuum.l10s_pro|Groundfloor|5") : published;

        // Select all reads the rooms of the floor from the vacuum.
        plugin.execute("clear", args("vacuum.l10s_pro", "Groundfloor"));
        Map<String, Object> rooms = new HashMap<>();
        List<Object> floor = new ArrayList<>();
        for (int id = 1; id <= 3; id++) floor.add(Collections.singletonMap("id", id));
        rooms.put("Groundfloor", floor);
        stateReply = Collections.singletonMap("attributes", Collections.singletonMap("rooms", rooms));
        plugin.execute("all", args("vacuum.l10s_pro", "Groundfloor"));
        assert published.size() == 4 : published;
        plugin.execute("clear", args("vacuum.l10s_pro", "Groundfloor"));
        assert published.equals(Arrays.asList("vacuum.l10s_pro|Firstfloor|2")) : published;
        // Start with nothing picked: the whole house with vacuum.start, or all rooms when cleaning more than once.
        plugin.execute("clear", args("vacuum.l10s_pro", "Firstfloor"));
        assert published.isEmpty() : published;
        calls.clear();
        plugin.execute("start", args("vacuum.l10s_pro", "Groundfloor"));
        assert calls.size() == 1 && "vacuum".equals(calls.get(0).get("domain")) && "start".equals(calls.get(0).get("service")) : calls;
        plugin.execute("repeats", args("vacuum.l10s_pro", "Groundfloor", "3"));
        plugin.execute("repeats", args("vacuum.l10s_pro", "Groundfloor", "9"));   // out of range, ignored
        calls.clear();
        plugin.execute("start", args("vacuum.l10s_pro", "Groundfloor"));
        assert calls.size() == 1 && "vacuum_clean_segment".equals(calls.get(0).get("service")) : calls;
        @SuppressWarnings("unchecked") Map<String, Object> all = (Map<String, Object>) calls.get(0).get("service_data");
        assert Arrays.asList(1, 2, 3).equals(all.get("segments")) && Integer.valueOf(3).equals(all.get("repeats")) : all;
        // Start with rooms picked cleans only those, with the set number of times.
        plugin.execute("toggle", args("vacuum.l10s_pro", "Groundfloor", "2"));
        calls.clear();
        plugin.execute("start", args("vacuum.l10s_pro", "Groundfloor"));
        @SuppressWarnings("unchecked") Map<String, Object> some = (Map<String, Object>) calls.get(0).get("service_data");
        assert Arrays.asList(2).equals(some.get("segments")) && Integer.valueOf(3).equals(some.get("repeats")) : some;
        // Announcements: the first report is silent, a finished clean and a new error are spoken once.
        DreamePlugin talker = new DreamePlugin();
        Map<String, Object> on = new HashMap<>();
        on.put("vacuum", "vacuum.l10s_pro");
        on.put("announce", Boolean.TRUE);
        on.put("quiet_from", 0);
        on.put("quiet_to", 0);
        talker.start(host(), on);
        spoken.clear();
        talker.onEvent("ks.ha.subscription.announce", report("docked|no_error|completed"));
        assert spoken.isEmpty() : spoken;
        talker.onEvent("ks.ha.subscription.announce", report("cleaning|no_error|in_progress"));
        talker.onEvent("ks.ha.subscription.announce", report("returning|no_error|completed"));
        assert spoken.isEmpty() : spoken;
        talker.onEvent("ks.ha.subscription.announce", report("docked|no_error|completed"));
        assert spoken.equals(Arrays.asList("Cleaning finished.")) : spoken;
        talker.onEvent("ks.ha.subscription.announce", report("docked|no_error|completed"));
        assert spoken.size() == 1 : spoken;
        talker.onEvent("ks.ha.subscription.announce", report("error|wheel_stuck|failed"));
        talker.onEvent("ks.ha.subscription.announce", report("error|wheel_stuck|failed"));
        assert spoken.size() == 2 && "The vacuum needs help: wheel stuck.".equals(spoken.get(1)) : spoken;
        // A clean that is stopped and sent home does not say it finished.
        talker.onEvent("ks.ha.subscription.announce", report("cleaning|no_error|in_progress"));
        talker.onEvent("ks.ha.subscription.announce", report("docked|no_error|cancelled"));
        assert spoken.size() == 2 : spoken;
        System.out.println("DreamePluginTest OK");
    }
}
