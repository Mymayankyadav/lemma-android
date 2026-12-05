package io.github.mymayankyadav.lemma.bridge;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

final class AndroidNotificationAccess implements LifeBridge.NotificationAccess {
    private final Activity activity;

    AndroidNotificationAccess(Activity activity) {
        this.activity = activity;
    }

    @Override
    public boolean granted() {
        // Keep the grant that the existing combined notification listener already owns.
        ComponentName listener = new ComponentName(activity, "io.github.mymayankyadav.lemma.MoneyNotificationListener");
        if (Build.VERSION.SDK_INT >= 27) {
            NotificationManager manager = activity.getSystemService(NotificationManager.class);
            return manager != null && manager.isNotificationListenerAccessGranted(listener);
        }
        String enabled = Settings.Secure.getString(activity.getContentResolver(), "enabled_notification_listeners");
        if (enabled == null) return false;
        for (String item : enabled.split(":")) {
            if (listener.equals(ComponentName.unflattenFromString(item))) return true;
        }
        return false;
    }

    @Override
    public boolean openSettings() {
        return open(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
    }

    @Override
    public boolean openRestrictedSettingsHelp() {
        return Build.VERSION.SDK_INT >= 33 && open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", activity.getPackageName(), null)));
    }

    private boolean open(Intent intent) {
        try {
            activity.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException missing) {
            return false;
        }
    }
}
