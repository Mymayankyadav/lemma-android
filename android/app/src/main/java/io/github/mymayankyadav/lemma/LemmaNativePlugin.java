package io.github.mymayankyadav.lemma;

import android.Manifest;
import android.app.Activity;
import android.app.AlarmManager;
import android.app.KeyguardManager;
import android.content.ComponentName;
import android.database.Cursor;
import android.hardware.biometrics.BiometricPrompt;
import android.os.CancellationSignal;
import android.provider.Telephony;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.speech.RecognizerIntent;
import androidx.activity.result.ActivityResult;
import androidx.core.content.FileProvider;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import io.github.mymayankyadav.lemma.bridge.ShareIntakeAdapter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import io.github.mymayankyadav.lemma.browser.mini.LineFrame;

/**
 * N123 · the app's own Capacitor plugin: the bridge between the web layer (src/platform/bridge.ts) and Android's system
 * surfaces. Every method is small and delegates to a class that owns one surface.
 */
@CapacitorPlugin(
    name = "LemmaNative",
    permissions = {
        @Permission(alias = "notifications", strings = {Manifest.permission.POST_NOTIFICATIONS}),
        @Permission(alias = "calendar", strings = {Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR}),
        @Permission(alias = "moneySms", strings = {Manifest.permission.RECEIVE_SMS}),
        @Permission(alias = "moneyBackfill", strings = {Manifest.permission.READ_SMS})
    }
)
public class LemmaNativePlugin extends Plugin {
    private static WeakReference<LemmaNativePlugin> instance = new WeakReference<>(null);

    @Override
    public void load() {
        instance = new WeakReference<>(this);
        Channels.create(getContext());
        getBridge().injectScriptBeforeLoad("lemma-native-host-version.js");
        if (BuildConfig.ATTESTED_WEB_RELEASE) {
            getBridge().injectScriptBeforeLoad("lemma-bridge-requirement.js");
        }
        getBridge().injectScriptBeforeLoad("lemma-bridge-compatibility.js");
    }

    /** Tell the web layer something happened natively (a lock-screen action, a share), if it is running. */
    static void signal(String event) {
        LemmaNativePlugin plugin = instance.get();
        if (plugin != null) plugin.notifyListeners(event, new JSObject());
    }

    /** Geometry only. The browser never receives text from the bar or chat. */
    @PluginMethod
    public void lineFrame(PluginCall call) {
        if (!LineFrame.valid(call.getData())) {
            call.reject("Invalid window geometry");
            return;
        }
        if (!(getActivity() instanceof MainActivity activity)) {
            call.unavailable();
            return;
        }
        activity.runOnUiThread(() -> {
            activity.lineFrame(call.getData());
            call.resolve();
        });
    }

    static void lineSeat(org.json.JSONObject bounds) {
        LemmaNativePlugin plugin = instance.get();
        if (plugin == null) return;
        JSObject data = new JSObject();
        data.put("side", bounds.optString("side"));
        data.put("size", bounds.optString("size"));
        data.put("pages", bounds.optInt("pages"));
        data.put("putAway", bounds.optBoolean("putAway"));
        plugin.notifyListeners("lineSeat", data, true);
    }

    // ---- keyboard ------------------------------------------------------------------------------------------------

    /**
     * N220 · the answer keyboard's key press: Android's own KEYBOARD_TAP feedback on the web view, the short tick an input
     * method plays. It follows the system's touch-feedback setting; the web layer checks Lemma's Haptics switch first.
     */
    @PluginMethod
    public void keyTap(PluginCall call) {
        getActivity().runOnUiThread(() -> {
            if (getBridge() != null && getBridge().getWebView() != null) {
                getBridge().getWebView().performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
            }
            call.resolve();
        });
    }

    // ---- app security --------------------------------------------------------------------------------------------

    @PluginMethod
    public void setSecureWindow(PluginCall call) {
        AppSecurityBridge.setSecureWindow(getBridge(), call);
    }

    @PluginMethod
    public void confirmAppLock(PluginCall call) {
        AppSecurityBridge.confirmAppLock(getBridge(), call);
    }

    // ---- session -------------------------------------------------------------------------------------------------

    @PluginMethod
    public void setSession(PluginCall call) {
        String url = call.getString("url", ""), key = call.getString("key", ""), token = call.getString("accessToken", "");
        Long expiresAt = call.getLong("expiresAt", 0L);
        if (!url.startsWith("https://") || key.isEmpty() || token.isEmpty()) {
            call.reject("Invalid session");
            return;
        }
        String owner=call.getString("ownerId","");
        if(owner.isEmpty()){call.reject("Owner required");return;}
        SessionStore.Session previous=SessionStore.load(getContext());
        if(previous==null||!owner.equals(previous.ownerId)) {
            SessionStore.clear(getContext());
            if(!clearAccountSurfaces()){call.reject("Could not clear the previous account's export");return;}
        }
        else PendingActions.adoptUnowned(getContext(),owner,call.getString("device",""));
        SessionStore.Session next = new SessionStore.Session(url, key, token, expiresAt == null ? 0 : expiresAt,
            owner, call.getString("device",""));
        SessionStore.save(getContext(), next);
        if (previous == null || !owner.equals(previous.ownerId) || !previous.authSessionId().equals(next.authSessionId())) {
            ShareIntake.signedIn(getContext());
        }
        call.resolve();
    }

