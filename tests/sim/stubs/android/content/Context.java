package android.content;

public class Context {
    public <T> T getSystemService(Class<T> serviceClass) { return null; }
    public void sendBroadcast(Intent intent) {}
    public Context getApplicationContext() { return this; }
}
