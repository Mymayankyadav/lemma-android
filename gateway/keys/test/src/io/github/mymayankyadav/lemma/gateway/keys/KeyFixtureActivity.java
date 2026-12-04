package io.github.mymayankyadav.lemma.gateway.keys;

import android.app.Activity;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.widget.TextView;

public final class KeyFixtureActivity extends Activity {
    CancellationSignal cancelAtBiometricServiceLookup;

    @Override
    public Object getSystemService(String name) {
        if (BIOMETRIC_SERVICE.equals(name) && cancelAtBiometricServiceLookup != null) {
            var cancellation = cancelAtBiometricServiceLookup;
            cancelAtBiometricServiceLookup = null;
            cancellation.cancel();
        }
        return super.getSystemService(name);
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        var label = new TextView(this);
        label.setText("Lemma A5 synthetic key test");
        setContentView(label);
    }
}
