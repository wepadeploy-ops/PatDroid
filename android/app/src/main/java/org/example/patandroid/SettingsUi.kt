package org.example.patandroid

import android.graphics.Typeface
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.AttrRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.TextViewCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.MaterialColors
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.radiobutton.MaterialRadioButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.R as M

/**
 * Material 3 building blocks for the native settings screens: a top bar,
 * cards for sections, outlined text fields, switches, and a Save bar that
 * stays at the bottom. Create it first thing in onCreate (after super):
 * it applies the wallpaper colours (Material You) where the phone has them.
 */
class SettingsUi(private val a: AppCompatActivity) {

    init { DynamicColors.applyToActivityIfAvailable(a) }

    private val density = a.resources.displayMetrics.density
    fun dp(v: Int) = (v * density).toInt()
    fun color(@AttrRes attr: Int) = MaterialColors.getColor(a, attr, 0)

    /** A text field: the label floats above, the help text sits under it. */
    class Field(val layout: TextInputLayout, val edit: TextInputEditText) {
        val text: String get() = edit.text.toString().trim()
        fun int(default: Int) = text.toIntOrNull() ?: default
        var error: CharSequence?
            get() = layout.error
            set(v) { layout.error = v }
    }

    enum class Kind { TEXT, CAPS, PASSWORD, NUMBER, SIGNED }

