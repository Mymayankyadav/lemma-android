package io.github.mymayankyadav.lemma.browser.session.fixture;

import android.app.assist.AssistStructure;
import android.os.CancellationSignal;
import android.service.autofill.AutofillService;
import android.service.autofill.Dataset;
import android.service.autofill.FillCallback;
import android.service.autofill.FillRequest;
import android.service.autofill.FillResponse;
import android.service.autofill.SaveCallback;
import android.service.autofill.SaveRequest;
import android.view.View;
import android.view.autofill.AutofillId;
import android.view.autofill.AutofillValue;
import android.widget.RemoteViews;

/** Offers one synthetic dataset through Android's standard Autofill UI. */
public final class FixturePasswordVault extends AutofillService {
    static final String LABEL = "Lemma test password";
    static final String VALUE = "fixture-only-password";

    @Override public void onFillRequest(FillRequest request, CancellationSignal cancellation, FillCallback callback) {
        var contexts = request.getFillContexts();
        var structure = contexts.get(contexts.size() - 1).getStructure();
        AutofillId field = null;
        for (int i = 0; field == null && i < structure.getWindowNodeCount(); i++) {
            field = focusedField(structure.getWindowNodeAt(i).getRootViewNode());
        }
        if (field == null || cancellation.isCanceled()) {
            callback.onSuccess(null);
            return;
        }
        var row = new RemoteViews("android", android.R.layout.simple_list_item_1);
        row.setTextViewText(android.R.id.text1, LABEL);
        var dataset = new Dataset.Builder(row).setValue(field, AutofillValue.forText(VALUE)).build();
        callback.onSuccess(new FillResponse.Builder().addDataset(dataset).build());
    }

    @Override public void onSaveRequest(SaveRequest request, SaveCallback callback) {
        callback.onFailure("The fixture never saves a dataset");
    }

    private AutofillId focusedField(AssistStructure.ViewNode node) {
        if (node.isFocused() && node.getAutofillType() == View.AUTOFILL_TYPE_TEXT) return node.getAutofillId();
        for (int i = 0; i < node.getChildCount(); i++) {
            var field = focusedField(node.getChildAt(i));
            if (field != null) return field;
        }
        return null;
    }
}
