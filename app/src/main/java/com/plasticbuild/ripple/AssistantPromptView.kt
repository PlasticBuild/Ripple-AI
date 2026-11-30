package com.plasticbuild.ripple

import android.content.Context
import android.os.Bundle
import android.os.Parcelable
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.ContextThemeWrapper
import android.view.MotionEvent
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import com.plasticbuild.ripple.R

/** Edits only the chosen instruction layer; provider changes never save a draft implicitly. */
class AssistantPromptView(context: Context, private val scope: AssistantPromptContext,
    private val editorOnly: Boolean = false) : LinearLayout(context) {
    private var expanded = editorOnly
    private var provider: ChatProvider? = null
    private val drafts = mutableMapOf<String, String>()
    private val toggle = Button(context)
    private val details = LinearLayout(context)
    private val owner = Button(context)
    private val editor = EditText(context)
    private val status = TextView(context)
    private val save = Button(context)
    init {
        id = when (scope) {
            AssistantPromptContext.GENERAL -> R.id.assistant_prompt_general
            AssistantPromptContext.CHAT -> R.id.assistant_prompt_chat
            AssistantPromptContext.VOICE -> R.id.assistant_prompt_voice
            AssistantPromptContext.VISUAL -> R.id.assistant_prompt_visual
            AssistantPromptContext.COPY_TEXT -> R.id.assistant_prompt_copy
            AssistantPromptContext.TRANSLATE -> R.id.assistant_prompt_translate
        }
        orientation = VERTICAL
        style(toggle); toggle.setOnClickListener { expand(!expanded) }
        if (!editorOnly) addView(toggle, LayoutParams(-1, -2).apply { topMargin = dp(12) })
        details.orientation = VERTICAL; details.setPadding(dp(12), dp(12), dp(12), dp(12))
        if (!editorOnly) details.background = ThemeSupport.glassDrawable(context)
        details.addView(TextView(context).apply {
            text = scope.detail + " General instructions are combined with this task's instructions. Technical result formats, privacy choices and tool permissions remain controlled by Ripple. Changes apply to the next request."
            textSize = 14f; setTextColor(ThemeSupport.text(context))
        }, LayoutParams(-1, -2))
        style(owner); owner.setOnClickListener { chooseProvider() }
        details.addView(owner, LayoutParams(-1, -2).apply { topMargin = dp(10) })
        editor.contentDescription = "${scope.title} instructions"
        editor.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        editor.gravity = Gravity.TOP or Gravity.START; editor.textSize = 14f
        editor.minHeight = dp(160); editor.maxHeight = dp(320); editor.isVerticalScrollBarEnabled = true
        editor.setPadding(dp(12), dp(12), dp(12), dp(12))
        editor.setTextColor(ThemeSupport.text(context)); editor.setHintTextColor(ThemeSupport.text(context))
        editor.highlightColor = ThemeSupport.selection(context); editor.background = ThemeSupport.glassDrawable(context)
        editor.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> view.parent.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.parent.requestDisallowInterceptTouchEvent(false)
            }; false
        }
        details.addView(editor, LayoutParams(-1, -2).apply { topMargin = dp(10) })
        status.textSize = 13f; status.setTextColor(ThemeSupport.text(context)); status.visibility = GONE
        status.accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        details.addView(status, LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val actions = LinearLayout(context).apply { orientation = HORIZONTAL }
        style(save); save.text = "Save"
        save.setOnClickListener {
            if (AssistantPromptSettings.save(context, scope, provider, editor.text.toString())) {
                drafts.remove(ownerKey()); showStatus("Saved for ${provider?.title ?: "all assistants"}.")
            }
        }
        actions.addView(save, LayoutParams(0, -2, 1f))
        actions.addView(Button(context).apply {
            style(this); text = "Restore default"
            setOnClickListener {
                AssistantPromptSettings.reset(context, scope, provider); drafts.remove(ownerKey()); load()
                showStatus(if (provider == null) "Default restored." else "Shared/default instructions restored.")
            }
        }, LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        details.addView(actions, LayoutParams(-1, -2).apply { topMargin = dp(10) })
        addView(details, LayoutParams(-1, -2))
        editor.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { validate() }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        load(); expand(editorOnly)
    }
    private fun ownerKey() = provider?.key ?: "shared"
    private fun load() {
        owner.text = "${provider?.title ?: "All assistants"} ▾"
        owner.contentDescription = "Choose assistant for ${scope.title}"
        // Display an inherited long online/shared prompt intact. Local users can
        // shorten it explicitly; switching provider must never truncate an edit.
        editor.filters = emptyArray()
        editor.setText(drafts[ownerKey()] ?: AssistantPromptSettings.get(context, scope, provider))
        editor.filters = arrayOf(InputFilter.LengthFilter(AssistantPromptSettings.limit(scope, provider))); validate()
    }
    private fun chooseProvider() {
        val providers = listOf<ChatProvider?>(null) + ChatProvider.entries
        PopupMenu(ContextThemeWrapper(context, ThemeSupport.fullTheme(context)), owner).apply {
            providers.forEachIndexed { index, item -> menu.add(0, index, index, item?.title ?: "All assistants").apply {
                isCheckable = true; isChecked = item == provider
            } }
            setOnMenuItemClickListener { item ->
                drafts[ownerKey()] = editor.text.toString(); provider = providers[item.itemId]; load(); true
            }
            show()
        }
    }
    private fun validate() {
        save.isEnabled = AssistantPromptSettings.canSave(scope, provider, editor.text.toString())
        when {
            editor.text.isBlank() -> showStatus("Enter instructions before saving.")
            editor.length() > AssistantPromptSettings.limit(scope, provider) -> showStatus("Use up to ${AssistantPromptSettings.limit(scope, provider)} characters for this assistant. Shorten the inherited prompt before saving.")
            !save.isEnabled -> showStatus("Remove unsupported control characters before saving.")
            else -> status.visibility = GONE
        }
    }
    private fun showStatus(value: String) { status.text = value; status.visibility = VISIBLE }
    private fun expand(value: Boolean) {
        expanded = value || editorOnly; details.visibility = if (expanded) VISIBLE else GONE
        toggle.text = "${scope.title} ${if (value) "▴" else "▾"}"
        toggle.contentDescription = "${if (value) "Collapse" else "Expand"} ${scope.title}"
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
    private fun style(button: Button) {
        button.isAllCaps = false; button.textSize = 15f; button.setTextColor(ThemeSupport.text(context))
        button.background = ThemeSupport.glassDrawable(context); button.setPadding(dp(12), dp(12), dp(12), dp(12)); button.minHeight = dp(48)
    }
    override fun onSaveInstanceState(): Parcelable = Bundle().apply {
        putParcelable("parent", super.onSaveInstanceState()); putBoolean("expanded", expanded); putString("provider", provider?.key)
        drafts[ownerKey()] = editor.text.toString()
        putBundle("drafts", Bundle().apply { drafts.forEach { (key, value) -> putString(key, value) } })
        putInt("selection", editor.selectionStart)
    }
    override fun onRestoreInstanceState(state: Parcelable?) {
        if (state !is Bundle) { super.onRestoreInstanceState(state); return }
        @Suppress("DEPRECATION") super.onRestoreInstanceState(state.getParcelable("parent"))
        provider = state.getString("provider")?.let { runCatching { ChatProvider.fromKey(it) }.getOrNull() }
        state.getBundle("drafts")?.let { saved -> saved.keySet().forEach { key -> saved.getString(key)?.let { drafts[key] = it } } }
        load(); editor.setSelection(state.getInt("selection", 0).coerceIn(0, editor.length())); expand(state.getBoolean("expanded"))
    }
}
