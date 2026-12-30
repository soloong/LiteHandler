package io.github.soloong.litehandler.sample;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import io.github.soloong.litehandler.LightHandler;
import io.github.soloong.litehandler.ShareHandlerThread;

/** Consumes the AAR through the same public API as an external application. */
public final class MainActivity extends Activity {
    private ShareHandlerThread worker;
    private LightHandler handler;
    private TextView output;
    private volatile boolean closed;
    private final Runnable delayed = () -> log("延时任务执行于 " + Thread.currentThread().getName());

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (20 * getResources().getDisplayMetrics().density);
        content.setPadding(padding, padding, padding, padding);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content); setContentView(scroll);
        TextView title = new TextView(this);
        title.setText("LiteHandler · 普通包名 / AAR 接入"); title.setTextSize(22);
        content.addView(title);
        TextView note = new TextView(this);
        note.setText("示例直接依赖构建出的 AAR，无额外运行时依赖。迁移版保留原有内部反射。");
        content.addView(note);
        output = new TextView(this); output.setTextIsSelectable(true); output.setTextSize(15);

        worker = new ShareHandlerThread("sample-worker");
        worker.start();
        handler = worker.createHandler(message -> {
            log("收到 what=" + message.what + "，线程=" + Thread.currentThread().getName());
            return true;
        });
        addButton(content, "发送消息", () -> handler.sendEmptyMessage(100));
        addButton(content, "立即执行 Runnable", () -> handler.post(() -> log("Runnable 执行于 " + Thread.currentThread().getName())));
        addButton(content, "3秒后执行（再次点击会替换）", () -> {
            handler.removeCallbacks(delayed);
            handler.postDelayed(delayed, 3000);
            log("已安排延时任务，uptime=" + SystemClock.uptimeMillis());
        });
        addButton(content, "取消延时任务", () -> { handler.removeCallbacks(delayed); log("已请求取消延时任务"); });
        if (Build.VERSION.SDK_INT >= 21) {
            Button probe = new Button(this);
            probe.setText("LiteFD · 模拟线程泄漏并清理");
            probe.setOnClickListener(view -> {
                probe.setEnabled(false);
                output.setText("正在对比两个 HandlerThread 的退出情况…");
                handler.post(() -> {
                    try {
                        showReport(probe, new FdDemo().report());
                    } catch (Exception failure) {
                        showReport(probe, "LiteFD 采样失败 " + failure);
                    }
                });
            });
            content.addView(probe);
        }
        content.addView(output);
        log("AAR 已接入，启动业务执行线程");
    }
    private void showReport(Button probe, String report) {
        runOnUiThread(() -> {
            if (closed) return;
            output.setText("LiteFD 采样结束");
            new AlertDialog.Builder(this)
                    .setTitle("LiteFD 诊断报告")
                    .setMessage(report)
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
            probe.setEnabled(true);
        });
    }

    private void addButton(LinearLayout parent, String text, Runnable action) {
        Button button = new Button(this); button.setText(text);
        button.setOnClickListener(view -> action.run()); parent.addView(button);
    }
    private void log(String text) {
        runOnUiThread(() -> { if (!closed) output.append(text + "\n"); });
    }
    @Override protected void onDestroy() {
        closed = true;
        if (handler != null) handler.close();
        if (worker != null) worker.quitSafely();
        super.onDestroy();
    }
}
