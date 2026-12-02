package io.github.mymayankyadav.lemma;

import android.app.Notification;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import io.github.mymayankyadav.lemma.intake.LemmaNotificationListener;
import io.github.mymayankyadav.lemma.intake.LemmaNotificationListener.Content;

/** Keep this component name so Android and the Money settings retain the existing grant. */
public final class MoneyNotificationListener extends NotificationListenerService {
    @Override public void onNotificationPosted(StatusBarNotification item) {
        if (item == null) return;
        String packageName = item.getPackageName();
        long postedAt = item.getPostTime();
        // A10 owns delivery of the returned Life event. A4 has no activity sink.
        LemmaNotificationListener.route(packageName, postedAt,
            () -> getResources().getBoolean(R.bool.lemma_life_enabled),
            () -> MoneyIntake.capture(this, "notification"),
            (consent, raw) -> MoneyIntake.receive(this, consent, packageName, raw, postedAt),
            () -> readContent(item.getNotification()));
    }

    private static Content readContent(Notification notification) {
        if (notification == null || (notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return null;
        Bundle extras = notification.extras;
        if (extras == null) return null;
        return new Content(extras.getCharSequence(Notification.EXTRA_TITLE),
            extras.getCharSequence(Notification.EXTRA_TEXT), extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
    }
}
