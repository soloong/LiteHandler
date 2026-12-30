package io.github.soloong.litehandler;

import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Message;
import android.os.Process;


import java.lang.reflect.Constructor;
import java.util.AbstractQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.LinkedTransferQueue;

public class ShareHandlerThread extends LightLooper implements Runnable, InternalHandler.SimpleCallback {
    final static HandlerThread realThreadHandler = new HandlerThread("realThreadHandler");

    static {
        realThreadHandler.start();
    }
    private final String threadName;
    Thread thread;
    private volatile boolean isStarted;

    private static final int MSG_QUIT = Integer.MAX_VALUE;
    final Object queueLock = new Object();
    private AbstractQueue<Message> queue;
    // Guarded by queueLock.
    private boolean stopping;
    private int tid;

    public ShareHandlerThread(String name) {
        this.threadName = "ShareThread#" + name;
    }
    public static HandlerThread real() {
        return realThreadHandler;
    }

    public void start() {
        synchronized (queueLock) {
            if (isStarted) {
                throw new IllegalThreadStateException();
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                queue = new LinkedTransferQueue<>();
            } else {
                queue = new LinkedBlockingQueue<>();
            }
            thread = new Thread(this, threadName);
            thread.start();
            isStarted = true;
        }
    }

    public LightHandler createHandlerFromClass(Class<? extends LightHandler> KlassLightHandler) {
        return createHandlerFromClass(KlassLightHandler, null);
    }

    public LightHandler createHandlerFromClass(Class<? extends LightHandler> KlassLightHandler, Handler.Callback callback) {
        try {
            Constructor<? extends LightHandler> constructor = KlassLightHandler.getDeclaredConstructor(Handler.class, Handler.Callback.class, ShareHandlerThread.class, String.class);
            Handler handler = new InternalHandler(realThreadHandler.getLooper(), this);
            return constructor.newInstance(handler, callback, this, threadName);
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
        LightHandler lightHandler = new LightHandler(new InternalHandler(realThreadHandler.getLooper(), shareHandlerThread), callback, shareHandlerThread, shareHandlerThread.threadName);
        return lightHandler;
    }

    public LightHandler createHandler() {
        return createHandler(null);
    }

    public LightHandler createHandler(Handler.Callback callback) {
        LightHandler lightHandler = new LightHandler(new InternalHandler(realThreadHandler.getLooper(), this), callback, this, threadName);
        return lightHandler;
    }

    public LightHandler createAsyncHandler() {
        return createAsyncHandler(null);
    }

    public LightHandler createAsyncHandler(Handler.Callback callback) {
        LightHandler lightHandler = new LightHandler(new InternalHandler(realThreadHandler.getLooper(), this, true), callback, this, threadName);
        return lightHandler;
    }

    @Override
    public void run() {
        onPrepare();
        tid = Process.myTid();
        try {
            while (true) {
                Message message = takeMessage();
                try {
                    if (message.what == MSG_QUIT) {
                        return;
                    }
                    LightHandler target;
                    synchronized (queueLock) {
                        target = getTarget(message);
                        if (target == null || target.isClosed()) {
                            continue;
                        }
                    }
                    target.dispatchMessage(message);
                } finally {
                    synchronized (queueLock) {
                        message.recycle();
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (queueLock) {
                stopping = true;
                clearQueue();
            }
            onEnd();
        }
    }

    private Message takeMessage() throws InterruptedException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            return ((LinkedTransferQueue<Message>) queue).take();
        }
        return ((LinkedBlockingQueue<Message>) queue).take();
    }

    @Override
    public void dispatchMessage(Message msg) {
        synchronized (queueLock) {
            LightHandler target = getTarget(msg);
            if (queue == null || stopping || target == null || target.isClosed()) {
                return;
            }
            Message copy = Message.obtain(msg);
            copy.setTarget(msg.getTarget());
            queue.offer(copy);
        }
    }

    public void quit() {
        requestQuit(false);
    }

    public void quitSafely() {
        requestQuit(true);
    }

    private void requestQuit(boolean drain) {
        synchronized (queueLock) {
            if (queue == null || stopping) {
                return;
            }
            stopping = true;
            if (!drain) {
                clearQueue();
            }
            Message marker = Message.obtain();
            marker.what = MSG_QUIT;
            queue.offer(marker);
        }
    }

    private void clearQueue() {
        Message message;
        while ((message = queue.poll()) != null) {
            message.recycle();
        }
    }

    public LightHandler getTarget(Message msg) {
        Handler target = msg.getTarget();
        if (target instanceof InternalHandler) {
            LightHandler handler = ((InternalHandler) target).getLightHandler();
            if (handler != null && handler.worker == this) {
                return handler;
            }
        }
        return null;
    }

    public boolean hasMessage(LightHandler handler, int what, Object object) {
        synchronized (queueLock) {
            if (queue == null) {
                return false;
            }
            for (Message message : queue) {
                if (message.what == what && message.obj == object && getTarget(message) == handler) {
                    return true;
                }
            }
            return false;
        }
    }

    public void removeCallbacksAndMessages(LightHandler handler, Object token) {
        synchronized (queueLock) {
            if (queue == null) {
                return;
            }
            for (Message message : queue) {
                if ((token == null || message.obj == token) && getTarget(message) == handler
                        && queue.remove(message)) {
                    message.recycle();
                }
            }
        }
    }

    public void removeMessages(LightHandler handler, int what, Object object) {
        synchronized (queueLock) {
            if (queue == null) {
                return;
            }
            for (Message message : queue) {
                if (message.what == what && (object == null || message.obj == object)
                        && getTarget(message) == handler && queue.remove(message)) {
                    message.recycle();
                }
            }
        }
    }

    public void removeCallbacks(LightHandler handler, Runnable callback, Object token) {
        synchronized (queueLock) {
            if (queue == null) {
                return;
            }
            for (Message message : queue) {
                if (message.getCallback() == callback && (token == null || message.obj == token)
                        && getTarget(message) == handler && queue.remove(message)) {
                    message.recycle();
                }
            }
        }
    }

    public boolean hasCallback(LightHandler handler, Runnable callback, Object token) {
        synchronized (queueLock) {
            if (queue == null) {
                return false;
            }
            for (Message message : queue) {
                if (message.getCallback() == callback && (token == null || message.obj == token)
                        && getTarget(message) == handler) {
                    return true;
                }
            }
            return false;
        }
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

    @Override
    public LightLooper getLooper() {
        if (isStarted) {
            return this;
        }
        return null;
    }
}
