package io.cocode.app.accessibility

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

class BridgeFixtureActivity : Activity() {
    companion object {
        /**
         * Global setting that makes a resume close the fixture at once, like a launch the system does not keep in
         * front. A setting because the fixture runs in the test APK's own process, apart from the instrumentation.
         */
        const val FINISH_ON_RESUME = "cocode_bridge_qa_finish_on_resume"
    }

    private var clicks = 0

    override fun onResume() {
        super.onResume()
        if (android.text.TextUtils.equals(android.provider.Settings.Global.getString(contentResolver, FINISH_ON_RESUME), "1")) finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            // A plain light screen, so the overlay test can tell its dark pill apart in screenshots.
            setBackgroundColor(android.graphics.Color.WHITE)
            isFocusableInTouchMode = true
            val result = TextView(context).apply { text = "Bridge fixture clicks 0" }
            addView(result)
            addView(Button(context).apply {
                text = "Bridge fixture button"
                // Apps often update after the click returns; the bridge must wait for that.
                setOnClickListener { postDelayed({ result.text = "Bridge fixture clicks ${++clicks}" }, 150) }
            })
            addView(Button(context).apply {
                text = "Bridge fixture relabel"
                setOnClickListener { postDelayed({ text = "Bridge fixture relabeled" }, 150) }
            })
            addView(EditText(context).apply { setText("Bridge fixture editable") })
            addView(EditText(context).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setText("BRIDGE_PASSWORD_SECRET")
            })
            requestFocus()
        })
    }
}
