package io.github.local.esimh4probe;

/** 供测试包 com.android.phone 读取包内私有 ThreadLocal 旁路标记的桥接助手。 */
public final class ModemSimTypeGuardHelper {
    private ModemSimTypeGuardHelper() {}

    public static Boolean isBypassActive() {
        return ModemSimTypeGuard.isBypassActive();
    }
}
