package io.github.soloong.litehandler.sample;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.soloong.litehandler.LightHandler;
import io.github.soloong.litehandler.LiteFD;
import io.github.soloong.litehandler.ShareHandlerThread;

/** Runs against the sample's actual AAR on an Android device or emulator. */
public final class LeakRegressionInstrumentation extends Instrumentation {
    private static final int TIMEOUT_SECONDS = 15;
    private static final int WORKER_MESSAGE = 100;
    private static final int SHARED_MESSAGE = 200;
    private static final long PAGE_DELAY_MS = 2_000;

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }

    @Override
    public void onStart() {
        Bundle result = new Bundle();
        try {
            delayedWorkKeepsHandlerAlive();
            result.putString("delayed_delivery", "PASS");
            closedPagesAreCollected();
            result.putString("closed_activity_collection", "PASS");
            if (Build.VERSION.SDK_INT >= 21) {
                result.putString("litefd", verifyFdDemo());
            }
            result.putString("stream", "\nLiteHandler regressions passed.\n");
            finish(Activity.RESULT_OK, result);
        } catch (Throwable failure) {
            StringWriter trace = new StringWriter();
            failure.printStackTrace(new PrintWriter(trace));
            result.putString("stream", "\n" + trace);
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private static String verifyFdDemo() throws java.io.IOException {
        FdDemo demo = new FdDemo();
        LiteFD.Diff started = LiteFD.diff(demo.baseline, demo.running);
        LiteFD.Diff leaked = LiteFD.diff(demo.baseline, demo.afterExit);
        LiteFD.Diff released = LiteFD.diff(demo.afterExit, demo.cleaned);
        LiteFD.Diff end = LiteFD.diff(demo.baseline, demo.cleaned);
        check(started.candidates.containsKey(demo.normalId), "Missed plain HandlerThread");
        check(started.candidates.containsKey(demo.retainedId), "Missed tracked HandlerThread");
        check(!leaked.candidates.containsKey(demo.normalId), "Reported stopped thread");
        LiteFD.ThreadInfo candidate = leaked.candidates.get(demo.retainedId);
        check(candidate != null && candidate.name.equals("Demo-Retained"), "Missing retained thread");
        check(!candidate.creationStack.isEmpty()
                && candidate.creationStack.get(0).getClassName().equals(FdDemo.class.getName()),
                "Missing creation site");
        check(Integer.valueOf(2).equals(started.byType.get("eventpoll")), "Expected two new epoll FDs");
        check(Integer.valueOf(1).equals(leaked.byType.get("eventpoll")), "Expected one remaining epoll FD");
        check(Integer.valueOf(-1).equals(released.byType.get("eventpoll")), "Missed closed epoll FD");
        check(!end.byType.containsKey("eventpoll") && !end.candidates.containsKey(demo.retainedId),
                "Demo left a worker or epoll FD behind");
        return "PASS\n" + demo.report();
    }

    private void delayedWorkKeepsHandlerAlive() throws InterruptedException {
        ShareHandlerThread worker = new ShareHandlerThread("delayed-delivery-test");
        worker.start();
        LightHandler sibling = worker.createHandler();
        try {
            CountDownLatch delivered = new CountDownLatch(1);
            WeakReference<LightHandler> reference = scheduleWithoutRetainingHandler(worker, delivered);
            Runtime.getRuntime().gc();
            await(delivered, "Delayed message did not execute");
            drain(worker, sibling);
            awaitCollected(reference, "Idle handler stayed reachable on a live worker");
        } finally {
            sibling.close();
            stop(worker);
        }
    }

    private static WeakReference<LightHandler> scheduleWithoutRetainingHandler(
            ShareHandlerThread worker, CountDownLatch delivered) {
        LightHandler handler = worker.createHandler(message -> {
            delivered.countDown();
            return true;
        });
        check(handler.sendEmptyMessageDelayed(WORKER_MESSAGE, 600), "Delayed submission was rejected");
        return new WeakReference<>(handler);
    }

    private void closedPagesAreCollected() throws InterruptedException {
        ShareHandlerThread worker = new ShareHandlerThread("closed-activity-test");
        worker.start();
        LightHandler sibling = worker.createHandler();
        CountDownLatch blockerStarted = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        AtomicInteger unexpectedCalls = new AtomicInteger();
        List<WeakReference<Activity>> pages = new ArrayList<>();
        try {
            check(sibling.post(() -> {
                blockerStarted.countDown();
                try {
                    await(releaseBlocker, "Test did not release the worker");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }), "Worker blocker was rejected");
            await(blockerStarted, "Worker blocker did not start");
            for (int page = 0; page < 3; page++) {
                pages.add(openAndClosePage(worker, unexpectedCalls));
            }
            releaseBlocker.countDown();
            CountDownLatch delayElapsed = new CountDownLatch(1);
            check(sibling.postDelayed(delayElapsed::countDown, PAGE_DELAY_MS), "Live handler was rejected");
            await(delayElapsed, "Closing a page stopped its sibling handler");
            check(unexpectedCalls.get() == 0, "A closed handler dispatched a callback");
            drain(worker, sibling);
            for (WeakReference<Activity> page : pages) {
                awaitCollected(page, "Destroyed Activity stayed reachable on a live worker");
            }
        } finally {
            releaseBlocker.countDown();
            sibling.close();
            stop(worker);
        }
    }

    private WeakReference<Activity> openAndClosePage(ShareHandlerThread worker, AtomicInteger unexpectedCalls)
            throws InterruptedException {
        Intent intent = new Intent(getTargetContext(), LeakProbeActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Activity page = startActivitySync(intent);
        LightHandler handler = worker.createHandler(message -> {
            check(!page.isDestroyed(), "Destroyed Activity received a message");
            unexpectedCalls.incrementAndGet();
            return true;
        });
        Handler sharedTarget = handler.obtainMessage().getTarget();

        try {
            check(handler.sendEmptyMessageDelayed(SHARED_MESSAGE, PAGE_DELAY_MS), "Shared submission was rejected");
            check(handler.sendEmptyMessage(WORKER_MESSAGE), "Worker submission was rejected");
            CountDownLatch transferred = new CountDownLatch(1);
            new Handler(ShareHandlerThread.real().getLooper()).post(transferred::countDown);
            await(transferred, "Shared scheduling did not transfer the immediate message");
            check(sharedTarget.hasMessages(SHARED_MESSAGE), "Delayed message was not in the shared queue");
            check(worker.hasMessage(handler, WORKER_MESSAGE, null), "Immediate message was not in the worker queue");

            handler.close();
            handler.close();
            check(!handler.sendEmptyMessage(WORKER_MESSAGE), "Closed handler accepted a message");
            check(!handler.postAtFrontOfQueue(() -> unexpectedCalls.incrementAndGet()),
                    "Closed handler accepted a queue-front Runnable");
            handler.obtainMessage(SHARED_MESSAGE).sendToTarget();
            check(!sharedTarget.hasMessages(SHARED_MESSAGE), "Shared queue retained or accepted closed work");
            check(!worker.hasMessage(handler, WORKER_MESSAGE, null), "Worker queue retained closed work");
        } finally {
            handler.close();
            runOnMainSync(page::finish);
            waitForIdleSync();
        }

        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (!page.isDestroyed() && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(25);
        }
        check(page.isDestroyed(), "Sample Activity did not reach onDestroy");
        return new WeakReference<>(page);
    }

    private static void drain(ShareHandlerThread worker, LightHandler handler) throws InterruptedException {
        CountDownLatch drained = new CountDownLatch(1);
        check(handler.post(drained::countDown), "Worker rejected a drain marker");
        await(drained, "Worker stopped processing");
        check(worker.getThread().isAlive(), "Worker exited before the collection check");
    }

    private static void stop(ShareHandlerThread worker) throws InterruptedException {
        worker.quit();
        worker.getThread().join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        check(!worker.getThread().isAlive(), "Worker did not stop");
    }

    private static void await(CountDownLatch latch, String failure) throws InterruptedException {
        check(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), failure);
    }

    private static void awaitCollected(WeakReference<?> reference, String failure) {
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (reference.get() != null && SystemClock.uptimeMillis() < deadline) {
            Runtime.getRuntime().gc();
            SystemClock.sleep(50);
        }
        check(reference.get() == null, failure);
    }

    private static void check(boolean condition, String failure) {
        if (!condition) {
            throw new AssertionError(failure);
        }
    }
}
