package io.github.mymayankyadav.lemma.browser;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import io.github.mymayankyadav.lemma.browser.session.SiteAccessBinding;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONException;
import org.json.JSONObject;

/** Private Canary entry point. Settings can enroll the phone and apply commands without a browser Activity. */
public final class SiteAccessSettingsProvider extends ContentProvider {
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "lemma-site-access-settings");
        thread.setDaemon(true);
        return thread;
    });

    @Override
    public boolean onCreate() {
        var context = getContext();
        if (Build.VERSION.SDK_INT >= 30 && context != null
                && context.getResources().getBoolean(R.bool.lemma_site_access_enabled)) {
            AndroidLifeGateway.installSiteAccessInitializer((app, gateway, connection) ->
                    SiteAccessBinding.attachSettings(app, gateway, connection, worker));
        }
        return true;
    }

    @Override
    public Bundle call(String method, String authSession, Bundle extras) {
        if (Binder.getCallingUid() != Process.myUid()) throw new SecurityException("Private phone settings");
        if (Build.VERSION.SDK_INT < 30 || AndroidLifeGateway.instance() == null
                || extras == null || authSession == null) return null;
        var gateway = AndroidLifeGateway.instance();
        if (!gateway.siteAccessEnabled() || !("siteAccessList".equals(method) || "siteAccessRevoke".equals(method))) {
            return null;
        }
        try {
            var request = new JSONObject(extras.getString("request", ""));
            var owner = uuid(request.getString("expected_owner"));
            var session = uuid(authSession);
            var connection = gateway.connectForSiteAccess(owner, session);
            var operation = "siteAccessList".equals(method) ? SiteAccessBinding.readSettings(gateway, connection)
                    : SiteAccessBinding.revokeSettings(gateway, connection, request);
            var reply = operation.get(15, TimeUnit.SECONDS);
            if (!gateway.current(connection) || !owner.toString().equals(reply.opt("owner_id"))) return null;
            var result = new Bundle();
            result.putString("reply", reply.toString());
            return result;
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException | GeneralSecurityException | ExecutionException | TimeoutException | JSONException
                | RuntimeException unavailable) {
            return null;
        }
    }

    private static UUID uuid(String value) {
        var id = UUID.fromString(value);
        if (!id.toString().equals(value)) throw new IllegalArgumentException("Invalid owner session");
        return id;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        throw new UnsupportedOperationException();
    }

    @Override public String getType(Uri uri) { return null; }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }

    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }

    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
}
