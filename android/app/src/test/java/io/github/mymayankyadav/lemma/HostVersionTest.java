package io.github.mymayankyadav.lemma;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import io.github.mymayankyadav.lemma.bridge.LifeBridgeFacade;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.Test;

public class HostVersionTest {
    @Test public void advertisesExactlyTheSupportedCapacitorMethods() {
        Set<String> declared = Arrays.stream(LemmaNativePlugin.class.getDeclaredMethods())
            .filter(method -> method.isAnnotationPresent(PluginMethod.class))
            .map(Method::getName)
            .collect(Collectors.toSet());
        assertEquals(Set.of(
            "keyTap", "setSecureWindow", "confirmAppLock", "setSession", "clearSession", "moneyIntakeStatus", "moneyIntakeSet",
            "openMoneyNotificationSettings", "moneyIntakePending", "moneyIntakeAck", "moneyIntakeReconcile",
            "moneyIntakeForgetDeletedOwner", "moneyIntakeBackfill", "moneyUnlock", "moneyOpenUpi",
            "timerUpdate", "timerClear", "timerPendingActions", "timerAckActions", "pushToken",
            "notificationStatus", "requestNotifications", "openNotificationSettings", "openExactAlarmSettings",
            "remindersSet", "studyModeStatus", "studyModeSetEnabled", "openStudyModeSettings",
            "calendarStatus", "calendarRequest", "calendarList", "calendarSync", "calendarRemoveAll",
            "calendarBusy", "shareTake", "shareAck", "voiceAvailable", "voiceRecognise", "shortcutsSet", "shareFile", "lineFrame"
        ), declared);
    }

    @Test public void registersTheVersionedLifePluginWithAllPromiseMethods() {
        assertEquals(List.of(LemmaNativePlugin.class, LifeBridgeFacade.class), MainActivity.APP_PLUGINS);
        assertEquals("LemmaLife", LifeBridgeFacade.class.getAnnotation(CapacitorPlugin.class).name());
        assertEquals(5, LifeBridgeFacade.BRIDGE_VERSION);
        Set<String> advertised = Arrays.stream(LifeBridgeFacade.class.getDeclaredMethods())
            .filter(method -> method.isAnnotationPresent(PluginMethod.class))
            .peek(method -> assertEquals(PluginMethod.RETURN_PROMISE, method.getAnnotation(PluginMethod.class).returnType()))
            .map(Method::getName)
            .collect(Collectors.toSet());
        assertEquals(Set.of(
            "lifeCapabilities", "browserOpen", "browserDrive", "browserWatch", "browserSessions", "browserStop",
            "browserPeek", "browserPeekSet", "browserPeekClose", "browserPeekContext",
            "browserSearchLocal", "browserSuggest", "browserSettingsOpen", "browserOpenTab",
            "siteConnect", "siteForget", "siteStatus", "siteAccessList", "siteAccessRevoke",
            "rulesGet", "rulesSet", "lookupWindowStart", "lookupStop",
            "lookupStatus", "approvalsPending", "approvalDecide", "intakeSettings", "intakeSet", "openNotificationAccess",
            "openRestrictedSettingsHelp", "healthStatus", "healthRequest", "usageStatus", "openUsageAccess", "usageSet",
            "memorySignals", "mailImapStatus", "mailImapConnect", "localMeasure", "phoneDataOpen", "deviceRevokeSelf", "setSecureWindow",
            "confirmAppLock"
        ), advertised);
    }

    @Test public void preservesEmbeddedCoreDispatchAndRefusals() throws Exception {
        Path checkout = Path.of(System.getProperty("lemma.checkout"));
        Path fixture = checkout.resolve("android/app/src/test/js/host-version-fixture.mjs");
        for (String scenario : List.of("legacy", "versioned", "unknown", "absent", "malformed",
                "foreign", "frame", "no-transport")) {
            assertNodeSucceeds(checkout, scenario, "--import", "tsx", fixture.toString(),
                checkout.toString(), scenario, "legacy");
        }
    }

    @Test public void verifiesArtifactPinsAndBridgeCompatibility() throws Exception {
        Path checkout = Path.of(System.getProperty("lemma.checkout"));
        assertNodeSucceeds(checkout, "Android artifacts and bridge compatibility", "--test",
            "android/buildSrc/lemma-artifacts.test.mjs", "android/app/src/test/js/bridge-compatibility.test.mjs");
    }

    private static void assertNodeSucceeds(Path checkout, String label, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("node"));
        command.addAll(Arrays.asList(arguments));
        Process process = new ProcessBuilder(command)
            .directory(checkout.toFile())
            .redirectErrorStream(true)
            .start();
        try {
            assertTrue(label + " did not finish", process.waitFor(20, TimeUnit.SECONDS));
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(label + "\n" + output, 0, process.exitValue());
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
