package io.github.mymayankyadav.lemma.lifedata;

import android.app.Activity;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.json.JSONObject;

/** Implemented only by the Canary Application; Community has no phone-data backend. */
public interface PhoneDataProvider {
    void phoneDataCall(String method, Activity activity, JSONObject arguments, BooleanSupplier current,
        Consumer<JSONObject> reply);

    void phoneDataCapabilities(Activity activity, BooleanSupplier current, Consumer<JSONObject> reply);

    /** Re-check persisted scheduling after a native session is saved or cleared. */
    void phoneDataSessionChanged();
}
