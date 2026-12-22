package io.github.mymayankyadav.lemma;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Drives the real ShareIntake with the stand-ins in a49-share-intake.test.mjs. Prints one JSON object. */
public final class ShareIntakeRun {
    private static Intent send(boolean multiple, Uri... files) {
        Intent intent = new Intent(multiple ? Intent.ACTION_SEND_MULTIPLE : Intent.ACTION_SEND);
        if (multiple) intent.extra(Intent.EXTRA_STREAM, new ArrayList<>(List.of(files)));
        else if (files.length > 0) intent.extra(Intent.EXTRA_STREAM, files[0]);
        // Android copies the stream into ClipData before the activity sees it.
        if (files.length > 0) intent.clip = new ClipData(files);
        return intent;
    }

    private static JSONArray copies(Context phone, Intent intent) throws Exception {
        ShareIntake.capture(phone, intent);
        return ShareIntake.takeCopies(phone, ShareIntake.owner(phone));
    }

    private static JSONArray selection(Context phone) throws Exception {
        return ShareIntake.deliver(ShareIntake.take(phone, ShareIntake.owner(phone), false), true);
    }

    public static void main(String[] args) throws Exception {
        Context phone = new Context(args[0]);
        SessionStore.owner = "owner";
        phone.resolver.file("statement", "statement.csv", "application/vnd.ms-excel", "date,amount\n1,2\n");
        phone.resolver.file("handout", "handout.pdf", "application/pdf", "%PDF-1.7 page");
        phone.resolver.file("scan", "scan.pdf", "application/pdf", "not a PDF signature");
        phone.resolver.file("preview", "preview.png", "image/png", "\211PNG");
        phone.resolver.file("denied", "denied.pdf", "application/pdf", "%PDF-1.7 page").readable = false;
        phone.resolver.files.put("content://app.fileprovider/export", phone.resolver.files.get("content://docs/handout"));
        Uri statement = Uri.parse("content://docs/statement"), handout = Uri.parse("content://docs/handout"),
            scan = Uri.parse("content://docs/scan"), denied = Uri.parse("content://docs/denied");
        JSONObject out = new JSONObject();
        out.put("statement", copies(phone, send(false, statement)));
        out.put("several", copies(phone, send(true, handout, scan)));
        out.put("unreadable", copies(phone, send(true, handout, denied)));
        out.put("own", copies(phone, send(false, Uri.parse("content://app.fileprovider/export"))));
        Intent link = send(false).extra(Intent.EXTRA_TEXT, "https://example.test/page").extra(Intent.EXTRA_SUBJECT, "Page");
        link.clip = new ClipData(Uri.parse("content://docs/preview"));
        out.put("link", copies(phone, link));
        ShareIntake.capture(phone, link);
        out.put("selectedLink", selection(phone));
        SessionStore.owner = "";
        ShareIntake.capture(phone, send(false, handout));
        SessionStore.owner = "owner";
        out.put("beforeSignIn", ShareIntake.takeCopies(phone, ShareIntake.owner(phone)));
        out.put("again", ShareIntake.takeCopies(phone, ShareIntake.owner(phone)));

        ShareIntake.capture(phone, send(true, denied, handout));
        out.put("mirrored", selection(phone));
        ShareIntake.clear();

        // The screen turns off while the provider is answering, and the owner then unlocks and returns.
        ShareIntake.capture(phone, send(false, handout));
        phone.resolver.onQuery = ShareIntake::lock;
        out.put("lockedAnswer", selection(phone));
        phone.resolver.onQuery = null;
        out.put("heldFiles", ShareIntake.hasFiles());
        JSONArray unlocked = selection(phone);
        out.put("unlocked", unlocked);
        out.put("replayed", selection(phone).toString().equals(unlocked.toString()));
        String ref = unlocked.getJSONObject(0).getJSONArray("references").getJSONObject(0).getString("transientRef");
        try (var stream = ShareIntake.read(phone, ref)) {
            out.put("read", new String(stream.readAllBytes(), StandardCharsets.UTF_8));
        }
        System.out.println(out);
    }
}
