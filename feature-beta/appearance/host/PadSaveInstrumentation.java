package io.github.mymayankyadav.lemma.canary;

import static io.github.mymayankyadav.lemma.canary.AppearanceInstrumentation.require;
import static io.github.mymayankyadav.lemma.canary.AppearanceInstrumentation.waitFor;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.view.KeyEvent;
import android.view.WindowInsets;
import android.view.accessibility.AccessibilityNodeInfo;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import org.json.JSONObject;

/** Exercises the launcher's existing Pad controls and the Android system chooser on a wiped AVD. */
final class PadSaveInstrumentation {
    private static final String FIXTURE = "LemmaPadSaveAsFixture";
    private static final String DIRECTORY = "/sdcard/Download/" + FIXTURE;
    private static final String BACKUP = "lemma-pad.json";
    private static final String HTML = "lemma-pad.html";
    private static final String ROUTE = "#/pad?path=real-analysis&checkpoint=CP4";
    static final String NOTES = "Synthetic Pad ∑ & <script>window.padExecuted=true</script>\nkeep this draft";
    private static final Set<String> PICKERS = Set.of("com.android.documentsui", "com.google.android.documentsui");
    private final AppearanceInstrumentation test;
    private final AppearanceActivity activity;
    private String padRoute;

    PadSaveInstrumentation(AppearanceInstrumentation test, AppearanceActivity activity) {
        this.test = test;
        this.activity = activity;
    }

