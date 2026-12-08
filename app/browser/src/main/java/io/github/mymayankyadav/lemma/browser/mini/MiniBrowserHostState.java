package io.github.mymayankyadav.lemma.browser.mini;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** Workspace-only state. The kit owns its browser modes, tab seats, and Watch lifecycle. */
final class MiniBrowserHostState {
    private static final int MAX_TABS = 5;
    private static final long CONSENT_MILLIS = 15_000;

    record Page(String tabId, String title, String url, String workspace, long workspaceDocument) {}

    record Context(Page page, String selection) {}

    record Membership(List<String> tabs, String selected) {
        static Membership read(String encoded) {
            if (encoded.isEmpty()) return new Membership(Collections.emptyList(), null);
            String[] parts = encoded.split("\n", -1);
            return of(Arrays.asList(parts).subList(1, parts.length), parts[0]);
        }

        static Membership of(List<String> candidates, String active) {
            List<String> tabs = new ArrayList<>();
            for (String id : candidates) {
                if (id != null && id.matches("[A-Za-z0-9_-]{1,128}") && !tabs.contains(id)) tabs.add(id);
                if (tabs.size() == MAX_TABS) break;
            }
            String selected = tabs.contains(active) ? active : tabs.isEmpty() ? null : tabs.get(tabs.size() - 1);
            return new Membership(Collections.unmodifiableList(tabs), selected);
        }

        String encode() {
            return selected == null ? "" : selected + "\n" + String.join("\n", tabs);
        }
    }

    private boolean nativeSheet;
    private boolean workspaceSheet = true;
    private boolean pictureInPicture;
    private boolean resumed;
    private boolean locked;
    private Context consent;
    private long expiresAt;

    boolean isObscured() { return nativeSheet || workspaceSheet && !pictureInPicture; }
    boolean isResumed() { return resumed; }
    boolean isLocked() { return locked; }
    boolean isPictureInPicture() { return pictureInPicture; }
    boolean canUseOwnerActions() { return resumed && !locked && !pictureInPicture && !isObscured(); }

    void setResumed(boolean active) {
        resumed = active;
        if (!active) clearConsent();
    }

    void setLocked(boolean active) {
        locked = active;
        if (active) clearConsent();
    }

    void setNativeSheet(boolean open) {
        nativeSheet = open;
        if (open) clearConsent();
    }

    void setWorkspaceSheet(boolean open) {
        workspaceSheet = open;
        if (open) clearConsent();
    }

    void setPictureInPicture(boolean active) {
        pictureInPicture = active;
        if (active) clearConsent();
    }

    boolean authorize(Page page, String selection, long now) {
        if (!canUseOwnerActions() || page == null) return false;
        consent = new Context(page, selection);
        expiresAt = now + CONSENT_MILLIS;
        return true;
    }

    void pageChanged(Page page) {
        if (consent != null && !Objects.equals(consent.page(), page)) clearConsent();
    }

    Context consume(Page page, long now) {
        var authorized = consent;
        clearConsent();
        return authorized != null && canUseOwnerActions() && now < expiresAt
                && authorized.page().equals(page) ? authorized : null;
    }

    void clearConsent() { consent = null; }

    static MiniBrowserKit.Mode requestedMode(String mode, boolean wide) {
        return switch (mode) {
            case "float" -> MiniBrowserKit.Mode.FLOAT;
            case "dock" -> wide ? MiniBrowserKit.Mode.DOCK_SIDE : MiniBrowserKit.Mode.DOCK_BOTTOM;
            case "bubble" -> MiniBrowserKit.Mode.BUBBLE;
            case "full" -> MiniBrowserKit.Mode.FULL;
            default -> null;
        };
    }

    static String wireMode(MiniBrowserKit.Mode mode) {
        return switch (mode) {
            case FLOAT -> "float";
            case DOCK_BOTTOM, DOCK_SIDE -> "dock";
            case BUBBLE -> "bubble";
            case FULL -> "full";
        };
    }
}
