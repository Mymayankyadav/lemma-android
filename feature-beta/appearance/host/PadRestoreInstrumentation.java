package io.github.mymayankyadav.lemma.canary;

import static io.github.mymayankyadav.lemma.canary.AppearanceInstrumentation.require;
import static io.github.mymayankyadav.lemma.canary.AppearanceInstrumentation.waitFor;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ClipData;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.provider.DocumentsContract;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/** The installed app imports the exact backup exported through Android in this scenario. */
final class PadRestoreInstrumentation {
    static final String FOLDER = "LemmaPadRestoreFixture";
    private static final String DIRECTORY = "/sdcard/Download/" + FOLDER;
    private static final String BACKUP = "lemma-pad.json";
    private static final String IMPORT = "Import a Pad JSON backup";
    private static final String READ_FAILED = "Could not read that Pad backup. Your current work is unchanged.";
    private static final String CANCELLED = "Import cancelled. Your current work is unchanged.";
    private static final String WORKING = "Synthetic working Pad before restore";
    private static final String SAVED = "Synthetic previous saved revision";
    private static final String OTHER = "Synthetic independent Sequences Pad";
    private static final String CP4 = "#/pad?path=real-analysis&checkpoint=CP4";
    private static final String CP3 = "#/pad?path=real-analysis&checkpoint=CP3";
    private static final String COMPACTNESS = "CP4 · Compactness";
    private static final String SEQUENCES = "CP3 · Sequences";
    private static final String PREVIEW = "[aria-label='Review Pad replacement']";
    private static final String RECEIPTS = "window.padRestoreReceipts";
    private final AppearanceInstrumentation test;
    private final AppearanceActivity activity;
    private final PadSaveInstrumentation app;

    PadRestoreInstrumentation(AppearanceInstrumentation test, AppearanceActivity activity) {
        this.test = test;
        this.activity = activity;
        app = new PadSaveInstrumentation(test, activity);
    }

    void run() throws Exception {
        app.openPad(SEQUENCES, CP3);
        app.setNotes(OTHER);
        saveDraft();
        app.chooseCheckpoint(COMPACTNESS);
        app.awaitPad(CP4);
        app.enterNotesAndInk();
        try (var asset = test.getContext().getAssets().open("pad-fixture.js")) {
            test.evaluate(new String(asset.readAllBytes(), StandardCharsets.UTF_8));
        }
        String expected = new JSONObject(test.evaluate("PadSaveFixture.snapshot()")).getString("backup");
        app.attempt(true);
        app.pick(FOLDER);
        app.save();
        app.status("Pad copy saved.");
        require(syntheticBackup().equals(expected), "Restore fixture differs from the real Core export");
        String ink = exportedInk(expected);

        app.setNotes(SAVED);
        test.click("[aria-label='Ink controls'] button", "Clear ink");
        saveDraft();
        app.setNotes(WORKING);
        observeReceipts();
        previewBackup(ink);
        working(WORKING, null);
        keep();
        working(WORKING, null);
        status("Unsaved changes. Save to keep them on this device.");
        discardAndReopen();
        working(SAVED, null);
        test.report("PAD_RESTORE_KEEP real_export_real_open preview_unchanged keep_unchanged saved_unchanged");

        previewBackup(ink);
        test.click(PREVIEW + " button", "Replace working Pad");
        working(PadSaveInstrumentation.NOTES, ink);
        status("Unsaved changes. Save to keep them on this device.");
        discardAndReopen();
        working(SAVED, null);
        test.report("PAD_RESTORE_REPLACE working_copy_only saved_revision_unchanged_until_save");

        previewBackup(ink);
        test.click(PREVIEW + " button", "Replace working Pad");
        saveDraft();
        working(PadSaveInstrumentation.NOTES, ink);
        priorRevision();

        importNegatives(expected, ink);
        test.report("PAD_RESTORE_DENIAL malformed unknown_fields oversized invalid_utf8 inaccessible single_document");
        cancelAndRepeat(ink);
        test.report("PAD_RESTORE_CANCEL real_picker_closed one_cancel_one_refusal draft_unchanged");
        denyGenericChooser();

        require(test.truth(RECEIPTS + " = []; true"), "Could not start stale receipt witness");
        openChooser();
        require(test.truth("location.hash='#/settings?section=data'; true"), "Could not retire the source Pad");
        waitFor("owning Pad route and component retired", () -> test.truthUnchecked("""
            location.hash === '#/settings?section=data' && !document.querySelector('textarea.local-pad-paper')
            """));
        pickBackup(BACKUP);
        waitFor("host resumed from the stale chooser", () -> test.onMain(activity::hasWindowFocus));
        require(test.truth(RECEIPTS + ".length === 0 && !document.querySelector(" + JSONObject.quote(PREVIEW) + ")"),
            "A retired Pad received an import receipt or preview");
        test.report("PAD_RESTORE_LIFECYCLE result_after_route_retirement no_receipt no_preview");
    }

