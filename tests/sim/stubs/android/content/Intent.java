package android.content;

import java.util.HashMap;
import java.util.Map;

public class Intent {
    private final String action;
    private final Map<String, Object> extras = new HashMap<>();

    public Intent(String action) {
        this.action = action;
    }

    public String getAction() { return action; }

    public Intent putExtra(String key, int value) {
        extras.put(key, value);
        return this;
    }

    public int getIntExtra(String key, int def) {
        Object v = extras.get(key);
        return v instanceof Integer ? (Integer) v : def;
    }
}
