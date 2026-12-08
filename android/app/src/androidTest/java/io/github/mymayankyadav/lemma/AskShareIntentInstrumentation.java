package io.github.mymayankyadav.lemma;

import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;

/** Runs production decoding with real Android Intent, Bundle, ClipData and read-grant flags. */
final class AskShareIntentInstrumentation {
    private static final Uri IMAGE = Uri.parse("content://example.test.share/picture.jpeg");

    private AskShareIntentInstrumentation() {}

    static void run() {
        String text = "Literal <b>caption</b>\nhttps://example.test/?a=1&b=2";
        expect(new AskShareIntent(text, null), new Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, text));

        expect(new AskShareIntent(null, IMAGE.toString()), image("image/jpeg"));
        expect(new AskShareIntent(text, IMAGE.toString()), image("image/png").putExtra(Intent.EXTRA_TEXT, text));
        expect(new AskShareIntent(text, IMAGE.toString()), image("text/plain").putExtra(Intent.EXTRA_TEXT, text));

        Intent clipText = new Intent(Intent.ACTION_SEND).setType("text/plain");
        clipText.setClipData(ClipData.newPlainText("Shared text", text));
        expect(new AskShareIntent(text, null), clipText);

        Intent clipImage = new Intent(Intent.ACTION_SEND).setType("image/png")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        clipImage.setClipData(ClipData.newRawUri("Shared image", IMAGE));
        expect(new AskShareIntent(null, IMAGE.toString()), clipImage);
        clipImage.getClipData().addItem(new ClipData.Item(text));
        expect(new AskShareIntent(text, IMAGE.toString()), clipImage);

        expect(null, image("application/pdf").putExtra(Intent.EXTRA_TEXT, text));
        expect(null, image("image/jpeg").setAction(Intent.ACTION_SEND_MULTIPLE));
        expect(null, image("image/jpeg").setFlags(0));
        expect(null, new Intent(Intent.ACTION_SEND).setType("image/jpeg")
            .putExtra(Intent.EXTRA_STREAM, "not an Android Uri").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));

        Intent secondImage = image("image/jpeg");
        secondImage.setClipData(ClipData.newRawUri("Other image", Uri.parse("content://example.test.share/other.jpeg")));
        expect(null, secondImage);
        Intent embeddedIntent = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text);
        embeddedIntent.setClipData(new ClipData("Nested intent", new String[] {"text/plain"},
            new ClipData.Item(new Intent(Intent.ACTION_VIEW))));
        expect(null, embeddedIntent);
    }

    private static Intent image(String mimeType) {
        return new Intent(Intent.ACTION_SEND).setType(mimeType).putExtra(Intent.EXTRA_STREAM, IMAGE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    }

    private static void expect(AskShareIntent expected, Intent intent) {
        AskShareIntent actual = AskShareAndroidIntent.read(intent);
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError("Shared " + intent.getType() + " decoded incorrectly: " + actual);
        }
    }
}
