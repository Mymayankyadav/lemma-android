package io.github.mymayankyadav.lemma;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ShellInvariantsTest {
    private static final String CONFIG = "capacitor.config.json";
    private static final String MANIFEST = "android/app/src/main/AndroidManifest.xml";
    private static final String APP_GRADLE = "android/app/build.gradle";
    private static final String ROOT_GRADLE = "android/build.gradle";
    private static final String PACKAGE = "io.github.mymayankyadav.lemma";
    private static final String FCM_ONLY = "Firebase is approved only for Cloud Messaging";

    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    private final Path checkout = Path.of(System.getProperty("lemma.checkout"));

    @Test public void acceptsCommunityShell() throws Exception {
        assertAccepted(checkout);
    }

    @Test public void rejectsChangedPackageInConfigOrGradle() throws Exception {
        assertRejected(mutate(CONFIG, PACKAGE, "com.example.wrong"), "wrong package");
        assertRejected(mutate(APP_GRADLE, "applicationId \"" + PACKAGE + "\"",
                "applicationId \"com.example.wrong\""), "wrong package");
    }

    @Test public void rejectsChangedStartPathOrOrigin() throws Exception {
        assertRejected(mutate(CONFIG, "\"/lemma/\"", "\"/wrong/\""), "missing launch path");
        assertRejected(mutate(CONFIG, "\"https\"", "\"http\""), "https://localhost");
        assertRejected(mutate(CONFIG, "\"androidScheme\"", "\"hostname\": \"example.org\", \"androidScheme\""),
                "https://localhost");
        assertRejected(mutate(CONFIG, "\"androidScheme\"", "\"url\": \"https://example.org\", \"androidScheme\""),
                "https://localhost");
    }

    @Test public void rejectsMissingAppLinksOrSignInCallback() throws Exception {
        assertRejected(mutate(MANIFEST, "android:autoVerify=\"true\"", ""), "missing asset-links");
        assertRejected(mutate(MANIFEST, "android:host=\"auth\"", "android:host=\"other\""), "missing sign-in callback");
    }

    @Test public void rejectsForbiddenPermissions() throws Exception {
        String allowed = "<uses-permission android:name=\"android.permission.INTERNET\" />";
        for (String permission : new String[] {
                "CAMERA", "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION", "READ_CONTACTS", "RECORD_AUDIO",
                "USE_EXACT_ALARM", "PACKAGE_USAGE_STATS", "FOREGROUND_SERVICE", "SYSTEM_ALERT_WINDOW",
                "READ_EXTERNAL_STORAGE", "READ_MEDIA_IMAGES"
        }) {
            String denied = "<uses-permission android:name=\"android.permission." + permission + "\" />";
            assertRejected(mutate(MANIFEST, allowed, allowed + "\n    " + denied), "forbidden permission " + permission);
        }
    }

    @Test public void rejectsGoogleServicesPluginAndOtherFirebaseLibraries() throws Exception {
        String plugin = "classpath 'com.android.tools.build:gradle";
        assertRejected(mutate(ROOT_GRADLE, plugin,
                "classpath 'com.google.gms:google-services:4.4.4'\n        " + plugin), "without the google-services plugin");
        for (String artifact : new String[] {"firebase-analytics:22.0.0", "firebase-crashlytics:19.0.0", "firebase-bom:33.0.0"}) {
            assertRejected(mutate(APP_GRADLE, "dependencies {",
                    "dependencies {\n    implementation 'com.google.firebase:" + artifact + "'"), FCM_ONLY);
        }
    }

    @Test public void acceptsFirebaseMessaging() throws Exception {
        assertAccepted(mutate(APP_GRADLE, "firebase-messaging:24.1.0", "firebase-messaging:25.0.0"));
    }

    @Test public void rejectsBackupsAndReleaseWebViewDebugging() throws Exception {
        assertRejected(mutate(MANIFEST, "android:allowBackup=\"false\"", "android:allowBackup=\"true\""),
                "backups must stay off");
        assertRejected(mutate(CONFIG, "\"webContentsDebuggingEnabled\": false", "\"webContentsDebuggingEnabled\": true"),
                "WebView debugging must stay off");
    }

    private Path mutate(String path, String before, String after) throws IOException {
        Path fixture = temp.newFolder().toPath();
        for (String file : new String[] {CONFIG, MANIFEST, APP_GRADLE, ROOT_GRADLE}) {
            String content = new String(Files.readAllBytes(checkout.resolve(file)), StandardCharsets.UTF_8);
            if (file.equals(path)) {
                assertTrue("Mutation anchor missing in " + path, content.contains(before));
                content = content.replace(before, after);
            }
            Path target = fixture.resolve(file);
            Files.createDirectories(target.getParent());
            Files.write(target, content.getBytes(StandardCharsets.UTF_8));
        }
        return fixture;
    }

    private void assertAccepted(Path root) throws Exception {
        Result result = check(root);
        assertEquals(result.output(), 0, result.status());
        assertTrue(result.output(), result.output().contains("Android shell OK"));
    }

    private void assertRejected(Path root, String message) throws Exception {
        Result result = check(root);
        assertNotEquals(result.output(), 0, result.status());
        assertTrue(result.output(), result.output().contains(message));
    }

    private Result check(Path root) throws IOException, InterruptedException {
        Process process = new ProcessBuilder("node", checkout.resolve("android/scripts/check-shell.mjs").toString(),
                root.toString()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Result(process.waitFor(), output);
    }

    private record Result(int status, String output) {}
}
