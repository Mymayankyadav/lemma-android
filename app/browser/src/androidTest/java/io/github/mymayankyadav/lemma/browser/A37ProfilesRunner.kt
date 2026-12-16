package io.github.mymayankyadav.lemma.browser

import android.app.Activity
import android.app.Instrumentation
import android.os.Build
import android.os.Bundle
import android.util.Log

/** Independent process entry for the six native A37 journeys; the full browser suite still runs them too. */
class A37ProfilesRunner : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            check(targetContext.packageName == "io.github.mymayankyadav.lemma.browser.test")
            check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) { "A37's Private journey requires Android 10 or later" }
            A37ProfilesInstrumentation.run(this)
            result.putString(REPORT_KEY_STREAMRESULT, "A37_PROFILES_PASS\n")
            finish(Activity.RESULT_OK, result)
        } catch (failure: Exception) {
            result.putString(REPORT_KEY_STREAMRESULT, "A37_PROFILES_FAIL " + Log.getStackTraceString(failure))
            finish(Activity.RESULT_CANCELED, result)
        } catch (failure: AssertionError) {
            result.putString(REPORT_KEY_STREAMRESULT, "A37_PROFILES_FAIL " + Log.getStackTraceString(failure))
            finish(Activity.RESULT_CANCELED, result)
        }
    }
}
