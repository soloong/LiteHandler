package io.github.soloong.litehandler.sample;

import android.os.HandlerThread;
import android.os.SystemClock;

import java.io.IOException;
import java.util.Map;

import io.github.soloong.litehandler.LiteFD;

/** Run off the main thread. Both workers are always stopped, including on probe failure. */
final class FdDemo {
    final LiteFD.Snapshot baseline;
    final LiteFD.Snapshot running;
    final LiteFD.Snapshot afterExit;
    final LiteFD.Snapshot cleaned;
    final long normalId;
    final long retainedId;

    FdDemo() throws IOException {
        baseline = LiteFD.snapshot();
        HandlerThread normal = new HandlerThread("Demo-Normal");
        HandlerThread retained = LiteFD.newHandlerThread("Demo-Retained");
        normalId = normal.getId();
        retainedId = retained.getId();
        try {
            normal.start();
            retained.start();
            if (normal.getLooper() == null || retained.getLooper() == null) {
                throw new IllegalStateException("HandlerThread failed to start");
            }
            running = LiteFD.snapshot();
            stop(normal);
            // Simulate an owner forgetting to shut down one of its two threads.
            SystemClock.sleep(500);
            afterExit = LiteFD.snapshot();
        } finally {
            try {
                stop(normal);
            } finally {
                stop(retained);
            }
        }
        cleaned = LiteFD.snapshot();
    }

    private static void stop(HandlerThread thread) {
        if (!thread.isAlive()) return;
        thread.quitSafely();
        try {
            thread.join(3000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
        if (thread.isAlive()) throw new IllegalStateException(thread.getName() + " did not exit");
    }

    String report() {
        StringBuilder out = new StringBuilder("LiteFD · 进程 FD 总数\n");
        out.append("基线 ").append(baseline.descriptors.size())
                .append(" → 两线程运行 ").append(running.descriptors.size())
                .append("\n退出一个 ").append(afterExit.descriptors.size())
                .append(" → 全部退出 ").append(cleaned.descriptors.size());
        LiteFD.Diff diff = LiteFD.diff(baseline, afterExit);
        out.append("\n\n场景结束 500 ms 后，FD 净变化 ").append(diff.netChange)
                .append("\n分类变化 ").append(diff.byType);
        for (Map.Entry<Integer, String> entry : diff.opened.entrySet()) {
            out.append("\n+ ").append(entry.getKey()).append("  ").append(entry.getValue());
        }
        out.append("\n\n新增且仍存活的 HandlerThread");
        for (LiteFD.ThreadInfo thread : diff.candidates.values()) {
            out.append("\n").append(thread.name).append(" #").append(thread.id);
            if (thread.creationStack.isEmpty()) {
                out.append("（未记录创建栈）");
            } else {
                StackTraceElement origin = thread.creationStack.get(0);
                out.append("\n创建位置 ").append(origin.getFileName()).append(':').append(origin.getLineNumber());
            }
        }
        LiteFD.Diff finalDiff = LiteFD.diff(baseline, cleaned);
        out.append("\n\n清理后 FD 净变化 ").append(finalDiff.netChange)
                .append("，新增存活线程 ").append(finalDiff.candidates.size());
        return out.toString();
    }
}
