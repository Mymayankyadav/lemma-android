package io.github.mymayankyadav.lemma.browser.mini;

import io.github.mymayankyadav.lemma.browser.R;
import java.util.List;

/** The app-owned rows in the kit menu, in the same order as the legacy options popup. */
final class MiniHostRows {
    private MiniHostRows() {}

    static List<Integer> actions(boolean shareable, boolean watchAttached) {
        int watch = watchAttached ? R.string.mini_host_resume_watch : R.string.mini_host_start_watch;
        return shareable
                ? List.of(R.string.mini_host_send_tutor, R.string.mini_host_send_notes, R.string.mini_host_open_adjacent, watch)
                : List.of(R.string.mini_host_open_adjacent, watch);
    }

    static boolean enabled(int action, boolean hasTarget) {
        // The legacy popup only disables the Watch row; other rows still validate their target on tap.
        return action != R.string.mini_host_start_watch && action != R.string.mini_host_resume_watch || hasTarget;
    }
}
