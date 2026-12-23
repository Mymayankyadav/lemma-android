package io.github.mymayankyadav.lemma;

/**
 * A34 · the host learns the Beta testing (v12 look) switch while the app is in front, not only when its page happens
 * to be read on a resume or a pause. The answer arrives asynchronously, so a read made only as the native browser
 * opens can land after the browser has drawn its first frame in the legacy look; and a page that was not yet loaded at
 * the resume answered nothing at all. Reading while resumed copies the choice (persisted by {@link V12Look#store}) well
 * before the owner opens the browser, so the browser is v12 from its first open.
 */
final class V12LookSync {
    /** How often the app's page is asked while the app is in front. The script reads the Beta key and the root attribute together. */
    static final long INTERVAL_MS = 1500;

    interface Scheduler {
        void postDelayed(Runnable work, long delayMillis);
        void cancel(Runnable work);
    }

    private final Scheduler scheduler;
    private final Runnable readOnce;
    private final Runnable tick = this::tick;
    private boolean running;

    V12LookSync(Scheduler scheduler, Runnable readOnce) {
        this.scheduler = scheduler;
        this.readOnce = readOnce;
    }

    /** Reads now, then every {@link #INTERVAL_MS} until {@link #stop}. */
    void start() {
        if (running) return;
        running = true;
        tick();
    }

    void stop() {
        running = false;
        scheduler.cancel(tick);
    }

    private void tick() {
        if (!running) return;
        readOnce.run();
        scheduler.postDelayed(tick, INTERVAL_MS);
    }
}