    void run() throws Exception {
        openPad();
        waitFor("owned Pad save generation", () -> test.truthUnchecked("!!window.lemmaPadSaveGeneration"));
        enterNotesAndInk();
        try (var asset = test.getContext().getAssets().open("pad-fixture.js")) {
            test.evaluate(new String(asset.readAllBytes(), StandardCharsets.UTF_8));
        }
        JSONObject expected = new JSONObject(test.evaluate("window.padExpected = PadSaveFixture.snapshot()"));
        require(expected.getJSONObject("edit").getString("text").equals(NOTES),
            "The installed Pad snapshot lost the synthetic text");

        attempt(true);
        chooseFixture();
        save();
        status("Pad copy saved.");
        String backup = read(BACKUP);
        require(backup.equals(expected.getString("backup")), "Saved JSON differs from the pinned export bytes");

        attempt(false);
        chooseFixture();
        save();
        status("Pad copy saved.");
        String html = read(HTML);
        require(html.equals(expected.getString("html")), "Saved HTML differs from the pinned export bytes");
        require(test.truth("""
            PadSaveFixture.verify(%s, %s, window.padExpected)
              .then(result => window.padRoundtrip = result)
              .catch(() => window.padRoundtrip = false);
            true
            """.formatted(JSONObject.quote(backup), JSONObject.quote(html))), "Could not invoke Core's importer");
        waitFor("strict Core JSON import and inert HTML", () -> test.truthUnchecked("window.padRoundtrip === true"));
        test.report("PAD_SAVE system_create_document exact_utf8 json_core_roundtrip inert_html synthetic_notes_ink");
        test.report("PAD_SAVE_BYTES json=" + recordedDigest(BACKUP, expected.getString("backup"))
            + " html=" + recordedDigest(HTML, expected.getString("html")));

        // Use two requests in a single page turn: only the real export control may open a picker.
        require(test.truth("""
            (() => {
              const button = [...document.querySelectorAll('[aria-label="Pad export"] button')]
                .find(control => control.textContent.trim() === 'Export Pad backup');
              const bridge = window.lemmaPadSave, generation = window.lemmaPadSaveGeneration;
              const id = '11111111111111111111111111111111';
              window.padCancelReceipts = [];
              window.observeCancelReceipt = event => window.padCancelReceipts.push(event.data);
              bridge.addEventListener('message', window.observeCancelReceipt);
              button.click();
              bridge.postMessage('1|' + generation + '|' + id + '|b|' + window.padExpected.backup);
              return true;
            })()
            """), "Could not exercise an overlapping save request");
        waitFor("system picker for cancellation", () -> picker() != null && !test.onMain(activity::hasWindowFocus));
        cancelPicker();
        status("Save As cancelled. Your Pad is unchanged.");
        require(test.truth("""
            (() => {
              const replies = window.padCancelReceipts;
              window.lemmaPadSave.removeEventListener('message', window.observeCancelReceipt);
              return replies.length === 2 && replies[0] === '11111111111111111111111111111111|refused'
                && /^[0-9a-f]{32}\\|cancelled$/.test(replies[1]);
            })()
            """), "Concurrent request and real picker cancel did not return exactly one refusal then one cancellation");
        require(read(BACKUP).equals(backup) && read(HTML).equals(html), "Cancel or repeat changed an existing fixture");
        require(Set.copyOf(test.shell("find " + DIRECTORY + " -type f").lines().toList()).equals(
            Set.of(DIRECTORY + "/" + BACKUP, DIRECTORY + "/" + HTML)), "Cancel or repeat created an extra synthetic document");
        unchangedDraft();
        test.report("PAD_SAVE_CANCEL real_picker_cancel no_success no_new_file repeated_request_refused");

        failWrite();
        unchangedDraft();
        test.report("PAD_SAVE_ERROR authorized_local_open_failed no_success draft_preserved");

        leaseBoundaries(html);
        test.report("PAD_SAVE_COMMIT retired_before_write_zero_bytes retired_after_write_keeps_bytes_no_receipt");

        denyInvalidRequests(backup, html);
        test.report("PAD_SAVE_DENIAL wrong_route stale_generation observed_csp_frame_denial native_frame_guard bad_format bad_payload oversized invalid_destination");

        require(test.truth("""
            window.padRetiredReplies = [];
            window.lemmaPadSave.addEventListener('message', event => window.padRetiredReplies.push(event.data));
            true
            """), "Could not observe the retiring document's actual message port");
        attempt(true);
        chooseFixture();
        editPickerFilename("lemma-stale.json");
        require(test.truth("history.pushState(history.state, '', '#/settings'); true"),
            "Could not retire the Pad route while the picker was showing");
        waitFor("native host observed navigation with the picker still open", () -> test.onMain(() ->
            activity.getBridge().getWebView().getUrl().endsWith("#/settings")) && picker() != null);
        save();
        waitFor("host regained focus after stale selection", () -> test.onMain(activity::hasWindowFocus));
        require(statFixture(DIRECTORY + "/lemma-stale.json").startsWith("0 regular"),
            "The picker wrote a payload after its owning Pad route was retired");
        require(test.truth("window.padRetiredReplies.length === 0"), "A retired Pad received a native receipt");
        require(test.truth("document.querySelector('[aria-label=\"Local Pad workspace\"]')?.textContent.includes('Pad copy saved.') !== true"),
            "A retired route received a false success");
        test.report("PAD_SAVE_LIFECYCLE picker_return_after_navigation payload_discarded");
    }

    void cancelPicker() throws Exception {
        // DocumentsUI Back can dismiss the IME or walk out of Download before cancelling the request.
        for (int step = 1; step <= 4 && !test.onMain(activity::hasWindowFocus); step++) {
            require(picker() != null, "The system picker lost the active window before Back");
            var input = test.getUiAutomation();
            long at = SystemClock.uptimeMillis();
            require(input.injectInputEvent(new KeyEvent(at, at, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0), true)
                    && input.injectInputEvent(new KeyEvent(at, at, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0), true),
                "Android rejected Back on the system picker");
            test.getUiAutomation().waitForIdle(250, 4_000);
            waitFor("picker Back transition", () -> test.onMain(activity::hasWindowFocus) || picker() != null);
            test.report("PAD_PICKER_BACK step=" + step + " picker_open=" + (picker() != null)
                + " host_focused=" + test.onMain(activity::hasWindowFocus));
        }
        waitFor("real chooser closed and host has focus",
            () -> test.onMain(activity::hasWindowFocus) && picker() == null);
    }

    void openPad() throws Exception {
        openPad("CP4 · Compactness", ROUTE);
    }

