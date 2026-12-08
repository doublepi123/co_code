package io.cocode.app.accessibility

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.content.Context
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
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
            // A send field: the bridge's submit presses its IME action.
            val submitted = TextView(context).apply { text = "Bridge fixture not submitted" }
            addView(submitted)
            addView(EditText(context).apply {
                hint = "Bridge fixture send field"
                inputType = InputType.TYPE_CLASS_TEXT
                imeOptions = EditorInfo.IME_ACTION_SEND
                // An object with nullable parameters: a lambda would call kotlin.jvm.internal.Intrinsics, absent from the test APK.
                setOnEditorActionListener(object : TextView.OnEditorActionListener {
                    override fun onEditorAction(view: TextView?, actionId: Int, event: android.view.KeyEvent?): Boolean {
                        submitted.text = "Bridge fixture submitted ${view?.text}"
                        return true
                    }
                })
            })
            // A field that only takes text from an input method, like many custom, web and game editors.
            val typed = TextView(context).apply { text = "Bridge fixture keyboard: " }
            addView(typed)
            addView(KeyboardOnlyField(context, typed), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 150))
            intent?.data?.let { data -> addView(TextView(context).apply { text = "Bridge fixture opened ${data}" }) }
            requestFocus()
        })
    }
}

/** Focusable editor without ACTION_SET_TEXT: text arrives only through an InputConnection. */
class KeyboardOnlyField(context: Context?, private val shown: TextView?) : View(context) {
    init {
        contentDescription = "Bridge fixture keyboard field"
        isFocusable = true
        isFocusableInTouchMode = true
        setBackgroundColor(0xFFE0E0E0.toInt())
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo?): InputConnection? {
        outAttrs?.inputType = InputType.TYPE_CLASS_TEXT
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                shown?.text = "Bridge fixture keyboard: ${text}"
                return true
            }
        }
    }
}

/** Sixty rows in a list, more than one screen holds, for android_collect. */
class BridgeListFixtureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val rows = arrayOfNulls<String>(60)
        for (i in 0 until 60) rows[i] = "Bridge row ${i + 1}"
        setContentView(ListView(this).apply {
            fitsSystemWindows = true
            adapter = ArrayAdapter(this@BridgeListFixtureActivity, android.R.layout.simple_list_item_1, rows)
        })
    }
}
