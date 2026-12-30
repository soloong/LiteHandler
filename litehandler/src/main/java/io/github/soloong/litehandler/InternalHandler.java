package io.github.soloong.litehandler;

import android.os.Handler;
import android.os.Looper;
import android.os.Message;


import android.annotation.SuppressLint;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

public class InternalHandler extends Handler {
    private final SimpleCallback callback;
    private volatile LightHandler target;

    void bind(LightHandler target) {
        this.target = target;
    }

    LightHandler getLightHandler() {
        return target;
    }

    @Override
    public boolean sendMessageAtTime(Message msg, long uptimeMillis) {
        LightHandler handler = target;
        if (handler == null) {
            return super.sendMessageAtTime(msg, uptimeMillis);
        }
        synchronized (handler.worker.queueLock) {
            return !handler.isClosed() && super.sendMessageAtTime(msg, uptimeMillis);
        }
    }

    public InternalHandler(Looper looper, SimpleCallback callback) {
        this(looper, callback, false);
    }

    public InternalHandler(Looper looper, SimpleCallback callback, boolean isAsync) {
        super(looper);
        this.callback = callback;
        this.setAsynchronous(isAsync);
    }

    private void setAsynchronous(boolean isAsync) {
        try {
            if(!isAsync) return;
            @SuppressLint("SoonBlockedPrivateApi")
            Field mAsynchronousField = Handler.class.getDeclaredField("mAsynchronous");
            changeFinalValue(this, mAsynchronousField, isAsync, true);
        } catch (NoSuchFieldException e) {
            e.printStackTrace();
        }
    }


    public static void changeFinalValue(Object object, Field field, Object newValue, boolean isSafeThread) {

        try {
            if (!field.isAccessible()) {
                field.setAccessible(true);
            }
            // 如果field为private,则需要使用该方法使其可被访问
            Field modifersField = null;
            try {
                modifersField = Field.class.getDeclaredField("modifiers");
            } catch (Throwable e) {
            }
            try {
                modifersField = Field.class.getDeclaredField("accessFlags");
            } catch (Throwable e) {
            }

            if(modifersField == null){
                return;
            }

            modifersField.setAccessible(true);

            int modifiers = field.getModifiers();
            if (Modifier.isFinal(modifiers)) {
                // 把指定的field中的final修饰符去掉
                modifersField.setInt(field, modifiers & ~Modifier.FINAL);
            }

            field.set(object, newValue); // 为指定field设置新值
            if (isSafeThread) {  //如果要考虑线程安全，建议还原
                if (Modifier.isFinal(modifiers)) {
                    modifersField.setInt(field, modifiers | Modifier.FINAL);
                }
            }
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }


    @Override
    public void dispatchMessage(Message msg) {
        if(callback != null) {
            callback.dispatchMessage(msg);
        }
    }

    public interface SimpleCallback {
         void dispatchMessage(Message msg);
    }
}