    void reopen() throws Exception {
        String ink = exportedInk(syntheticBackup());
        app.openPad();
        status("Saved on this device.");
        working(PadSaveInstrumentation.NOTES, ink);
        priorRevision();
        app.chooseCheckpoint(SEQUENCES);
        app.awaitPad(CP3);
        status("Saved on this device.");
        working(OTHER, null);
        test.report("PAD_RESTORE_REOPEN explicit_save cold_reopen exact_text_ink previous_revision other_checkpoint_unchanged");
    }

    private void saveDraft() throws Exception {
        test.click("[aria-label='Pad draft actions'] button", "Save draft");
        status("Saved on this device.");
    }

    private void discardAndReopen() throws Exception {
        app.chooseCheckpoint(SEQUENCES);
        test.click("dialog[open] button", "Discard and leave");
        app.awaitPad(CP3);
        working(OTHER, null);
        app.chooseCheckpoint(COMPACTNESS);
        app.awaitPad(CP4);
        status("Saved on this device.");
    }

    private void previewBackup(String ink) throws Exception {
        openChooser();
        pickBackup(BACKUP);
        preview("Preview backup", PadSaveInstrumentation.NOTES, ink);
    }

    private void priorRevision() throws Exception {
        test.click("[aria-label='Pad draft actions'] button", "Review previous draft");
        preview("Previous saved draft", SAVED, null);
        keep();
    }

    private void keep() throws Exception {
        test.click(PREVIEW + " button", "Keep current work");
        waitFor("preview closed by Keep", () -> test.truthUnchecked("!document.querySelector(" + JSONObject.quote(PREVIEW) + ")"));
    }

    private void openChooser() throws Exception {
        test.click("button", IMPORT);
        waitFor("actual system Open Document chooser", () -> app.picker() != null && !test.onMain(activity::hasWindowFocus));
    }

    private void pickBackup(String name) {
        app.pick(FOLDER);
        app.pick(name);
    }

    private void observeReceipts() throws Exception {
        require(test.truth("""
            window.padRestoreReceipts = [];
            window.lemmaPadSave.addEventListener('message', event => {
              const separator = event.data.indexOf('|');
              window.padRestoreReceipts.push(event.data.slice(separator + 1).split('|', 1)[0]);
            });
            true
            """), "Could not observe actual native import receipts");
    }

