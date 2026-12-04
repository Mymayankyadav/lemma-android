package io.github.mymayankyadav.lemma;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.getcapacitor.PluginMethod;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.Test;

public class HostVersionTest {
    @Test public void keepsExactlyTheExistingCapacitorMethods() {
        Set<String> declared = Arrays.stream(LemmaNativePlugin.class.getDeclaredMethods())
            .filter(method -> method.isAnnotationPresent(PluginMethod.class))
            .map(Method::getName)
            .collect(Collectors.toSet());
        assertEquals(Set.of(
            "keyTap", "setSession", "clearSession", "moneyIntakeStatus", "moneyIntakeSet",
            "openMoneyNotificationSettings", "moneyIntakePending", "moneyIntakeAck", "moneyIntakeReconcile",
            "moneyIntakeForgetDeletedOwner", "moneyIntakeBackfill", "moneyUnlock", "moneyOpenUpi",
            "timerUpdate", "timerClear", "timerPendingActions", "timerAckActions", "pushToken",
            "notificationStatus", "requestNotifications", "openNotificationSettings", "openExactAlarmSettings",
            "remindersSet", "studyModeStatus", "studyModeSetEnabled", "openStudyModeSettings",
            "calendarStatus", "calendarRequest", "calendarList", "calendarSync", "calendarRemoveAll",
            "calendarBusy", "shareTake", "shareAck", "voiceAvailable", "voiceRecognise", "shortcutsSet", "shareFile"
        ), declared);
    }

    @Test public void preservesEmbeddedCoreDispatchAndRefusals() throws Exception {
        Path checkout = Path.of(System.getProperty("lemma.checkout"));
        Path fixture = checkout.resolve("android/app/src/test/js/host-version-fixture.mjs");
        for (String scenario : List.of("legacy", "versioned", "unknown", "absent", "malformed",
                "foreign", "frame", "no-transport")) {
            Process process = new ProcessBuilder("node", "--import", "tsx", fixture.toString(),
                checkout.toString(), scenario, "legacy")
                .directory(checkout.toFile())
                .redirectErrorStream(true)
                .start();
            try {
                assertTrue(scenario + " did not finish", process.waitFor(20, TimeUnit.SECONDS));
                String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertEquals(scenario + "\n" + output, 0, process.exitValue());
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
        }
    }
}
