package io.github.mymayankyadav.lemma;

import android.app.Notification;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

public final class MoneyNotificationListener extends NotificationListenerService {
    @Override public void onNotificationPosted(StatusBarNotification item) {
        if(item==null || !MoneyMessageParser.allowedPackage(item.getPackageName())) return;
        MoneyIntake.Consent consent=MoneyIntake.capture(this,"notification");
        if(consent==null) return;
        Notification notification=item.getNotification();
        if(notification==null || (notification.flags&Notification.FLAG_GROUP_SUMMARY)!=0) return;
        Bundle extras=notification.extras; if(extras==null) return;
        CharSequence title=extras.getCharSequence(Notification.EXTRA_TITLE,"");
        CharSequence text=extras.getCharSequence(Notification.EXTRA_BIG_TEXT,extras.getCharSequence(Notification.EXTRA_TEXT,""));
        MoneyIntake.receive(this,consent,item.getPackageName(),title+" "+text,item.getPostTime());
    }
}