    private void importNegatives(String original, String ink) throws Exception {
        var samples = new String[][]{{"malformed.json", "read"}, {"unknown-shape.json", "read"},
            {"invalid-utf8.json", "failed"}, {"oversize.json", "failed"}};
        for (String[] sample : samples) {
            test.evaluate(RECEIPTS + " = []");
            openChooser();
            pickBackup(sample[0]);
            status(READ_FAILED);
            require(test.truth(RECEIPTS + ".join() === " + JSONObject.quote(sample[1])),
                "Native import boundary did not produce the expected " + sample[1] + " receipt for " + sample[0]);
            require(test.truth("!document.querySelector(" + JSONObject.quote(PREVIEW) + ")"), "Invalid backup opened a replacement preview");
            working(PadSaveInstrumentation.NOTES, ink);
        }
        Uri owned = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download/" + FOLDER + "/" + BACKUP);
        String path = DIRECTORY + "/" + BACKUP;
        test.shell("mv " + path + " " + path + ".parked");
        require(original.equals(test.shell("cat " + path + ".parked")), "Owned inaccessible-file witness was not parked");
        try {
            require(PadBackupRead.read(activity.getContentResolver(), owned, new android.os.CancellationSignal()) == null,
                "Missing owned file yielded bytes from the actual native reader");
            deniedResult(new Intent().setData(owned).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } finally {
            test.shell("mv " + path + ".parked " + path);
            require(original.equals(syntheticBackup()), "Could not restore the owned backup fixture");
        }
        var multiple = ClipData.newRawUri("Synthetic backup", owned);
        multiple.addItem(new ClipData.Item(owned));
        var multiResult = new Intent().addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        multiResult.setClipData(multiple);
        deniedResult(multiResult);
        working(PadSaveInstrumentation.NOTES, ink);
    }

    private void deniedResult(Intent result) throws Exception {
        var filter = new IntentFilter(Intent.ACTION_OPEN_DOCUMENT, "application/json");
        filter.addCategory(Intent.CATEGORY_OPENABLE);
        var monitor = test.addMonitor(filter, new Instrumentation.ActivityResult(Activity.RESULT_OK, result), true);
        try {
            test.evaluate(RECEIPTS + " = []");
            test.click("button", IMPORT);
            status(READ_FAILED);
            require(monitor.getHits() == 1 && test.truth(RECEIPTS + ".join() === 'failed' && !document.querySelector("
                + JSONObject.quote(PREVIEW) + ")"), "Ineligible test-only result was not rejected by the actual controller");
        } finally {
            test.removeMonitor(monitor);
        }
    }

    private void cancelAndRepeat(String ink) throws Exception {
        require(test.truth(RECEIPTS + " = []; window.restoreGeneration = window.lemmaPadSaveGeneration; !!window.restoreGeneration"),
            "Could not capture the current synthetic document generation");
        openChooser();
        require(test.truth("""
            window.lemmaPadSave.postMessage('1|' + window.restoreGeneration + '|44444444444444444444444444444444|r|');
            true
            """), "Could not submit a second request while the native picker was active");
        app.cancelPicker();
        status(CANCELLED);
        require(test.truth(RECEIPTS + ".join() === 'refused,cancelled'"), "Expected one refusal followed by one genuine cancellation");
        working(PadSaveInstrumentation.NOTES, ink);
    }

    private void denyGenericChooser() throws Exception {
        var unexpected = new AtomicBoolean();
        var monitor = new Instrumentation.ActivityMonitor() {
            @Override public Instrumentation.ActivityResult onStartActivity(Intent request) {
                if (!Intent.ACTION_GET_CONTENT.equals(request.getAction())
                        && !Intent.ACTION_OPEN_DOCUMENT.equals(request.getAction())) return null;
                unexpected.set(true);
                return new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null);
            }
        };
        test.addMonitor(monitor);
        try {
            require(test.truth("""
                const input = document.createElement('input');
                input.id = 'generic-pad-chooser-fixture';
                input.type = 'file';
                input.style.cssText = 'position:fixed;top:40px;left:10px;z-index:999';
                input.addEventListener('cancel', () => window.genericPadCancelled = true);
                document.body.append(input);
                true
                """), "Could not create the harmless generic input probe");
            test.click("#generic-pad-chooser-fixture", null);
            waitFor("generic WebView input received cancellation", () -> test.truthUnchecked("window.genericPadCancelled === true"));
            require(!unexpected.get() && app.picker() == null, "Generic WebView input opened an Android chooser");
            test.evaluate("document.querySelector('#generic-pad-chooser-fixture').remove()");
            require(test.truth("""
                window.padRestoreReceipts = [];
                window.lemmaPadSave.postMessage('1|' + window.lemmaPadSaveGeneration +
                  '|55555555555555555555555555555555|r|content://foreign.invalid/document');
                true
                """), "Could not submit the forbidden page-supplied destination");
            waitFor("native refusal for a supplied URI", () -> test.truthUnchecked(RECEIPTS + ".join() === 'refused'"));
            require(app.picker() == null, "Page-supplied URI opened a chooser");
            test.report("PAD_RESTORE_BOUNDARY generic_web_file_chooser_closed page_uri_refused");
        } finally {
            test.removeMonitor(monitor);
        }
    }

    private void status(String text) {
        waitFor(text, () -> test.onMain(activity::hasWindowFocus) && test.truthUnchecked(
            "[...document.querySelectorAll('.local-pad [role=status]')].some(node => node.textContent === " + JSONObject.quote(text) + ")"));
    }

    private void working(String text, String ink) {
        awaitPadState("working", "textarea.local-pad-paper", "svg.local-pad-ink", text, ink);
    }

    private void preview(String title, String notes, String ink) {
        waitFor(title, () -> test.truthUnchecked(
            "document.querySelector(" + JSONObject.quote(PREVIEW + " h3") + ")?.textContent === " + JSONObject.quote(title)));
        awaitPadState("preview", PREVIEW + " pre", PREVIEW + " svg", notes, ink);
    }

    private void awaitPadState(String label, String textSelector, String inkSelector, String notes, String ink) {
        String points = ink == null ? "paths.length === 0"
            : "paths.length === 1 && paths[0].getAttribute('d') === " + JSONObject.quote(ink);
        waitFor(label + " Pad notes and ink", () -> test.truthUnchecked("""
            (() => {
              const notes = document.querySelector(%s);
              const paths = document.querySelectorAll(%s);
              return (notes?.value ?? notes?.textContent) === %s && %s;
            })()
            """.formatted(JSONObject.quote(textSelector), JSONObject.quote(inkSelector + " path"),
                JSONObject.quote(notes), points)));
    }

    private String syntheticBackup() throws Exception {
        return test.shell("cat " + DIRECTORY + "/" + BACKUP);
    }

    private static String exportedInk(String backup) throws Exception {
        var point = new JSONObject(backup).getJSONObject("ink").getJSONArray("strokes").getJSONArray(0).getJSONObject(0);
        return "M" + point.getInt("x") + " " + point.getInt("y") + "h.01";
    }
}
