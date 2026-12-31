# Keep JNI bridge methods and NativeCallback interface for libtesmaps_wt.so
-keep class com.tesmaps.net.WebTransportBridge {
    native <methods>;
}
-keep interface com.tesmaps.net.WebTransportBridge$NativeCallback {
    *;
}
-keep class * implements com.tesmaps.net.WebTransportBridge$NativeCallback {
    public void onClientConnected(java.lang.String);
    public void onClientDisconnected(java.lang.String);
    public void onControlMessage(byte[]);
    public void onTouchEvent(byte[]);
    public void onServerError(java.lang.String);
    public void onVideoDelivered(int);
}
