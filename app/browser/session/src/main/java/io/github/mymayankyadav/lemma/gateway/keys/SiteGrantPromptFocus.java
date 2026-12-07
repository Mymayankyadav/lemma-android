package io.github.mymayankyadav.lemma.gateway.keys;

/** Tracks window focus across one launched Android authentication prompt. */
final class SiteGrantPromptFocus {
    static final long FOCUS_TRANSITION_MS = 1_000;

    private enum Stage { IDLE, PROMPT, RETURNING }

    private Stage stage = Stage.IDLE;
    private long transitionUntil;
    private boolean promptTookFocus;

    void launched(long now) {
        stage = Stage.PROMPT;
        transitionUntil = now + FOCUS_TRANSITION_MS;
        promptTookFocus = false;
    }

    boolean ownsLostFocus(long now) {
        if (stage == Stage.RETURNING) return !returnExpired(now);
        if (stage != Stage.PROMPT) return false;
        if (now < transitionUntil) promptTookFocus = true;
        return promptTookFocus;
    }

    boolean authenticated(boolean browserFocused, long now) {
        if (browserFocused) {
            clear();
            return true;
        }
        if (stage != Stage.PROMPT || !ownsLostFocus(now)) return false;
        stage = Stage.RETURNING;
        transitionUntil = now + FOCUS_TRANSITION_MS;
        return true;
    }

    boolean awaitingReturn() { return stage == Stage.RETURNING; }

    boolean returnExpired(long now) { return awaitingReturn() && now >= transitionUntil; }

    boolean browserFocused(long now) {
        if (returnExpired(now)) return false;
        if (awaitingReturn() || promptTookFocus) clear();
        return true;
    }

    void clear() {
        stage = Stage.IDLE;
        promptTookFocus = false;
    }
}
