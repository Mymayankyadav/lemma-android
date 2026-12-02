package io.github.mymayankyadav.lemma;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;

public final class MoneyIntakeLifecycleTest {
    @Test public void signOutClearsCiphertextAndRetainsCoverageForTheIntakeOwner() {
        Map<String,Object> queue=new HashMap<>();
        queue.put("owner","first-owner");
        queue.put("sms",true);
        queue.put("iv","fixture-iv");
        queue.put("data","fixture-ciphertext");
        Map<String,Object> warnings=new HashMap<>();
        warnings.put("owner","first-owner");
        warnings.put("issues",MoneyIntakeQueue.OVERFLOW);
        warnings.put("revision","old-marker");
        warnings.put("issues:other-owner",MoneyIntakeQueue.EXPIRED);
        warnings.put("revision:other-owner","other-marker");
        Context context=new ContextWrapper(null) {
            @Override public SharedPreferences getSharedPreferences(String name,int mode) {
                return preferences(name.endsWith(".coverage") ? warnings : queue);
            }
        };

        MoneyIntake.clear(context);
        assertTrue(queue.isEmpty());
        assertEquals(MoneyIntakeQueue.OVERFLOW|MoneyIntakeQueue.SIGN_OUT_LOSS,warnings.get("issues:first-owner"));
        Object revision=warnings.get("revision:first-owner");
        assertNotNull(revision);
        assertNotEquals("old-marker",revision);
        assertEquals("other-marker",warnings.get("revision:other-owner"));
        assertFalse(warnings.containsValue("fixture-ciphertext"));
        assertFalse(warnings.containsValue("fixture-iv"));

        MoneyIntake.clear(context);
        assertEquals(revision,warnings.get("revision:first-owner"));
    }

    @Test public void signOutStillClearsCiphertextWhenCoveragePreferencesCannotOpen() {
        Map<String,Object> queue=new HashMap<>();
        queue.put("owner","offline-owner");
        queue.put("iv","fixture-iv");
        queue.put("data","fixture-ciphertext");
        Context context=new ContextWrapper(null) {
            @Override public SharedPreferences getSharedPreferences(String name,int mode) {
                if(name.endsWith(".coverage")) throw new IllegalStateException("Preferences cannot open");
                return preferences(queue);
            }
        };

        MoneyIntake.clear(context);
        assertTrue(queue.isEmpty());
    }

    private static SharedPreferences preferences(Map<String,Object> values) {
        return (SharedPreferences)Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),new Class<?>[]{SharedPreferences.class},
            (proxy,method,args) -> {
                switch(method.getName()) {
                    case "getAll": return new HashMap<>(values);
                    case "contains": return values.containsKey(args[0]);
                    case "getInt":
                    case "getString": return values.getOrDefault(args[0],args[1]);
                    case "edit": return editor(values);
                    default: throw new AssertionError(method.getName());
                }
            });
    }

    private static SharedPreferences.Editor editor(Map<String,Object> values) {
        Map<String,Object> edited=new HashMap<>(values);
        return (SharedPreferences.Editor)Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),new Class<?>[]{SharedPreferences.Editor.class},
            (proxy,method,args) -> {
                switch(method.getName()) {
                    case "clear": edited.clear(); return proxy;
                    case "remove": edited.remove(args[0]); return proxy;
                    case "putString":
                    case "putInt": edited.put((String)args[0],args[1]); return proxy;
                    case "apply":
                    case "commit": values.clear(); values.putAll(edited); return method.getName().equals("commit") ? Boolean.TRUE : null;
                    default: throw new AssertionError(method.getName());
                }
            });
    }
}
