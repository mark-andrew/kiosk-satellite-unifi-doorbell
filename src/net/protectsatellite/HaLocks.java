// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import java.util.*;
import java.util.function.Consumer;
import me.jxl.kiosk.plugins.PluginHost;
import org.json.*;

/** Optional HA lock/gate-cover support. KS owns credentials; no Protect credential is reused. */
final class HaLocks {
    interface Listener { void changed(String state, boolean busy); void error(String message); }
    interface Picker { void result(List<Choice> locks, String error); }
    static final class Choice {
        final String id, name;
        Choice(String id, String name) { this.id = id; this.name = name == null || name.isEmpty() || name.equals(id) ? "" : name; }
        /** Display label: a friendly name only. The stored value stays the entity ID. */
        public String toString() { return name.isEmpty() ? unnamed(id) : name; }
    }
    /** Neutral label when HA has no friendly name; never the raw entity ID. */
    static String unnamed(String id) { return id != null && id.startsWith("cover.") ? "Unnamed gate or cover" : "Unnamed lock"; }
    private PluginHost host;
    private final Listener listener;
    private String entity = "", state = "";
    private int revision, pickerRevision, nameRevision;
    private long eventRevision;
    private boolean subscribed, busy;
    private Picker picker;
    private String pickerKey = "";
    private static final String PICKER = "protect_lock_picker";
    private static final Set<String> COVER_CLASSES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList("gate", "garage", "door", "shutter")));
    static final String PICKER_TEMPLATE = "{% set n = namespace(rows=[], covers=[]) %}{% set allowed = ['gate', 'garage', 'door', 'shutter'] %}"
        + "{% for e in states.cover | sort(attribute='entity_id') %}{% if e.attributes.device_class in allowed %}{% set n.covers = n.covers + [e] %}{% endif %}{% endfor %}"
        + "{% set all = (states.lock | list) + n.covers %}{% for e in (all | sort(attribute='entity_id'))[:64] %}"
        + "{% set n.rows = n.rows + [{'id': e.entity_id, 'name': e.name[:80]}] %}{% endfor %}{{ n.rows | to_json }}";
    HaLocks(PluginHost host, Listener listener) { this.host = host; this.listener = listener; }
    static boolean valid(String id) { return id != null && id.length() <= 255 && id.matches("(lock|cover)\\.[a-z0-9_]+"); }
    static String known(Object snapshot) { return known(snapshot, ""); }
    static String known(Object snapshot, String entity) {
        if (!(snapshot instanceof Map)) return "";
        Map<?, ?> m = (Map<?, ?>) snapshot;
        if (!"available".equals(m.get("status"))) return "";
        String id = Objects.toString(m.get("entityId"), Objects.toString(m.get("entity_id"), entity));
        Object value = m.get("state");
        if (id.startsWith("cover.")) {
            if (!coverAllowed(m)) return "";
            return "closed".equals(value) ? "locked" : "open".equals(value) ? "unlocked" : "";
        }
        return "locked".equals(value) ? "locked" : "unlocked".equals(value) ? "unlocked" : "";
    }
    private static boolean coverAllowed(Map<?, ?> snapshot) {
        Object attributes = snapshot.get("attributes");
        return attributes instanceof Map && COVER_CLASSES.contains(Objects.toString(((Map<?, ?>) attributes).get("device_class"), ""));
    }
    static String service(String state) { return service(state, ""); }
    static String service(String state, String entity) {
        if (entity != null && entity.startsWith("cover.")) return "locked".equals(state) ? "open_cover" : "unlocked".equals(state) ? "close_cover" : "";
        return "locked".equals(state) ? "unlock" : "unlocked".equals(state) ? "lock" : "";
    }
    synchronized void select(String id) {
        revision++; eventRevision++; busy = false; state = "";
        if (host != null && subscribed) try { host.unsubscribe("ha.entity." + entity); } catch (RuntimeException ignored) {}
        subscribed = false; entity = valid(id) ? id : ""; publish();
        if (host != null && !entity.isEmpty()) try { host.subscribe("ha.entity." + entity); subscribed = true; }
        catch (RuntimeException ignored) { listener.error("HA gate/door status is unavailable on this kiosk"); }
    }
    private void publish() { listener.changed(state, busy); }
    synchronized void refresh() { publish(); }
    synchronized void event(String name, Map<String, Object> payload) {
        if (host == null) return;
        if (!entity.isEmpty() && name.equals("ks.ha.entity." + entity)) {
            String next = known(payload, entity); eventRevision++;
            if (!next.equals(state) || next.isEmpty()) busy = false;
            state = next; publish();
        }
        if (name.equals("ks.ha.subscription." + pickerKey) && picker != null) {
            if ("event".equals(payload.get("type"))) {
                Object event = payload.get("event");
                try {
                    Object result = event instanceof Map ? ((Map<?, ?>) event).get("result") : null;
                    JSONArray rows;
                    if (result instanceof String) rows = new JSONArray((String) result);
                    else if (result instanceof Collection) rows = new JSONArray((Collection<?>) result);
                    else throw new IllegalArgumentException("Unsupported lock list");
                    List<Choice> choices = new ArrayList<>(); Set<String> ids = new HashSet<>();
                    for (int i = 0; i < Math.min(rows.length(), 64); i++) {
                        JSONObject row = rows.getJSONObject(i); String id = row.optString("id", "");
                        if (valid(id) && ids.add(id)) choices.add(new Choice(id, DisplayText.singleLine(row.optString("name", id), 80)));
                    }
                    picker.result(Collections.unmodifiableList(choices), "");
                } catch (Exception ignored) { picker.result(Collections.emptyList(), "Could not read HA lock/gate list"); }
            } else if (!"resubscribed".equals(payload.get("type"))) picker.result(Collections.emptyList(), "HA lock/gate picker disconnected or unavailable");
        }
    }
    synchronized void openPicker(Picker callback) {
        closePicker(); picker = callback;
        final int token = pickerRevision;
        pickerKey = PICKER + "_" + token;
        if (host == null) { callback.result(Collections.emptyList(), "Home Assistant is unavailable"); return; }
        try {
            Map<String, Object> message = new HashMap<>(); message.put("type", "render_template"); message.put("template", PICKER_TEMPLATE);
            host.haSubscribe(pickerKey, message, (ok, data, error) -> {
                synchronized (HaLocks.this) { if (!ok && host != null && token == pickerRevision && picker != null)
                    picker.result(Collections.emptyList(), "Cannot load locks and gates — check this kiosk's HA connection and permissions"); }
            });
        } catch (RuntimeException ignored) { callback.result(Collections.emptyList(), "HA lock/gate picker is not supported by this kiosk"); }
    }
    synchronized void closePicker() {
        pickerRevision++; Picker old = picker; picker = null; String key = pickerKey; pickerKey = "";
        if (old != null && host != null) try { host.haUnsubscribe(key); } catch (RuntimeException ignored) {}
    }
    /** Resolve a saved entity's friendly name for display; no raw ID is ever returned as a label. */
    synchronized void resolveName(String id, Consumer<String> callback) {
        final int token = ++nameRevision;
        if (host == null || !valid(id)) { callback.accept(""); return; }
        try {
            host.executeCommand("getHaEntityState", Collections.singletonMap("entityId", id), (ok, data, error) -> {
                synchronized (HaLocks.this) { if (host == null || token != nameRevision) return; }
                callback.accept(ok ? friendly(data, id) : "");
            });
        } catch (RuntimeException ignored) { callback.accept(""); }
    }
    static String friendly(Object snapshot, String id) {
        if (!(snapshot instanceof Map)) return "";
        Object attributes = ((Map<?, ?>) snapshot).get("attributes");
        if (!(attributes instanceof Map)) return "";
        Map<?, ?> a = (Map<?, ?>) attributes;
        String name = Objects.toString(a.get("friendly_name"), "").trim();
        if (name.isEmpty()) name = Objects.toString(a.get("name"), "").trim();
        if (name.isEmpty() || name.equals(id)) return "";
        return DisplayText.singleLine(name, 80);
    }
    synchronized void cancelAction() { revision++; busy = false; publish(); }
    synchronized void toggle() {
        if (host == null || entity.isEmpty() || state.isEmpty() || busy) return;
        busy = true; publish(); final int token = revision; final String id = entity, expected = state;
        final long before = eventRevision;
        try {
            host.executeCommand("getHaEntityState", Collections.singletonMap("entityId", id), (ok, data, error) -> {
                synchronized (HaLocks.this) {
                    if (host == null || token != revision) return;
                    // Do not invert a newly changed control or trust an old snapshot.
                    if (!ok || !expected.equals(known(data, id)) || before != eventRevision || !expected.equals(state)) {
                        busy = false; if (!ok || known(data, id).isEmpty()) state = ""; publish();
                        listener.error("Status changed or is unavailable; no command sent"); return;
                    }
                    Map<String, Object> message = new HashMap<>(); message.put("type", "call_service"); message.put("domain", id.substring(0, id.indexOf('.'))); message.put("service", service(expected, id));
                    message.put("target", Collections.singletonMap("entity_id", id));
                    try { host.haCall(message, (sent, result, failure) -> {
                        synchronized (HaLocks.this) {
                            if (host == null || token != revision) return;
                            if (!sent) { busy = false; state = ""; publish(); listener.error("Control command failed or outcome is unconfirmed; check Home Assistant. Not retried."); }
                            // Success is not a confirmed state: wait for the subscription.
                        }
                    }); } catch (RuntimeException ignored) { fail("Control is unavailable; check Home Assistant"); }
                }
            });
        } catch (RuntimeException ignored) { fail("Cannot verify status; no command sent"); }
    }
    private void fail(String message) { busy = false; state = ""; publish(); listener.error(message); }
    // Host access is already revoked at plugin stop.
    synchronized void stop() { revision++; pickerRevision++; nameRevision++; picker = null; host = null; state = ""; busy = false; }
}
