package io.github.mymayankyadav.lemma;

import android.app.Application;

/** N163 · starts Firebase in every process the app runs in, including the one Android starts to deliver a push. */
public class LemmaApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        PushToken.init(this);
        initializeLifeData();
    }

    /** Canary restores its opted-in jobs whenever Android recreates the application process. */
    protected void initializeLifeData() {}
}
