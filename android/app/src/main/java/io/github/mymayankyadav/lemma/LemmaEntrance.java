package io.github.mymayankyadav.lemma;

import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import io.github.mymayankyadav.lemma.browser.mini.MiniWatchNotice;
import java.util.ArrayList;
import java.util.UUID;

/** The short-lived, external route to the workspace. Never forward a caller's Intent or its flags. */
public final class LemmaEntrance extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        try {
            Intent source = getIntent();
            if (state != null || source == null ||
                    (source.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return;
            Intent request = checked(this, source);
            if (request != null) MainActivity.open(this, request);
        } catch (RuntimeException malformed) {
            // The provider can revoke a grant, or the caller can supply unreadable extras.
        } finally {
            finish();
        }
    }

    static Intent checked(Context context, Intent source) {
        String action = source.getAction();
        Uri data = source.getData();
        if (Intent.ACTION_VIEW.equals(action) && data != null) {
            String path = data.getEncodedPath();
            boolean link = "https".equals(data.getScheme()) && "mymayankyadav.github.io".equals(data.getEncodedAuthority())
                    && ("/lemma".equals(path) || path != null && path.startsWith("/lemma/"));
            boolean callback = context.getPackageName().equals(data.getScheme()) && "auth".equals(data.getEncodedAuthority())
                    && "/callback".equals(path);
            return link || callback ? new Intent(Intent.ACTION_VIEW, data) : null;
        }
        if (data == null && LemmaSearchShortcut.ACTION.equals(action)) {
            return new Intent(action).putExtra(LemmaSearchShortcut.QUERY, source.getStringExtra(LemmaSearchShortcut.QUERY));
        }
        if (data == null && Intent.ACTION_MAIN.equals(action)) {
            UUID request = MiniWatchNotice.takeRequest(source);
            return request == null ? new Intent(Intent.ACTION_MAIN)
                    : MiniWatchNotice.intent(context, MainActivity.class, request).setFlags(0);
        }
        boolean multiple = Intent.ACTION_SEND_MULTIPLE.equals(action);
        if (!multiple && !Intent.ACTION_SEND.equals(action)) return null;
        String type = source.getType();
        if (!ShareIntake.acceptedFile(null, type) && !ShareIntake.acceptedMoneyFile(null, type)
                && (multiple || !"text/plain".equals(type))) return null;
        return share(context, source, multiple);
    }

    /** Rebuild the stream list and ClipData, so Android grants MainActivity its own read access before we close. */
    @SuppressWarnings("deprecation")
    private static Intent share(Context context, Intent source, boolean multiple) {
        Intent out = new Intent(source.getAction()).setType(source.getType());
        CharSequence text = source.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (text != null) out.putExtra(Intent.EXTRA_TEXT, text.toString());
        String subject = source.getStringExtra(Intent.EXTRA_SUBJECT);
        if (subject != null) out.putExtra(Intent.EXTRA_SUBJECT, subject);
        ArrayList<Uri> streams = new ArrayList<>();
        if (source.hasExtra(Intent.EXTRA_STREAM)) {
            Object stream = source.getExtras().get(Intent.EXTRA_STREAM);
            if (multiple && stream instanceof ArrayList<?> items) {
                for (Object item : items) {
                    if (!(item instanceof Uri uri)) return null;
                    streams.add(uri);
                }
                out.putParcelableArrayListExtra(Intent.EXTRA_STREAM, new ArrayList<>(streams));
            } else if (!multiple && stream instanceof Uri uri) {
                streams.add(uri);
                out.putExtra(Intent.EXTRA_STREAM, uri);
            } else return null;
        }
        // A text link can include a preview image. It is not an attachment.
        ClipData clip = streams.isEmpty() && text != null && text.length() > 0 ? null : source.getClipData();
        for (int i = 0; clip != null && i < clip.getItemCount(); i++) {
            ClipData.Item item = clip.getItemAt(i);
            if (item.getIntent() != null) return null;
            if (item.getUri() != null && !streams.contains(item.getUri())) streams.add(item.getUri());
        }
        // Some senders grant a single stream by also setting data. Never treat an unrelated URI as a file.
        if (source.getData() != null && !streams.contains(source.getData())) return null;
        ClipData grants = null;
        for (Uri uri : streams) {
            if (!ShareIntake.permitted(context, uri)) return null;
            if (grants == null) grants = ClipData.newRawUri("", uri);
            else grants.addItem(new ClipData.Item(uri));
        }
        if (grants != null) {
            out.setClipData(grants);
            out.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        return out;
    }
}