    @PluginMethod
    public void clearSession(PluginCall call) {
        SessionStore.clear(getContext());
        if(!clearAccountSurfaces()){call.reject("Could not clear the previous account's export");return;}
        call.resolve();
    }

    private boolean clearAccountSurfaces(){
        ShareIntake.signedOut();
        TimerController.clear(getContext());Reminders.reset(getContext());clearMoneyUnlock();MoneyIntake.clear(getContext());
        boolean exportsCleared = clearExportCache();
        getContext().getSharedPreferences("lemma.push.order",android.content.Context.MODE_PRIVATE).edit().clear().apply();
        try{CalendarSync.removeAll(getContext());}catch(SecurityException noCalendarPermission){/* No calendar access to clear. */}
        return exportsCleared;
    }

    private boolean clearExportCache() {
        return Exports.clearCache(new File(getContext().getCacheDir(), Exports.DIR), file -> {
            Uri uri = FileProvider.getUriForFile(getContext(), getContext().getPackageName() + ".fileprovider", file);
            getContext().revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        });
    }

    // ---- Money: every permission request follows an explicit tap in Money settings -------------------------------
    private boolean isMoneyOwner(String owner) {
        SessionStore.Session session=SessionStore.load(getContext());
        return session!=null && owner!=null && !owner.isEmpty() && owner.equals(session.ownerId);
    }

    @PluginMethod
    public void moneyIntakeStatus(PluginCall call) {
        String owner=call.getString("ownerId","");
        if(!isMoneyOwner(owner)) { call.reject("The signed-in account changed."); return; }
        JSObject out=new JSObject();
        PermissionState smsPermission=getPermissionState("moneySms");
        out.put("smsPermission",smsPermission==PermissionState.GRANTED?"granted":smsPermission==PermissionState.DENIED?"denied":"prompt");
        boolean access=false;
        ComponentName component=new ComponentName(getContext(),MoneyNotificationListener.class);
        if(Build.VERSION.SDK_INT>=27) {
            NotificationManager manager=(NotificationManager)getContext().getSystemService(Context.NOTIFICATION_SERVICE);
            access=manager!=null && manager.isNotificationListenerAccessGranted(component);
        } else {
            String listeners=Settings.Secure.getString(getContext().getContentResolver(),"enabled_notification_listeners");
            if(listeners!=null) for(String entry:listeners.split(":")) if(component.equals(ComponentName.unflattenFromString(entry))) access=true;
        }
        try {
            MoneyIntake.Status status=MoneyIntake.status(getContext(),owner);
            if(!isMoneyOwner(owner)) { call.reject("The signed-in account changed."); return; }
            out.put("notificationAccess",access);
            out.put("smsEnabled",status.smsEnabled);
            out.put("notificationsEnabled",status.notificationsEnabled);
            out.put("pending",status.pending==null?JSONObject.NULL:status.pending);
            out.put("overflow",status.coverage.has(MoneyIntakeQueue.OVERFLOW));
            out.put("storageError",status.coverage.has(MoneyIntakeQueue.STORAGE_ERROR));
            out.put("expired",status.coverage.has(MoneyIntakeQueue.EXPIRED));
            out.put("signOutLoss",status.coverage.has(MoneyIntakeQueue.SIGN_OUT_LOSS));
            out.put("consentLoss",status.coverage.has(MoneyIntakeQueue.CONSENT_LOSS));
            out.put("reconciliationId",status.coverage.revision==null?JSONObject.NULL:status.coverage.revision);
            call.resolve(out);
        } catch(RuntimeException unavailable) { call.reject("Money alert status could not be read."); }
    }

