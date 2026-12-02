package io.github.mymayankyadav.lemma;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import io.github.mymayankyadav.lemma.MoneyIntakeCoverage.Marker;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;
import java.util.Set;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.json.JSONArray;
import org.json.JSONObject;

/** Explicit opt-in, owner-bound encrypted queue for structured observations. */
public final class MoneyIntake {
    private MoneyIntake() {}
    private static final String NAME="lemma.money.intake", KEY="lemma.money.intake.v1";
    private static final long RETENTION_MS=90L*86400000;
    private static SharedPreferences prefs(Context context) { return context.getSharedPreferences(NAME,Context.MODE_PRIVATE); }
    private static final MoneyIntakeCoverage coverage=new MoneyIntakeCoverage();
    private static long consentGeneration=0;
    static final class Status {
        final boolean smsEnabled,notificationsEnabled;
        final Integer pending;
        final Marker coverage;
        Status(boolean smsEnabled,boolean notificationsEnabled,Integer pending,Marker coverage) {
            this.smsEnabled=smsEnabled;
            this.notificationsEnabled=notificationsEnabled;
            this.pending=pending;
            this.coverage=coverage;
        }
    }
    public static final class Consent {
        final String owner,source;
        final long generation;
        private Consent(String owner,String source,long generation) { this.owner=owner; this.source=source; this.generation=generation; }
    }
    public static synchronized void clear(Context context) {
        consentGeneration++;
        SharedPreferences settings=prefs(context);
        try {
            Object savedOwner=settings.getAll().get("owner");
            // The native session has already been removed. The queue's previously verified owner still owns this gap.
            if(savedOwner instanceof String && !((String)savedOwner).isEmpty() && (settings.contains("iv") || settings.contains("data"))) {
                recordCoverage(context,(String)savedOwner,MoneyIntakeQueue.SIGN_OUT_LOSS,true);
            }
        } finally {
            settings.edit().clear().apply();
        }
    }

    private static boolean sessionMatches(Context context,String owner) {
        return sessionMatches(context,owner,null);
    }
    private static boolean sessionMatches(Context context,String owner,String sessionId) {
        SessionStore.Session session=SessionStore.load(context);
        return owner!=null && !owner.isEmpty() && session!=null && owner.equals(session.ownerId)
            && (sessionId==null || sessionId.equals(session.authSessionId()));
    }
    private static boolean sourceEnabled(SharedPreferences prefs,String source) {
        if("sms".equals(source)) return prefs.getBoolean("sms",false);
        if("notification".equals(source)) return prefs.getBoolean("notifications",false);
        return false;
    }
    public static synchronized void setConsent(Context context,String owner,String sessionId,String source,boolean enabled) {
        if(sessionId==null || sessionId.isEmpty() || !sessionMatches(context,owner,sessionId))
            throw new SecurityException("Sign in before enabling Money intake");
        boolean updateSms="sms".equals(source),updateNotifications="notification".equals(source);
        if(!updateSms && !updateNotifications) throw new IllegalArgumentException("Choose an alert source");
        SharedPreferences settings=prefs(context);
        try {
            boolean owned=owner.equals(settings.getString("owner",""));
            boolean sms=updateSms ? enabled : owned && sourceEnabled(settings,"sms");
            boolean notifications=updateNotifications ? enabled : owned && sourceEnabled(settings,"notification");
            SharedPreferences.Editor editor=settings.edit().putString("owner",owner).putBoolean("sms",sms).putBoolean("notifications",notifications);
            if(!owned) {
                editor.remove("iv").remove("data");
            } else {
                MoneyIntakeQueue.updateConsent(store(context,settings,owner,editor),System.currentTimeMillis()-RETENTION_MS,
                    candidate -> sms && "sms".equals(candidate) || notifications && "notification".equals(candidate),!sms || !notifications);
            }
            if(!sessionMatches(context,owner,sessionId)) throw new SecurityException("Account changed");
            if(!editor.commit()) throw new MoneyIntakeQueue.Unavailable();
        } catch(RuntimeException failed) {
            mark(context,owner,MoneyIntakeQueue.STORAGE_ERROR,false);
            throw new MoneyIntakeQueue.Unavailable();
        }
        consentGeneration++;
    }
    public static synchronized Consent capture(Context context,String source) {
        SharedPreferences settings=prefs(context);
        String owner=settings.getString("owner","");
        return sourceEnabled(settings,source) && sessionMatches(context,owner) ? new Consent(owner,source,consentGeneration) : null;
    }
    public static String enabledOwner(Context context,String source) {
        Consent consent=capture(context,source);
        return consent==null?null:consent.owner;
    }
    public static synchronized boolean currentConsent(Context context,Consent consent) {
        return consent!=null && consent.generation==consentGeneration && consent.owner.equals(enabledOwner(context,consent.source));
    }

