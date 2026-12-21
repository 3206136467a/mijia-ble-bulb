package com.blebulb.app.update;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

/**
 * 接收 Android PackageInstaller 会话安装结果（适配 Android 7.0 – 15 / targetSdk 35，无需 FileProvider）。
 */
public class UpdateInstallReceiver extends BroadcastReceiver {

    public static final String ACTION_INSTALL_RESULT = "com.blebulb.app.ACTION_INSTALL_RESULT";
    private static final String TAG = "BleBulbUpdate";

    public interface Callback {
        void onInstallUserAction(Intent confirmIntent);
        void onInstallStatus(int status, String message);
    }

    private static volatile Callback sCallback;

    public static void setCallback(Callback cb) {
        sCallback = cb;
    }

    @Override
    public void onReceive(final Context context, Intent intent) {
        if (intent == null) return;
        final int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        final String rawMsg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        Log.d(TAG, "install status=" + status + " msg=" + rawMsg);

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            final Intent confirm = (Intent) intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm == null) {
                notifyUi(context, PackageInstaller.STATUS_FAILURE, "系统没有返回安装确认界面");
                return;
            }
            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
            Log.i(TAG, "received PackageInstaller confirmation intent component="
                    + confirm.getComponent() + " package=" + confirm.getPackage()
                    + " flags=" + confirm.getFlags());
            if (confirm != null) {
                final Callback cb = sCallback;
                if (cb != null) {
                    new Handler(Looper.getMainLooper()).post(new Runnable() {
                        @Override
                        public void run() {
                            cb.onInstallUserAction(confirm);
                        }
                    });
                } else {
                    try {
                        context.startActivity(confirm);
                    } catch (Exception e) {
                        Log.e(TAG, "start confirm activity failed", e);
                        notifyUi(context, PackageInstaller.STATUS_FAILURE, "无法拉起系统安装界面：" + e.getMessage());
                        return;
                    }
                }
            }
            notifyUi(context, status, "请在系统弹窗中确认更新安装");
            return;
        }

        if (status == PackageInstaller.STATUS_SUCCESS) {
            notifyUi(context, status, "更新安装成功");
            return;
        }

        if (status == PackageInstaller.STATUS_FAILURE_ABORTED) {
            notifyUi(context, status, "已取消更新安装");
            return;
        }

        String reason = describeFailure(status, rawMsg);
        notifyUi(context, status, reason);
    }

    private static void notifyUi(final Context context, final int status, final String message) {
        final Callback cb = sCallback;
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                if (cb != null) {
                    cb.onInstallStatus(status, message);
                } else if (status != PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    Toast.makeText(context.getApplicationContext(), message, Toast.LENGTH_LONG).show();
                }
            }
        });
    }

    private static String describeFailure(int status, String rawMsg) {
        String base;
        switch (status) {
            case PackageInstaller.STATUS_FAILURE_BLOCKED:
                base = "安装被系统拦截，请检查未知来源应用安装权限";
                break;
            case PackageInstaller.STATUS_FAILURE_CONFLICT:
                base = "安装包签名冲突，请卸载旧版后重新安装";
                break;
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
                base = "安装包与当前系统不兼容";
                break;
            case PackageInstaller.STATUS_FAILURE_INVALID:
                base = "安装包校验无效，请重新下载";
                break;
            case PackageInstaller.STATUS_FAILURE_STORAGE:
                base = "手机存储空间不足";
                break;
            default:
                base = "安装失败 (code=" + status + ")";
                break;
        }
        if (rawMsg != null && !rawMsg.trim().isEmpty()) {
            return base + "：" + rawMsg.trim();
        }
        return base;
    }
}
