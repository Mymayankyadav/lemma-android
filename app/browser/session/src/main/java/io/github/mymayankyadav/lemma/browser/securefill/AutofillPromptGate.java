package io.github.mymayankyadav.lemma.browser.securefill;

/** Bounds a real platform picker and its selected provider's authentication task to one request. */
public final class AutofillPromptGate {
    private final String service;
    private final int task;
    private final long expires;
    private boolean shown;
    private boolean picker;
    private boolean retired;

    public AutofillPromptGate(String service, int task, long expires) {
        this.service = service;
        this.task = task;
        this.expires = expires;
    }

    public void inputShown() { if (!retired) { shown = true; picker = true; } }
    public void inputHidden() { picker = false; }
    public void retire() { retired = true; picker = false; }

    public boolean owns(long now, boolean authorized, boolean unlocked, boolean singleWindow,
            String currentService, int visibleTask, boolean taskVisible, boolean hostOnTop, boolean providerOnTop) {
        if (retired || now >= expires || !authorized || !unlocked || !singleWindow || !shown
                || service == null || !service.equals(currentService) || task != visibleTask || !taskVisible) return false;
        return providerOnTop || hostOnTop && picker;
    }
}
