# LiteHandler

简体中文 · [English](README.md) · [MIT 许可证](LICENSE) · [Maven Central · 0.2.0](https://central.sonatype.com/artifact/io.github.soloong/litehandler/0.2.0)

**让每个业务模块保留独立的串行执行线程，共用一套原生消息队列，减少文件描述符（FD）开销。**

## 为什么要做 LiteHandler

在一款 K 歌应用里，播放、歌词和评分各有自己的线程。每个模块都要按顺序处理自己的任务。假设一次评分计算要花 200 毫秒，播放指令和歌词更新也应该能在这段时间里继续执行。

给每个模块分配一个 `HandlerThread` 就能做到这一点。代价是每个线程都会创建自己的 `Looper` 和原生 `MessageQueue`。Android 需要用 FD 来等待消息和唤醒队列。随着模块增多，这些队列会占用越来越多的进程 FD 配额。

LiteHandler 把消息调度和业务执行分开。**一条共享线程负责等消息到期，各模块在自己的线程上执行回调。** 评分计算耗时再长，也只占用评分线程。播放和歌词线程仍能继续处理各自的任务。

### 以 20 个业务线程为例

| 这组业务使用的资源 | Android HandlerThread | LiteHandler |
| --- | ---: | ---: |
| 执行业务回调的线程 | 20 | 20 |
| 原生 MessageQueue | 20 | 1 |
| 额外的调度线程 | 0 | 1 |
| 供业务线程执行任务的 Java 队列 | 0 | 20 |

替换 N 个 `HandlerThread`，可以**少建 N−1 套原生队列**。代价是多一条共享调度线程，每个业务线程还需要一条 Java 队列。

**在 Android 11 和 15 模拟器上，保留 20 个独立业务线程，新增 FD 从 40 个降到 2 个，节省 38 个（95%）。** 在 Android 5.0.2 模拟器上，节省了 57 个 FD。LiteHandler 的数据已计入共享调度线程。[FD 实测明细](#fd-实测明细)

## 快速接入

可以先从一组由应用自行管理、需要各自串行执行的 `HandlerThread` 开始。排查 FD 压力时，如果发现原生消息队列占用了较多 FD，这组线程就值得优先评估。

### Maven Central

LiteHandler 0.2.0 支持 API 17 起的设备，包含 `LightHandler.close()` 和 LiteFD 诊断工具。LiteFD 需要 API 21 或更高版本。

确认 `settings.gradle.kts` 的依赖仓库包含 `google()` 和 `mavenCentral()`，再将依赖添加到应用模块。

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

### 可选方式：本地 AAR

如需离线接入，请[构建 AAR](#构建)，把 `litehandler-release.aar` 放到 `app/libs/`，用下面的依赖替换 Maven Central 依赖。

```groovy
dependencies {
    implementation files('libs/litehandler-release.aar')
}
```

### 为每个模块创建独立的 worker

将各模块自己管理的 `HandlerThread` 换成 `ShareHandlerThread`，再分别创建 `LightHandler`。这些 worker 会自动共用调度线程。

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

两条播放指令在播放线程上串行执行。评分任务在另一条线程上执行，可以和播放指令同时运行。接入时将日志调用替换成各模块的业务逻辑。

模块结束时，调用 `close()` 取消该 handler 的待处理任务。如果模块也负责管理 worker，再请求 worker 退出。

```java
player.close();
playback.quitSafely();

scorer.close();
scoring.quitSafely();
```

从当前源码构建的示例会在 Activity 销毁时调用 `close()`。界面有四个按钮，分别发送 `what=100`、立即提交 Runnable、请求移除上一次延时任务后重新安排三秒延时，以及取消延时任务。界面会显示操作结果和任务执行线程。[示例按钮代码](sample/src/main/java/io/github/soloong/litehandler/sample/MainActivity.java#L37-L50)

## LiteFD 诊断

Android 5.0（API 21）及以上可直接用同一个 AAR 对比进程 FD 和存活的 HandlerThread。请在后台线程采样。

```java
import io.github.soloong.litehandler.LiteFD;

LiteFD.Snapshot before = LiteFD.snapshot();
// Run the scenario and wait for teardown.
LiteFD.Diff diff = LiteFD.diff(before, LiteFD.snapshot());
```

场景结束后，给线程留出正常退出时间，再采集第二份快照。`diff.opened` 和 `diff.closed` 给出新增和消失的 FD 及目标，`diff.byType` 给出分类净变化。`diff.candidates` 列出新增且仍存活的 HandlerThread 和当前堆栈。用 `LiteFD.newHandlerThread(name)` 创建线程，再照常调用 `start()`，还能记录创建栈。候选线程仅供排查，快照无法确定 FD 归属，也无法识别编号和目标都相同的 FD 复用。在示例中点击 LiteFD 按钮，即可对比正常退出和多存活 500 毫秒的线程。演示结束后会清理两个线程。

## 工作原理

```mermaid
sequenceDiagram
    participant S as 发送方 / LightHandler
    participant M as 共享调度 / MessageQueue
    participant Q as Worker / Java 队列
    participant W as Worker 线程
    S->>M: 提交以 InternalHandler 为目标的 Message
    Note over M: 等待指定的 uptime
    M->>Q: 转入保留同一目标的 Message 副本
    Q->>W: 通过 InternalHandler 直接取得 LightHandler
    W->>W: 目标仍开放时分发，随后回收 Message
```

1. 共享 MessageQueue 决定消息何时到期。
2. InternalHandler 直接引用 LightHandler。原消息和转入 worker 的副本都会保留目标，直到消息处理或移除。`Message.obj` 和 Bundle 中的可变值可能仍是同一对象。请使用不可变或线程安全的数据。
3. 每个 worker 串行消费自己的队列。业务工作应在 worker 上执行。

[设计背景](https://juejin.cn/post/7313242069099462706)

## 迁移注意事项

只有一个 worker 时，原生队列仍为一套，还会增加一条调度线程。worker 较少时，建议实测 FD 收益，再权衡多一条线程和消息转交的开销。

接口要求 `android.os.Handler` 或 `android.os.Looper` 时，保留系统类型。如果原来继承 Handler，可以把业务逻辑放到回调中，或在 LightHandler 子类中覆写 `handleMessage(Message, LightHandler)`。调用这个方法前，LightHandler 会清空消息副本的 target。

| 行为 | HandlerThread | LiteHandler |
| --- | --- | --- |
| 调用方使用的类型 | Android Handler 和 Looper | LightHandler 和 LightLooper |
| 插入队首 | 插入该线程的系统队列 | 插入共享调度队列的队首。worker 队列保持原有顺序。 |
| 查询与移除 | 操作同一套 MessageQueue | 分别检查共享队列和 worker 队列。遇到转交竞争时只做尽力处理。 |
| 退出 | Looper 对自己的 MessageQueue 应用退出规则 | `LightHandler.close()` 取消单个 handler 的待处理任务。worker 另用退出标记退出。 |

### 发送与取消

`sendMessage()` 返回 `true`，表示内部 Handler 已将消息提交到共享队列。如果分发前 handler 已关闭，或 worker 已停止，任务可能无法执行。用业务状态控制是否继续发送。需要确认执行时，让任务在 worker 上主动回报。

消息可能已经离开共享队列，还未进入 worker 队列。查询或移除可能漏过这个窗口。移除也无法中断正在运行的回调。如果取消需要跨过转交阶段生效，让回调在执行业务前检查业务侧取消标记。

在 API 17–28 上，`hasCallbacks()` 能查到已经进入 worker 队列的 Runnable。Runnable 仍在共享队列时，该查询会返回 `false`。反射分支把 Handler 当成 MessageQueue 方法的调用对象，还少传了 Handler 参数，并且丢弃了返回值。需要用结果驱动业务逻辑时，请自行维护 Runnable 的待执行状态。消息可以用 `hasMessages(what)` 尽力查询，也会遇到同样的转交窗口。未传对象时，worker 队列的检查只匹配 `obj` 为 `null` 的消息。[源码](litehandler/src/main/java/io/github/soloong/litehandler/LightHandler.java#L175-L217)

### Handler 关闭与 worker 退出

业务所有者结束时调用 `handler.close()`。可以重复调用。关闭后会拒绝新提交，并从两条队列移除该 handler 的待处理任务。正处于转交阶段的消息会被跳过。已经获准执行的回调可以继续完成。同一 worker 上的其他 handler 仍可使用。

- `quit()` 清空 worker 的 Java 队列，再加入退出标记。已开始的回调仍可执行完。
- `quitSafely()` 将退出标记放到 worker 队尾。正常情况下，worker 会执行标记前的任务。worker 收到退出请求后停止接收转交。共享队列中尚未到期的消息会保留到 handler 关闭、任务被移除，或消息到期后被丢弃。
- 业务结束时关闭自己的 handler。拥有 worker 的代码才请求 worker 退出。如需先处理已转入的任务，在排空前保留相应 handler，之后再关闭它们以清理共享队列。需要等待 worker 结束时，可通过 `getThread()` 获取底层 Thread。

避免将 `Integer.MAX_VALUE` 用作业务的 `Message.what`。worker 将该值识别为退出标记。

类初始化时会启动静态 `realThreadHandler`，即使尚未启动任何 worker，它也会随进程常驻。库没有受支持的停止、重启或重新配置方式。对 `ShareHandlerThread.real()` 返回的线程调用 `quit()` 或 `quitSafely()`，可能使进程内所有 worker 失去调度能力。

## 常用 API

| API | 行为 |
| --- | --- |
| `ShareHandlerThread.start()` | 启动 worker 并初始化 Java 队列。 |
| `createHandler(callback)` | 创建 LightHandler。可以先创建，再调用 `start()`。操作队列前需要启动 worker。 |
| `createAsyncHandler(callback)` | 尝试给共享调度消息加异步标记。见[反射说明](#包名与反射)。 |
| `createHandlerFromClass(...)` | 通过反射构造 LightHandler 子类。构造失败时返回 `null`。见[反射说明](#包名与反射)。 |
| `sendMessage(...)` / `sendEmptyMessage(...)` / `post(...)` | 提交 Message 或 Runnable。返回值见[发送与取消](#发送与取消)。 |
| `sendMessageDelayed(...)` / `postDelayed(...)` | 按相对延时提交，单位是毫秒。 |
| `sendMessageAtTime(...)` / `postAtTime(...)` | 按 `SystemClock.uptimeMillis()` 时间域调度。 |
| `hasMessages(...)` / `hasCallbacks(...)` | 查询待执行任务。见[查询边界](#发送与取消)。 |
| `removeMessages(...)` / `removeCallbacks(...)` / `removeCallbacksAndMessages(token)` | 请求移除待执行任务。向 `removeCallbacksAndMessages` 传入 `null` 会匹配该 LightHandler 的全部待执行任务。 |
| `ShareHandlerThread.getLooper()` | `start()` 前返回 `null`，启动后返回作为 LightLooper 的 worker。`LightHandler.getLooper()` 直接返回关联的 worker。 |
| `LightLooper.myLooper()` | 仅在 worker 循环运行期间，从该 worker 线程调用才会返回 LightLooper。主线程和其他无关线程返回 `null`。 |
| `LightHandler.close()` | 拒绝提交并清理该 handler 的待处理任务。见[关闭行为](#handler-关闭与-worker-退出)。 |
| `quit()` / `quitSafely()` | 请求 worker 退出。见[关闭行为](#handler-关闭与-worker-退出)。 |

## 已知边界与验证状态

- **所有者生命周期。** 排队任务会保留回调及其捕获的对象，直到任务执行或被移除。与页面生命周期绑定的 handler 应在页面销毁时关闭。
- **Worker 异常。** 回调抛出的异常可能使 worker 退出。worker 退出时会回收执行队列里剩余的消息副本。[Worker 循环](litehandler/src/main/java/io/github/soloong/litehandler/ShareHandlerThread.java#L103-L144)

已有记录包括构建 AAR、直接消费 AAR 的示例 Debug 构建、R8 Release 构建，以及核对 AAR 和 Debug APK 内的类。API 21 模拟器回归已验证两种情况：业务不再持有 handler 时，延时消息仍能送达。共享同一 worker 的页面关闭 handler 后，两条队列中的任务被移除，销毁的 Activity 可以回收，其他 handler 仍能处理任务。其他 Android 版本的兼容性、吞吐和时延仍待验证。[回归测试源码](sample/src/androidTest/java/io/github/soloong/litehandler/sample/LeakRegressionInstrumentation.java)

### FD 实测明细

表中箭头两侧是启动 20 个业务线程前后的进程 FD 总数，括号内为增量。节省量按同一系统版本下两组增量的差值计算。

| Android 模拟器 | 20 个 HandlerThread | 20 个 ShareHandlerThread | 节省的 FD |
| --- | ---: | ---: | ---: |
| 15 (API 35) | 49 → 89 (+40) | 49 → 51 (+2) | **38** |
| 11 (API 30) | 31 → 71 (+40) | 31 → 33 (+2) | **38** |
| 5.0.2 (API 21) | 14 → 75 (+61) | 14 → 18 (+4) | **57** |

- **Android 11 和 15** 每套原生队列新增 1 个 `eventpoll` 和 1 个 `eventfd`。共享调度后两类描述符各少 19 个，共节省 38 个 FD。
- **Android 5.0.2** 每套原生队列新增 1 个 `eventpoll` 和 2 个管道端点。共享调度后节省 19 × 3 = 57 个 FD。两组还各新增了 1 个 socket。

每个版本都在 ARM64 模拟器上做了 5 轮对照，逐轮调换两组的先后顺序。每组每轮都用 `app_process` 启动独立的新进程，运行同一个与库源码一起编译的测量程序。每个版本的 5 轮结果均一致。各镜像的进程基线不同，95% 的降幅仅针对启动业务线程带来的 FD 增量。

测量程序先读取 `/proc/self/fd` 作为基线，再启动线程，向每个线程各提交一次回调。全部 20 个回调执行后等待 300 毫秒，再次采样并确认所有业务线程仍存活。统计时只计入能读取符号链接目标的条目，排除遍历目录时临时打开的 FD。

## 包名与反射

库使用 `io.github.soloong.litehandler`。包名迁移保留了三类已有反射。

- InternalHandler 查找 `Handler.mAsynchronous` 和字段修饰信息。`createAsyncHandler()` 在所有受支持的 API 级别都走反射。Android 9 及以上的非 SDK 接口限制可能使异步标记设置失败，消息按普通同步方式调度。
- API 29 以下的 `hasCallbacks()` 分支查找 `MessageQueue.hasMessages`。API 23 以下还查找 `Handler.mQueue`。见[查询边界](#发送与取消)。
- `createHandlerFromClass()` 查找可访问的 `(Handler, Handler.Callback, ShareHandlerThread, String)` 构造器。AAR 内的 `consumer-rules` 会让 R8 保留该构造器。

[历史包名迁移核对记录](docs/migration.md)

## 构建

已有构建记录使用 JDK 11、Gradle 6.8.3 和 AGP 4.1.2，Java 语言级别为 8。库与示例均声明 minSdk 17、compileSdk 29、targetSdk 29。

设置 `ANDROID_HOME` 或在 `local.properties` 中设置 `sdk.dir`，并安装 Android SDK Platform 29。示例直接依赖 AAR 文件，首次构建或清理后都要先构建 AAR。

```sh
git clone https://github.com/soloong/LiteHandler.git
cd LiteHandler
./gradlew :litehandler:assembleRelease
./gradlew :sample:assembleDebug :sample:assembleRelease
```

- AAR 路径为 `litehandler/build/outputs/aar/litehandler-release.aar`
- Debug APK 路径为 `sample/build/outputs/apk/debug/sample-debug.apk`
- Release APK 路径为 `sample/build/outputs/apk/release/sample-release.apk`，启用 R8，使用 debug 签名供本地验证

```sh
adb install -r sample/build/outputs/apk/debug/sample-debug.apk
adb shell am start -n io.github.soloong.litehandler.sample/.MainActivity
```

在仅连接一个模拟器或设备时，可运行以下泄漏回归测试。

```sh
./gradlew :sample:assembleDebugAndroidTest
adb install -r sample/build/outputs/apk/debug/sample-debug.apk
adb install -r sample/build/outputs/apk/androidTest/debug/sample-debug-androidTest.apk
adb shell am instrument -w -r io.github.soloong.litehandler.sample.test/io.github.soloong.litehandler.sample.LeakRegressionInstrumentation
```

通过时会输出 `delayed_delivery=PASS` 和 `closed_activity_collection=PASS`。

## 项目结构

- [litehandler/](litehandler/) 包含四个核心类和 R8 consumer-rules。
- [sample/](sample/) 是直接依赖已构建 AAR 的示例应用。
- [scripts/build-sample.sh](scripts/build-sample.sh) 依次构建 AAR 和示例。
- [docs/](docs/) 包含包名迁移记录与源码差异。

## 反馈

提交问题时请注明 Android 版本、设备、LiteHandler 版本、操作步骤以及预期和实际结果。涉及调度时序时，请附最小复现工程链接。[GitHub Issues](https://github.com/soloong/LiteHandler/issues)
