package io.github.mymayankyadav.lemma.gateway.keys;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

public final class KeyFixtureActivity extends Activity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        var label = new TextView(this);
        label.setText("Lemma A5 synthetic key test");
        setContentView(label);
    }
}
