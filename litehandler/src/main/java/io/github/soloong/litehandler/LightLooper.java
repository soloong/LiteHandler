package io.github.soloong.litehandler;

public abstract class LightLooper {
    public abstract LightLooper getLooper();
    static final ThreadLocal<LightLooper> sThreadLocal = new ThreadLocal<LightLooper>();
    public static LightLooper myLooper() {
        return sThreadLocal.get();
    }

    void onPrepare() {
        sThreadLocal.set(this);
    }

    void onEnd() {
        sThreadLocal.set(null);
    }
}
