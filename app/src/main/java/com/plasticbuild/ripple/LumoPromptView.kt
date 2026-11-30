package com.plasticbuild.ripple

import android.content.Context
import android.os.Bundle
import android.os.Parcelable
import android.text.Editable
import android.text.TextWatcher
import android.text.InputType
import android.text.InputFilter
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.plasticbuild.ripple.R

/** The gear menu edits the same local instructions that each Lumo request reads. */
class LumoPromptView @JvmOverloads constructor(context: Context, private val localAi: Boolean = false) : LinearLayout(context) {
    private val label = if (localAi) "Local AI prompt" else "Lumo prompt"
    private val limit = if (localAi) LocalAiPromptSettings.MAX_LENGTH else LumoPromptSettings.MAX_LENGTH
    private fun currentPrompt() = if (localAi) LocalAiPromptSettings.get(context) else LumoPromptSettings.get(context)
    private var expanded = false
    private val toggle = Button(context)
    private val details = LinearLayout(context)
    private val editor = EditText(context)
    private val status = TextView(context)
    private val save = Button(context)

    init {
        id = if (localAi) R.id.local_ai_prompt_settings else R.id.lumo_prompt_settings
        orientation = VERTICAL
        toggle.text = "$label ▾"
        toggle.contentDescription = "Expand $label"
        style(toggle)
        toggle.setOnClickListener { expand(!expanded) }
        addView(toggle, LayoutParams(-1, -2).apply { topMargin = dp(12) })

        details.orientation = VERTICAL
        details.setPadding(dp(12), dp(12), dp(12), dp(12))
        details.background = ThemeSupport.glassDrawable(context)
        val explanation = TextView(context).apply {
            text = "Edit ${if (localAi) "Local AI's offline screen-search" else "Lumo's"} instructions (up to $limit characters). Saved changes apply to the next request."
            textSize = 14f
            setTextColor(ThemeSupport.text(context))
        }
        details.addView(explanation, LayoutParams(-1, -2))

        editor.contentDescription = "$label instructions"
        editor.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        editor.filters = arrayOf(InputFilter.LengthFilter(limit))
        editor.gravity = Gravity.TOP or Gravity.START
        editor.textSize = 14f
        editor.minHeight = dp(160)
        editor.maxHeight = dp(320)
        editor.isVerticalScrollBarEnabled = true
        editor.setPadding(dp(12), dp(12), dp(12), dp(12))
        editor.setTextColor(ThemeSupport.text(context))
        editor.setHintTextColor(ThemeSupport.text(context))
        editor.highlightColor = ThemeSupport.selection(context)
        editor.background = ThemeSupport.glassDrawable(context)
        editor.setText(currentPrompt())
        // Let a swipe inside the long prompt scroll the editor rather than the settings page.
        editor.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> view.parent.requestDisallowInterceptTouchEvent(true)
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL ->
                    view.parent.requestDisallowInterceptTouchEvent(false)
            }
            false
        }
        details.addView(editor, LayoutParams(-1, -2).apply { topMargin = dp(12) })

        status.textSize = 13f
        status.setTextColor(ThemeSupport.text(context))
        status.accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        status.visibility = GONE
        details.addView(status, LayoutParams(-1, -2).apply { topMargin = dp(8) })

        val actions = LinearLayout(context).apply { orientation = HORIZONTAL }
        save.text = "Save"
        style(save)
        save.setOnClickListener {
            if (if (localAi) LocalAiPromptSettings.save(context, editor.text.toString()) else LumoPromptSettings.save(context, editor.text.toString())) showStatus("Saved")
        }
        actions.addView(save, LayoutParams(0, -2, 1f))
        val reset = Button(context).apply {
            text = "Restore default"
            style(this)
            setOnClickListener {
                if (localAi) LocalAiPromptSettings.reset(context) else LumoPromptSettings.reset(context)
                editor.setText(if (localAi) LocalAiPromptSettings.DEFAULT_PROMPT else LumoPromptSettings.DEFAULT_PROMPT)
                showStatus("Default restored")
            }
        }
        actions.addView(reset, LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        details.addView(actions, LayoutParams(-1, -2).apply { topMargin = dp(12) })
        addView(details, LayoutParams(-1, -2))
        editor.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) { validate() }
            override fun afterTextChanged(text: Editable?) {}
        })
        validate()
        expand(false)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
    private fun style(button: Button) {
        button.isAllCaps = false
        button.textSize = 15f
        button.setTextColor(ThemeSupport.text(context))
        button.background = ThemeSupport.glassDrawable(context)
        button.setPadding(dp(12), dp(12), dp(12), dp(12))
        button.minHeight = dp(48)
    }
    private fun expand(value: Boolean) {
        expanded = value
        details.visibility = if (value) VISIBLE else GONE
        toggle.text = if (value) "$label ▴" else "$label ▾"
        toggle.contentDescription = if (value) "Collapse $label" else "Expand $label"
    }
    private fun showStatus(message: String) { status.text = message; status.visibility = VISIBLE }
    private fun validate() {
        val text = editor.text
        save.isEnabled = text.isNotBlank() && text.length <= limit
        when {
            text.isBlank() -> showStatus("Enter a prompt before saving.")
            text.length > limit -> showStatus("Use up to $limit characters.")
            text.length == limit -> showStatus("Character limit reached ($limit).")
            else -> status.visibility = GONE
        }
    }

    // AndroidView saves this draft with the settings screen across rotation/recreation.
    override fun onSaveInstanceState(): Parcelable = Bundle().apply {
        putParcelable("parent", super.onSaveInstanceState())
        putBoolean("expanded", expanded)
        putString("draft", editor.text.toString())
        putInt("selection", editor.selectionStart)
    }
    override fun onRestoreInstanceState(state: Parcelable?) {
        if (state !is Bundle) { super.onRestoreInstanceState(state); return }
        @Suppress("DEPRECATION")
        super.onRestoreInstanceState(state.getParcelable("parent"))
        editor.setText(state.getString("draft", currentPrompt()))
        editor.setSelection(state.getInt("selection", 0).coerceIn(0, editor.length()))
        expand(state.getBoolean("expanded"))
    }
}
