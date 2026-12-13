package io.github.mymayankyadav.lemma.browser.features

/**
 * A34 · why the live (attached or recorded) Companion path is or is not available on this device, and what to tell the
 * owner when attaching a chat cannot start. Ask itself never depends on this: without the live path it hands the
 * question to Claude on the device ([LocalHandOffs]).
 */
enum class CompanionAvailability {
    READY, ANDROID_TOO_OLD, NOT_STARTED, NOT_SIGNED_IN;

    companion object {
        /** The relay needs SDK 30, the native browser Activity, the life gateway, Core access and a signed-in identity. */
        @JvmStatic
        fun of(sdk: Int, hasBrowserActivity: Boolean, hasGateway: Boolean, hasCore: Boolean, signedIn: Boolean): CompanionAvailability = when {
            sdk < 30 -> ANDROID_TOO_OLD
            !hasBrowserActivity || !hasGateway || !hasCore -> NOT_STARTED
            !signedIn -> NOT_SIGNED_IN
            else -> READY
        }

        /** The sentence shown when "Keep Claude here" cannot produce a code; it says what to do next. */
        @JvmStatic
        fun attachMessage(availability: CompanionAvailability): String = when (availability) {
            ANDROID_TOO_OLD -> "Attaching a chat needs Android 11 or later. Ask still opens Claude."
            NOT_STARTED -> "Lemma is still starting. Wait a moment, close the Ask panel and open it again."
            NOT_SIGNED_IN -> "Sign in to Lemma, then reopen Ask to attach a chat. Ask still opens Claude."
            READY -> "Could not attach a chat. Check that you are online and signed in to Lemma, then try Keep Claude here again."
        }
    }
}
