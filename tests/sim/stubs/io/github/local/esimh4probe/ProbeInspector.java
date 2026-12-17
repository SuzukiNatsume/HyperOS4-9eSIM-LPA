package io.github.local.esimh4probe;

import java.util.HashMap;
import java.util.Map;

/** 仅用于纯 JVM 模拟测试的轻量 ProbeInspector 属性桩。 */
public final class ProbeInspector {
    public static final Map<String, String> PROPS = new HashMap<>();

    public static String getProp(String key, String def) {
        return PROPS.getOrDefault(key, def);
    }
}
