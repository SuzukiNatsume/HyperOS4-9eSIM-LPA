package android.os;

public final class Binder {
    public static long clearCallingIdentity() { return 0L; }
    public static void restoreCallingIdentity(long token) {}
}
