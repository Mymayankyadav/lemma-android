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
        return copies(phone);
    }

    private static JSONArray copies(Context phone) throws Exception {
        return ShareIntake.deliverCopies(ShareIntake.takeCopies(phone, ShareIntake.owner(phone)), true);
    }

    /** What arrived, as text or file names. The copies are acknowledged, so the cache stays as it was. */
    private static String arrived(Context phone, JSONArray items) throws Exception {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < items.length(); i++) {
            JSONArray files = items.getJSONObject(i).optJSONArray("files"), paths = new JSONArray();
            out.append(i > 0 ? " | " : "").append(files == null ? items.getJSONObject(i).getString("text") : "");
            for (int j = 0; files != null && j < files.length(); j++) {
                out.append(j > 0 ? ", " : "").append(files.getJSONObject(j).getString("name"));
                paths.put(files.getJSONObject(j).getString("path"));
            }
            ShareIntake.ack(phone, paths);
        }
        return out.toString();
    }

    /** With file intake: the name and state of each file, or the text. */
    private static String selected(Context phone) throws Exception {
        StringBuilder out = new StringBuilder();
        JSONArray items = selection(phone);
        for (int i = 0; i < items.length(); i++) {
            JSONArray files = items.getJSONObject(i).optJSONArray("references");
            out.append(i > 0 ? " | " : "").append(files == null ? items.getJSONObject(i).getString("text") : "");
            for (int j = 0; files != null && j < files.length(); j++) {
                JSONObject file = files.getJSONObject(j);
                out.append(j > 0 ? ", " : "").append(file.getString("displayName")).append(' ').append(file.getString("accessState"));
            }
        }
        return out.toString();
    }

    private static void signOut(Context phone) { new LemmaNativePlugin(phone).clearSession(new PluginCall()); }

    private static void session(Context phone, String account, String session) {
        PluginCall call = new PluginCall().with("url", "https://example.test").with("key", "key")
            .with("accessToken", session).with("ownerId", account);
        new LemmaNativePlugin(phone).setSession(call);
        if (!call.resolved) throw new AssertionError("The session was not accepted");
    }

    /** The web layer always clears the native session before a new sign-in. */
    private static void signIn(Context phone, String account, String session) {
        signOut(phone);
        session(phone, account, session);
    }

    private static void accounts(Context phone, JSONObject out, Uri handout) throws Exception {
        Intent text = send(false).extra(Intent.EXTRA_TEXT, "A note"), file = send(false, handout);
        for (boolean intake : new boolean[] {false, true}) {
            JSONObject seen = new JSONObject();
            signOut(phone);
            ShareIntake.capture(phone, text);
            ShareIntake.capture(phone, file);
            signIn(phone, "owner", "session 2");
            seen.put("signedOut", intake ? selected(phone) : arrived(phone, copies(phone)));
            ShareIntake.clear();
            // The saved session had ended on the server, so the same person signs in again.
            ShareIntake.capture(phone, file);
            signIn(phone, "owner", "session 3");
            seen.put("sameAccount", intake ? selected(phone) : arrived(phone, copies(phone)));
            ShareIntake.clear();
            ShareIntake.capture(phone, file);
            session(phone, "owner", "session 4");
            seen.put("renewed", intake ? selected(phone) : arrived(phone, copies(phone)));
            ShareIntake.clear();
            ShareIntake.capture(phone, file);
            ShareIntake.capture(phone, text);
            signIn(phone, "someone else", "session 5");
            seen.put("otherAccount", intake ? selected(phone) : arrived(phone, copies(phone)));
            seen.put("otherAccountHolds", ShareIntake.pending());
            ShareIntake.capture(phone, file);
            session(phone, "owner", "session 6");
            seen.put("switched", intake ? selected(phone) : arrived(phone, copies(phone)));
            seen.put("switchedHolds", ShareIntake.pending());
            out.put(intake ? "accountsWithIntake" : "accounts", seen);
        }
        ShareIntake.capture(phone, file);
        String ref = selection(phone).getJSONObject(0).getJSONArray("references").getJSONObject(0).getString("transientRef");
        var open = ShareIntake.read(phone, ref);
        signOut(phone);
        try { open.read(); }
        catch (java.io.IOException closed) { out.put("endedReference", ShareIntake.read(phone, ref) == null); }
        session(phone, "owner", "session 7");

        // Sign-in finishes while a provider is still answering an earlier request.
        signOut(phone);
        ShareIntake.capture(phone, file);
        var early = ShareIntake.takeCopies(phone, ShareIntake.owner(phone));
        signIn(phone, "owner", "session 8");
        out.put("overtaken", ShareIntake.deliverCopies(early, false));
        out.put("afterOvertaken", arrived(phone, copies(phone)));
        // The screen turns off during a copy. The copy is delivered, once.
        ShareIntake.capture(phone, file);
        var copied = ShareIntake.takeCopies(phone, ShareIntake.owner(phone));
        ShareIntake.lock();
        out.put("lockedCopy", arrived(phone, ShareIntake.deliverCopies(copied, true)));
        out.put("lockedCopyAgain", copies(phone));
    }

    private static void restart(Context phone, JSONObject out, Uri handout, Uri statement) throws Exception {
        Intent files = send(true, handout, statement), text = send(false).extra(Intent.EXTRA_TEXT, "A note");
        JSONObject seen = new JSONObject();
        for (boolean intake : new boolean[] {false, true}) {
            for (Intent original : new Intent[] {files, text, null}) {
                ShareIntake.clear();
                ShareIntake.recover(phone, original);
                String name = (original == files ? "files" : original == text ? "text" : "unknown") + (intake ? "WithIntake" : "");
                seen.put(name, intake ? selected(phone) : arrived(phone, copies(phone)));
                if (!intake) seen.put(name + "Hold", ShareIntake.pending());
            }
        }
        ShareIntake.clear();
        ShareIntake.capture(phone, files);
        ShareIntake.recover(phone, files);
        seen.put("alive", arrived(phone, copies(phone)));
        out.put("restart", seen);
    }

    /** Addresses that Android accepts and java.net.URI does not, or that name another profile. */
    private static void addresses(Context phone, JSONObject out, Uri handout) throws Exception {
        JSONObject seen = new JSONObject();
        for (String address : new String[] {"content://95@docs/item/9", "content://docs/chapter one.pdf", "content://docs/a[1].pdf",
                "content://docs/100%.pdf", "content://docs/chapter#2", "content://docs"}) {
            phone.resolver.files.put(address, phone.resolver.files.get("content://docs/handout"));
            seen.put(address, arrived(phone, copies(phone, send(true, handout, Uri.parse(address)))));
        }
        for (String address : new String[] {"content://app.fileprovider/export", "content://0@app.fileprovider/export",
                "content://app%2Efileprovider/export", "content://10%40app.fileprovider/export", "content://App.FileProvider/export",
                "content://app.fileprovider/export#1", "file:///data/export"}) {
            phone.resolver.files.put(address, phone.resolver.files.get("content://docs/handout"));
            seen.put(address, arrived(phone, copies(phone, send(false, Uri.parse(address)))));
        }
        out.put("addresses", seen);
    }

    private static JSONArray selection(Context phone) throws Exception {
        return ShareIntake.deliver(ShareIntake.take(phone, ShareIntake.owner(phone), false), true);
    }

    private static JSONObject entrance(Context phone, Uri handout, Uri scan, Uri denied) throws Exception {
        JSONObject results = new JSONObject();
        Intent source = new Intent(Intent.ACTION_SEND, handout).setType("application/pdf")
                .putExtra(Intent.EXTRA_STREAM, handout).putExtra("untrusted", "ignore").addFlags(0x10000040);
        Intent single = LemmaEntrance.checked(phone, source);
        results.put("single", single != null && !single.hasExtra("untrusted") && single.getData() == null
                && single.getFlags() == Intent.FLAG_GRANT_READ_URI_PERMISSION && single.getClipData().getItemCount() == 1
                && handout.equals(single.getClipData().getItemAt(0).getUri()) && handout.equals(single.getExtras().get(Intent.EXTRA_STREAM)));
        Intent multiple = LemmaEntrance.checked(phone, send(true, handout, scan).setType("application/pdf"));
        results.put("multiple", multiple != null && multiple.getClipData().getItemCount() == 2
                && scan.equals(multiple.getClipData().getItemAt(1).getUri())
                && multiple.getFlags() == Intent.FLAG_GRANT_READ_URI_PERMISSION);
        results.put("refused", LemmaEntrance.checked(phone, send(true, handout, denied).setType("application/pdf")) == null
                && LemmaEntrance.checked(phone, send(false, Uri.parse("content://app.fileprovider/export")).setType("image/png")) == null
                && LemmaEntrance.checked(phone, send(false, handout).setType("application/octet-stream")) == null);
        boolean valid = true;
        for (String link : new String[]{"app://auth/callback#hello", "https://mymayankyadav.github.io/lemma/#/review"}) {
            Uri uri = Uri.parse(link);
            Intent route = LemmaEntrance.checked(phone, new Intent(Intent.ACTION_VIEW, uri).putExtra("other", "drop"));
            valid &= route != null && uri.equals(route.getData()) && !route.hasExtra("other");
        }
        for (String link : new String[]{"app://auth/callback/other", "https://mymayankyadav.github.io/lemma2/",
                "https://mymayankyadav.github.io@other.example/lemma/", "javascript:bad()"}) {
            valid &= LemmaEntrance.checked(phone, new Intent(Intent.ACTION_VIEW, Uri.parse(link))) == null;
        }
        return results.put("links", valid);
    }

    public static void main(String[] args) throws Exception {
        Context phone = new Context(args[0]);
        signIn(phone, "owner", "session");
        phone.resolver.file("statement", "statement.csv", "application/vnd.ms-excel", "date,amount\n1,2\n");
        phone.resolver.file("handout", "handout.pdf", "application/pdf", "%PDF-1.7 page");
        phone.resolver.file("scan", "scan.pdf", "application/pdf", "not a PDF signature");
        phone.resolver.file("preview", "preview.png", "image/png", "\211PNG");
        phone.resolver.file("denied", "denied.pdf", "application/pdf", "%PDF-1.7 page").readable = false;
        phone.resolver.files.put("content://app.fileprovider/export", phone.resolver.files.get("content://docs/handout"));
        Uri statement = Uri.parse("content://docs/statement"), handout = Uri.parse("content://docs/handout"),
            scan = Uri.parse("content://docs/scan"), denied = Uri.parse("content://docs/denied");
        JSONObject out = new JSONObject();
        out.put("entrance", entrance(phone, handout, scan, denied));
        out.put("statement", copies(phone, send(false, statement)));
        out.put("several", copies(phone, send(true, handout, scan)));
        out.put("unreadable", copies(phone, send(true, handout, denied)));
        out.put("own", copies(phone, send(false, Uri.parse("content://app.fileprovider/export"))));
        Intent link = send(false).extra(Intent.EXTRA_TEXT, "https://example.test/page").extra(Intent.EXTRA_SUBJECT, "Page");
        link.clip = new ClipData(Uri.parse("content://docs/preview"));
        out.put("link", copies(phone, link));
        ShareIntake.capture(phone, link);
        out.put("selectedLink", selection(phone));
        signOut(phone);
        ShareIntake.capture(phone, send(false, handout));
        signIn(phone, "owner", "session");
        out.put("beforeSignIn", copies(phone));
        out.put("again", copies(phone));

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
        ShareIntake.clear();
        accounts(phone, out, handout);
        restart(phone, out, handout, statement);
        addresses(phone, out, handout);
        System.out.println(out);
    }
}
