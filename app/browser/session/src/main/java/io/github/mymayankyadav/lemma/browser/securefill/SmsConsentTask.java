package io.github.mymayankyadav.lemma.browser.securefill;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.ComponentName;
import android.os.Build;

final class SmsConsentTask {
    private SmsConsentTask() {}

    // RecentTaskInfo exposed topActivity before Android 10 moved it to the superclass TaskInfo.
    @SuppressLint("NewApi")
    @SuppressWarnings("deprecation")
    static ComponentName topActivity(Activity owner) {
        var manager = owner.getSystemService(ActivityManager.class);
        if (manager == null) return null;
        for (var appTask : manager.getAppTasks()) {
            ActivityManager.RecentTaskInfo info;
            try {
                info = appTask.getTaskInfo();
            } catch (IllegalArgumentException taskRemoved) {
                continue;
            }
            if (info != null && (Build.VERSION.SDK_INT >= 29 ? info.taskId : info.id) == owner.getTaskId()) {
                return info.topActivity;
            }
        }
        return null;
    }
}