    private static SecretKey secret(boolean create) throws Exception {
        KeyStore store=KeyStore.getInstance("AndroidKeyStore"); store.load(null);
        if(store.containsAlias(KEY)) return ((KeyStore.SecretKeyEntry)store.getEntry(KEY,null)).getSecretKey();
        if(!create) throw new MoneyIntakeQueue.Unavailable();
        KeyGenerator generator=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build());
        return generator.generateKey();
    }
    private static JSONArray readStored(SharedPreferences settings,String owner) throws Exception {
        String iv=settings.getString("iv",null),data=settings.getString("data",null);
        if(iv==null && data==null) return new JSONArray();
        if(iv==null || data==null) throw new MoneyIntakeQueue.Unavailable();
        return MoneyIntakeQueue.decrypt(secret(false),Base64.decode(iv,Base64.NO_WRAP),Base64.decode(data,Base64.NO_WRAP),owner);
    }
    private static void seal(SharedPreferences.Editor editor,JSONArray rows,String owner) {
        if(rows.length()==0) { editor.remove("iv").remove("data"); return; }
        try {
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,secret(true));
            cipher.updateAAD(MoneyIntakeQueue.ownerTag(owner));
            byte[] data=cipher.doFinal(rows.toString().getBytes(StandardCharsets.UTF_8));
            editor.putString("iv",Base64.encodeToString(cipher.getIV(),Base64.NO_WRAP)).putString("data",Base64.encodeToString(data,Base64.NO_WRAP));
        } catch(Exception failed) { throw new MoneyIntakeQueue.Unavailable(); }
    }
    private static boolean queueOwnedBy(Context context,SharedPreferences settings,String owner) {
        return sessionMatches(context,owner) && owner.equals(settings.getString("owner",""));
    }
    private static MoneyIntakeCoverage.Store coverageStore(Context context) {
        return new MoneyIntakeCoverage.Store() {
            private SharedPreferences preferences() {
                return context.getSharedPreferences(NAME+".coverage",Context.MODE_PRIVATE);
            }
            @Override public Marker read(String owner) {
                SharedPreferences saved=preferences();
                String issues="issues:"+owner,revision="revision:"+owner;
                if(saved.contains(issues) || saved.contains(revision)) return readMarker(saved,issues,revision);
                if(owner.equals(saved.getAll().get("owner"))) {
                    return readMarker(saved,"issues","revision");
                }
                return null;
            }
            private Marker readMarker(SharedPreferences saved,String issues,String revision) {
                int flags=saved.getInt(issues,0);
                String id=saved.getString(revision,null);
                if(flags==0 || id==null || id.isEmpty()) throw new MoneyIntakeQueue.Unavailable();
                return new Marker(flags,id);
            }
            @Override public boolean write(String owner,Marker marker) {
                SharedPreferences saved=preferences();
                String issues="issues:"+owner,revision="revision:"+owner;
                SharedPreferences.Editor editor=saved.edit();
                if(owner.equals(saved.getAll().get("owner"))) editor.remove("owner").remove("issues").remove("revision");
                if(marker==null) editor.remove(issues).remove(revision);
                else editor.putInt(issues,marker.issues).putString(revision,marker.revision);
                return editor.commit();
            }
        };
    }
    private static void mark(Context context,String owner,int issue,boolean newGap) {
        if(sessionMatches(context,owner)) recordCoverage(context,owner,issue,newGap);
    }
    private static void recordCoverage(Context context,String owner,int issue,boolean newGap) {
        if(coverage.mark(coverageStore(context),owner,issue,newGap)) {
            LemmaNativePlugin.signal("moneyIntakeCoverage");
        }
    }
    private static MoneyIntakeQueue.Store store(Context context,SharedPreferences settings,String owner) {
        return store(context,settings,owner,null);
    }
    private static MoneyIntakeQueue.Store store(Context context,SharedPreferences settings,String owner,SharedPreferences.Editor staged) {
        return new MoneyIntakeQueue.Store() {
            @Override public JSONArray read() throws Exception { return readStored(settings,owner); }
            @Override public void write(JSONArray rows) {
                SharedPreferences.Editor editor=staged==null ? settings.edit() : staged;
                seal(editor,rows,owner);
                if(staged!=null) return;
                if(!queueOwnedBy(context,settings,owner)) throw new SecurityException("Account changed");
                if(!editor.commit()) throw new MoneyIntakeQueue.Unavailable();
            }
            @Override public void mark(int issue,boolean newGap) { MoneyIntake.mark(context,owner,issue,newGap); }
        };
    }
    public static synchronized void markBackfillIncomplete(Context context,Consent consent) {
        if(currentConsent(context,consent)) mark(context,consent.owner,MoneyIntakeQueue.OVERFLOW,true);
    }
    public static synchronized void receive(Context context,Consent consent,String sender,String raw,long at) {
        if(!currentConsent(context,consent)) return;
        String owner=consent.owner;
        SharedPreferences settings=prefs(context);
        MoneyMessageParser.Alert alert=MoneyMessageParser.parse(consent.source,sender,raw,at);
        if(alert==null) return;
        long cutoff=System.currentTimeMillis()-RETENTION_MS;
        if(at<cutoff) return;
        try {
            SimpleDateFormat format=new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",Locale.ROOT);
            format.setTimeZone(TimeZone.getTimeZone("UTC"));
            JSONObject row=new JSONObject().put("id",UUID.randomUUID().toString()).put("source",alert.source).put("sender",alert.sender)
                .put("amountMinor",alert.amountMinor).put("currency","INR").put("at",at).put("occurredAt",format.format(new Date(at)))
                .put("accountMask",alert.accountMask==null?JSONObject.NULL:alert.accountMask).put("reference",alert.reference==null?JSONObject.NULL:alert.reference)
                .put("merchantText",alert.merchantText).put("bodyHash",alert.bodyHash).put("templateVersion","in-bank-v1");
            boolean appended=MoneyIntakeQueue.append(store(context,settings,owner),row,cutoff,source -> sourceEnabled(settings,source));
            if(appended && queueOwnedBy(context,settings,owner)) LemmaNativePlugin.signal("moneyObservation");
        } catch(MoneyIntakeQueue.Unavailable unavailable) {
            // The queue has already recorded a non-sensitive coverage warning.
        } catch(Exception failed) {
            mark(context,owner,MoneyIntakeQueue.STORAGE_ERROR,true);
        }
    }
    public static synchronized Status status(Context context,String owner) {
        if(!sessionMatches(context,owner)) return new Status(false,false,0,MoneyIntakeCoverage.COMPLETE);
        MoneyIntakeCoverage.Store warnings=coverageStore(context);
        SharedPreferences settings=prefs(context);
        boolean sms=false,notifications=false;
        try {
            if(!owner.equals(settings.getString("owner",""))) return new Status(false,false,0,coverage.get(warnings,owner));
            sms=sourceEnabled(settings,"sms");
            notifications=sourceEnabled(settings,"notification");
            int count=MoneyIntakeQueue.active(store(context,settings,owner),System.currentTimeMillis()-RETENTION_MS,
                source -> sourceEnabled(settings,source),true).length();
            return new Status(sms,notifications,count,coverage.get(warnings,owner));
        } catch(RuntimeException unavailable) {
            mark(context,owner,MoneyIntakeQueue.STORAGE_ERROR,false);
            return new Status(sms,notifications,null,coverage.get(warnings,owner));
        }
    }
    public static synchronized JSONArray pending(Context context,String owner) {
        SharedPreferences settings=prefs(context);
        if(!queueOwnedBy(context,settings,owner)) return new JSONArray();
        JSONArray rows=MoneyIntakeQueue.active(store(context,settings,owner),System.currentTimeMillis()-RETENTION_MS,
            source -> sourceEnabled(settings,source),true),out=new JSONArray();
        for(int index=0;index<Math.min(rows.length(),50);index++) {
            JSONObject row=rows.optJSONObject(index);
            row.remove("at");
            out.put(row);
        }
        return queueOwnedBy(context,settings,owner) ? out : new JSONArray();
    }
    public static synchronized void acknowledge(Context context,String owner,Set<String> ids) {
        SharedPreferences settings=prefs(context);
        if(!queueOwnedBy(context,settings,owner)) throw new SecurityException("Account changed");
        MoneyIntakeQueue.Store queue=store(context,settings,owner);
        JSONArray rows=MoneyIntakeQueue.load(queue,false),kept=new JSONArray();
        for(int index=0;index<rows.length();index++) {
            JSONObject row=rows.optJSONObject(index);
            if(row!=null && !ids.contains(row.optString("id"))) kept.put(row);
        }
        MoneyIntakeQueue.save(queue,kept,false);
    }
    public static synchronized void reconcile(Context context,String owner,String revision) {
        if(!sessionMatches(context,owner)) throw new SecurityException("Account changed");
        SharedPreferences settings=prefs(context);
        MoneyIntakeCoverage.Store warnings=coverageStore(context);
        Marker reviewed=coverage.get(warnings,owner);
        if(revision==null || !revision.equals(reviewed.revision)) throw new IllegalStateException("Coverage changed");
        if(queueOwnedBy(context,settings,owner)) {
            MoneyIntakeQueue.Store queue=store(context,settings,owner);
            try { MoneyIntakeQueue.load(queue,false); }
            catch(MoneyIntakeQueue.Unavailable unreadable) {
                if(!revision.equals(coverage.get(warnings,owner).revision)) throw new IllegalStateException("Coverage changed");
                MoneyIntakeQueue.save(queue,new JSONArray(),false);
            }
            JSONArray remaining=MoneyIntakeQueue.active(queue,System.currentTimeMillis()-RETENTION_MS,
                source -> sourceEnabled(settings,source),true);
            if(reviewed.has(MoneyIntakeQueue.STORAGE_ERROR)) MoneyIntakeQueue.save(queue,remaining,false);
        }
        if(!sessionMatches(context,owner) || !coverage.reconcile(warnings,owner,revision))
            throw new MoneyIntakeQueue.Unavailable();
        LemmaNativePlugin.signal("moneyIntakeCoverage");
    }

    public static synchronized void forgetDeletedOwner(Context context,String owner) {
        if(!sessionMatches(context,owner)) throw new SecurityException("Account changed");
        SharedPreferences settings=prefs(context);
        if(owner.equals(settings.getString("owner",""))) {
            consentGeneration++;
            if(!settings.edit().clear().commit()) throw new MoneyIntakeQueue.Unavailable();
        }
        if(!coverage.forget(coverageStore(context),owner)) throw new MoneyIntakeQueue.Unavailable();
    }
}
