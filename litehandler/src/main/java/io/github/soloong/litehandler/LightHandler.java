package io.github.soloong.litehandler;

import android.os.Build;
import android.os.Handler;
import android.os.Message;
import android.os.MessageQueue;
import android.os.SystemClock;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

public class LightHandler {

    private final Handler handler;
    private final Handler.Callback callback;
    final ShareHandlerThread worker;
    // Guarded by worker.queueLock.
    private boolean closed;
    private Field mMessageQueueField;
    private Method hasMessagesMethod;

    public LightHandler(Handler handler, Handler.Callback callback, ShareHandlerThread fakeLooper, String name) {
        this.handler = handler;
        this.callback = callback;
        this.worker = fakeLooper;
        if (handler instanceof InternalHandler) {
            ((InternalHandler) handler).bind(this);
        }
    }

    /**
     * Rejects further submissions and removes this handler's pending work from both queues.
     * A callback already admitted for execution can finish.
     */
    public final void close() {
        synchronized (worker.queueLock) {
            if (closed) {
                return;
            }
            closed = true;
            removeCallbacksAndMessages(null);
        }
    }

    boolean isClosed() {
        return closed;
    }

    public final boolean sendMessage(Message msg) {
        return enqueueAtTime(msg, SystemClock.uptimeMillis());
    }

    public final boolean sendMessageDelayed(Message msg, long delayMillis) {
        return enqueueAtTime(msg, SystemClock.uptimeMillis() + Math.max(0, delayMillis));
    }

    public final boolean sendMessageAtFrontOfQueue(Message msg) {
        synchronized (worker.queueLock) {
            return !closed && handler.sendMessageAtFrontOfQueue(msg);
        }
    }

    private boolean enqueueAtTime(Message msg, long uptimeMillis) {
        synchronized (worker.queueLock) {
            return !closed && handler.sendMessageAtTime(msg, uptimeMillis);
        }
    }

    public final boolean sendEmptyMessage(int what) {
        return sendEmptyMessageDelayed(what, 0);
    }

    public final boolean sendEmptyMessageDelayed(int what, long delayMillis) {
        Message msg = Message.obtain();
        msg.what = what;
        return sendMessageDelayed(msg, delayMillis);
    }

    public final boolean sendEmptyMessageAtTime(int what, long uptimeMillis) {
        Message msg = Message.obtain();
        msg.what = what;
        return enqueueAtTime(msg, uptimeMillis);
    }

    public boolean sendMessageAtTime(Message msg, long uptimeMillis) {
        return enqueueAtTime(msg, uptimeMillis);
    }

    // obtain方法

    public final Message obtainMessage() {
        return Message.obtain(this.handler);
    }

    public final Message obtainMessage(int what) {
        return Message.obtain(this.handler, what);
    }

    public final Message obtainMessage(int what, Object obj) {
        return Message.obtain(this.handler, what, obj);
    }

    public final Message obtainMessage(int what, int arg1, int arg2) {
        return Message.obtain(this.handler, what, arg1, arg2);
    }

    public final Message obtainMessage(int what, int arg1, int arg2, Object obj) {
        return Message.obtain(this.handler, what, arg1, arg2, obj);
    }

    //runable方法
    private Message getPostMessage(Runnable r) {
        return getPostMessage(r, null);
    }

    private Message getPostMessage(Runnable r, Object token) {
        Message m = Message.obtain(this.handler, r);
        m.setTarget(null);
        m.obj = token;
        return m;
    }

    public final boolean post(Runnable r) {
        return sendMessageDelayed(getPostMessage(r), 0);
    }

    public final boolean postAtFrontOfQueue(Runnable r) {
        return sendMessageAtFrontOfQueue(getPostMessage(r));
    }

    public final boolean postAtTime(Runnable r, long uptimeMillis) {
        return sendMessageAtTime(getPostMessage(r), uptimeMillis);
    }

    public final boolean postAtTime(
            Runnable r, Object token, long uptimeMillis) {
        return sendMessageAtTime(getPostMessage(r, token), uptimeMillis);
    }

    public final boolean postDelayed(Runnable r, long delayMillis) {
        return sendMessageDelayed(getPostMessage(r), delayMillis);
    }

    public final boolean postDelayed(
            Runnable r, Object token, long delayMillis) {
        return sendMessageDelayed(getPostMessage(r, token), delayMillis);
    }

    //remove类方法

    /**
     * Remove any pending posts of messages with code 'what' that are in the
     * message queue.
     */
    public final void removeMessages(int what) {
        removeMessages(what, null);
    }

    /**
     * Remove any pending posts of messages with code 'what' and whose obj is
     * 'object' that are in the message queue.  If <var>object</var> is null,
     * all messages will be removed.
     */
    public final void removeMessages(int what, Object object) {
        this.handler.removeMessages(what, object);
        worker.removeMessages(this, what, object);
    }


    public final void removeCallbacksAndMessages(Object token) {
        this.handler.removeCallbacksAndMessages(token);
        worker.removeCallbacksAndMessages(this, token);
    }

    public final boolean hasMessages(int what) {
        return hasMessages(what, null);
    }

    public final boolean hasMessages(int what, Object object) {
        return this.handler.hasMessages(what, object) || worker.hasMessage(this, what, object);
    }

    public final boolean hasCallbacks(Runnable r) {
        if (worker.hasCallback(this, r, null)) {
            return true;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return this.handler.hasCallbacks(r);
        }
        MessageQueue queue = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            queue = this.handler.getLooper().getQueue();
        } else {
            try {
                if (mMessageQueueField == null) {
                    mMessageQueueField = Handler.class.getDeclaredField("mQueue");
                }
                mMessageQueueField.setAccessible(true);
                queue = (MessageQueue) mMessageQueueField.get(this.handler);
            } catch (Throwable e) {
                e.printStackTrace();
            }
        }
        if (queue == null) {
            return false;
        }
        try {
            if (hasMessagesMethod == null) {
                hasMessagesMethod = MessageQueue.class.getDeclaredMethod("hasMessages", Handler.class, Runnable.class, Object.class);
            }
            hasMessagesMethod.setAccessible(true);
            hasMessagesMethod.invoke(this.handler, r, null);
        } catch (Throwable e) {
            e.printStackTrace();
        }
        return false;
    }


    /**
     * Remove any pending posts of Runnable r that are in the message queue.
     */
    public final void removeCallbacks(Runnable r) {
        removeCallbacks(r, null);
    }

    public final void removeCallbacks(Runnable r, Object token) {
        this.handler.removeCallbacks(r, token);
        worker.removeCallbacks(this, r, token);
    }

    public LightLooper getLooper() {
        return worker;
    }

    public void dispatchMessage(Message msg) {
        try {
            Runnable msgCallback = msg.getCallback();
            if(msgCallback != null){
                msgCallback.run();
                return;
            }
            Handler.Callback callback = getCallback();

            if (callback != null) {
                if (callback.handleMessage(msg)) {
                    return;
                }
            }
            msg.setTarget(null);
            handleMessage(msg, this);
        } catch (Throwable e) {
            e.printStackTrace();
            throw e;
        }
    }

    public void handleMessage(Message msg, LightHandler lightHandler) {

    }

    public Handler.Callback getCallback() {
        return callback;
    }
}