    void openPad(String label, String route) throws Exception {
        test.click("a[href='#/settings']", null);
        test.click("a[href='#/settings?section=data']", null);
        test.click("a[href='#/pad']", "Open saved notes");
        test.click("button[aria-label^='Path:']", null);
        test.click("label.v7-radio-row, button[role=option]", "Real Analysis");
        chooseCheckpoint(label);
        awaitPad(route);
    }

    void chooseCheckpoint(String label) throws Exception {
        test.evaluate("window.padFixturePreviousEditor = {route:location.hash, field:document.querySelector('textarea.local-pad-paper')}");
        test.click("button[aria-label^='Checkpoint:']", null);
        test.click("label.v7-radio-row, button[role=option]", label);
    }

    void awaitPad(String route) throws Exception {
        padRoute = route;
        awaitStableEditor();
        test.evaluate("delete window.padFixturePreviousEditor");
    }

    private void awaitStableEditor() throws Exception {
        require(padRoute != null, "Pad fixture must open a checkpoint first");
        require(test.truth("""
            (() => {
              const route = %s;
              const code = new URLSearchParams(route.split('?')[1]).get('checkpoint');
              const transition = window.padFixturePreviousEditor;
              const editor = () => {
                const section = document.querySelector('section[aria-label="Selected checkpoint Pad"]');
                const heading = section?.querySelector('h2')?.textContent;
                const field = section?.querySelector('textarea.local-pad-paper');
                return location.hash === route && window.lemmaPadSaveGeneration && field?.getClientRects().length
                  && heading?.split(' · ')[0] === code
                  && !field.closest('[inert]') && (transition?.route === route || field !== transition?.field) ? field : null;
              };
              const readiness = {field:null};
              window.padFixtureEditor = readiness;
              let previous, drawn = 0;
              const frame = () => {
                const field = editor();
                drawn = field && field === previous ? drawn + 1 : 0;
                previous = field;
                if (drawn >= 2) readiness.field = field;
                else requestAnimationFrame(frame);
              };
              requestAnimationFrame(frame);
              return true;
            })()
            """.formatted(JSONObject.quote(padRoute))), "Could not observe the actual Pad editor");
        try {
            waitFor("settled Local Pad editor for " + padRoute, () ->
                test.onMain(activity::hasWindowFocus) && test.truthUnchecked("""
                    (() => {
                      const field = window.padFixtureEditor?.field;
                      return location.hash === %s && !!field?.isConnected && field === document.querySelector('textarea.local-pad-paper');
                    })()
                    """.formatted(JSONObject.quote(padRoute))));
        } catch (AssertionError failure) {
            throw new AssertionError(failure.getMessage() + " state=" + padEditorState(), failure);
        }
    }

    void enterNotesAndInk() throws Exception {
        setNotes(NOTES);
        drawInkDot();
    }

    void setNotes(String notes) throws Exception {
        awaitStableEditor();
        String result = test.evaluate("""
            (() => {
              const field = window.padFixtureEditor?.field;
              const text = %s;
              if (location.hash !== %s || !field?.isConnected || field !== document.querySelector('textarea.local-pad-paper'))
                return 'Selected editor retired before entry';
              try {
                Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value').set.call(field, text);
                field.setSelectionRange(text.length, text.length);
                field.dispatchEvent(new Event('input', {bubbles:true}));
                return true;
              } catch (failure) {
                return {name:failure.name,message:failure.message};
              }
            })()
            """.formatted(JSONObject.quote(notes), JSONObject.quote(padRoute)));
        if (!"true".equals(result)) {
            throw new AssertionError("Could not enter synthetic Pad notes on " + padRoute + " result=" + result + " state=" + padEditorState());
        }
        try {
            waitFor("exact notes on the same live Pad editor", () -> test.truthUnchecked("""
                (() => {
                  const field = window.padFixtureEditor?.field;
                  return location.hash === %s && !!field?.isConnected && field === document.querySelector('textarea.local-pad-paper')
                    && field.value === %s;
                })()
                """.formatted(JSONObject.quote(padRoute), JSONObject.quote(notes))));
        } catch (AssertionError failure) {
            throw new AssertionError(failure.getMessage() + " state=" + padEditorState(), failure);
        }
    }

