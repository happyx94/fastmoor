package com.lulabs.fastmoor.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Checkable
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

enum class Btn { FILLED, TONAL, OUTLINE, TEXT, DANGER }

enum class Tone { OK, WARN, BAD, NEUTRAL }

/** View factory bound to one context + resolved palette. Recreated when the theme changes. */
class Ui(val ctx: Context, val p: Pal) {
    private val density = ctx.resources.displayMetrics.density
    fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    fun dpf(v: Float): Float = v * density

    val regular: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    val medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    val mono: Typeface = Typeface.MONOSPACE

    // ---------- drawables ----------
    fun rounded(fill: Int, radiusDp: Float, strokeColor: Int = 0, strokeDp: Int = 0): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dpf(radiusDp)
        setColor(fill)
        if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
    }

    fun ripple(content: Drawable?, radiusDp: Float, color: Int = p.ripple): RippleDrawable =
        RippleDrawable(ColorStateList.valueOf(color), content, rounded(Color.WHITE, radiusDp))

    fun toneFg(t: Tone) = when (t) { Tone.OK -> p.ok; Tone.WARN -> p.warn; Tone.BAD -> p.danger; Tone.NEUTRAL -> p.muted }
    fun toneBg(t: Tone) = when (t) { Tone.OK -> p.okContainer; Tone.WARN -> p.warnContainer; Tone.BAD -> p.dangerContainer; Tone.NEUTRAL -> p.surface2 }
    /** Text colour on a tone container (NEUTRAL chips use body text on surface2). */
    fun toneOnBg(t: Tone) = if (t == Tone.NEUTRAL) p.text else toneFg(t)

    // ---------- layout params ----------
    fun lp(w: Int = MATCH, h: Int = WRAP, weight: Float = 0f, top: Int = 0, bottom: Int = 0, start: Int = 0, end: Int = 0) =
        LinearLayout.LayoutParams(w, h, weight).apply { topMargin = dp(top); bottomMargin = dp(bottom); marginStart = dp(start); marginEnd = dp(end) }

    fun vertical(): LinearLayout = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    fun horizontal(center: Boolean = true): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        if (center) gravity = Gravity.CENTER_VERTICAL
    }

    fun space(h: Int): View = View(ctx).apply { layoutParams = LinearLayout.LayoutParams(1, dp(h)) }
    fun flex(): View = View(ctx).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }
    fun divider(): View = View(ctx).apply { setBackgroundColor(p.divider); layoutParams = LinearLayout.LayoutParams(MATCH, maxOf(1, dp(1))) }

    // ---------- text ----------
    fun text(s: CharSequence, size: Float = Theme.T_BODY, color: Int = p.text, medium: Boolean = false, mono: Boolean = false): TextView =
        TextView(ctx).apply {
            text = s
            textSize = size
            setTextColor(color)
            typeface = when { mono -> this@Ui.mono; medium -> this@Ui.medium; else -> regular }
            setLineSpacing(0f, if (size >= Theme.T_TITLE) 1.05f else 1.18f)
        }

    fun title(s: String, size: Float = Theme.T_TITLE): TextView = text(s, size, p.text, medium = true).apply { isAccessibilityHeading = true }

    /** Small upper-case section label ("WHEN", "STATUS"). */
    fun label(s: String, color: Int = p.muted): TextView = text(s.uppercase(), Theme.T_LABEL, color, medium = true).apply {
        letterSpacing = 0.08f
        isAccessibilityHeading = true
    }

    fun badge(s: String, tone: Tone): TextView = text(s, Theme.T_LABEL, toneOnBg(tone), medium = true).apply {
        background = rounded(toneBg(tone), 8f)
        setPadding(dp(8), dp(3), dp(8), dp(3))
        isSingleLine = true
    }

    // ---------- controls ----------
    fun button(label: String, style: Btn = Btn.FILLED, glyph: Glyph.Kind? = null, onClick: () -> Unit): TextView {
        val fg: Int
        val bg: Drawable?
        val rip: Int
        when (style) {
            Btn.FILLED -> { fg = p.onAccent; bg = rounded(p.accent, Theme.R_BTN); rip = p.rippleOnAccent }
            Btn.TONAL -> { fg = p.accentText; bg = rounded(p.accentContainer, Theme.R_BTN); rip = p.ripple }
            Btn.OUTLINE -> { fg = p.accentText; bg = rounded(Color.TRANSPARENT, Theme.R_BTN, p.outline, 1); rip = p.ripple }
            Btn.TEXT -> { fg = p.accentText; bg = null; rip = p.ripple }
            Btn.DANGER -> { fg = p.danger; bg = null; rip = p.ripple }
        }
        return TextView(ctx).apply {
            text = label
            textSize = 15f
            typeface = medium
            setTextColor(fg)
            gravity = Gravity.CENTER
            minHeight = dp(Theme.TOUCH)
            minWidth = dp(Theme.TOUCH)
            val h = if (style == Btn.TEXT || style == Btn.DANGER) 12 else 18
            setPadding(dp(h), 0, dp(h), 0)
            background = ripple(bg, Theme.R_BTN, rip)
            if (glyph != null) {
                val g = Glyph(glyph, fg, sizePx = dp(20)).apply { setBounds(0, 0, dp(20), dp(20)) }
                setCompoundDrawablesRelative(g, null, null, null)
                compoundDrawablePadding = dp(8)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    fun iconButton(kind: Glyph.Kind, desc: String, color: Int = p.muted, onClick: () -> Unit): ImageView = ImageView(ctx).apply {
        setImageDrawable(Glyph(kind, color, sizePx = dp(24)))
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = desc
        tooltipText = desc
        background = ripple(null, 24f)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(dp(Theme.TOUCH), dp(Theme.TOUCH))
    }

    fun glyphView(kind: Glyph.Kind, color: Int, sizeDp: Int = 24, second: Int = 0): ImageView = ImageView(ctx).apply {
        setImageDrawable(Glyph(kind, color, second, dp(sizeDp)))
        scaleType = ImageView.ScaleType.CENTER
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    fun fieldBg(): Drawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), rounded(p.field, Theme.R_BTN, p.accent, 2))
        addState(intArrayOf(), rounded(p.field, Theme.R_BTN, p.outline, 1))
    }

    fun field(hint: String = "", mono: Boolean = false, multiline: Boolean = false, type: Int? = null): EditText = EditText(ctx).apply {
        textSize = Theme.T_BODY
        setTextColor(p.text)
        setHintTextColor(p.muted)
        this.hint = hint
        typeface = if (mono) this@Ui.mono else regular
        background = fieldBg()
        setPadding(dp(14), dp(12), dp(14), dp(12))
        minHeight = dp(Theme.TOUCH)
        highlightColor = (p.accent and 0x00FFFFFF) or 0x55000000
        if (Build.VERSION.SDK_INT >= 29) textCursorDrawable = rounded(p.accent, 1f).apply { setSize(dp(2), dp(22)) }
        inputType = type ?: if (multiline) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        if (multiline) {
            isSingleLine = false
            minLines = 3
            maxLines = 12
            gravity = Gravity.TOP or Gravity.START
        } else {
            isSingleLine = true
        }
    }

    /** Card: rounded surface (1dp hairline in light mode so white cards read on the cream background). */
    fun card(bg: Int = p.surface, padDp: Int = Theme.CARD_PAD, onClick: (() -> Unit)? = null): LinearLayout = vertical().apply {
        val hair = !p.dark && bg == p.surface
        background = rounded(bg, Theme.RADIUS, if (hair) p.divider else 0, if (hair) 1 else 0)
        setPadding(dp(padDp), dp(padDp), dp(padDp), dp(padDp))
        if (onClick != null) {
            foreground = ripple(null, Theme.RADIUS)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    /** Monospace command with a Copy button. */
    fun codeBlock(code: String, onCopy: () -> Unit): LinearLayout = horizontal().apply {
        background = rounded(p.surface2, 12f)
        setPadding(dp(12), dp(2), dp(2), dp(2))
        addView(text(code, Theme.T_SMALL, p.text, mono = true).apply { setTextIsSelectable(true); setPadding(0, dp(10), 0, dp(10)) }, lp(0, WRAP, 1f))
        addView(iconButton(Glyph.Kind.COPY, "Copy: $code", p.accentText) { onCopy() })
    }

    /** A chip with a coloured dot, 48dp tall touch area around a 32dp visible pill. */
    fun statusChip(s: String, tone: Tone, onClick: (() -> Unit)? = null): LinearLayout = horizontal().apply {
        val pill = rounded(toneBg(tone), 16f)
        background = if (onClick != null) InsetDrawable(ripple(pill, 16f), 0, dp(8), 0, dp(8)) else InsetDrawable(pill, 0, dp(8), 0, dp(8))
        minimumHeight = dp(Theme.TOUCH)
        setPadding(dp(10), dp(8), dp(12), dp(8))
        addView(glyphView(Glyph.Kind.DOT, toneFg(tone), 12), lp(dp0(12), dp0(12), end = 6))
        addView(text(s, Theme.T_LABEL, toneOnBg(tone), medium = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
        if (onClick != null) { isClickable = true; isFocusable = true; setOnClickListener { onClick() } }
    }

    private fun dp0(v: Int) = dp(v)

    /** Scrollable page body: ScrollView › Clamp (max width, side padding) › vertical column. */
    fun scrollPage(): Pair<ScrollView, LinearLayout> {
        val sv = ScrollView(ctx).apply {
            isFillViewport = true
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        val clamp = Clamp(ctx, dp(Theme.MAX_W), dp(Theme.PAD))
        val col = vertical().apply { setPadding(0, dp(8), 0, dp(32)) }
        clamp.addView(col, FrameLayout.LayoutParams(MATCH, WRAP))
        sv.addView(clamp, FrameLayout.LayoutParams(MATCH, WRAP))
        return sv to col
    }

    /** Top bar for pushed pages: nav icon, title, trailing actions. */
    fun topBar(title: String, nav: Glyph.Kind, navDesc: String, onNav: () -> Unit, vararg actions: View): LinearLayout = vertical().apply {
        setBackgroundColor(p.bg)
        val row = horizontal().apply {
            minimumHeight = dp(56)
            setPadding(dp(4), 0, dp(12), 0)
            addView(iconButton(nav, navDesc, p.text) { onNav() })
            addView(text(title, Theme.T_TITLE, p.text, medium = true).apply {
                isSingleLine = true; ellipsize = TextUtils.TruncateAt.END; isAccessibilityHeading = true
            }, lp(0, WRAP, 1f, start = 4))
            for (a in actions) addView(a, (a.layoutParams as? LinearLayout.LayoutParams) ?: lp(WRAP, WRAP, start = 8))
        }
        addView(row, lp())
        addView(divider())
    }

    fun setEnabledLook(v: View, on: Boolean) { v.isEnabled = on; v.alpha = if (on) 1f else 0.45f }
}

/** Centers its content and caps the content width (landscape / tablets) while keeping a minimum side padding. */
class Clamp(ctx: Context, private val maxPx: Int, private val side: Int) : FrameLayout(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val pad = maxOf(side, (w - maxPx) / 2)
        if (paddingLeft != pad || paddingRight != pad) setPadding(pad, paddingTop, pad, paddingBottom)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

private fun blend(a: Int, b: Int, t: Float): Int {
    val u = 1f - t
    return Color.argb(
        (Color.alpha(a) * u + Color.alpha(b) * t).toInt(), (Color.red(a) * u + Color.red(b) * t).toInt(),
        (Color.green(a) * u + Color.green(b) * t).toInt(), (Color.blue(a) * u + Color.blue(b) * t).toInt(),
    )
}

/**
 * Switch drawn by hand so it looks the same on Pixel, Samsung and OnePlus. Reports itself as android.widget.Switch
 * (checkable/checked) to TalkBack and UiAutomator. Touch area 60x48dp, track 52x32dp.
 */
class Toggle(ctx: Context, private val p: Pal) : View(ctx), Checkable {
    private val d = ctx.resources.displayMetrics.density
    private var on = false
    private var pos = 0f
    private var anim: ValueAnimator? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    var onChange: ((Boolean) -> Unit)? = null

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize((60 * d).toInt(), widthMeasureSpec), resolveSize((48 * d).toInt(), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val tw = 52 * d
        val th = 32 * d
        val left = (width - tw) / 2f
        val top = (height - th) / 2f
        val r = th / 2f
        val a = if (isEnabled) 255 else 97
        rect.set(left, top, left + tw, top + th)
        paint.style = Paint.Style.FILL
        paint.color = blend(p.surface2, p.accent, pos); paint.alpha = a
        canvas.drawRoundRect(rect, r, r, paint)
        if (pos < 1f) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2 * d
            paint.color = p.outline; paint.alpha = ((1f - pos) * a).toInt()
            rect.inset(d, d)
            canvas.drawRoundRect(rect, r - d, r - d, paint)
        }
        paint.style = Paint.Style.FILL
        paint.color = blend(p.outline, p.onAccent, pos); paint.alpha = a
        canvas.drawCircle(left + r + (tw - 2 * r) * pos, top + r, (8 + 4 * pos) * d, paint)
    }

    fun setChecked(checked: Boolean, animate: Boolean, notify: Boolean) {
        val changed = checked != on
        on = checked
        anim?.cancel()
        val target = if (checked) 1f else 0f
        if (animate && isAttachedToWindow) {
            anim = ValueAnimator.ofFloat(pos, target).setDuration(160).apply {
                addUpdateListener { pos = it.animatedValue as Float; invalidate() }
                start()
            }
        } else {
            pos = target; invalidate()
        }
        if (changed) {
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED)
            if (notify) onChange?.invoke(checked)
        }
    }

    override fun setChecked(checked: Boolean) = setChecked(checked, false, false)
    override fun isChecked(): Boolean = on
    override fun toggle() = setChecked(!on, true, true)

    override fun performClick(): Boolean {
        setChecked(!on, true, true)
        return super.performClick()
    }

    override fun setEnabled(enabled: Boolean) { super.setEnabled(enabled); invalidate() }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Switch"

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isCheckable = true
        info.isChecked = on
    }

    override fun onInitializeAccessibilityEvent(event: AccessibilityEvent) {
        super.onInitializeAccessibilityEvent(event)
        event.isChecked = on
    }
}

/** Single-choice segmented control; segments report as radio buttons for accessibility. */
class Segmented(
    ctx: Context, private val u: Ui, private val options: List<Pair<String, String>>, initial: String,
    private val onSelect: (String) -> Unit,
) : LinearLayout(ctx) {
    var value: String = initial
        private set
    private val views = ArrayList<TextView>()

    init {
        orientation = HORIZONTAL
        background = u.rounded(Color.TRANSPARENT, Theme.R_BTN, u.p.outline, 1)
        setPadding(u.dp(3), u.dp(3), u.dp(3), u.dp(3))
        for ((v, label) in options) {
            val t = object : TextView(ctx) {
                override fun getAccessibilityClassName(): CharSequence = "android.widget.RadioButton"
                override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(info)
                    info.isCheckable = true
                    info.isChecked = value == v
                }
            }
            t.text = label
            t.gravity = Gravity.CENTER
            t.textSize = Theme.T_SMALL
            t.minHeight = u.dp(48)
            t.maxLines = 2
            t.setPadding(u.dp(6), 0, u.dp(6), 0)
            t.isClickable = true
            t.isFocusable = true
            t.setOnClickListener { select(v, true) }
            views.add(t)
            addView(t, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        }
        style()
    }

    fun select(v: String, notify: Boolean) {
        if (value == v) return
        value = v
        style()
        if (notify) onSelect(v)
    }

    private fun style() {
        val r = Theme.R_BTN - 3f
        views.forEachIndexed { i, t ->
            val sel = options[i].first == value
            t.setTextColor(if (sel) u.p.onAccent else u.p.text)
            t.typeface = if (sel) u.medium else u.regular
            t.background = if (sel) u.ripple(u.rounded(u.p.accent, r), r, u.p.rippleOnAccent) else u.ripple(null, r)
        }
    }
}

/** afterTextChanged shortcut. */
fun android.widget.TextView.onText(f: (String) -> Unit) {
    addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: android.text.Editable?) { f(s?.toString() ?: "") }
    })
}
