package io.github.mymayankyadav.lemma;

import android.app.Application;

/** N163 · starts Firebase in every process the app runs in, including the one Android starts to deliver a push. */
public class LemmaApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        PushToken.init(this);
        io.github.mymayankyadav.lemma.browser.RunningHost.install(this);
        // A28: the v12 detail bar on the native settings screens, when the app's v12 look is on.
        registerActivityLifecycleCallbacks(new V12NativeBars());
        initializeLifeGateway();
        initializeLifeData();
    }

    /** The Canary host installs Life before Firebase can deliver data messages in this process. */
    protected void initializeLifeGateway() {}

    /** Canary restores its opted-in jobs whenever Android recreates the application process. */
    protected void initializeLifeData() {}
}
