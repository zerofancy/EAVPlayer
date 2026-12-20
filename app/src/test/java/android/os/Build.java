package android.os;

/**
 * JVM 单测专用桩：
 * Media3 1.11+ 的 ParsableByteArray.isRunningInTest() 会调用
 * Ascii.equalsIgnoreCase("robolectric", Build.FINGERPRINT)，在非 Robolectric
 * 的纯 JVM 单测中 android.jar 桩的 FINGERPRINT 为 null 会触发 NPE。
 */
public class Build {
    public static final String BOARD = "";
    public static final String BRAND = "";
    public static final String DEVICE = "jvm-test";
    public static final String FINGERPRINT = "jvm-test";
    public static final String HARDWARE = "";
    public static final String MANUFACTURER = "";
    public static final String MODEL = "jvm-test";
    public static final String PRODUCT = "";

    public static class VERSION {
        public static final String RELEASE = "14";
        public static final int SDK_INT = 34;
    }

    public static class VERSION_CODES {
        public static final int O = 26;
        public static final int P = 28;
        public static final int Q = 29;
        public static final int R = 30;
        public static final int S = 31;
        public static final int TIRAMISU = 33;
        public static final int UPSIDE_DOWN_CAKE = 34;
    }
}
