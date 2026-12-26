# LiteHandler

**用 ShareHandlerThread 替代业务 HandlerThread，减少 MessageQueue 创建与 FD 申请。**

LiteHandler 是面向 Android 的 HandlerThread 替代方案。将业务中的多个 `HandlerThread` 换成 `ShareHandlerThread`，让它们共享一套系统消息队列，同时保留各自独立的执行线程，降低大量 MessageQueue 带来的 FD 压力。

**Android 4.2 / API 17 起** · [下载 AAR 和示例 APK](https://github.com/soloong/LiteHandler/releases/latest)

适合 Android TV、盒子和长期运行的应用。排查到 FD 压力与多个业务 HandlerThread 有关时，可以从一个模块开始迁移，逐步复用共享调度队列。

中文 | [English](README.en.md)

[GitHub](https://github.com/soloong/LiteHandler) · [原理文章](https://juejin.cn/post/7313242069099462706) · [MIT](LICENSE)

## 目录

- [设计背景](#设计背景)
- [工作原理](#工作原理)
- [特点与适用场景](#特点与适用场景)
- [从 HandlerThread 迁移](#从-handlerthread-迁移)
- [快速接入](#快速接入)
- [常用 API](#常用-api)
- [与 HandlerThread 的区别](#与-handlerthread-的区别)
- [包名与反射](#包名与反射)
- [构建与运行](#构建与运行)
- [验证记录与当前边界](#验证记录与当前边界)
- [项目结构](#项目结构)
- [贡献与许可](#贡献与许可)

## 设计背景

**LiteHandler 要解决的是：业务中创建过多 HandlerThread，也随之创建了过多 MessageQueue，增加了相关 FD 的申请。**

系统 `HandlerThread` 启动后会准备自己的 `Looper`，并创建对应的原生 `MessageQueue`。原生消息队列的事件等待与唤醒机制需要使用 FD。业务模块各自创建 HandlerThread 时，这部分资源也会随队列数量一起增长。

LiteHandler 使用 `ShareHandlerThread` 替代这些业务 HandlerThread：

1. 每个 `ShareHandlerThread` 仍有独立的普通 Java 工作线程，保留业务任务串行执行的方式。
2. 所有实例共用一个真实 `HandlerThread`，共享它的 `Looper` 和 `MessageQueue`。
3. 消息到期后，再转入目标工作线程的 Java 队列执行。

**这样，N 个业务 HandlerThread 原本需要的 N 套原生 MessageQueue，替换后只保留1套共享 MessageQueue，从而减少这一部分 FD 的重复申请。**

| 被替换的 N 个业务线程对应的资源 | HandlerThread 方案 | ShareHandlerThread 方案 |
| --- | --- | --- |
| 原生 Looper / MessageQueue | N套，每个 HandlerThread 各1套 | 1套，由共享调度线程持有 |
| 业务执行线程 | N个 HandlerThread | N个普通 Java Thread |
| 额外调度线程 | 无 | 1个共享 HandlerThread |
| 业务执行队列 | 各自的系统 MessageQueue | 各自的 Java 队列 |
| MessageQueue 相关 FD | 每个原生队列分别申请 | 集中到共享的原生队列 |

例如，10个业务 HandlerThread 替换为10个 ShareHandlerThread 后，这部分原生消息队列从10套减少为1套，避免再创建其余9套队列及对应的队列 FD。表中只统计被替换业务引入的资源，不包含主线程和其他库的队列；每套队列使用的具体 FD 数量取决于 Android 系统实现。

设计原理见[《Android HandlerThread FD 裁剪优化》](https://juejin.cn/post/7313242069099462706)。

## 工作原理

```mermaid
flowchart TD
    A[LightHandler A] --> S[共享 HandlerThread / Looper / MessageQueue]
    B[LightHandler B] --> S
    S --> IA[InternalHandler A]
    S --> IB[InternalHandler B]
    IA --> QA[Worker A 的 Java 队列]
    IB --> QB[Worker B 的 Java 队列]
    QA --> TA[Worker A 执行业务]
    QB --> TB[Worker B 执行业务]
```

当前代码的处理路径：

1. `LightHandler` 给消息附加内部路由标识，交给关联的 `InternalHandler`。
2. `InternalHandler` 绑定共享调度线程的 Looper，利用系统消息队列处理定时和调度。
3. 到期消息通过 `Message.obtain(msg)` 复制到对应 worker 的 Java 队列。
4. worker 取出消息，找到目标 `LightHandler` 并执行 Runnable、Callback 或 `handleMessage()`。
5. 正常分发结束后，worker 回收消息副本。

每个 worker 内的任务通过同一个消费线程处理；不同 worker 使用不同执行线程，业务执行路径相互分开。但它们仍共享上游调度路径，不应在共享调度线程中执行耗时业务。

资源优化来自 **共享原生 MessageQueue**：各业务线程的 Java 执行队列不再各自配备一套原生 Looper / MessageQueue。业务仍可在不同线程执行，同时减少原生队列及相关 FD 的创建。

## 特点与适用场景

- **减少 MessageQueue 和 FD**：用 ShareHandlerThread 替代业务 HandlerThread，共享原生消息队列。
- **独立业务执行**：每个 worker 有自己的线程和 Java 执行队列。
- **接近 Handler 的调用习惯**：提供发送消息、延时、Runnable、查询和取消等接口。
- **直接 AAR 接入**：普通包名，无外部运行时库依赖。
- **迁移差异可审阅**：提供原文件哈希、反射查找调用数量和源码差异。
- **附带示例应用**：消费者直接依赖实际 AAR 文件，包含启用 R8 的构建配置。

适用于应用中存在多个业务 `HandlerThread`、需要保留各自独立且串行执行的场景，尤其适合因原生消息队列过多而面临 FD 压力的项目。

若只需要多个任务在同一线程执行，共用系统 `HandlerThread` 可能更简单；若需要灵活的并行度、取消或结构化生命周期，也应评估线程池、协程等方案。

## 从 HandlerThread 迁移

业务内部原来这样创建线程与 Handler：

```java
import android.os.Handler;
import android.os.HandlerThread;

HandlerThread worker = new HandlerThread("business-worker");
worker.start();
Handler handler = new Handler(worker.getLooper(), message -> {
    // 串行处理业务消息。
    return true;
});
handler.sendEmptyMessage(100);
```

替换为 `ShareHandlerThread` 和 `LightHandler`：

```java
import io.github.soloong.litehandler.LightHandler;
import io.github.soloong.litehandler.ShareHandlerThread;

ShareHandlerThread worker = new ShareHandlerThread("business-worker");
worker.start();
LightHandler handler = worker.createHandler(message -> {
    // 仍在该 worker 的独立工作线程串行执行。
    return true;
});
handler.sendEmptyMessage(100);
```

迁移时，业务消息的发送与处理方式接近原来；变化在于消息定时由共享 MessageQueue 完成，业务执行由独立工作线程完成。`post()`、延时发送和移除消息等接口见下方示例。

`LightHandler` 和 `LightLooper` 是库内类型。对于必须接收系统 `Handler` / `Looper` 的第三方或框架接口，仍需保留系统类型；适用的替换对象是业务自身管理的消息线程。具体语义差异见[与 HandlerThread 的区别](#与-handlerthread-的区别)。

## 快速接入

### 1. 获取源码与 AAR

可在 Release 下载 AAR，或执行以下命令自行构建。

```sh
git clone https://github.com/soloong/LiteHandler.git
cd LiteHandler
./gradlew :litehandler:assembleRelease
```

生成文件：`litehandler/build/outputs/aar/litehandler-release.aar`。

当前没有发布 Maven Central / JitPack 依赖坐标，也没有预设 GitHub Release 下载地址。请使用源码构建的产物。

### 2. 引入应用

将 AAR 复制到应用模块的 `libs/`，在 Groovy `build.gradle` 中声明：

```groovy
dependencies {
    implementation files('libs/litehandler-release.aar')
}
```

不需要特殊 bootclasspath、自定义系统 android.jar 或编译后包名重定位。构建阶段仍需要标准 Android SDK。

### 3. 创建 worker 与 Handler

```java
import io.github.soloong.litehandler.LightHandler;
import io.github.soloong.litehandler.ShareHandlerThread;

ShareHandlerThread worker = new ShareHandlerThread("audio-worker");
worker.start();

LightHandler handler = worker.createHandler(message -> {
    // 此处在 worker 的工作线程执行；更新 UI 需切回主线程。
    switch (message.what) {
        case 100:
            // 处理业务消息。
            return true;
        default:
            return false;
    }
});

handler.sendEmptyMessage(100);
handler.post(() -> {
    // 同样在该 worker 线程执行。
});
```

### 4. 延时与取消

```java
Runnable task = () -> {
    // 延时任务。
};
handler.postDelayed(task, 3_000);
handler.removeCallbacks(task);

handler.sendEmptyMessageDelayed(200, 1_000);
handler.removeMessages(200);
```

取消时要使用对应的 Runnable 实例。调度和执行之间有消息转交阶段，当前版本的取消竞争边界尚待测试，不能据此承诺取消正在执行的任务。

### 5. 生命周期清理

```java
handler.removeCallbacksAndMessages(null);
worker.quitSafely();
```

这会请求清理该 handler 的待处理工作并退出 worker；不代表提供了完整的停止、等待与线程回收协议。当前实现没有 `join()` 或通用 `close()` API。全局共享调度线程独立于单个 worker 生命周期，不能随意停止 `ShareHandlerThread.real()`。

## 常用 API

| API | 用途 |
| --- | --- |
| `ShareHandlerThread.start()` | 创建并启动工作线程 |
| `createHandler(callback)` | 为 worker 创建 `LightHandler` |
| `createAsyncHandler(callback)` | 创建异步标记版本；当前仍涉及原有内部反射 |
| `createHandlerFromClass(...)` | 通过反射构造自定义子类；AAR 附带 consumer R8 规则 |
| `sendMessage(...)` / `sendEmptyMessage(...)` | 发送消息 |
| `sendMessageDelayed(...)` / `sendMessageAtTime(...)` | 延时或 uptime 定时发送 |
| `post(...)` / `postDelayed(...)` | 提交 Runnable |
| `removeMessages(...)` / `removeCallbacks(...)` | 查询对应目标后移除待处理工作 |
| `removeCallbacksAndMessages(token)` | 按 token 清理；`null` 表示该 handler 的全部待处理工作 |
| `hasMessages(...)` / `hasCallbacks(...)` | 查询；低版本 `hasCallbacks` 分支存在待修复问题 |
| `getLooper()` / `LightLooper.myLooper()` | 获取库内的逻辑 Looper 对象 |
| `quit()` / `quitSafely()` | 向工作队列提交退出指令 |

`sendMessageAtTime()`、`postAtTime()` 使用 `SystemClock.uptimeMillis()` 时间域，不是 Unix 时间戳。`obtainMessage(...).sendToTarget()` 沿用关联内部 Handler 的发送路径，但不要将本库消息跨系统 Handler 任意转交。

## 与 HandlerThread 的区别

| 维度 | 系统 HandlerThread | LiteHandler 当前实现 |
| --- | --- | --- |
| 调度队列 | 每个 HandlerThread 对应自己的 Looper / MessageQueue | 一个静态共享调度 Looper，worker 使用 Java 队列 |
| 业务执行 | 在该 HandlerThread 执行 | 在对应 worker 的普通 Java 线程执行 |
| 返回的 Looper | `android.os.Looper` | `LightLooper`，不兼容要求系统 Looper 的接口 |
| 原生集成 | 可传给接收系统 Handler / Looper 的 API | `LightHandler` 不是系统 Handler 子类，不能直接替代 |
| 队首插入 | 操作本身的系统队列 | 作用于共享调度阶段，不会抢占已转入 worker 的消息 |
| 安全退出 | 系统队列的既定语义 | 退出标记进入 Java 队列，不能假定等同于系统行为 |
| 兼容与成熟度 | Android 公共 API | 当前提取版含内部反射及待验证边界 |

`quitSafely()` 当前只在 worker 已有执行队列后追加退出标记，并不会把仍在共享调度队列等待到期的所有延时消息一并排空。发送返回值也不等于任务一定执行完成，尤其是在 worker 已退出时。请结合业务验证，不要将当前版本作为完全等价的替换。

## 包名与反射

四个核心类从 `android.os` 迁移为 `io.github.soloong.litehandler`，只增加公开 Android 类型的 import，方法实现不变。保留类名 `LightHandler`、`LightLooper`、`InternalHandler`、`ShareHandlerThread`。

当前仍保留：

- `InternalHandler` 对 `Handler.mAsynchronous` 及字段修饰信息的反射。
- `LightHandler` 低版本分支对 `Handler.mQueue`、`MessageQueue.hasMessages` 的反射。
- `ShareHandlerThread.createHandlerFromClass()` 的构造器反射。

改包名没有增加这些反射，也不等于解决非 SDK 接口限制。`LightHandler.KEY` 中的旧字符串是 Bundle 内部键，保留不影响类加载。

具体见[迁移核对记录](docs/migration.md)与[逐文件差异](docs/package-migration.diff)。

## 构建与运行

已验证环境：JDK 11、Gradle 6.8.3、AGP 4.1.2、Android SDK 29，Java 8 语言级别，minSdk 17。使用既有构建版本是为了先验证独立迁移，不代表最新工具链推荐。

配置 `ANDROID_HOME` 或本机 `local.properties` 中的 `sdk.dir`；安装 SDK Platform 29。Android Studio 中请设置兼容的 Gradle JDK，新版 Studio 对旧 AGP 的支持以实际提示为准。首次运行 Wrapper 及解析构建依赖需要联网。

```sh
# 必须依次执行：先生成 AAR，再构建消费者。
./gradlew :litehandler:assembleRelease
./gradlew :sample:assembleDebug :sample:assembleRelease
```

或者：

```sh
# 默认使用本机 Gradle。
bash scripts/build-sample.sh
# 使用 Wrapper。
GRADLE_CMD=./gradlew bash scripts/build-sample.sh
```

示例通过 `implementation files(...)` 引入生成的 AAR，没有项目模块依赖。首次或 clean 后必须先生成 AAR，不能假定不存在的本地文件会自动生成。

产物：

- `litehandler/build/outputs/aar/litehandler-release.aar`
- `sample/build/outputs/apk/debug/sample-debug.apk`
- `sample/build/outputs/apk/release/sample-release.apk`

示例 Release 开启 R8，使用 debug 密钥，仅用于本地验证，不是生产签名配置。

```sh
adb install -r sample/build/outputs/apk/debug/sample-debug.apk
adb shell am start -n io.github.soloong.litehandler.sample/.MainActivity
```

示例显示发送消息、立即执行、延时执行和取消的操作结果与执行线程。修改生命周期代码后应验证页面退出、任务仍在排队及异常场景。

## 验证记录与当前边界

已完成：AAR 构建、直接消费 AAR 的 Debug 构建、R8 Release 构建；核对 AAR 和 Debug APK 中的新包名类；确认提取过程没有增加反射查找。

原生 MessageQueue 从 N 套共享为1套的结构可直接从源码核对。下一步运行验收包括：真机 FD 前后对比、吞吐与时延、并发压力、泄漏与系统兼容性测试；具体 FD 减少数量以目标系统上的测量为准。

现有实现还需要逐项整理：

- 低版本 `hasCallbacks()` 分支中的反射调用对象、参数及返回值处理。
- 毫秒生成 handler 名称的碰撞风险。
- `WeakHashMap` 的跨线程访问、`finalize()` 清理及异常路径。
- 启动、重复退出、退出后继续发送和退出期间的消息转交。
- 双队列查询、移除和转交之间的竞争行为。
- 异步标记与非 SDK API 的兼容性。

FD 验收应比较同一设备、同一业务负载下的进程 `/proc/self/fd` 数量与资源类型，并单独考虑采样自身、系统实现和其他业务资源的影响。构建成功不等于运行时验收完成。

## 项目结构

```text
LiteHandler/
├── litehandler/                    Android Library
│   ├── src/main/java/io/github/soloong/litehandler/
│   │   ├── LightHandler.java       消息与 Runnable 接口
│   │   ├── LightLooper.java        逻辑 Looper 标识
│   │   ├── InternalHandler.java    系统消息的转发入口
│   │   └── ShareHandlerThread.java 工作线程与执行队列
│   └── consumer-rules.pro         反射构造器保留规则
├── sample/                         直接消费 AAR 的示例
├── scripts/build-sample.sh         两阶段构建脚本
├── docs/                           迁移核对与源码差异
├── README.md / README.en.md        中英文说明
└── LICENSE                         MIT
```

## 贡献与许可

欢迎通过 [Issues](https://github.com/soloong/LiteHandler/issues) 提交用例，注明 Android 版本、设备、构建版本、操作时序及预期/实际结果。修复调度、取消、退出语义时，请附带能复现相应竞争边界的测试。

原理参考[《Android HandlerThread FD 裁剪优化》](https://juejin.cn/post/7313242069099462706)；本仓库以当前提取源码为准，文章中的历史片段不应直接覆盖当前实现。

代码采用 [MIT License](LICENSE)。使用或分发副本时保留版权及许可声明。
