package android.os;

import java.util.HashMap;
import java.util.Map;

public final class Bundle {
    private final Map<String, Object> map = new HashMap<>();

    public void putInt(String k, int v) { map.put(k, v); }
    public void putString(String k, String v) { map.put(k, v); }
    public void putBoolean(String k, boolean v) { map.put(k, v); }

    public int getInt(String k, int def) {
        Object v = map.get(k);
        return v instanceof Integer ? (Integer) v : def;
    }

    public String getString(String k, String def) {
        Object v = map.get(k);
        return v instanceof String ? (String) v : def;
    }

    public boolean getBoolean(String k, boolean def) {
        Object v = map.get(k);
        return v instanceof Boolean ? (Boolean) v : def;
    }
}
