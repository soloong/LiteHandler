# 包名迁移核对记录

仅改变 package 并补齐 android.os 的公开类型 import；四个类的方法实现不变。

| 文件 | 原始 SHA-256 | 原始/迁移后反射查找调用数 |
| --- | --- | --- |
| InternalHandler.java | `4bb1d47c611e7151d95e696e439817f8be75bb3100a24b67a5c6aca2c5e72455` | 3 / 3 |
| LightHandler.java | `faaee674cec0fd5bea4e502fa22dbafb82a550ed89536cf9eb2235ea50423da6` | 2 / 2 |
| LightLooper.java | `d485ac930ba0ece3fc1e9209ca7d5516ba6bad4bd257088821e5320d4a597016` | 0 / 0 |
| ShareHandlerThread.java | `13fe9c4c310122a65f502e286bd63da13246c627bd8a006b4ceb1abaead755ba` | 1 / 1 |

`LightHandler.KEY` 保留原字符串：它是 Bundle 内部键，不是需要加载的类名。
