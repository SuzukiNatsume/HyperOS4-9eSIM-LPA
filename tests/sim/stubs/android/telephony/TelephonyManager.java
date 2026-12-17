package android.telephony;

public class TelephonyManager {
    public static final int SIM_STATE_UNKNOWN = 0;
    public static final int SIM_STATE_ABSENT = 1;
    public static final int SIM_STATE_READY = 5;
    public static final int SIM_STATE_NOT_READY = 6;
    public static final int SIM_STATE_LOADED = 10;

    public int getSimState(int slotIndex) {
        return SIM_STATE_UNKNOWN;
    }
}
