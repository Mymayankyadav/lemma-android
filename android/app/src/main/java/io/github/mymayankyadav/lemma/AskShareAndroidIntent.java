package io.github.mymayankyadav.lemma;

import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

/** Decodes Android's granted share payload before the content policy or image decoder runs. */
final class AskShareAndroidIntent {
    private AskShareAndroidIntent() {}

    @SuppressWarnings("deprecation") // Malformed extra types fail closed on every supported API.
    static AskShareIntent read(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) return null;
        try {
            Bundle extras = intent.getExtras();
            Object text = extras == null ? null : extras.get(Intent.EXTRA_TEXT);
            Object stream = extras == null ? null : extras.get(Intent.EXTRA_STREAM);
            if (stream != null && !(stream instanceof Uri)) return null;

            Uri uri = (Uri) stream;
            ClipData clip = intent.getClipData();
            if (clip != null) {
                if (clip.getItemCount() > 2) return null;
                for (int i = 0; i < clip.getItemCount(); i++) {
                    ClipData.Item item = clip.getItemAt(i);
                    if (item.getIntent() != null) return null;
                    if (text == null) text = item.getText();
                    if (uri == null) uri = item.getUri();
                    else if (item.getUri() != null && !uri.equals(item.getUri())) return null;
                }
            }

            if (uri != null && (intent.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0) return null;
            return AskShareIntent.parse(intent.getAction(), intent.getType(), text, uri == null ? null : uri.toString());
        } catch (RuntimeException malformed) {
            return null;
        }
    }
}
