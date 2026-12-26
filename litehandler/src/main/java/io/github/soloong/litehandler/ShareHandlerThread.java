package io.github.soloong.litehandler;

import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Message;
import android.os.Process;
import android.os.SystemClock;

import android.text.TextUtils;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.util.AbstractQueue;
import java.util.Iterator;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.LinkedTransferQueue;

public class ShareHandlerThread extends LightLooper implements Runnable, InternalHandler.SimpleCallback {
    final static HandlerThread realThreadHandler = new HandlerThread("realThreadHandler");

    static {
        realThreadHandler.start();
    }
    private final Map<String, WeakReference<LightHandler>> lightHandlerMaps = new ConcurrentHashMap<String, WeakReference<LightHandler>>();
    // 防止消息执行之前 LightHandler 被提前回收
    private final WeakHashMap<Handler, LightHandler> recycleMonitor = new WeakHashMap<>();
    private final String threadName;
    Thread thread = null;
    private volatile boolean isQuited = false;
    private volatile boolean isStarted = false;

    private static final int MSG_QUIT = Integer.MAX_VALUE;
    private AbstractQueue<Message> queue = null;
    //带名称的锁
    private final Object nameLock = "queueLock";
    private int tid;
    private volatile boolean isPrepared = false;

    public ShareHandlerThread(String name) {
        this.threadName = "ShareThread#" + name;
    }
    public static HandlerThread real() {
        return realThreadHandler;
    }

