# LiteHandler

**Replace business HandlerThreads with ShareHandlerThread to reduce MessageQueue creation and FD allocations.**

LiteHandler is an Android HandlerThread replacement for business message processing. Replace multiple `HandlerThread` instances with `ShareHandlerThread` so they share one system message queue while retaining independent execution threads, reducing FD pressure caused by many MessageQueues.

[中文](README.md) | English

[GitHub](https://github.com/soloong/LiteHandler) · [Design article, Chinese](https://juejin.cn/post/7313242069099462706) · [MIT](LICENSE)

**Android 4.2 / API 17+** · [Download AAR and sample APK](https://github.com/soloong/LiteHandler/releases/latest)

Use LiteHandler in long-running Android TV, set-top box or mobile apps where many business HandlerThreads are contributing to FD pressure. Migrate one module at a time and reuse the shared scheduling queue.

## Contents

- [Motivation](#motivation)
- [How it works](#how-it-works)
- [Features and use cases](#features-and-use-cases)
- [Migrating from HandlerThread](#migrating-from-handlerthread)
- [Quick start](#quick-start)
- [API overview](#api-overview)
- [Differences from HandlerThread](#differences-from-handlerthread)
- [Packages and reflection](#packages-and-reflection)
- [Building and running](#building-and-running)
- [Verification and current limitations](#verification-and-current-limitations)
- [Repository layout](#repository-layout)
- [Contributing and license](#contributing-and-license)

## Motivation

**LiteHandler addresses a specific problem: creating many business HandlerThreads also creates many MessageQueues, increasing related file-descriptor allocations.**

A system `HandlerThread` prepares its own `Looper` and native `MessageQueue`. The native queue's event-waiting and wake-up mechanisms use file descriptors. When business modules create separate HandlerThreads, this resource usage grows with the number of queues.

Replace those business HandlerThreads with `ShareHandlerThread`:

1. Each instance retains an independent ordinary Java worker thread for serial business execution.
2. All instances share one real `HandlerThread`, including its `Looper` and `MessageQueue`.
3. Due messages are forwarded to the destination worker's Java queue for execution.

**N business HandlerThreads originally require N native MessageQueues. After replacement, they share one native MessageQueue, reducing duplicate allocations of the associated FDs.**

| Resources for the N replaced business workers | HandlerThread approach | ShareHandlerThread approach |
| --- | --- | --- |
| Native Looper / MessageQueue | N sets, one for each HandlerThread | One set owned by the shared scheduling thread |
| Business execution threads | N HandlerThreads | N ordinary Java Threads |
| Additional scheduler thread | None | One shared HandlerThread |
| Business execution queues | Separate system MessageQueues | Separate Java queues |
| MessageQueue-related FDs | Allocated by each native queue | Concentrated in the shared native queue |

For example, replacing ten business HandlerThreads with ten ShareHandlerThreads reduces this part of native message-queue creation from ten sets to one, avoiding the other nine queues and their associated queue FDs. The table counts only resources introduced by the replaced business workers, excluding the main thread and unrelated library queues. Exact FD counts per queue depend on the Android implementation.

See the design article: [Android HandlerThread FD optimization](https://juejin.cn/post/7313242069099462706).

## How it works

```mermaid
flowchart TD
    A[LightHandler A] --> S[Shared HandlerThread / Looper / MessageQueue]
    B[LightHandler B] --> S
    S --> IA[InternalHandler A]
    S --> IB[InternalHandler B]
    IA --> QA[Worker A Java queue]
    IB --> QB[Worker B Java queue]
    QA --> TA[Worker A executes work]
    QB --> TB[Worker B executes work]
```

Current implementation:

1. `LightHandler` attaches an internal routing identifier and sends through its associated `InternalHandler`.
2. `InternalHandler` uses the shared scheduling Looper and system queue for timing and dispatch.
3. A due message is copied using `Message.obtain(msg)` into the destination worker's Java queue.
4. The worker takes it, resolves the target `LightHandler`, and executes its Runnable, Callback, or `handleMessage()`.
5. After normal dispatch, the worker recycles the message copy.

One consumer thread processes a worker's tasks. Different workers execute on different threads, but still share the upstream scheduling path. Keep expensive business work off that shared scheduler.

The resource saving comes from **sharing the native MessageQueue**: each worker has a Java execution queue without its own native Looper / MessageQueue. Business work still executes on separate threads while fewer native queues and associated FDs are created.

## Features and use cases

- **Fewer MessageQueues and FDs:** replace business HandlerThreads with ShareHandlerThread and share the native message queue.
- **Independent execution:** each worker has its own thread and Java execution queue.
- **Handler-like API:** messages, delays, Runnables, queries, and removals.
- **Direct AAR integration:** ordinary package names and no external runtime library dependencies.
- **Reviewable extraction:** original hashes, reflection lookup counts, and a package-migration diff.
- **Consumer sample:** depends on the actual AAR file and includes an R8-enabled build variant.

Use it for applications with multiple business `HandlerThread` instances that need independent serial execution, particularly when many native message queues are putting pressure on the FD budget.

If all work can run on one thread, a shared system `HandlerThread` may be simpler. Evaluate executors or coroutines when flexible parallelism, cancellation, or structured lifecycle management is the primary need.

## Migrating from HandlerThread

A business component may currently create a thread and handler like this:

```java
import android.os.Handler;
import android.os.HandlerThread;

HandlerThread worker = new HandlerThread("business-worker");
worker.start();
Handler handler = new Handler(worker.getLooper(), message -> {
    // Process business messages serially.
    return true;
});
handler.sendEmptyMessage(100);
```

Replace them with `ShareHandlerThread` and `LightHandler`:

```java
import io.github.soloong.litehandler.LightHandler;
import io.github.soloong.litehandler.ShareHandlerThread;

ShareHandlerThread worker = new ShareHandlerThread("business-worker");
worker.start();
LightHandler handler = worker.createHandler(message -> {
    // Still executes serially on this worker's independent thread.
    return true;
});
handler.sendEmptyMessage(100);
```

The message-sending and business-handling style stays familiar. Timing moves to the shared MessageQueue, while execution stays on the independent worker. Examples below cover `post()`, delayed messages, and removal.

`LightHandler` and `LightLooper` are library types. Framework or third-party APIs that require a system `Handler` / `Looper` still need those types. The replacement targets message threads managed by your own business components. See [Differences from HandlerThread](#differences-from-handlerthread) for semantic details.

## Quick start

### 1. Get the AAR

Download the AAR from Releases or build it from source.

```sh
git clone https://github.com/soloong/LiteHandler.git
cd LiteHandler
./gradlew :litehandler:assembleRelease
```

Output: `litehandler/build/outputs/aar/litehandler-release.aar`.

No Maven Central / JitPack coordinate or predetermined GitHub Release download is published by this project yet. Build the artifact from source.

### 2. Add it to an app

Copy the AAR into your app module's `libs/` directory and add to its Groovy `build.gradle`:

```groovy
dependencies {
    implementation files('libs/litehandler-release.aar')
}
```

No special bootclasspath, custom framework android.jar, or post-compilation relocation is required. Building still requires the standard Android SDK.

### 3. Create a worker and handler

```java
import io.github.soloong.litehandler.LightHandler;
import io.github.soloong.litehandler.ShareHandlerThread;

ShareHandlerThread worker = new ShareHandlerThread("audio-worker");
worker.start();

LightHandler handler = worker.createHandler(message -> {
    // Runs on the worker thread. Switch to the main thread for UI updates.
    switch (message.what) {
        case 100:
            // Handle the business message.
            return true;
        default:
            return false;
    }
});

handler.sendEmptyMessage(100);
handler.post(() -> {
    // Also runs on this worker.
});
```

### 4. Delays and removal

```java
Runnable task = () -> {
    // Delayed work.
};
handler.postDelayed(task, 3_000);
handler.removeCallbacks(task);

handler.sendEmptyMessageDelayed(200, 1_000);
handler.removeMessages(200);
```

Use the corresponding Runnable instance for removal. Messages move between scheduling and execution queues; cancellation race boundaries remain untested. This does not promise to cancel a running task.

### 5. Lifecycle cleanup

```java
handler.removeCallbacksAndMessages(null);
worker.quitSafely();
```

This requests pending-work removal and worker exit, not a complete stop/wait/reclamation protocol. There is no `join()` or general `close()` API. The global scheduling thread has a separate lifetime from each worker; do not arbitrarily stop `ShareHandlerThread.real()`.

## API overview

| API | Purpose |
| --- | --- |
| `ShareHandlerThread.start()` | Create and start the worker thread |
| `createHandler(callback)` | Create a worker's `LightHandler` |
| `createAsyncHandler(callback)` | Async-marked variant; still uses existing internal reflection |
| `createHandlerFromClass(...)` | Reflectively construct a subclass; consumer R8 rules are included |
| `sendMessage(...)` / `sendEmptyMessage(...)` | Send a message |
| `sendMessageDelayed(...)` / `sendMessageAtTime(...)` | Delayed or uptime-based scheduling |
| `post(...)` / `postDelayed(...)` | Submit a Runnable |
| `removeMessages(...)` / `removeCallbacks(...)` | Remove pending work for the corresponding target |
| `removeCallbacksAndMessages(token)` | Remove by token; `null` selects all pending work for that handler |
| `hasMessages(...)` / `hasCallbacks(...)` | Query pending work; the older-platform callback branch needs fixes |
| `getLooper()` / `LightLooper.myLooper()` | Get the library's logical Looper object |
| `quit()` / `quitSafely()` | Submit an exit instruction to the worker queue |

`sendMessageAtTime()` and `postAtTime()` use the `SystemClock.uptimeMillis()` time domain, not Unix timestamps. `obtainMessage(...).sendToTarget()` uses the associated internal Handler path; do not arbitrarily transfer these messages between framework Handlers.

## Differences from HandlerThread

| Dimension | System HandlerThread | Current LiteHandler implementation |
| --- | --- | --- |
| Scheduling queue | A Looper / MessageQueue for each HandlerThread | One static shared scheduling Looper; Java queues for workers |
| Business execution | Runs on that HandlerThread | Runs on the destination worker's ordinary Java thread |
| Returned Looper | `android.os.Looper` | `LightLooper`; incompatible with APIs requiring a framework Looper |
| Framework integration | Works with APIs accepting system Handler / Looper | `LightHandler` is not a Handler subclass and is not a direct substitute |
| Front-of-queue operations | Affect its system queue | Affect shared scheduling, not messages already transferred to a worker |
| Safe shutdown | Defined system queue behavior | An exit marker enters the Java queue; not assumed equivalent |
| Compatibility and maturity | Public Android API | Extracted implementation with internal reflection and unverified edges |

Currently `quitSafely()` appends a worker exit marker after its existing execution queue. It does not drain every delayed message still waiting in the shared scheduler. A successful send return is also not proof of execution, particularly after worker exit. Validate application behavior rather than treating this version as a fully equivalent replacement.

## Packages and reflection

The four core classes moved from `android.os` to `io.github.soloong.litehandler`, with imports for public Android types. Method bodies are unchanged. Class names remain `LightHandler`, `LightLooper`, `InternalHandler`, and `ShareHandlerThread`.

Existing reflection remains:

- `InternalHandler` accesses `Handler.mAsynchronous` and field modifier metadata.
- Older-platform `LightHandler` branches inspect `Handler.mQueue` and `MessageQueue.hasMessages`.
- `ShareHandlerThread.createHandlerFromClass()` looks up a constructor.

Relocation added none of these calls and does not solve non-SDK restrictions. The old string in `LightHandler.KEY` is an internal Bundle key and does not affect class loading.

See the [migration record](docs/migration.md) and [per-file diff](docs/package-migration.diff). The detailed migration record is currently in Chinese.

## Building and running

Verified environment: JDK 11, Gradle 6.8.3, AGP 4.1.2, Android SDK 29, Java 8 language level, minSdk 17. These existing tool versions were selected to isolate the extraction, not as a recommendation for a new toolchain.

Configure `ANDROID_HOME` or `sdk.dir` in a local `local.properties` and install SDK Platform 29. Set a compatible Gradle JDK in Android Studio; recent Studio versions may flag the older AGP. The initial Wrapper and dependency downloads require network access.

```sh
# Run sequentially: build the AAR before the consumer.
./gradlew :litehandler:assembleRelease
./gradlew :sample:assembleDebug :sample:assembleRelease
```

Alternatively:

```sh
# Uses locally installed Gradle by default.
bash scripts/build-sample.sh
# Use the Wrapper instead.
GRADLE_CMD=./gradlew bash scripts/build-sample.sh
```

The sample uses `implementation files(...)` rather than a project dependency. Build the AAR first after a clean checkout or clean; a missing local artifact is not generated automatically.

Artifacts:

- `litehandler/build/outputs/aar/litehandler-release.aar`
- `sample/build/outputs/apk/debug/sample-debug.apk`
- `sample/build/outputs/apk/release/sample-release.apk`

Sample Release enables R8 and uses a debug signing key for local verification, not production distribution.

```sh
adb install -r sample/build/outputs/apk/debug/sample-debug.apk
adb shell am start -n io.github.soloong.litehandler.sample/.MainActivity
```

The sample displays message, immediate Runnable, delayed Runnable, and removal operations with execution-thread names. Lifecycle changes should be checked with navigation away, queued work, and exceptional paths.

## Verification and current limitations

Completed: AAR build, direct-AAR Debug consumer build, R8 Release consumer build, new-package checks in the AAR and Debug APK, and verification that the extraction added no reflection lookups.

The N-to-one native MessageQueue structure can be verified directly in the code. Runtime acceptance work includes before/after device FD measurements, throughput/latency, concurrency stress, leak checks, and system compatibility. Measure exact FD savings on the target Android implementation.

Existing implementation issues still need work:

- Invocation receiver, arguments, and return handling in the older-platform `hasCallbacks()` reflection branch.
- Millisecond-generated handler-name collisions.
- Cross-thread `WeakHashMap` access, `finalize()` cleanup, and exception paths.
- Start, repeated quit, sends after exit, and forwarding during shutdown.
- Races among querying, removing, and transferring across the two queues.
- Async marking and non-SDK API compatibility.

Evaluate FDs on the same device under the same workload using process `/proc/self/fd` counts and resource types. Account for sampling overhead, system implementation, and unrelated resources. Successful builds are not runtime acceptance tests.

## Repository layout

```text
LiteHandler/
├── litehandler/                    Android Library
│   ├── src/main/java/io/github/soloong/litehandler/
│   │   ├── LightHandler.java       Message and Runnable API
│   │   ├── LightLooper.java        Logical Looper identity
│   │   ├── InternalHandler.java    Framework-message forwarding
│   │   └── ShareHandlerThread.java Worker and execution queue
│   └── consumer-rules.pro         Reflective constructor rules
├── sample/                         Direct AAR consumer
├── scripts/build-sample.sh         Two-stage build script
├── docs/                           Migration record and source diff
├── README.md / README.en.md        Chinese / English documentation
└── LICENSE                         MIT
```

## Contributing and license

Report cases through [Issues](https://github.com/soloong/LiteHandler/issues), including Android version, device, build version, operation timing, and expected/actual behavior. Changes to scheduling, cancellation, or shutdown semantics should include tests that reproduce the relevant race boundaries.

Design reference: [Android HandlerThread FD optimization](https://juejin.cn/post/7313242069099462706). This repository follows the currently extracted source; historical snippets in the article should not overwrite it directly.

Licensed under the [MIT License](LICENSE). Retain the copyright and permission notice when distributing copies.