    private String padEditorState() throws Exception {
        return test.evaluate("""
            (() => {
              const field = document.querySelector('textarea.local-pad-paper'), observed = window.padFixtureEditor?.field;
              return {route:location.hash, checkpoint:document.querySelector('section[aria-label="Selected checkpoint Pad"] h2')?.textContent,
                generation:!!window.lemmaPadSaveGeneration, field:!!field, visible:!!field?.getClientRects().length,
                observedConnected:!!observed?.isConnected, sameField:field === observed};
            })()
            """);
    }

    private void drawInkDot() throws Exception {
        test.runOnMainSync(() -> {
            var insets = activity.getWindow().getInsetsController();
            if (insets != null) insets.hide(WindowInsets.Type.ime());
        });
        waitFor("Android IME hidden in the foreground Pad", () -> test.onMain(() -> {
            var decor = activity.getWindow().getDecorView();
            var insets = decor.getRootWindowInsets();
            return decor.hasWindowFocus() && insets != null && !insets.isVisible(WindowInsets.Type.ime());
        }));
        require(test.truth("""
            (() => {
              const paper = document.querySelector('svg.local-pad-ink');
              paper.scrollIntoView({block:'center',behavior:'instant'});
              const sample = () => {
                const v = visualViewport, r = paper.getBoundingClientRect();
                return [v.width,v.height,v.offsetLeft,v.offsetTop,v.scale,r.x,r.y,r.width,r.height].join(',');
              };
              window.padInkViewportStable = false;
              let previous = sample(), stableFrames = 0;
              const settle = () => {
                const current = sample();
                stableFrames = current === previous ? stableFrames + 1 : 0;
                previous = current;
                if (stableFrames >= 2) window.padInkViewportStable = true;
                else requestAnimationFrame(settle);
              };
              requestAnimationFrame(settle);
              return true;
            })()
            """), "Could not bring the actual Pad paper into view");
        waitFor("settled Pad drawing bounds and visual viewport", () -> test.truthUnchecked("window.padInkViewportStable === true"));
        test.waitForDrawnWebView("Pad ink");
        String point = """
            (() => {
              const svg = document.querySelector('svg.local-pad-ink');
              const r = svg.getBoundingClientRect(), v = visualViewport;
              const left = Math.max(0,r.left), right = Math.min(v.width,r.right);
              const top = Math.max(0,r.top), bottom = Math.min(v.height,r.bottom);
              if (right <= left || bottom <= top) return null;
              for (const fx of [.5,.25,.75]) for (const fy of [.5,.25,.75]) {
                const x = left+(right-left)*fx, y = top+(bottom-top)*fy;
                if (svg.contains(document.elementFromPoint(x,y))) return {x,y,dpr:devicePixelRatio,
                  layoutWidth:innerWidth, viewport:[v.width,v.height,v.offsetLeft,v.offsetTop,v.scale]};
              }
              return null;
            })()
            """;
        waitFor("visible hit on Pad SVG", () -> test.truthUnchecked("(" + point + ") !== null"));
        var hit = new JSONObject(test.evaluate(point));
        var display = test.visibleWebView();
        require(display != null, "Pad WebView is not in the foreground");
        var viewport = hit.getJSONArray("viewport");
        double dpr = hit.getDouble("dpr");
        require(viewport.getDouble(2) == 0 && viewport.getDouble(3) == 0 && viewport.getDouble(4) == 1
                && Math.abs(hit.getDouble("layoutWidth") * dpr - display.width()) <= 3,
            "Could not map Pad ink viewport to Android pixels: " + hit + " WebView=" + display);
        int x = (int) Math.round(display.x() + hit.getDouble("x") * dpr);
        int y = (int) Math.round(display.y() + hit.getDouble("y") * dpr);
        require(display.visible().contains(x, y), "Pad ink touch missed the WebView: " + hit + " WebView=" + display);
        require(test.truth("""
            (() => {
              window.padInkTouch = null;
              const paper = document.querySelector('svg.local-pad-ink');
              paper.addEventListener('pointerdown', event => {
                window.padInkTouch = {trusted:event.isTrusted,type:event.pointerType,owned:paper.contains(event.target)};
              }, {once:true,capture:true});
              return true;
            })()
            """), "Could not observe the real pointer on the Pad drawing surface");
        test.shell("input touchscreen tap " + x + " " + y);
        waitFor("completed Pad ink from trusted Android touch", () -> test.truthUnchecked("""
            window.padInkTouch?.trusted === true && window.padInkTouch.type === 'touch' && window.padInkTouch.owned &&
            /^M\\d+ \\d+h\\.01$/.test(document.querySelector('svg.local-pad-ink path:not([opacity])')?.getAttribute('d')||'')
            """));
        test.report("PAD_INK_TOUCH ime_hidden viewport_settled trusted_touch svg_owned screen_pixels=" + x + "," + y);
    }