    public void start() {
        if (isStarted) {
            throw new IllegalThreadStateException();
        }
        if (this.queue == null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                this.queue = new LinkedTransferQueue<>();
            } else {
                this.queue = new LinkedBlockingQueue<>();
            }
        }
        try {
            thread = new Thread(this, this.threadName);
            thread.start();
            isStarted = true;
        } catch (Throwable e) {
            e.printStackTrace();
            throw new RuntimeException(e);
        }

    }

    public LightHandler createHandlerFromClass(Class<? extends LightHandler> KlassLightHandler) {
        return createHandlerFromClass(KlassLightHandler, null);
    }

    public LightHandler createHandlerFromClass(Class<? extends LightHandler> KlassLightHandler, Handler.Callback callback) {
        try {
            Constructor<? extends LightHandler> constructor = KlassLightHandler.getDeclaredConstructor(Handler.class, Handler.Callback.class, ShareHandlerThread.class, String.class);
            Handler handler = new InternalHandler(realThreadHandler.getLooper(), this);
            return constructor.newInstance(handler, callback, this, generateHandlerName());
        } catch (NoSuchMethodException e) {
            e.printStackTrace();
        } catch (Throwable e) {
            e.printStackTrace();
        }
        return null;
    }

    public static LightHandler newHandler(LightLooper looper) {
        return newHandler(looper,null);
    }
    public static LightHandler newHandler(LightLooper looper, Handler.Callback callback) {
        if (!(looper instanceof ShareHandlerThread)) {
            return null;
        }
        ShareHandlerThread shareHandlerThread = (ShareHandlerThread) looper;
        LightHandler lightHandler = new LightHandler(new InternalHandler(realThreadHandler.getLooper(), shareHandlerThread), callback, shareHandlerThread, shareHandlerThread.generateHandlerName());
        return lightHandler;
    }

    public LightHandler createHandler() {
        return createHandler(null);
    }

    public LightHandler createHandler(Handler.Callback callback) {
        LightHandler lightHandler = new LightHandler(new InternalHandler(realThreadHandler.getLooper(), this), callback, this, generateHandlerName());
        return lightHandler;
    }

    private String generateHandlerName() {
        return threadName + "#" + SystemClock.uptimeMillis();
    }

    public LightHandler createAsyncHandler() {
        return createAsyncHandler(null);
    }

    public LightHandler createAsyncHandler(Handler.Callback callback) {
        LightHandler lightHandler = new LightHandler(new InternalHandler(realThreadHandler.getLooper(), this, true), callback, this, generateHandlerName());
        return lightHandler;
    }

    @Override
    public void run() {
        isPrepared = true;
        onPrepare();
        tid = Process.myTid();
        while (!isQuited) {
            Message msg = takeMessage();
            if (msg == null) {
                continue;
            }
            if (msg.what == MSG_QUIT) {
                isQuited = true;
                msg.recycle();
                break;
            }
            doHandleMessage(msg);
            msg.recycle();
        }
        onEnd();
    }

    private Message takeMessage() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && (queue instanceof LinkedTransferQueue)) {
                return ((LinkedTransferQueue<Message>) queue).take();
            } else if (queue instanceof LinkedBlockingQueue) {
                return ((LinkedBlockingQueue<Message>) queue).take();
            }
        } catch (Throwable e) {
            e.printStackTrace();
        }
        return null;
    }

    private void doHandleMessage(Message msg) {
        LightHandler lightHandler = getTarget(msg);
        if (lightHandler == null) {
            return;
        }
        lightHandler.dispatchMessage(msg);
    }

    @Override
    public void dispatchMessage(Message msg) {
        Message copyMessage = Message.obtain(msg);
        queue.offer(copyMessage);
        //这里返回true，不要和共享looper关联
    }

    public void addLightHandler(String handlerName, LightHandler lightHandler) {
        lightHandlerMaps.put(handlerName, new WeakReference<>(lightHandler));
    }

    //不安全退出
    public void quit() {
        Message message = Message.obtain();
        message.what = MSG_QUIT;
        synchronized (nameLock) {
            queue.clear();
            queue.offer(message);
        }
    }

    //安全退出
    public void quitSafely() {
        Message message = Message.obtain();
        message.what = MSG_QUIT;
        synchronized (nameLock) {
            queue.offer(message);
        }
    }

    public LightHandler getTarget(Message msg) {
        Bundle data = msg.peekData();
        if (data == null) {
            return null;
        }
        if (data.isEmpty()) {
            return null;
        }
        String keyName = (String) data.get(LightHandler.KEY);
        if (TextUtils.isEmpty(keyName)) {
            return null;
        }
        WeakReference<LightHandler> reference = lightHandlerMaps.get(keyName);
        if (reference == null) {
            return null;
        }
        return reference.get();
    }

    //判断是否有消息
    public boolean hasMessage(LightHandler lightHandler, int what, Object object) {
        synchronized (nameLock) {
            Iterator<Message> iterator = queue.iterator();
            while (iterator.hasNext()) {
                Message next = iterator.next();
                if (next.what != what || next.obj != object) {
                    continue;
                }
                LightHandler target = getTarget(next);
                if (target != lightHandler) {
                    continue;
                }
                return true;
            }
        }
        return false;
    }

    //移除消息
    public void removeCallbacksAndMessages(LightHandler lightHandler, Object token) {
        synchronized (nameLock) {
            Iterator<Message> iterator = queue.iterator();
            while (iterator.hasNext()) {
                Message next = iterator.next();
                if ((next.obj == token || token == null) && getTarget(next) == lightHandler) {
                    iterator.remove();
                }
            }
        }
    }

    // 移除消息
    public void removeMessages(LightHandler lightHandler, int what, Object object) {
        synchronized (nameLock) {
            Iterator<Message> iterator = queue.iterator();
            while (iterator.hasNext()) {
                Message next = iterator.next();
                if (next.what == what && (next.obj == object || object == null) && getTarget(next) == lightHandler) {
                    iterator.remove();
                }
            }
        }
    }

    //删除callback，要删除的callback无需做保护， == 比较的是hashcode
    public void removeCallbacks(LightHandler lightHandler, Runnable callback, Object token) {

        synchronized (nameLock) {
            Iterator<Message> iterator = queue.iterator();
            while (iterator.hasNext()) {
                Message next = iterator.next();
                if (next.getCallback() == callback && (next.obj == token || token == null) && getTarget(next) == lightHandler) {
                    iterator.remove();
                }
            }
        }
    }

    //查询callback
    public boolean hasCallback(LightHandler lightHandler, Runnable callback, Object o) {
        synchronized (nameLock) {
            Iterator<Message> iterator = queue.iterator();
            while (iterator.hasNext()) {
                Message next = iterator.next();
                if (next.getCallback() == callback && (next.obj == o || o == null) && getTarget(next) == lightHandler) {
                    return true;
                }
            }
        }
        return false;
    }

    public int getTid() {
        return tid;
    }

    public long getThreadId() {
        return thread == null ? -1 : thread.getId();
    }

    public Thread getThread() {
        return thread;
    }

    //移除LightHandler
    public void removeLightHandler(String key) {
        lightHandlerMaps.remove(key);
    }

    public void addMonitor(Handler handler, LightHandler lightHandler) {
        recycleMonitor.put(handler, lightHandler);
    }

    @Override
    public LightLooper getLooper() {
        if (isStarted) {
            return this;
        }
        return null;
    }
}
