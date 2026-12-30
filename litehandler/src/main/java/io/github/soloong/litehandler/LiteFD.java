package io.github.soloong.litehandler;

import android.annotation.TargetApi;
import android.os.Build;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.WeakHashMap;

/** On-demand process diagnostics. Take snapshots on a background thread. */
public final class LiteFD {
    private static final Map<HandlerThread, List<StackTraceElement>> origins =
            Collections.synchronizedMap(new WeakHashMap<>());

    private LiteFD() {}

    /** Returns an unstarted thread with its creation stack recorded. */
    public static HandlerThread newHandlerThread(String name) {
        HandlerThread thread = new HandlerThread(name);
        StackTraceElement[] frames = new Throwable().getStackTrace();
        origins.put(thread, Collections.unmodifiableList(Arrays.asList(frames).subList(1, frames.length)));
        return thread;
    }

    public static final class ThreadInfo {
        public final long id;
        public final String name;
        public final List<StackTraceElement> creationStack;
        public final List<StackTraceElement> currentStack;

        private ThreadInfo(HandlerThread thread, StackTraceElement[] stack) {
            id = thread.getId();
            name = thread.getName();
            List<StackTraceElement> origin = origins.get(thread);
            creationStack = origin == null ? Collections.emptyList() : origin;
            currentStack = Collections.unmodifiableList(Arrays.asList(stack));
        }
    }

    public static final class Snapshot {
        public final long uptimeMillis;
        public final Map<Integer, String> descriptors;
        public final Map<String, Integer> counts;
        public final Map<Long, ThreadInfo> threads;

        private Snapshot(Map<Integer, String> descriptors, Map<Long, ThreadInfo> threads) {
            uptimeMillis = SystemClock.uptimeMillis();
            this.descriptors = Collections.unmodifiableMap(descriptors);
            this.threads = Collections.unmodifiableMap(threads);
            Map<String, Integer> types = new TreeMap<>();
            for (String target : descriptors.values()) {
                increment(types, typeOf(target), 1);
            }
            counts = Collections.unmodifiableMap(types);
        }
    }

    /** A descriptor whose symlink target changed appears on both sides of the diff. */
    public static final class Diff {
        public final int netChange;
        public final Map<Integer, String> opened;
        public final Map<Integer, String> closed;
        public final Map<String, Integer> byType;
        /** New live HandlerThreads. Check again after the owner's shutdown grace period. */
        public final Map<Long, ThreadInfo> candidates;

        private Diff(Snapshot before, Snapshot after) {
            netChange = after.descriptors.size() - before.descriptors.size();
            opened = changes(after.descriptors, before.descriptors);
            closed = changes(before.descriptors, after.descriptors);
            Map<String, Integer> delta = new TreeMap<>();
            for (String target : opened.values()) increment(delta, typeOf(target), 1);
            for (String target : closed.values()) increment(delta, typeOf(target), -1);
            byType = Collections.unmodifiableMap(delta);
            Map<Long, ThreadInfo> added = new TreeMap<>(after.threads);
            added.keySet().removeAll(before.threads.keySet());
            candidates = Collections.unmodifiableMap(added);
        }

        private static Map<Integer, String> changes(Map<Integer, String> from, Map<Integer, String> other) {
            Map<Integer, String> result = new TreeMap<>();
            for (Map.Entry<Integer, String> entry : from.entrySet()) {
                if (!entry.getValue().equals(other.get(entry.getKey()))) {
                    result.put(entry.getKey(), entry.getValue());
                }
            }
            return Collections.unmodifiableMap(result);
        }
    }

    public static Diff diff(Snapshot before, Snapshot after) {
        return new Diff(before, after);
    }

    public static Snapshot snapshot() throws IOException {
        if (Build.VERSION.SDK_INT < 21) {
            throw new UnsupportedOperationException("LiteFD snapshots require Android API 21+");
        }
        Map<Long, ThreadInfo> threads = new TreeMap<>();
        for (Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
            Thread thread = entry.getKey();
            if (thread instanceof HandlerThread && thread.isAlive()) {
                threads.put(thread.getId(), new ThreadInfo((HandlerThread) thread, entry.getValue()));
            }
        }
        return new Snapshot(Api21.readDescriptors(), threads);
    }

    @TargetApi(21)
    private static final class Api21 {
        static Map<Integer, String> readDescriptors() throws IOException {
            File directory = new File("/proc/self/fd");
            String[] names = directory.list();
            if (names == null) throw new IOException("Cannot enumerate " + directory);
            Map<Integer, String> result = new TreeMap<>();
            for (String name : names) {
                try {
                    result.put(Integer.parseInt(name), Os.readlink(new File(directory, name).getPath()));
                } catch (ErrnoException error) {
                    // The directory FD itself closes after list(), as can other transient FDs.
                    if (error.errno != OsConstants.ENOENT) throw new IOException(error);
                }
            }
            return result;
        }
    }

    private static String typeOf(String target) {
        if (target.startsWith("anon_inode:")) {
            return target.substring("anon_inode:".length()).replace("[", "").replace("]", "");
        }
        if (target.startsWith("pipe:")) return "pipe";
        if (target.startsWith("socket:")) return "socket";
        if (target.startsWith("/dev/ashmem")) return "ashmem";
        if (target.startsWith("/memfd:") || target.startsWith("memfd:")) return "memfd";
        return target.startsWith("/") ? "file" : "other";
    }

    private static void increment(Map<String, Integer> counts, String key, int delta) {
        Integer old = counts.get(key);
        int value = (old == null ? 0 : old) + delta;
        if (value == 0) counts.remove(key);
        else counts.put(key, value);
    }
}