    void attempt(boolean json) throws Exception {
        test.click("[aria-label='Pad export'] button", json ? "Export Pad backup" : "Export readable Pad");
        waitFor("Android system create-document chooser", () -> picker() != null);
    }

    AccessibilityNodeInfo picker() {
        var root = test.getUiAutomation().getRootInActiveWindow();
        return root != null && root.getPackageName() != null && PICKERS.contains(root.getPackageName().toString()) ? root : null;
    }

    private AccessibilityNodeInfo namedPickerControl(String label) {
        var root = picker();
        if (root == null) return null;
        for (var node : root.findAccessibilityNodeInfosByText(label)) {
            if (node.getText() != null && label.equalsIgnoreCase(node.getText().toString())) {
                for (var target = node; target != null; target = target.getParent()) {
                    if (target.isClickable() && target.isEnabled() && target.isVisibleToUser()) return target;
                }
            }
        }
        return null;
    }

    private void chooseFixture() {
        // The production start location is primary:Download. The test selects its own subfolder.
        pick(FIXTURE);
        waitFor("Save control in the owned folder", () -> namedPickerControl("Save") != null);
    }

    void pick(String name) {
        waitFor("system picker control " + name, () -> namedPickerControl(name) != null);
        require(namedPickerControl(name).performAction(AccessibilityNodeInfo.ACTION_CLICK),
            "Could not select the owned picker entry " + name);
    }

