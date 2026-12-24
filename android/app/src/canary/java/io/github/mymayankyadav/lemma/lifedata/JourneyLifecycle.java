package io.github.mymayankyadav.lemma.lifedata;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import io.github.mymayankyadav.lemma.SessionStore;
import io.github.mymayankyadav.lemma.browser.journey.InstalledJourneySources;
import io.github.mymayankyadav.lemma.gateway.CanaryJourneyOwner;
import io.github.mymayankyadav.lemma.gateway.CoreAccess;
import java.time.Clock;
import java.util.concurrent.Executors;

/** Refresh only while the app is visible. Backgrounding cannot extend the last confirmed authority. */
final class JourneyLifecycle implements Application.ActivityLifecycleCallbacks, Runnable {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CanaryJourneyOwner owner;
    private int started;

    JourneyLifecycle(CanaryLemmaApplication app, LifeDataSessionClient sessions) {
        CoreAccess core = new CoreAccess(() -> {
            SessionStore.Session account = sessions.currentSession();
            return account == null ? null : new CoreAccess.AppSession(account.url, account.key, account.accessToken,
                    account.ownerId, account.expiresAt);
        }, Clock.systemUTC());
        owner = new CanaryJourneyOwner(core, SessionStore::version, System::currentTimeMillis,
                SystemClock::elapsedRealtime, InstalledJourneySources::ready, () ->
                    new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("*/*").resolveActivity(app.getPackageManager()) != null,
                Executors.newSingleThreadExecutor(task -> new Thread(task, "lemma-journey-settings")),
                main::post, app::bindJourneySources);
        app.registerActivityLifecycleCallbacks(this);
    }

    void sessionChanged() {
        owner.sessionChanged();
        main.post(this);
    }

    @Override public void run() {
        main.removeCallbacks(this);
        if (started == 0) return;
        owner.refresh();
        main.postDelayed(this, 30_000);
    }

    @Override public void onActivityStarted(Activity activity) { if (++started == 1) run(); }
    @Override public void onActivityStopped(Activity activity) { if (--started == 0) main.removeCallbacks(this); }
    @Override public void onActivityCreated(Activity activity, Bundle saved) {}
    @Override public void onActivitySaveInstanceState(Activity activity, Bundle out) {}
    @Override public void onActivityDestroyed(Activity activity) {}
    @Override public void onActivityPaused(Activity activity) {}
    @Override public void onActivityResumed(Activity activity) {}
}
