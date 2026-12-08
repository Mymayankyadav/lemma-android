package io.github.mymayankyadav.lemma;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Process;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import io.github.mymayankyadav.lemma.browser.BrowserEntry;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** The system share target prepares a local draft before opening the Companion. */
public final class AskClaudeShareActivity extends Activity {
    private static final ThreadPoolExecutor IMAGE_WORK = new ThreadPoolExecutor(
        0, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1));

    private final AskSharePreview handoff = new AskSharePreview((text, jpeg) -> BrowserEntry.openAskHandoff(this, text, jpeg));
    private CancellationSignal cancellation;
    private FutureTask<Void> preparation;
    private LinearLayout preview;
    private TextView status;
    private Button continueButton;

    @Override protected void onCreate(Bundle state) {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        super.onCreate(state);
        if (!BrowserEntry.isAvailable(this)) {
            finish();
            return;
        }

        showScreen();
        if (getLastNonConfigurationInstance() instanceof AskSharePreview.Attachment retained) {
            showPreview(retained);
            return;
        }
        loadShare(getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (!isFinishing()) loadShare(intent);
    }

    private void loadShare(Intent intent) {
        cancelPreparation();
        handoff.dismiss();
        preview.removeAllViews();
        status.setVisibility(View.GONE);
        continueButton.setVisibility(View.GONE);

        AskShareIntent share = readIntent(intent);
        if (share == null) {
            showStatus(R.string.ask_claude_share_unsupported);
        } else if (share.imageUri() == null) {
            showPreview(new AskSharePreview.Attachment(share.text(), null));
        } else {
            prepareImage(share.text(), Uri.parse(share.imageUri()));
        }
    }

    @Override public Object onRetainNonConfigurationInstance() {
        return handoff.attachment();
    }

    @Override protected void onDestroy() {
        cancelPreparation();
        handoff.dismiss();
        super.onDestroy();
    }

    private void cancelPreparation() {
        if (preparation != null) {
            preparation.cancel(true);
            IMAGE_WORK.remove(preparation);
            preparation = null;
            cancellation.cancel();
            cancellation = null;
        }
    }

    @SuppressWarnings("deprecation") // Bundle#get lets malformed extra types fail closed on every supported API.
    private static AskShareIntent readIntent(Intent intent) {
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

    private void prepareImage(String text, Uri uri) {
        int permission = Intent.FLAG_GRANT_READ_URI_PERMISSION;
        if (checkUriPermission(uri, Process.myPid(), Process.myUid(), permission) != PackageManager.PERMISSION_GRANTED) {
            showStatus(R.string.ask_claude_image_unavailable);
            return;
        }

        showStatus(R.string.ask_claude_image_preparing);
        CancellationSignal request = new CancellationSignal();
        cancellation = request;
        preparation = new FutureTask<>(() -> {
            byte[] jpeg = null;
            try (AssetFileDescriptor asset = getContentResolver().openAssetFileDescriptor(uri, "r", request)) {
                if (asset != null) {
                    try (InputStream input = asset.createInputStream()) {
                        jpeg = AskShareImage.prepare(input);
                    }
                }
            } catch (IOException | RuntimeException unreadable) {
                // The grant can be revoked or the provider can return data that is not a decodable image.
            }
            byte[] prepared = jpeg;
            runOnUiThread(() -> {
                if (cancellation != request || isDestroyed() || isFinishing()) return;
                preparation = null;
                cancellation = null;
                if (prepared == null) showStatus(R.string.ask_claude_image_unavailable);
                else showPreview(new AskSharePreview.Attachment(text, prepared));
            });
            return null;
        });
        try {
            IMAGE_WORK.execute(preparation);
        } catch (RejectedExecutionException busy) {
            preparation = null;
            cancellation = null;
            showStatus(R.string.ask_claude_image_unavailable);
        }
    }

    private void showScreen() {
        LinearLayout content = column();
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);

        int padding = dp(24);
        ViewCompat.setOnApplyWindowInsetsListener(scroll, (view, windowInsets) -> {
            var insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            content.setPadding(padding + insets.left, padding + insets.top, padding + insets.right, padding + insets.bottom);
            return windowInsets;
        });

        TextView title = new TextView(this);
        title.setText(R.string.ask_claude_share);
        title.setTextSize(24);
        ViewCompat.setAccessibilityHeading(title, true);
        content.addView(title);

        preview = column();
        preview.setPadding(0, dp(12), 0, dp(12));
        content.addView(preview);

        status = new TextView(this);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setVisibility(View.GONE);
        content.addView(status);

        continueButton = button(R.string.ask_claude_continue);
        continueButton.setVisibility(View.GONE);
        continueButton.setFilterTouchesWhenObscured(true);
        continueButton.setOnClickListener(view -> openCompanion());
        content.addView(continueButton);

        Button cancel = button(android.R.string.cancel);
        cancel.setOnClickListener(view -> {
            handoff.dismiss();
            finish();
        });
        content.addView(cancel);
        setContentView(scroll);
    }

    private void showPreview(AskSharePreview.Attachment prepared) {
        Bitmap image = null;
        byte[] jpeg = prepared.jpeg();
        if (jpeg != null) {
            image = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
            if (image == null) {
                showStatus(R.string.ask_claude_image_unavailable);
                return;
            }
        }
        if (prepared.text() != null) {
            TextView text = new TextView(this);
            text.setText(prepared.text());
            preview.addView(text);
        }
        if (image != null) {
            ImageView attachment = new ImageView(this);
            attachment.setImageBitmap(image);
            attachment.setAdjustViewBounds(true);
            attachment.setMaxHeight(dp(360));
            attachment.setContentDescription(getString(R.string.ask_claude_image_preview));
            preview.addView(attachment);
        }

        handoff.show(prepared);
        status.setVisibility(View.GONE);
        continueButton.setVisibility(View.VISIBLE);
    }

    private void openCompanion() {
        if (isFinishing() || handoff.attachment() == null) return;
        if (handoff.ownerContinues()) {
            finish();
        } else {
            showStatus(R.string.ask_claude_companion_unavailable);
        }
    }

    private void showStatus(int message) {
        status.setText(message);
        status.setVisibility(View.VISIBLE);
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private Button button(int label) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setMinHeight(dp(48));
        return button;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