    private String moneyIntakeRequestId="";
    private String moneyIntakeRequestSession="";
    @PluginMethod
    public synchronized void moneyIntakeSet(PluginCall call) {
        String owner=call.getString("ownerId",""),source=call.getString("source","");
        Boolean enabled=call.getBoolean("enabled");
        if(enabled==null || !("sms".equals(source) || "notification".equals(source))) {
            call.reject("Choose an alert source and an intake setting.");
            return;
        }
        SessionStore.Session session=SessionStore.load(getContext());
        String sessionId=session!=null && owner.equals(session.ownerId) ? session.authSessionId() : "";
        if(sessionId.isEmpty()) { call.reject("Sign in before enabling Money intake."); return; }
        moneyIntakeRequestId=call.getCallbackId();
        moneyIntakeRequestSession=sessionId;
        if("sms".equals(source) && enabled && getPermissionState("moneySms")!=PermissionState.GRANTED
            && !owner.equals(MoneyIntake.enabledOwner(getContext(),"sms"))) {
            requestPermissionForAlias("moneySms",call,"moneySmsGranted");
            return;
        }
        setMoneyIntake(call);
    }
    @PermissionCallback
    private synchronized void moneySmsGranted(PluginCall call) {
        if(!call.getCallbackId().equals(moneyIntakeRequestId)) { call.reject("The Money intake choice changed."); return; }
        if(getPermissionState("moneySms")!=PermissionState.GRANTED) {
            moneyIntakeRequestId="";
            moneyIntakeRequestSession="";
            call.reject("SMS permission was not granted. Statement imports remain available.");
            return;
        }
        setMoneyIntake(call);
    }
    private synchronized void setMoneyIntake(PluginCall call) {
        if(!call.getCallbackId().equals(moneyIntakeRequestId)) { call.reject("The Money intake choice changed."); return; }
        String sessionId=moneyIntakeRequestSession;
        moneyIntakeRequestId="";
        moneyIntakeRequestSession="";
        String owner=call.getString("ownerId","");
        if(!isCurrentMoneySession(owner,sessionId)) { call.reject("The signed-in account changed."); return; }
        try {
            MoneyIntake.setConsent(getContext(),owner,sessionId,call.getString("source",""),Boolean.TRUE.equals(call.getBoolean("enabled")));
            call.resolve();
        } catch(Exception denied) { call.reject("The signed-in account changed or Money intake could not be updated."); }
    }
    @PluginMethod
    public void openMoneyNotificationSettings(PluginCall call) {
        try { getActivity().startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); call.resolve(); }
        catch(ActivityNotFoundException missing) { call.reject("Notification access settings are unavailable on this device."); }
    }
    @PluginMethod
    public void moneyIntakePending(PluginCall call) {
        String owner=call.getString("ownerId","");
        if(!isMoneyOwner(owner)) { call.reject("The signed-in account changed."); return; }
        try {
            JSONArray rows=MoneyIntake.pending(getContext(),owner);
            if(!isMoneyOwner(owner)) { call.reject("The signed-in account changed."); return; }
            JSObject out=new JSObject();
            out.put("ownerId",owner);
            out.put("items",rows);
            call.resolve(out);
        } catch(RuntimeException unavailable) { call.reject("Money alert storage is unavailable."); }
    }
    @PluginMethod
    public void moneyIntakeAck(PluginCall call) {
        String owner=call.getString("ownerId","");
        if(!isMoneyOwner(owner)) { call.reject("The signed-in account changed."); return; }
        Set<String> ids=new HashSet<>();
        JSArray list=call.getArray("ids",new JSArray());
        for(int index=0;index<Math.min(50,list.length());index++) ids.add(list.optString(index));
        try { MoneyIntake.acknowledge(getContext(),owner,ids); call.resolve(); }
        catch(Exception failed) { call.reject("Could not acknowledge Money observations."); }
    }
    @PluginMethod
    public void moneyIntakeReconcile(PluginCall call) {
        String owner=call.getString("ownerId","");
        if(!isMoneyOwner(owner)) { call.reject("The signed-in account changed."); return; }
        try {
            MoneyIntake.reconcile(getContext(),owner,call.getString("reconciliationId"));
            call.resolve();
        } catch(RuntimeException changed) { call.reject("Refresh the Money alert status before recording reconciliation."); }
    }
    @PluginMethod
    public void moneyIntakeForgetDeletedOwner(PluginCall call) {
        String owner=call.getString("ownerId","");
        try {
            MoneyIntake.forgetDeletedOwner(getContext(),owner);
            call.resolve();
        } catch(RuntimeException unavailable) { call.reject("Could not clear this account's Money alert data."); }
    }
    private String moneyBackfillRequestId="";
    private MoneyIntake.Consent moneyBackfillConsent;
    @PluginMethod
    public synchronized void moneyIntakeBackfill(PluginCall call) {
        String owner=call.getString("ownerId","");
        MoneyIntake.Consent consent=MoneyIntake.capture(getContext(),"sms");
        if(!isMoneyOwner(owner) || consent==null || !owner.equals(consent.owner)) {
            call.reject("Sign in and enable SMS intake first.");
            return;
        }
        moneyBackfillRequestId=call.getCallbackId();
        moneyBackfillConsent=consent;
        if(getPermissionState("moneyBackfill")!=PermissionState.GRANTED) {
            requestPermissionForAlias("moneyBackfill",call,"moneyBackfillGranted");
            return;
        }
        readMoneyBackfill(call);
    }
    @PermissionCallback
    private synchronized void moneyBackfillGranted(PluginCall call) {
        if(!call.getCallbackId().equals(moneyBackfillRequestId)) { call.reject("The SMS history request changed."); return; }
        if(getPermissionState("moneyBackfill")!=PermissionState.GRANTED) {
            moneyBackfillRequestId="";
            moneyBackfillConsent=null;
            call.reject("SMS history permission was not granted.");
            return;
        }
        readMoneyBackfill(call);
    }
    private synchronized void readMoneyBackfill(PluginCall call) {
        if(!call.getCallbackId().equals(moneyBackfillRequestId)) { call.reject("The SMS history request changed."); return; }
        final MoneyIntake.Consent consent=moneyBackfillConsent;
        moneyBackfillRequestId="";
        moneyBackfillConsent=null;
        int days=Math.max(1,Math.min(90,call.getInt("days",90)));
        if(!MoneyIntake.currentConsent(getContext(),consent)) {
            call.reject("The signed-in account or SMS intake choice changed.");
            return;
        }
        new Thread(() -> {
            int inspected=0;
            try(Cursor cursor=getContext().getContentResolver().query(Telephony.Sms.Inbox.CONTENT_URI,
                new String[]{"address","body","date"},"date >= ?",
                new String[]{String.valueOf(System.currentTimeMillis()-days*86400000L)},"date DESC")) {
                if(cursor==null) throw new IllegalStateException("SMS history is unavailable");
                while(cursor.moveToNext()) {
                    if(!MoneyIntake.currentConsent(getContext(),consent)) break;
                    if(inspected++>=1000) {
                        MoneyIntake.markBackfillIncomplete(getContext(),consent);
                        break;
                    }
                    String sender=cursor.getString(0);
                    if(MoneyMessageParser.allowedSender(sender)) MoneyIntake.receive(getContext(),consent,sender,cursor.getString(1),cursor.getLong(2));
                }
                if(!MoneyIntake.currentConsent(getContext(),consent)) { call.reject("The signed-in account or SMS intake choice changed."); return; }
                Integer pending=MoneyIntake.status(getContext(),consent.owner).pending;
                call.resolve(new JSObject().put("pending",pending==null?JSONObject.NULL:pending));
            } catch(Exception denied) { call.reject("The device did not allow the requested SMS history read."); }
        },"lemma-money-backfill").start();
    }

    private String moneyUnlockOwner="";
    private String moneyUnlockSession="";
    private long moneyUnlockedAt=0;
    private boolean moneyUnlockPending=false;
    private PluginCall moneyUnlockCall;
    private CancellationSignal moneyUnlockCancellation;

    @PluginMethod
    public synchronized void moneyUnlock(PluginCall call) {
        if(moneyUnlockPending) { call.reject("A device confirmation is already open."); return; }
        String owner=call.getString("ownerId","");
        SessionStore.Session session=SessionStore.load(getContext());
        if(session==null || owner.isEmpty() || !owner.equals(session.ownerId)) { call.reject("Sign in before opening a Money handoff."); return; }
        String sessionId=session.authSessionId();
        if(sessionId.isEmpty()) { call.reject("Sign in before opening a Money handoff."); return; }
        moneyUnlockedAt=0;
        moneyUnlockOwner="";
        moneyUnlockSession="";
        KeyguardManager keyguard=(KeyguardManager)getContext().getSystemService(Context.KEYGUARD_SERVICE);
        try {
            if(keyguard==null || !keyguard.isDeviceSecure()) { call.reject("Set a device screen lock before using this handoff."); return; }
            moneyUnlockOwner=owner;
            moneyUnlockSession=sessionId;
            moneyUnlockCall=call;
            moneyUnlockPending=true;
            getActivity().runOnUiThread(() -> beginMoneyUnlock(call,keyguard));
        } catch(RuntimeException unavailable) {
            if(isPendingMoneyUnlock(call)) failMoneyUnlock(call,"Device confirmation is unavailable.");
            else call.reject("Device confirmation is unavailable.");
        }
    }
    private synchronized boolean isPendingMoneyUnlock(PluginCall call) {
        return moneyUnlockPending && moneyUnlockCall!=null && moneyUnlockCall.getCallbackId().equals(call.getCallbackId());
    }
    private boolean isCurrentMoneySession(String owner,String sessionId) {
        SessionStore.Session session=SessionStore.load(getContext());
        return session!=null && !owner.isEmpty() && owner.equals(session.ownerId) && !sessionId.isEmpty() && sessionId.equals(session.authSessionId());
    }
    private synchronized void beginMoneyUnlock(PluginCall call,KeyguardManager keyguard) {
        if(!isPendingMoneyUnlock(call)) return;
        if(!isCurrentMoneySession(moneyUnlockOwner,moneyUnlockSession)) { failMoneyUnlock(call,"The signed-in account changed."); return; }
        try {
            if(Build.VERSION.SDK_INT>=30) {
                BiometricPrompt prompt=new BiometricPrompt.Builder(getActivity()).setTitle("Confirm Money handoff")
                    .setDescription("Confirm with your device screen lock before opening the payment app.")
                    .setAllowedAuthenticators(android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
                        |android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL).build();
                moneyUnlockCancellation=new CancellationSignal();
                prompt.authenticate(moneyUnlockCancellation,getContext().getMainExecutor(),new BiometricPrompt.AuthenticationCallback() {
                    @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) { completeMoneyUnlock(call); }
                    @Override public void onAuthenticationError(int code,CharSequence message) { failMoneyUnlock(call,"Device confirmation was cancelled or unavailable."); }
                });
            } else {
                Intent intent=keyguard.createConfirmDeviceCredentialIntent("Confirm Money handoff","Confirm before opening the payment app.");
                if(intent==null) { failMoneyUnlock(call,"Device confirmation is unavailable."); return; }
                startActivityForResult(call,intent,"moneyUnlockResult");
            }
        } catch(RuntimeException unavailable) { failMoneyUnlock(call,"Device confirmation is unavailable."); }
    }
    @ActivityCallback
    private synchronized void moneyUnlockResult(PluginCall call,ActivityResult result) {
        if(call==null || !isPendingMoneyUnlock(call)) return;
        if(result.getResultCode()==android.app.Activity.RESULT_OK) completeMoneyUnlock(call);
        else failMoneyUnlock(call,"Device confirmation was cancelled.");
    }
    private synchronized void completeMoneyUnlock(PluginCall call) {
        if(!isPendingMoneyUnlock(call)) return;
        if(!isCurrentMoneySession(moneyUnlockOwner,moneyUnlockSession)) { failMoneyUnlock(call,"The signed-in account changed."); return; }
        moneyUnlockPending=false;
        moneyUnlockCall=null;
        moneyUnlockCancellation=null;
        moneyUnlockedAt=android.os.SystemClock.elapsedRealtime();
        call.resolve(new JSObject().put("authenticated",true));
    }
    private synchronized void failMoneyUnlock(PluginCall call,String message) {
        if(!isPendingMoneyUnlock(call)) return;
        clearMoneyUnlockState();
        call.reject(message);
    }
    private synchronized void clearMoneyUnlock() {
        PluginCall pending=moneyUnlockCall;
        moneyIntakeRequestId="";
        moneyIntakeRequestSession="";
        moneyBackfillRequestId="";
        moneyBackfillConsent=null;
        clearMoneyUnlockState();
        if(pending!=null) pending.reject("The signed-in account changed.");
    }
    private void clearMoneyUnlockState() {
        CancellationSignal cancellation=moneyUnlockCancellation;
        moneyUnlockPending=false;
        moneyUnlockCall=null;
        moneyUnlockCancellation=null;
        moneyUnlockOwner="";
        moneyUnlockSession="";
        moneyUnlockedAt=0;
        if(cancellation!=null) try { cancellation.cancel(); }
        catch(RuntimeException ignored) { /* Request state is already invalidated. */ }
    }
    @PluginMethod
    public synchronized void moneyOpenUpi(PluginCall call) {
        String owner=moneyUnlockOwner;
        String sessionId=moneyUnlockSession;
        long unlocked=moneyUnlockedAt;
        moneyUnlockOwner="";
        moneyUnlockSession="";
        moneyUnlockedAt=0;
        if(!owner.equals(call.getString("ownerId","")) || !isCurrentMoneySession(owner,sessionId) ||
            unlocked==0 || android.os.SystemClock.elapsedRealtime()-unlocked>=30000) {
            call.reject("Confirm this handoff with your device screen lock.");
            return;
        }
        Long expiresAt=call.getLong("expiresAt");
        if(expiresAt!=null && System.currentTimeMillis()>=expiresAt) {
            call.reject("This Money handoff has expired.");
            return;
        }
        String uri=call.getString("url","");
        if(!Links.validUpi(uri)) { call.reject("Invalid UPI handoff."); return; }
        try {
            getActivity().startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(uri)));
            call.resolve(new JSObject().put("opened",true));
        } catch(ActivityNotFoundException missing) { call.reject("No UPI app is installed."); }
        catch(RuntimeException unavailable) { call.reject("The device could not open the UPI handoff."); }
    }

    // ---- focus timer ---------------------------------------------------------------------------------------------

    @PluginMethod
    public void timerUpdate(PluginCall call) {
        try {
            TimerState incoming = TimerState.fromJson(call.getObject("state"));
            TimerState current = TimerController.load(getContext());
            // A lock-screen action not yet replayed wins over an older server read of the same session.
            boolean stale = current != null && current.unsynced && current.entryId.equals(incoming.entryId)
                && incoming.version <= current.version && PendingActions.all(getContext()).length() > 0;
            if (!stale) TimerController.show(getContext(), incoming);
            call.resolve();
        } catch (JSONException | NullPointerException e) {
            call.reject("Invalid timer state");
        }
    }

    @PluginMethod
    public void timerClear(PluginCall call) {
        TimerController.clear(getContext());
        call.resolve();
    }

    @PluginMethod
    public void timerPendingActions(PluginCall call) {
        call.resolve(result("actions", PendingActions.forOwner(getContext())));
    }

    @PluginMethod
    public void timerAckActions(PluginCall call) {
        Set<String> ids = new HashSet<>();
        JSArray list = call.getArray("ids", new JSArray());
        for (int i = 0; i < list.length(); i++) ids.add(list.optString(i));
        PendingActions.remove(getContext(), ids);
        call.resolve();
    }

    // ---- push (N163) ---------------------------------------------------------------------------------------------

    /** Starts Firebase if the app has its four values, and returns this phone's token once it has one (else null: a `pushToken` event follows). */
    @PluginMethod
    public void pushToken(PluginCall call) {
        JSObject out = new JSObject();
        boolean configured = PushToken.configured();
        out.put("configured", configured);
        if (configured) PushToken.request(getContext());
        String token = configured ? PushToken.saved(getContext()) : null;
        out.put("token", token == null ? JSObject.NULL : token);
        call.resolve(out);
    }

    // ---- notifications and reminders ------------------------------------------------------------------------------

    private String notificationWord() {
        NotificationManager manager = (NotificationManager) getContext().getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT < 33) return manager.areNotificationsEnabled() ? "granted" : "denied";
        PermissionState state = getPermissionState("notifications");
        if (state == PermissionState.GRANTED) return "granted";
        if (state == PermissionState.DENIED) return "denied";
        return "prompt";
    }

    private boolean exactAlarms() {
        if (Build.VERSION.SDK_INT < 31) return true;
        return ((AlarmManager) getContext().getSystemService(Context.ALARM_SERVICE)).canScheduleExactAlarms();
    }

    @PluginMethod
    public void notificationStatus(PluginCall call) {
        call.resolve(new JSObject().put("permission", notificationWord()).put("exactAlarms", exactAlarms())
            .put("channelsBlocked", new JSONArray(Channels.blocked(getContext()))));
    }

    @PluginMethod
    public void requestNotifications(PluginCall call) {
        if (Build.VERSION.SDK_INT < 33 || getPermissionState("notifications") == PermissionState.GRANTED) {
            call.resolve(new JSObject().put("permission", notificationWord()));
            return;
        }
        requestPermissionForAlias("notifications", call, "notificationsAnswered");
    }

    @PermissionCallback
    private void notificationsAnswered(PluginCall call) {
        call.resolve(new JSObject().put("permission", notificationWord()));
    }

    @PluginMethod
    public void openNotificationSettings(PluginCall call) {
        String channel = call.getString("channel");
        if (Build.VERSION.SDK_INT < 26) {
            open(call, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getContext().getPackageName())));
            return;
        }
        Intent intent = channel != null && !channel.isEmpty()
            ? new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, channel)
            : new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
        intent.putExtra(Settings.EXTRA_APP_PACKAGE, getContext().getPackageName());
        open(call, intent);
    }

    @PluginMethod
    public void openExactAlarmSettings(PluginCall call) {
        if (Build.VERSION.SDK_INT < 31) {
            call.resolve();
            return;
        }
        open(call, new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + getContext().getPackageName())));
    }

    @PluginMethod
    public void remindersSet(PluginCall call) {
        int scheduled = Reminders.set(getContext(), call.getArray("items", new JSArray()));
        call.resolve(new JSObject().put("scheduled", scheduled));
    }

    // ---- study mode ----------------------------------------------------------------------------------------------

    @PluginMethod
    public void studyModeStatus(PluginCall call) {
        Context c = getContext();
        call.resolve(new JSObject().put("access", StudyMode.hasAccess(c)).put("enabled", StudyMode.enabled(c)).put("active", StudyMode.active(c)));
    }

    @PluginMethod
    public void studyModeSetEnabled(PluginCall call) {
        boolean enabled = Boolean.TRUE.equals(call.getBoolean("enabled", false));
        StudyMode.setEnabled(getContext(), enabled);
        TimerState state = TimerController.load(getContext());
        StudyMode.apply(getContext(), state != null && TimerState.RUNNING.equals(state.status));
        call.resolve();
    }

    @PluginMethod
    public void openStudyModeSettings(PluginCall call) {
        open(call, new Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS));
    }

    // ---- calendar ------------------------------------------------------------------------------------------------

    private String calendarWord() {
        PermissionState state = getPermissionState("calendar");
        return state == PermissionState.GRANTED ? "granted" : state == PermissionState.DENIED ? "denied" : "prompt";
    }

    @PluginMethod
    public void calendarStatus(PluginCall call) {
        call.resolve(new JSObject().put("permission", calendarWord()));
    }

    @PluginMethod
    public void calendarRequest(PluginCall call) {
        if (getPermissionState("calendar") == PermissionState.GRANTED) {
            call.resolve(new JSObject().put("permission", "granted"));
            return;
        }
        requestPermissionForAlias("calendar", call, "calendarAnswered");
    }

    @PermissionCallback
    private void calendarAnswered(PluginCall call) {
        call.resolve(new JSObject().put("permission", calendarWord()));
    }

    private boolean calendarAllowed(PluginCall call) {
        if (getPermissionState("calendar") == PermissionState.GRANTED) return true;
        call.reject("Calendar permission is not granted");
        return false;
    }

    @PluginMethod
    public void calendarList(PluginCall call) {
        if (!calendarAllowed(call)) return;
        runInBackground(call, () -> call.resolve(result("calendars", CalendarSync.list(getContext()))));
    }

    @PluginMethod
    public void calendarSync(PluginCall call) {
        if (!calendarAllowed(call)) return;
        JSArray events = call.getArray("events", new JSArray());
        long from = call.getLong("from", 0L), to = call.getLong("to", 0L);
        runInBackground(call, () -> {
            int[] counts = CalendarSync.sync(getContext(), events, from, to);
            call.resolve(new JSObject().put("inserted", counts[0]).put("updated", counts[1]).put("deleted", counts[2]));
        });
    }

    @PluginMethod
    public void calendarRemoveAll(PluginCall call) {
        if (getPermissionState("calendar") != PermissionState.GRANTED) {
            call.resolve(new JSObject().put("deleted", 0));
            return;
        }
        runInBackground(call, () -> call.resolve(new JSObject().put("deleted", CalendarSync.removeAll(getContext()))));
    }

    @PluginMethod
    public void calendarBusy(PluginCall call) {
        if (!calendarAllowed(call)) return;
        long from = call.getLong("from", 0L), to = call.getLong("to", 0L);
        JSArray ids = call.getArray("calendarIds", new JSArray());
        Set<String> chosen = new HashSet<>();
        for (int i = 0; i < ids.length(); i++) chosen.add(ids.optString(i));
        runInBackground(call, () -> call.resolve(result("busy", CalendarSync.busy(getContext(), from, to, chosen))));
    }

    // ---- capture: share, voice, shortcuts -----------------------------------------------------------------------

    @PluginMethod
    public void shareTake(PluginCall call) {
        boolean intake = ShareIntakeAdapter.enabled(call.getData());
        if (!intake && !call.getData().has("picker")) {
            // An older core still asks for text and temporary cache descriptors.
            deliverShares(call, false, false, null);
            return;
        }
        if (!intake) { emptyShare(call); return; }
        WorkspaceBridgeAccess.withCurrentSession(getBridge(), (activity, current) -> {
            String owner = ShareIntake.owner(activity);
            if (!ShareIntakeAdapter.permitted(call.getData(), owner) || !ShareIntake.unlocked(activity)) {
                emptyShare(call);
                return;
            }
            if (ShareIntakeAdapter.picker(call.getData())) {
                Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try { startActivityForResult(call, picker, "sharePicked"); }
                catch (ActivityNotFoundException unavailable) { emptyShare(call); }
            } else deliverShares(call, true, false, current);
        }, ignored -> emptyShare(call));
    }

    @ActivityCallback
    private void sharePicked(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) {
            emptyShare(call);
            return;
        }
        WorkspaceBridgeAccess.withCurrentSession(getBridge(), (activity, current) -> {
            String owner = ShareIntake.owner(activity);
            if (!ShareIntakeAdapter.permitted(call.getData(), owner) || !ShareIntake.unlocked(activity)) {
                emptyShare(call);
                return;
            }
            ShareIntake.picked(activity, result.getData(), owner);
            deliverShares(call, true, true, current);
        }, ignored -> emptyShare(call));
    }

    private static void emptyShare(PluginCall call) { call.resolve(result("items", new JSONArray())); }

    private void deliverShares(PluginCall call, boolean intake, boolean picker,
                               java.util.function.BooleanSupplier current) {
        String owner = ShareIntake.owner(getContext());
        if ((intake || !owner.isEmpty() && call.getData().has("session"))
                && !ShareIntakeAdapter.permitted(call.getData(), owner)) { emptyShare(call); return; }
        // Keep provider queries and legacy cache copies off the UI thread.
        getBridge().execute(() -> {
            try {
                var answer = intake ? ShareIntake.take(getContext(), owner, picker) : ShareIntake.takeCopies(getContext(), owner);
                getBridge().executeOnMainThread(() -> {
                    boolean allowed = owner.equals(ShareIntake.owner(getContext()))
                        && (!intake || current.getAsBoolean() && ShareIntake.unlocked(getActivity()));
                    // A selection that cannot be handed over now, for example after a lock, stays in the queue.
                    JSONArray items = intake ? ShareIntake.deliver(answer, allowed) : ShareIntake.deliverCopies(answer, allowed);
                    if (intake && items.length() > 0 && getActivity() instanceof MainActivity host) {
                        host.protectSharePreview();
                    }
                    call.resolve(result("items", items));
                });
            } catch (JSONException | RuntimeException unavailable) { emptyShare(call); }
        });
    }

    @PluginMethod
    public void shareAck(PluginCall call) {
        if (!call.getData().has("references")) {
            ShareIntake.ack(getContext(), call.getArray("paths", new JSArray()));
            call.resolve();
            return;
        }
        WorkspaceBridgeAccess.withCurrentSession(getBridge(), (activity, current) -> {
            String owner = ShareIntake.owner(activity);
            if (ShareIntakeAdapter.permitted(call.getData(), owner)) {
                ShareIntake.discard(owner, call.getString("id", ""), ShareIntakeAdapter.acknowledged(call.getData()));
            }
            call.resolve();
        }, ignored -> call.resolve());
    }

    private Intent recogniser(String prompt) {
        return new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, prompt)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
    }

    @PluginMethod
    public void voiceAvailable(PluginCall call) {
        boolean available = recogniser("").resolveActivity(getContext().getPackageManager()) != null;
        call.resolve(new JSObject().put("available", available));
    }

    @PluginMethod
    public void voiceRecognise(PluginCall call) {
        try {
            startActivityForResult(call, recogniser(call.getString("prompt", "Say what to add")), "voiceResult");
        } catch (ActivityNotFoundException e) {
            call.reject("Voice input is not available on this phone");
        }
    }

    @ActivityCallback
    private void voiceResult(PluginCall call, ActivityResult result) {
        String text = null;
        if (result.getData() != null) {
            ArrayList<String> found = result.getData().getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (found != null && !found.isEmpty()) text = found.get(0);
        }
        JSObject out = new JSObject();
        out.put("text", text == null ? JSONObject.NULL : text);
        call.resolve(out);
    }

    @PluginMethod
    public void shortcutsSet(PluginCall call) {
        Shortcuts.set(getContext(), call.getArray("items", new JSArray()));
        call.resolve();
    }

    // ---- export ----------------------------------------------------------------------------------------------------

    /**
     * AW2 (v7 UX audit r3, Owner decision E14): a WebView cannot save a download (Capacitor registers no download
     * listener), so "Download a backup" did nothing in the app. The web layer sends the file's text; it is written to
     * the app's cache (only the newest export is kept) and handed to Android's share sheet, where the learner picks
     * Files, Drive or email. No storage permission is needed.
     */
    @PluginMethod
    public void shareFile(PluginCall call) {
        String text = call.getString("text");
        if (text == null) {
            call.reject("Nothing to share");
            return;
        }
        String name = Exports.safeName(call.getString("name"));
        String mime = Exports.mime(call.getString("mime"));
        try {
            File dir = new File(getContext().getCacheDir(), Exports.DIR);
            if (!clearExportCache()) throw new IOException("Could not clear the previous export");
            File file = Exports.newFile(dir, name);
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
            Uri uri = FileProvider.getUriForFile(getContext(), getContext().getPackageName() + ".fileprovider", file);
            Intent send = new Intent(Intent.ACTION_SEND)
                .setType(mime)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_TITLE, name)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setClipData(ClipData.newRawUri(name, uri));
            getActivity().startActivity(Intent.createChooser(send, call.getString("title", "Save your Lemma backup")));
            call.resolve(new JSObject().put("shared", true));
        } catch (Exception e) {
            call.reject("Could not prepare the file");
        }
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    private interface Work { void run() throws Exception; }

    private void runInBackground(PluginCall call, Work work) {
        new Thread(() -> {
            try {
                work.run();
            } catch (Exception e) {
                call.reject(e.getMessage() == null ? "Failed" : e.getMessage());
            }
        }, "lemma-native").start();
    }

    private void open(PluginCall call, Intent intent) {
        try {
            getActivity().startActivity(intent);
            call.resolve();
        } catch (ActivityNotFoundException e) {
            call.reject("Settings page not available");
        }
    }

    /**
     * `{key: [...]}` for a JS caller. N126: `JSArray.from(List)` returns null (it takes only Java arrays), which left
     * the web layer with `items: null` on every resume ("Lemma could not open what was shared"); put the array itself.
     */
    static JSObject result(String key, JSONArray array) {
        JSObject out = new JSObject();
        out.put(key, array == null ? new JSONArray() : array);
        return out;
    }
}
