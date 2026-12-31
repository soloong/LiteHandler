# LiteHandler

English · [简体中文](README.zh-CN.md) · [MIT License](LICENSE) · [Maven Central · 0.2.0](https://central.sonatype.com/artifact/io.github.soloong/litehandler/0.2.0)

**Keep a dedicated thread for each Android worker while sharing one native message queue to reduce file descriptor (FD) overhead.**

## Why LiteHandler exists

Imagine a karaoke app with separate threads for playback, lyrics, and scoring. Each module needs to process its own tasks in order. If scoring takes 200 ms, playback commands and lyric updates should still be able to run.

A dedicated `HandlerThread` gives each module that independence. It also creates a `Looper` and a native `MessageQueue` for every thread. Android uses FDs to wait for messages and wake the queue. As more modules adopt this pattern, those queues draw on the same process-wide FD budget.

LiteHandler separates scheduling from execution. **One shared thread waits for messages to become due. Each module runs its callbacks on its own thread.** A slow scoring callback occupies the scoring thread while playback and lyrics can keep processing their own work.

### What changes with 20 workers?

| Resources for these workers | Android HandlerThread | LiteHandler |
| --- | ---: | ---: |
| Threads running application callbacks | 20 | 20 |
| Native MessageQueue instances | 20 | 1 |
| Additional scheduling threads | 0 | 1 |
| Java queues for worker execution | 0 | 20 |

For N workers, LiteHandler saves **N−1 native queues** at the cost of one extra thread and a Java queue per worker.

**With 20 workers on Android 11 and 15 emulators, LiteHandler cut the FD increase from 40 to 2, saving 38 FDs (95%).** On Android 5.0.2, it saved 57 FDs. All counts include the shared scheduler where applicable. [FD measurements](#fd-measurements)

## Quick start

Start with a group of app-owned `HandlerThread` instances that need independent serial execution, especially if profiling points to queue-related FD pressure.

### Maven Central

LiteHandler 0.2.0 supports API 17+ and includes `LightHandler.close()` and LiteFD diagnostics. LiteFD requires API 21+.

Check that `settings.gradle.kts` includes both repositories, then add the dependency to your app module.

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
```

```kotlin
// app/build.gradle.kts
dependencies {
    implementation("io.github.soloong:litehandler:0.2.0")
}
```

### Local AAR alternative

For offline use, [build the AAR](#build), copy `litehandler-release.aar` to `app/libs/` and replace the Maven dependency with the following.

```groovy
dependencies {
    implementation files('libs/litehandler-release.aar')
}
```

### Give each module its own worker

Replace each app-owned `HandlerThread` with a `ShareHandlerThread`. Create a `LightHandler` on each worker. The workers share scheduling automatically.

```java
import android.util.Log;
import io.github.soloong.litehandler.LightHandler;
import io.github.soloong.litehandler.ShareHandlerThread;

ShareHandlerThread playback = new ShareHandlerThread("playback");
ShareHandlerThread scoring = new ShareHandlerThread("scoring");
playback.start();
scoring.start();

LightHandler player = playback.createHandler();
LightHandler scorer = scoring.createHandler();

player.post(() -> Log.d("Playback", "Start track"));
scorer.post(() -> Log.d("Scoring", "Analyze vocal input"));
player.postDelayed(() -> Log.d("Playback", "Check position"), 500);
```

The playback commands run serially on the playback thread. Scoring runs on a separate thread and can overlap either command. Replace the log calls with your module’s work.

When a module shuts down, close its handler to cancel pending work. If the module also owns the worker, request its exit.

```java
player.close();
playback.quitSafely();

scorer.close();
scoring.quitSafely();
```

The sample built from this checkout calls `close()` when its Activity is destroyed. Its labels are in Chinese. The four buttons send `what=100`, post an immediate Runnable, schedule a three-second Runnable after requesting removal of the previous one, and cancel that delayed Runnable. The screen logs what happened and shows the execution thread. [Sample button handlers](sample/src/main/java/io/github/soloong/litehandler/sample/MainActivity.java#L37-L50)

## LiteFD diagnostics

On Android 5.0+ (API 21+), use the same AAR to compare process FDs and live HandlerThreads. Call the snapshot API off the UI thread.

```java
import io.github.soloong.litehandler.LiteFD;

LiteFD.Snapshot before = LiteFD.snapshot();
// Run the scenario and wait for teardown.
LiteFD.Diff diff = LiteFD.diff(before, LiteFD.snapshot());
```

After teardown, wait for expected shutdowns before taking the second snapshot. Inspect `diff.opened`, `diff.closed`, `diff.byType` and `diff.candidates`. Each new live HandlerThread has a current stack. Use `LiteFD.newHandlerThread(name)` in place of the constructor to capture its creation stack too, then call `start()` as usual. A new live thread is a lead, not proof of FD ownership. Reuse of an FD number with an identical target is invisible between snapshots. Tap LiteFD in the sample to compare a stopped worker with one deliberately kept alive for 500 ms. The demo cleans up both.

## How it works

```mermaid
sequenceDiagram
    participant S as Sender / LightHandler
    participant M as Shared scheduling / MessageQueue
    participant Q as Worker / Java queue
    participant W as Worker thread
    S->>M: Enqueue Message targeting InternalHandler
    Note over M: Wait until scheduled uptime
    M->>Q: Enqueue Message copy with the same target
    Q->>W: Follow InternalHandler’s direct reference to LightHandler
    W->>W: Dispatch if open, then recycle Message
```

1. The shared MessageQueue controls when each message becomes eligible.
2. InternalHandler holds a direct reference to its LightHandler. The original message and its worker copy keep the target alive until dispatch or removal. Treat `Message.obj` and mutable Bundle values as shared references. Use immutable or thread-safe payloads.
3. Each worker consumes its own queue serially. Keep application work on the worker side of the handoff.

[Design background](https://juejin.cn/post/7313242069099462706)

## Migration considerations

With a single worker, the native queue count stays at one and the extra scheduler adds overhead. For a small number of workers, measure whether the FD savings justify the extra thread and message handoff.

Keep the system types for APIs that require `android.os.Handler` or `android.os.Looper`. If you subclassed Handler, move your logic to a callback or override `handleMessage(Message, LightHandler)` in a LightHandler subclass. The fallback path clears the copied message’s target before invoking that method.

| Behavior | HandlerThread | LiteHandler |
| --- | --- | --- |
| Types used by callers | Android Handler and Looper | LightHandler and LightLooper |
| Queue-front calls | Insert into the thread's system queue | Insert at the front of shared scheduling, ahead of its pending messages. The worker queue keeps its order. |
| Query and removal | Operate on a single MessageQueue | Check the shared and worker queues separately. Treat results and removal as best effort during handoff. |
| Shutdown | Looper applies the shutdown policy to its own MessageQueue | `LightHandler.close()` cancels one handler’s pending work. Worker exit uses a separate marker. |

### Submission and cancellation

`sendMessage()` returning `true` means the internal Handler accepted the message into the shared queue. Execution can still be skipped if the handler closes or the worker stops before dispatch. Gate sends with application-owned lifecycle state. If you need execution confirmation, acknowledge the task from the worker.

A message can leave shared scheduling before it enters the worker queue. A query or removal can miss it in that interval. Removal cannot interrupt a running callback. For cancellation that must survive the handoff, have the callback check an application-owned cancellation flag before doing work.

On API 17–28, `hasCallbacks()` can find a Runnable already in the worker queue. When the Runnable is still in the shared queue, the lookup returns `false`. The reflection branch uses the Handler as the receiver for a MessageQueue method, omits the Handler argument, and discards the return value. Keep your own pending state for Runnable work when the result affects application behavior. For messages, `hasMessages(what)` is a best-effort lookup with the same handoff window. Its worker scan with no object argument matches messages whose `obj` is `null`. [Source](litehandler/src/main/java/io/github/soloong/litehandler/LightHandler.java#L175-L217)

### Handler close and worker shutdown

Call `handler.close()` when its owner is done. Repeated calls are safe. Closing rejects new submissions and removes this handler's pending work from both queues. A message caught in the handoff is skipped. A callback already admitted for execution can finish. Other handlers on the same worker keep running.

- `quit()` clears the worker's Java queue and enqueues an exit marker. A callback already running can finish.
- `quitSafely()` appends the exit marker. The worker normally runs tasks ahead of it. The worker stops accepting new handoffs when the quit request is made. Delayed work still in the shared queue stays there until the associated handler is closed, the work is removed, or it becomes due and is dropped.
- Close handlers whose owners are ending. Request worker exit only if you own the worker as well. To drain already transferred work, keep its handlers open through that drain, then close them to clear any remaining shared work. The worker exposes its underlying Thread through `getThread()` if you need to await termination.

Keep `Integer.MAX_VALUE` out of application `Message.what` values. The worker treats it as its exit marker.

Class initialization starts the static final `realThreadHandler` for the lifetime of the process, even if no worker is started. LiteHandler provides no supported way to stop, restart, or reconfigure it. Calling `quit()` or `quitSafely()` on the thread returned by `ShareHandlerThread.real()` can disable scheduling for every worker in the process.

## Common APIs

| API | Behavior |
| --- | --- |
| `ShareHandlerThread.start()` | Starts the worker and initializes the Java queue. |
| `createHandler(callback)` | Creates a LightHandler. Creation can precede `start()`. Start the worker before using the handler for queue operations. |
| `createAsyncHandler(callback)` | Attempts to mark shared scheduling messages asynchronous. See [reflection](#package-and-reflection). |
| `createHandlerFromClass(...)` | Reflectively constructs a LightHandler subclass, or returns `null` if construction fails. See [reflection](#package-and-reflection). |
| `sendMessage(...)` / `sendEmptyMessage(...)` / `post(...)` | Submit a Message or Runnable. See [submission](#submission-and-cancellation) for what the return value means. |
| `sendMessageDelayed(...)` / `postDelayed(...)` | Submit work with a relative delay in milliseconds. |
| `sendMessageAtTime(...)` / `postAtTime(...)` | Schedule against `SystemClock.uptimeMillis()`. |
| `hasMessages(...)` / `hasCallbacks(...)` | Query pending work. See [query limitations](#submission-and-cancellation). |
| `removeMessages(...)` / `removeCallbacks(...)` / `removeCallbacksAndMessages(token)` | Request removal of pending work. A `null` token in `removeCallbacksAndMessages` targets all pending work for that LightHandler. |
| `ShareHandlerThread.getLooper()` | Returns `null` before `start()`, then returns the worker as a LightLooper. `LightHandler.getLooper()` returns the associated worker directly. |
| `LightLooper.myLooper()` | Returns the LightLooper on the worker thread while its loop is active. Returns `null` on the main thread and other unrelated threads. |
| `LightHandler.close()` | Rejects submissions and clears this handler’s pending work. See [shutdown behavior](#handler-close-and-worker-shutdown). |
| `quit()` / `quitSafely()` | Request worker exit. See [shutdown behavior](#handler-close-and-worker-shutdown). |

## Known issues and verification

- **Owner lifecycle.** Queued work can retain callbacks and their captured objects until it runs or is removed. Close lifecycle-bound handlers when their owner is destroyed.
- **Worker failures.** An exception that escapes a callback can end the worker. The worker recycles the remaining message copies on exit. [Worker loop](litehandler/src/main/java/io/github/soloong/litehandler/ShareHandlerThread.java#L103-L144)

Previous checks recorded AAR assembly, a sample Debug build consuming the AAR, an R8 Release build, and inspection of classes in the AAR and Debug APK. The API 21 emulator regression verifies delayed delivery without an external handler reference. It also verifies that closing handlers on a live worker removes their work from both queues, lets destroyed Activities be collected, and leaves sibling handlers usable. Testing on more Android versions and measuring throughput and latency remain open. [Regression source](sample/src/androidTest/java/io/github/soloong/litehandler/sample/LeakRegressionInstrumentation.java)

### FD measurements

Each cell shows the process FD count before and after starting 20 workers, with the increase in parentheses. Savings compare the increases within each Android version.

| Android emulator | 20 HandlerThread | 20 ShareHandlerThread | FDs saved |
| --- | ---: | ---: | ---: |
| 15 (API 35) | 49 → 89 (+40) | 49 → 51 (+2) | **38** |
| 11 (API 30) | 31 → 71 (+40) | 31 → 33 (+2) | **38** |
| 5.0.2 (API 21) | 14 → 75 (+61) | 14 → 18 (+4) | **57** |

- **Android 11 and 15.** Each native queue added one `eventpoll` and one `eventfd`. Sharing one queue eliminated 19 of each, saving 38 FDs.
- **Android 5.0.2.** Each native queue added one `eventpoll` and two pipe endpoints. Sharing one queue saved 19 × 3 = 57 FDs. Both implementations also opened one socket.

We ran five paired trials on each ARM64 emulator, alternating which implementation ran first. Every run used a fresh `app_process` and the same probe compiled with the library source. All five trials agreed on each image. The 95% reduction applies to FDs added by worker startup. Process baselines vary by image.

The probe read `/proc/self/fd` before starting any workers, then posted one callback per worker. It sampled again 300 ms after all 20 callbacks had run and verified that every worker was alive. It counted only entries whose symlink targets could still be read, excluding the temporary directory descriptor used for enumeration.

## Package and reflection

The library uses `io.github.soloong.litehandler`. The package migration retained these three categories of reflection:

- InternalHandler looks up `Handler.mAsynchronous` and field modifier metadata. `createAsyncHandler()` uses reflection on every supported API level. On Android 9 and later, non-SDK restrictions can prevent applying the async flag, leaving normal synchronous scheduling.
- The pre-Q `hasCallbacks()` path looks up `MessageQueue.hasMessages` and, below API 23, `Handler.mQueue`. See [query limitations](#submission-and-cancellation).
- `createHandlerFromClass()` looks for an accessible constructor with parameters `(Handler, Handler.Callback, ShareHandlerThread, String)`. The AAR's `consumer-rules` preserve it for R8.

[Historical package migration evidence](docs/migration.md)

## Build

The repository uses JDK 11 for the recorded builds, Gradle 6.8.3, AGP 4.1.2, and Java 8 source compatibility. The library and sample both declare minSdk 17, compileSdk 29, and targetSdk 29.

Set `ANDROID_HOME` or `sdk.dir` in `local.properties`, and install Android SDK Platform 29. Build the AAR before building the sample, including after a clean. The sample consumes the AAR file directly.

```sh
git clone https://github.com/soloong/LiteHandler.git
cd LiteHandler
./gradlew :litehandler:assembleRelease
./gradlew :sample:assembleDebug :sample:assembleRelease
```

- AAR: `litehandler/build/outputs/aar/litehandler-release.aar`
- Debug APK: `sample/build/outputs/apk/debug/sample-debug.apk`
- Release APK: `sample/build/outputs/apk/release/sample-release.apk` (R8 enabled, debug-signed for local testing)

```sh
adb install -r sample/build/outputs/apk/debug/sample-debug.apk
adb shell am start -n io.github.soloong.litehandler.sample/.MainActivity
```

To run the leak regression on a single connected emulator or device:

```sh
./gradlew :sample:assembleDebugAndroidTest
adb install -r sample/build/outputs/apk/debug/sample-debug.apk
adb install -r sample/build/outputs/apk/androidTest/debug/sample-debug-androidTest.apk
adb shell am instrument -w -r io.github.soloong.litehandler.sample.test/io.github.soloong.litehandler.sample.LeakRegressionInstrumentation
```

Look for `delayed_delivery=PASS` and `closed_activity_collection=PASS`.

## Project structure

- [litehandler/](litehandler/) contains the four core classes and consumer R8 rules.
- [sample/](sample/) is the application that consumes the assembled AAR.
- [scripts/build-sample.sh](scripts/build-sample.sh) builds the AAR and then the sample.
- [docs/](docs/) contains the package migration record and source diff.

## Feedback

Report issues with the Android version, device, library version, steps, and expected and observed results. For timing issues, include a link to a minimal reproduction. [GitHub Issues](https://github.com/soloong/LiteHandler/issues)