    private void editPickerFilename(String name) {
        waitFor("system file name field", () -> nameField(picker()) != null);
        var value = new Bundle();
        value.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, name);
        require(nameField(picker()).performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, value),
            "Could not name the synthetic stale selection");
    }

    private static AccessibilityNodeInfo nameField(AccessibilityNodeInfo node) {
        if (node == null) return null;
        if ("android.widget.EditText".contentEquals(node.getClassName()) && node.isEditable()) return node;
        for (int index = 0; index < node.getChildCount(); index++) {
            var child = nameField(node.getChild(index));
            if (child != null) return child;
        }
        return null;
    }

    void save() {
        waitFor("system Save button", () -> namedPickerControl("Save") != null);
        require(namedPickerControl("Save").performAction(AccessibilityNodeInfo.ACTION_CLICK),
            "Could not explicitly confirm the system destination");
    }

    void status(String text) {
        String label = "document.querySelector('[aria-label=\"Local Pad workspace\"] > p[role=status]')?.textContent";
        try {
            waitFor(text, () -> test.onMain(activity::hasWindowFocus) && test.truthUnchecked(label + " === " + JSONObject.quote(text)));
        } catch (AssertionError failure) {
            test.report("PAD_PICKER_STATUS picker_open=" + (picker() != null) + " host_focused="
                + test.onMain(activity::hasWindowFocus) + " cancellation_receipts="
                + test.truthUnchecked("window.padCancelReceipts?.some(value => value.endsWith('|cancelled')) === true"));
            throw failure;
        }
    }

    private String read(String name) throws Exception {
        return test.shell("cat " + DIRECTORY + "/" + name);
    }

    private String statFixture(String path) throws Exception {
        return test.shell("stat -c %s:%F " + path).trim().replaceFirst(":", " ");
    }

    private String recordedDigest(String name, String expected) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(expected.getBytes(StandardCharsets.UTF_8));
        var hex = new StringBuilder();
        for (byte value : digest) hex.append(Character.forDigit((value & 0xff) >>> 4, 16))
            .append(Character.forDigit(value & 0x0f, 16));
        String witness = test.shell("sha256sum " + DIRECTORY + "/" + name);
        require(witness.startsWith(hex + " "), "Raw file digest differs from the pinned Core exporter");
        return hex.toString();
    }

    private void unchangedDraft() throws Exception {
        require(test.truth("""
            document.querySelector('textarea.local-pad-paper')?.value === %s &&
            !!document.querySelector('svg.local-pad-ink path:not([opacity])')
            """.formatted(JSONObject.quote(NOTES))), "Save As altered the current Pad");
    }

    private void failWrite() throws Exception {
        Uri owned = ownedHtml();
        int access = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        require(activity.checkUriPermission(owned, Process.myPid(), Process.myUid(), access) == PackageManager.PERMISSION_GRANTED,
            "The real chooser did not grant the exact local fixture URI");
        String original = read(HTML);
        sendTestResult(owned, access);
        require(read(HTML).equals(original), "The canary accepted replacement of an existing document");
        String file = DIRECTORY + "/" + HTML;
        String parked = file + ".original";
        test.shell("mv " + file + " " + parked);
        require(original.equals(read(HTML + ".original")) && statFixture(file).isEmpty(),
            "The existing synthetic HTML did not move to its owned fixture sibling");
        try {
            test.shell("mkdir " + file);
            require(statFixture(file).endsWith(" directory"), "The test-only destination is not a directory");
            var unavailable = new PadDocuments.WriteLease();
            require(!PadDocuments.write(activity.getContentResolver(), owned, new byte[]{1}, unavailable)
                    && unavailable.finish(false) == PadDocuments.Receipt.FAILED,
                "The platform unexpectedly opened the fixture directory for writing");
            sendTestResult(owned, access);
        } finally {
            test.shell("rmdir " + file);
            require(statFixture(file).isEmpty(), "Could not remove the owned failure directory");
            test.shell("mv " + parked + " " + file);
            require(original.equals(read(HTML)) && statFixture(parked).isEmpty(), "Could not restore the disposable HTML fixture");
        }
    }

    private static Uri ownedHtml() {
        return DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download/" + FIXTURE + "/" + HTML);
    }

    private void leaseBoundaries(String html) throws Exception {
        // The real system chooser granted this exact synthetic file. Only this companion empties it for the two lease cases.
        var resolver = activity.getContentResolver();
        Uri owned = ownedHtml();
        try (var empty = resolver.openFileDescriptor(owned, "rwt")) {
            require(empty != null, "Could not reset the disposable HTML bytes");
        }
        String path = DIRECTORY + "/" + HTML;
        require(statFixture(path).startsWith("0 regular"), "Synthetic lease witness did not begin empty");
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        var before = new PadDocuments.WriteLease();
        before.retire();
        require(!PadDocuments.write(resolver, owned, bytes, before), "A retired lease crossed the write boundary");
        var cancelled = before.finish(false);
        require(cancelled == PadDocuments.Receipt.CANCELLED && before.delivery(cancelled) == null
                && statFixture(path).startsWith("0 regular"), "Retirement before commit did not preserve the empty witness");
        var after = new PadDocuments.WriteLease();
        require(PadDocuments.write(resolver, owned, bytes, after), "The platform did not write the exact lease witness");
        after.retire(); // Retire after the output closed and before its receipt can reach the document.
        var committed = after.finish(true);
        require(committed == PadDocuments.Receipt.SAVED && after.delivery(committed) == null && html.equals(read(HTML)),
            "Retirement changed the committed bytes or exposed the retired document to its receipt");
    }

    private void sendTestResult(Uri owned, int access) throws Exception {
        var createHtml = new IntentFilter(Intent.ACTION_CREATE_DOCUMENT);
        createHtml.addCategory(Intent.CATEGORY_OPENABLE);
        createHtml.addDataType("text/html");
        var intercepted = test.addMonitor(createHtml,
            new Instrumentation.ActivityResult(Activity.RESULT_OK, new Intent().setData(owned).addFlags(access)), true);
        try {
            test.click("[aria-label='Pad export'] button", "Export readable Pad");
            status("Could not save a Pad copy. Your Pad is unchanged.");
            require(intercepted.getHits() == 1, "Fixture did not drive the same document-result handler");
        } finally {
            test.removeMonitor(intercepted);
        }
    }

    private void denyInvalidRequests(String backup, String html) throws Exception {
        expectRefused("x", JSONObject.quote(backup), "window.lemmaPadSaveGeneration");
        expectRefused("b", JSONObject.quote(backup.replace("\"version\":1", "\"version\":1,\"uri\":\"content://foreign/file\"")),
            "window.lemmaPadSaveGeneration");
        expectRefused("h", JSONObject.quote(html.replace("</pre>", "<script>window.padExecuted=true</script></pre>")),
            "window.lemmaPadSaveGeneration");
        expectRefused("b", "'x'.repeat(1_000_001)", "window.lemmaPadSaveGeneration");
        require(test.truth("window.retiredPadSave = window.lemmaPadSaveGeneration;"
            + "history.pushState(history.state, '', '#/settings'); true"), "Could not leave the Pad route");
        waitFor("wrong-route generation cleared", () -> test.truthUnchecked("window.lemmaPadSaveGeneration === null"));
        expectRefused("b", JSONObject.quote(backup), "window.retiredPadSave");
        require(test.truth("history.pushState(history.state, '', " + JSONObject.quote(ROUTE) + "); true"),
            "Could not return to the owned route");
        waitFor("new Pad route generation", () -> test.truthUnchecked(
            "!!window.lemmaPadSaveGeneration && window.lemmaPadSaveGeneration !== window.retiredPadSave"));
        expectRefused("b", JSONObject.quote(backup), "window.retiredPadSave");
        var origin = Uri.parse(AppearanceActivity.ORIGIN);
        require(PadDocuments.ownsFrame(origin, true) && !PadDocuments.ownsFrame(origin, false)
                && !PadDocuments.ownsFrame(Uri.parse("https://foreign.invalid"), true),
            "The native bridge did not exclude foreign and non-main frames");
        require(test.truth("""
            (() => {
              window.padBlockedFrame = false;
              window.addEventListener('securitypolicyviolation', event => {
                if (event.effectiveDirective === 'frame-src' && event.blockedURI.startsWith('https://foreign.invalid'))
                  window.padBlockedFrame = true;
              });
              const frame = document.createElement('iframe');
              frame.id = 'pad-foreign-fixture';
              frame.setAttribute('sandbox', '');
              frame.src = 'https://foreign.invalid/pad-frame-fixture';
              document.body.append(frame);
              return true;
            })()
            """), "Could not probe the subframe boundary");
        waitFor("installed CSP rejected the foreign synthetic frame", () -> test.truthUnchecked("window.padBlockedFrame === true"));
        require(test.truth("!document.querySelector('#pad-foreign-fixture').contentDocument") && picker() == null,
            "The blocked frame had access to the document or a system picker");
        require(!PadDocuments.localDocument(Uri.parse("content://com.android.providers.downloads.documents/document/3"))
            && !PadDocuments.localDocument(Uri.parse("content://cloud.example/document/primary%3ADownload%2Fx"))
            && !PadDocuments.localDocument(Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADownload")),
            "A foreign provider or a directory tree qualified as the destination");
    }

    private void expectRefused(String format, String body, String generation) throws Exception {
        require(test.truth("""
            (() => {
              const id = '33333333333333333333333333333333', bridge = window.lemmaPadSave;
              window.padDenied = false;
              bridge.onmessage = event => {window.padDenied = event.data === id + '|refused';};
              bridge.postMessage('1|' + %s + '|' + id + '|%s|' + %s);
              return true;
            })()
            """.formatted(generation, format, body)), "Malformed fixture request was not submitted");
        waitFor("explicit native refusal", () -> test.truthUnchecked("window.padDenied === true"));
        require(picker() == null, "A refused request opened a system picker");
    }
}