    /** Sets the content: top bar, scrolling [content], and [footer] pinned at the bottom. */
    fun page(title: String, content: List<View>, footer: View? = null) {
        val bar = MaterialToolbar(a).apply {
            this.title = title
            setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
            setNavigationIconTint(color(M.attr.colorOnSurface))
            setNavigationContentDescription("Back")
            setNavigationOnClickListener { a.onBackPressedDispatcher.onBackPressed() }
        }
        val body = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(24))
            content.forEach { addView(it) }
        }
        a.setFullScreenContent(LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(M.attr.colorSurface))
            addView(bar, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(ScrollView(a).apply { addView(body) }, LinearLayout.LayoutParams(MATCH, 0, 1f))
            footer?.let {
                addView(LinearLayout(a).apply {
                    setPadding(dp(16), dp(8), dp(16), dp(12))
                    setBackgroundColor(color(M.attr.colorSurfaceContainer))
                    addView(it, LinearLayout.LayoutParams(MATCH, WRAP))
                }, LinearLayout.LayoutParams(MATCH, WRAP))
            }
        })
    }

    /**
     * A section: a filled card whose title bar collapses and expands it (the
     * arrow turns). Collapsed sections are remembered per screen and title.
     */
    fun card(title: String, subtitle: String? = null, vararg views: View): MaterialCardView {
        val key = "collapsed:${a.javaClass.simpleName}:$title"
        val content = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(16))
            subtitle?.let { addView(help(it)) }
            views.forEach { addView(it) }
        }
        val arrow = android.widget.ImageView(a).apply {
            setImageResource(R.drawable.ic_expand)
            setColorFilter(color(M.attr.colorOnSurfaceVariant))
        }
        val head = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(12), dp(14))
            isClickable = true; isFocusable = true
            val ripple = android.util.TypedValue()
            if (a.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)) {
                setBackgroundResource(ripple.resourceId)
            }
            addView(text(title, M.attr.textAppearanceTitleMedium).apply { setTypeface(typeface, Typeface.BOLD) },
                LinearLayout.LayoutParams(0, WRAP, 1f))
            addView(arrow, LinearLayout.LayoutParams(dp(24), dp(24)))
        }
        fun apply(open: Boolean, animate: Boolean) {
            content.visibility = if (open) View.VISIBLE else View.GONE
            val angle = if (open) 180f else 0f
            if (animate) arrow.animate().rotation(angle).setDuration(150).start() else arrow.rotation = angle
            head.contentDescription = "$title, ${if (open) "expanded" else "collapsed"}"
        }
        apply(!prefs.getBoolean(key, false), animate = false)
        head.setOnClickListener {
            val open = content.visibility != View.VISIBLE
            apply(open, animate = true)
            prefs.edit().putBoolean(key, !open).apply()
        }
        return MaterialCardView(a, null, M.attr.materialCardViewFilledStyle).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) }
            radius = dp(16).toFloat()
            addView(LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                addView(head); addView(content)
            })
        }
    }

    private val prefs = a.getSharedPreferences("settings_ui", android.content.Context.MODE_PRIVATE)

    /** Views in a vertical group, to show or hide together. */
    fun group(vararg views: View) = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL; views.forEach { addView(it) }
    }

    /** Views side by side, sharing the width. */
    fun row(vararg views: View) = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0)
        views.forEachIndexed { i, v ->
            addView(v, LinearLayout.LayoutParams(0, WRAP, 1f).apply { if (i > 0) marginStart = dp(12) })
        }
    }

    fun field(label: String, value: String, kind: Kind = Kind.TEXT, help: String? = null, suffix: String? = null): Field {
        val layout = TextInputLayout(a, null, M.attr.textInputOutlinedStyle).apply {
            hint = label
            help?.let { helperText = it }
            suffix?.let { suffixText = it }
            if (kind == Kind.PASSWORD) endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) }
        }
        val edit = TextInputEditText(layout.context).apply {
            setText(value); isSingleLine = true
            inputType = when (kind) {
                Kind.TEXT -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                Kind.CAPS -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                Kind.PASSWORD -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                Kind.NUMBER -> InputType.TYPE_CLASS_NUMBER
                Kind.SIGNED -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
            }
        }
        layout.addView(edit, LinearLayout.LayoutParams(MATCH, WRAP))
        return Field(layout, edit)
    }

    /** One option of a choice list: a title, and a smaller line explaining it. */
    fun choice(title: String, detail: String? = null) = MaterialRadioButton(a).apply {
        id = View.generateViewId()
        text = twoLine(title, detail)
        setPadding(dp(8), dp(10), 0, dp(10))
        layoutParams = RadioGroup.LayoutParams(MATCH, WRAP)
    }

    fun choices(vararg options: MaterialRadioButton) = RadioGroup(a).apply {
        setPadding(0, dp(4), 0, 0)
        options.forEach { addView(it) }
    }

    fun switch(title: String, detail: String? = null, on: Boolean) = MaterialSwitch(a).apply {
        text = twoLine(title, detail); isChecked = on
        setPadding(0, dp(8), 0, dp(8))
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) }
    }

    fun primaryButton(t: String) = MaterialButton(a).apply { text = t }

    fun outlinedButton(t: String) = MaterialButton(a, null, M.attr.materialButtonOutlinedStyle).apply {
        text = t; isSingleLine = true
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    /** Buttons in a row, sharing the width equally. */
    fun buttons(vararg b: View) = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(8), 0, 0)
        b.forEachIndexed { i, v ->
            addView(v, LinearLayout.LayoutParams(0, WRAP, 1f).apply { if (i > 0) marginStart = dp(12) })
        }
    }

    fun help(t: CharSequence) = text(t, M.attr.textAppearanceBodyMedium).apply {
        setTextColor(color(M.attr.colorOnSurfaceVariant))
        setPadding(0, dp(4), 0, 0)
    }

    fun body(t: CharSequence = "") = text(t, M.attr.textAppearanceBodyMedium).apply { setPadding(0, dp(8), 0, 0) }

    /** Status lines: a "Failed" or "not" line in the error colour, "Running"/"ready" lines in the primary colour. */
    fun statusText(lines: List<String>): CharSequence = SpannableStringBuilder().apply {
        lines.forEachIndexed { i, line ->
            if (i > 0) append('\n')
            val start = length
            append(line)
            val c = when {
                line.contains("Failed") || line.contains("not ", ignoreCase = true) -> color(M.attr.colorError)
                line.contains("Running") || line.contains("ready") || line.contains("TRANSMITTING") ->
                    color(M.attr.colorPrimary)
                else -> null
            }
            c?.let { setSpan(ForegroundColorSpan(it), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        }
    }

    private fun text(t: CharSequence, @AttrRes appearance: Int) = TextView(a).apply {
        text = t
        val tv = android.util.TypedValue()
        if (a.theme.resolveAttribute(appearance, tv, true)) TextViewCompat.setTextAppearance(this, tv.resourceId)
    }

    private fun twoLine(title: String, detail: String?): CharSequence = SpannableStringBuilder(title).apply {
        if (detail == null) return@apply
        append('\n')
        val start = length
        append(detail)
        setSpan(AbsoluteSizeSpan(13, true), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        setSpan(ForegroundColorSpan(color(M.attr.colorOnSurfaceVariant)), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        setSpan(StyleSpan(Typeface.NORMAL), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
