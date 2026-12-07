package io.cocode.app.accessibility

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

class BridgeFixtureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true
            val result = TextView(context).apply { text = "Bridge fixture ready" }
            addView(result)
            addView(Button(context).apply {
                text = "Bridge fixture button"
                setOnClickListener { result.text = "Bridge fixture clicked" }
            })
            addView(EditText(context).apply { setText("DO_NOT_SERIALIZE_EDITABLE") })
            addView(EditText(context).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setText("DO_NOT_SERIALIZE_PASSWORD")
            })
            requestFocus()
        })
    }
}
