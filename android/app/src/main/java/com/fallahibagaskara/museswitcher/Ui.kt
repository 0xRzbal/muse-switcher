package com.fallahibagaskara.museswitcher

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Programmatic Views UI — no XML layouts, so there are no resource
 * references to get wrong, and dark mode is one palette switch. Visual
 * language follows the iOS redesign: cards, coloured initial avatars,
 * green/orange/red quota bars.
 */
class Ui(val activity: Activity) {
    companion object { private val animatedBarKeys = HashSet<String>() }
    val dark: Boolean =
        (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    val bg = if (dark) Color.parseColor("#0D0D0D") else Color.parseColor("#F4F5F8")
    val card = if (dark) Color.parseColor("#1E1E1E") else Color.WHITE
    val text = if (dark) Color.parseColor("#F5F5F5") else Color.parseColor("#16181F")
    val muted = if (dark) Color.parseColor("#A3A3A3") else Color.parseColor("#6B7186")
    val line = if (dark) Color.parseColor("#2E2E2E") else Color.parseColor("#E3E6EE")
    val accent = Color.parseColor("#2F6BFF")
    val danger = Color.parseColor("#FF453A")
    val warn = Color.parseColor("#FF9F0A")

    // iOS AppTheme.heroGradient: SwiftUI .indigo -> .blue, top-leading to
    // bottom-trailing. Used for the dashboard summary card and icon tiles.
    val heroStart = Color.parseColor("#3B6FE0")
    val heroEnd = Color.parseColor("#2F6BFF")
    val indigo = heroStart

    /** Quota color by how much is LEFT (iOS AppTheme.quotaColor): red <= 10, orange <= 30, else green. */
    /** Free-plan bar color scale. */
    fun quotaColor(remainingPercent: Int): Int = when {
        remainingPercent <= 10 -> Color.parseColor("#FF453A")
        remainingPercent <= 25 -> Color.parseColor("#FF9F0A")
        remainingPercent <= 45 -> Color.parseColor("#FFD60A")
        remainingPercent <= 65 -> Color.parseColor("#A6D854")
        else -> Color.parseColor("#30D158")
    }

    /** Extra-tokens bar color scale (sky family, distinct from plan). */
    fun extraColor(remainingPercent: Int): Int = when {
        remainingPercent <= 10 -> Color.parseColor("#FF6482")
        remainingPercent <= 30 -> Color.parseColor("#64D2FF")
        else -> Color.parseColor("#66D4CF")
    }

    /** "5 min ago", "2 hr ago", "yesterday" — Android mirror of iOS
     *  AppTheme.relativeText (RelativeDateTimeFormatter, short style). */
    fun relativeTime(millis: Long): String {
        val diff = System.currentTimeMillis() - millis
        if (diff < 60_000) return "just now"
        val min = diff / 60_000
        if (min < 60) return "$min min ago"
        val hr = min / 60
        if (hr < 24) return "$hr hr ago"
        val days = hr / 24
        if (days == 1L) return "yesterday"
        return "$days days ago"
    }

    fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

    fun rounded(fill: Int, radiusDp: Int = 16, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            if (stroke != null) setStroke(dp(1), stroke)
        }

    fun column(vararg children: View): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        children.forEach { addView(it) }
    }

    fun row(vararg children: View): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        children.forEach { addView(it) }
    }

    fun lp(
        width: Int = ViewGroup.LayoutParams.MATCH_PARENT,
        height: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
        weight: Float = 0f, top: Int = 0, bottom: Int = 0, start: Int = 0, end: Int = 0
    ): LinearLayout.LayoutParams = LinearLayout.LayoutParams(width, height, weight).apply {
        topMargin = dp(top); bottomMargin = dp(bottom)
        marginStart = dp(start); marginEnd = dp(end)
    }

    val wrap: Int get() = ViewGroup.LayoutParams.WRAP_CONTENT
    val match: Int get() = ViewGroup.LayoutParams.MATCH_PARENT

    fun title(s: String, size: Float = 24f): TextView = TextView(activity).apply {
        text = s; textSize = size; setTextColor(this@Ui.text)
        letterSpacing = -0.01f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    fun label(s: String, size: Float = 15f, color: Int = text, bold: Boolean = false): TextView =
        TextView(activity).apply {
            text = s; textSize = size; setTextColor(color)
            if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setLineSpacing(0f, 1.3f)
        }

    fun mutedLabel(s: String, size: Float = 13f): TextView = label(s, size, muted)

    fun cardView(content: View, onClick: (() -> Unit)? = null): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(card, 24, line)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            elevation = dp(2).toFloat()
            addView(content)
            if (onClick != null) { isClickable = true; setOnClickListener { onClick() } }
        }

    /** Tighter card for dense lists (account cards, manage rows). */
    fun compactCard(content: View, onClick: (() -> Unit)? = null): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(card, 24, line)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            elevation = dp(1).toFloat()
            addView(content)
            if (onClick != null) { isClickable = true; setOnClickListener { onClick() } }
        }

    /** Chat bubble background: rounded with a small tail corner. */
    fun bubbleBg(mine: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(if (mine) accent else card)
        val r = dp(20).toFloat(); val t = dp(6).toFloat()
        cornerRadii = if (mine)
            floatArrayOf(r, r, r, r, t, t, r, r)
        else
            floatArrayOf(r, r, r, r, r, r, t, t)
        if (!mine) setStroke(dp(1), line)
    }

    /** Small caps section heading. */
    fun sectionLabel(s: String): TextView = TextView(activity).apply {
        text = s.uppercase(); textSize = 12f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(muted)
        letterSpacing = 0.06f
    }

    fun button(s: String, primary: Boolean = false, dangerBtn: Boolean = false, onClick: () -> Unit): Button =
        Button(activity).apply {
            text = s; isAllCaps = false; textSize = 15f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            when {
                primary -> { background = rounded(accent, 24); setTextColor(Color.WHITE) }
                dangerBtn -> { background = rounded(card, 24, line); setTextColor(danger) }
                else -> { background = rounded(card, 24, line); setTextColor(this@Ui.text) }
            }
            setPadding(dp(20), dp(12), dp(20), dp(12))
            minHeight = dp(48); minimumHeight = dp(48)
            pressFeedback(this)
            setOnClickListener { onClick() }
        }

    /** Restyle an existing pill button in place (no screen rebuild). */
    fun restyleButton(btn: Button, s: String, primary: Boolean) {
        btn.text = s
        if (primary) { btn.background = rounded(accent, 24); btn.setTextColor(Color.WHITE) }
        else { btn.background = rounded(card, 24, line); btn.setTextColor(text) }
    }

    /** Soft press: tiny scale + fade, never a jump. */
    fun pressFeedback(v: View) {
        // Press animation only; must never swallow the click. Use the
        // view's own pressed-state callback instead of a touch listener
        // so click dispatch stays on Android's default path.
        v.setOnTouchListener { view, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN ->
                    view.animate().scaleX(0.96f).scaleY(0.96f)
                        .setDuration(120).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL ->
                    view.animate().scaleX(1f).scaleY(1f)
                        .setDuration(120).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
            }
            false
        }
        v.isClickable = true
    }

    fun chip(s: String, selected: Boolean, onClick: () -> Unit): Button = Button(activity).apply {
        text = s; isAllCaps = false; textSize = 12.5f
        background = if (selected) rounded(accent, 15) else rounded(card, 15, line)
        setTextColor(if (selected) Color.WHITE else this@Ui.text)
        setPadding(dp(12), dp(4), dp(12), dp(4))
        minHeight = dp(30); minimumHeight = dp(30)
        pressFeedback(this)
        setOnClickListener { onClick() }
    }

    fun input(hintText: String, value: String = "", multiline: Boolean = false, minLines: Int = 1): EditText =
        EditText(activity).apply {
            hint = hintText; setText(value)
            textSize = 15f; setTextColor(this@Ui.text); setHintTextColor(muted)
            background = rounded(card, 16, line)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            minHeight = dp(52)
            if (multiline) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                gravity = Gravity.TOP or Gravity.START
                this.minLines = minLines
            } else {
                inputType = InputType.TYPE_CLASS_TEXT
                isSingleLine = true
            }
        }

    /** Password field: masked, no suggestions/autocorrect. */
    fun passwordInput(hintText: String): EditText = input(hintText).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    }

    /** Account avatar: agent photo when scraped, letter tile behind it. */
    fun accountAvatar(acc: MuseAccount, sizeDp: Int = 40): View {
        val size = dp(sizeDp)
        val frame = android.widget.FrameLayout(activity)
        frame.layoutParams = LinearLayout.LayoutParams(size, size)
        frame.addView(avatar(acc.name, acc.colorHex, sizeDp),
            android.widget.FrameLayout.LayoutParams(size, size))
        val url = acc.avatarUrl
        if (acc.avatarSeed >= 0) {
            // Generated Muse avatar: unique per account, always present.
            val img = android.widget.ImageView(activity).apply {
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL; setColor(line)
                }
                foreground = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(1), Color.argb(26, 255, 255, 255))
                }
                val bmp = if (acc.avatarSeed < AvatarGen.ASSET_COUNT)
                    AvatarGen.assetBitmap(activity, acc.avatarSeed)
                        ?: AvatarGen.bitmap(acc.avatarSeed, size * 2)
                else AvatarGen.bitmap(acc.avatarSeed, size * 2)
                setImageBitmap(bmp)
            }
            frame.addView(img, android.widget.FrameLayout.LayoutParams(size, size))
        } else if (!url.isNullOrEmpty()) {
            val img = android.widget.ImageView(activity).apply {
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL; setColor(line)
                    setStroke(dp(2), try { Color.parseColor(acc.colorHex) } catch (e: Exception) { accent })
                }
                clipToOutline = true
                foreground = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(1), Color.argb(26, 255, 255, 255))
                }
            }
            frame.addView(img, android.widget.FrameLayout.LayoutParams(size, size))
            AvatarLoader.load(activity, acc, url) { bmp -> img.setImageBitmap(bmp) }
        }
        return frame
    }

    /** Compact square icon button (reorder, header actions). */
    fun iconBtn(glyph: String, primary: Boolean = false, sizeDp: Int = 40, onClick: () -> Unit): Button =
        Button(activity).apply {
            text = glyph; isAllCaps = false; textSize = 16f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            background = if (primary) rounded(accent, 14) else rounded(card, 14, line)
            setTextColor(if (primary) Color.WHITE else this@Ui.text)
            setPadding(0, 0, 0, 0)
            minWidth = dp(sizeDp); minimumWidth = dp(sizeDp)
            minHeight = dp(sizeDp); minimumHeight = dp(sizeDp)
            pressFeedback(this)
            setOnClickListener { onClick() }
        }

    /** Equal-width action pill for card action rows. */
    fun actionChip(s: String, primary: Boolean = false, onClick: () -> Unit): Button =
        Button(activity).apply {
            text = s; isAllCaps = false; textSize = 13f; maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            background = if (primary) rounded(accent, 21) else rounded(bg, 21, line)
            setTextColor(if (primary) Color.WHITE else this@Ui.text)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            minHeight = dp(42); minimumHeight = dp(42)
            pressFeedback(this)
            setOnClickListener { onClick() }
        }

    /** Restyle an existing state pill in place (no screen rebuild). */
    fun restyleStateChip(chip: TextView, s: String, on: Boolean) {
        chip.text = s
        chip.setTextColor(if (on) Color.WHITE else muted)
        chip.background = rounded(if (on) accent else bg, 12, if (on) null else line)
        chip.animate().cancel()
        chip.scaleX = 0.9f; chip.scaleY = 0.9f
        chip.animate().scaleX(1f).scaleY(1f).setDuration(140)
            .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
    }

    /** Restyle an existing action pill in place (no screen rebuild). */
    fun restyleActionChip(chip: Button, s: String, primary: Boolean) {
        chip.text = s
        chip.background = if (primary) rounded(accent, 21) else rounded(bg, 21, line)
        chip.setTextColor(if (primary) Color.WHITE else text)
        chip.animate().cancel()
        chip.scaleX = 0.94f; chip.scaleY = 0.94f
        chip.animate().scaleX(1f).scaleY(1f).setDuration(140)
            .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
    }

    /** Small state pill: green when on, muted when off. */
    fun stateChip(s: String, on: Boolean): TextView = TextView(activity).apply {
        text = s; textSize = 12f; maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(if (on) Color.WHITE else muted)
        background = rounded(if (on) accent else bg, 12, if (on) null else line)
        setPadding(dp(10), dp(4), dp(10), dp(4))
    }

    /** Hairline divider in the theme line colour. */
    fun divider(): View = View(activity).apply {
        setBackgroundColor(line)
        layoutParams = LinearLayout.LayoutParams(match, dp(1))
    }

    /** Section card: icon tile + title + subtitle; collapsible keeps long screens short.
     *  Collapsible sections keep long screens short (bal, 20 Dec). */
    /** Open/closed state of collapsible sections, kept across screen
     *  rebuilds so toggling something inside a section never snaps it
     *  shut or jumps the scroll position. */
    private val sectionStates = HashMap<String, Boolean>()

    fun sectionCard(glyph: String, colorHex: String, title: String, subtitle: String,
                    content: View, collapsible: Boolean = false, startExpanded: Boolean = true,
                    onClick: (() -> Unit)? = null): LinearLayout {
        val expanded0 = if (collapsible) sectionStates.getOrPut(title) { startExpanded } else true
        val inner = column()
        val head = row()
        head.addView(colorTile(glyph, colorHex, 38, 18f, 11))
        val tc = column()
        tc.addView(label(title, 16f, text, true))
        tc.addView(mutedLabel(subtitle, 12f))
        head.addView(tc, lp(0, weight = 1f, start = 12))
        val chev = label(if (expanded0) "\u25BE" else "\u25B8", 16f, text, true)
        if (collapsible) head.addView(chev)
        inner.addView(head)
        val body = column()
        body.addView(spacer(12))
        body.addView(content)
        if (collapsible && !expanded0) body.visibility = View.GONE
        inner.addView(body)
        if (collapsible) {
            head.isClickable = true
            head.setOnClickListener {
                val open = body.visibility != View.VISIBLE
                body.visibility = if (open) View.VISIBLE else View.GONE
                chev.text = if (open) "\u25BE" else "\u25B8"
                sectionStates[title] = open
            }
        }
        return cardView(inner, onClick)
    }

    /** Small capsule badge, like the iOS proxy badge on account cards. */
    fun badge(s: String, active: Boolean): TextView = TextView(activity).apply {
        text = s; textSize = 12f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(if (active) indigo else muted)
        background = rounded(
            if (active) Color.argb(31, 88, 86, 214) else line, 12)
        setPadding(dp(10), dp(4), dp(10), dp(4))
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    fun check(s: String, checked: Boolean): CheckBox = CheckBox(activity).apply {
        text = s; isChecked = checked; textSize = 15f; setTextColor(this@Ui.text)
    }

    fun avatar(name: String, colorHex: String, sizeDp: Int = 44): TextView = TextView(activity).apply {
        // fresh: soft ring in the account colour around the letter avatar
        text = name.trim().take(1).uppercase().ifEmpty { "?" }
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        textSize = sizeDp * 0.42f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(try { Color.parseColor(colorHex) } catch (e: Exception) { accent })
        }
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    fun spacer(h: Int): View = View(activity).apply {
        layoutParams = LinearLayout.LayoutParams(match, dp(h))
    }

    fun scroll(content: View): ScrollView = ScrollView(activity).apply {
        setBackgroundColor(bg)
        isFillViewport = true
        addView(content)
    }

    fun page(vararg children: View): ScrollView {
        val col = column(*children)
        col.setPadding(dp(20), dp(16), dp(20), dp(36))
        return scroll(col)
    }

    /** Quota bar: remaining percent, filled with what is LEFT, colored
     *  like iOS (green > 30, orange > 10, red below). */
    /** Mutable quota bar for in-place dashboard patching (no rebuild). */
    inner class QuotaBarView(heightDp: Int) : View(activity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        var percent: Int = 0
            private set
        var barColor: Int = quotaColor(0)
            private set
        init { layoutParams = LinearLayout.LayoutParams(match, dp(heightDp)) }
        private var shownF = 0f
        private var barAnimator: android.animation.ValueAnimator? = null
        fun setPercent(p: Int, color: Int) {
            val target = p.coerceIn(0, 100)
            barColor = color
            if (target == percent && shownF == target.toFloat()) { invalidate(); return }
            percent = target
            barAnimator?.cancel()
            barAnimator = android.animation.ValueAnimator.ofFloat(shownF, target.toFloat()).apply {
                duration = 550
                interpolator = android.view.animation.DecelerateInterpolator()
                addUpdateListener { shownF = it.animatedValue as Float; invalidate() }
                start()
            }
        }
        override fun onDetachedFromWindow() { barAnimator?.cancel(); super.onDetachedFromWindow() }
        private var shader: android.graphics.LinearGradient? = null
        private var shaderKey = 0
        override fun onDraw(canvas: Canvas) {
            val r = height / 2f
            paint.shader = null
            paint.color = line
            canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), r, r, paint)
            if (shownF <= 0f) return
            val w = maxOf(height.toFloat(), width * shownF / 100f)
            val key = barColor * 31 + width
            if (shader == null || shaderKey != key) {
                val light = android.graphics.Color.rgb(
                    minOf(255, android.graphics.Color.red(barColor) + 45),
                    minOf(255, android.graphics.Color.green(barColor) + 45),
                    minOf(255, android.graphics.Color.blue(barColor) + 45))
                shader = android.graphics.LinearGradient(
                    0f, 0f, w, 0f, barColor, light, android.graphics.Shader.TileMode.CLAMP)
                shaderKey = key
            }
            paint.shader = shader
            canvas.drawRoundRect(RectF(0f, 0f, w, height.toFloat()), r, r, paint)
            paint.shader = null
            paint.color = android.graphics.Color.WHITE
            canvas.drawCircle(w - r, r, r * 0.42f, paint)
        }
    }

    fun quotaBar(remainingPercent: Int, heightDp: Int = 8, colorOverride: Int? = null, barKey: String = ""): View = object : View(activity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var shown = 0f
        private var animator: android.animation.ValueAnimator? = null
        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            animator?.cancel()
            val target = remainingPercent.coerceIn(0, 100)
            // Keyed per bar (account + kind), not just by value: two
            // accounts at the same percent must each animate once.
            val key = "$barKey/$target/${colorOverride ?: 0}"
            if (!animatedBarKeys.add(key)) { shown = target.toFloat(); invalidate(); return }
            animator = android.animation.ValueAnimator.ofFloat(0f, target.toFloat()).apply {
                duration = 650
                interpolator = android.view.animation.DecelerateInterpolator()
                addUpdateListener { shown = it.animatedValue as Float; invalidate() }
                start()
            }
        }
        override fun onDetachedFromWindow() { animator?.cancel(); super.onDetachedFromWindow() }
        override fun onDraw(canvas: Canvas) {
            val r = height / 2f
            paint.color = line
            canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), r, r, paint)
            if (shown <= 0f) return
            val pct = remainingPercent.coerceIn(0, 100)
            paint.color = colorOverride ?: quotaColor(pct)
            val w = maxOf(height.toFloat(), width * shown / 100f)
            canvas.drawRoundRect(RectF(0f, 0f, w, height.toFloat()), r, r, paint)
        }
    }.apply { layoutParams = LinearLayout.LayoutParams(match, dp(heightDp)) }

    /**
     * The iOS hero gradient (indigo -> blue, diagonal) with the two
     * translucent white circles iOS overlays at the top-right and
     * bottom-right corners. A custom Drawable, not a plain
     * GradientDrawable, because programmatic Views has no built-in way
     * to layer circles over a gradient.
     */
    fun heroDrawable(): Drawable = object : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun draw(canvas: Canvas) {
            val b = bounds
            paint.shader = LinearGradient(
                b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(),
                heroStart, heroEnd, Shader.TileMode.CLAMP
            )
            val r = dp(20).toFloat()
            canvas.drawRoundRect(
                RectF(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat()), r, r, paint
            )
            paint.shader = null
            // iOS: 170dp circle, white 12%, centred just off the top-right corner.
            paint.color = Color.argb(31, 255, 255, 255)
            canvas.drawCircle(b.right - dp(30).toFloat(), b.top + dp(10).toFloat(), dp(85).toFloat(), paint)
            // iOS: 110dp circle, white 8%, centred on the bottom-right edge.
            paint.color = Color.argb(20, 255, 255, 255)
            canvas.drawCircle(b.right - dp(25).toFloat(), b.bottom.toFloat(), dp(55).toFloat(), paint)
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /** White label for use on the hero gradient (alpha 217 = iOS white 85%). */
    fun whiteLabel(s: String, size: Float = 15f, alpha: Int = 255, bold: Boolean = false): TextView =
        TextView(activity).apply {
            text = s; textSize = size
            setTextColor(Color.argb(alpha, 255, 255, 255))
            if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setLineSpacing(0f, 1.3f)
        }

    /** White capsule button with indigo text — the "Open" pill on the iOS summary card. */
    fun whitePillButton(s: String, onClick: () -> Unit): TextView = TextView(activity).apply {
        text = s; textSize = 15f; gravity = Gravity.CENTER
        setTextColor(indigo)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.WHITE)
            cornerRadius = dp(20).toFloat()
        }
        setPadding(dp(14), dp(7), dp(14), dp(7))
        isClickable = true; setOnClickListener { onClick() }
    }

    /** Translucent-white capsule with white text — the "↻ Quota" pill on the iOS summary card. */
    fun ghostPillButton(s: String, onClick: () -> Unit): TextView = TextView(activity).apply {
        text = s; textSize = 12f; gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.argb(51, 255, 255, 255))
            cornerRadius = dp(20).toFloat()
        }
        setPadding(dp(12), dp(7), dp(12), dp(7))
        isClickable = true; setOnClickListener { onClick() }
    }

    /** Translucent-white circle icon, like the bolt badge on the iOS summary card. */
    fun ghostCircle(glyph: String, sizeDp: Int = 36, glyphSize: Float = 16f): TextView = TextView(activity).apply {
        text = glyph; gravity = Gravity.CENTER
        setTextColor(Color.WHITE); textSize = glyphSize
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.argb(51, 255, 255, 255))
        }
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    /** Square tile with the hero gradient — the Group Chats icon on iOS (52dp, 15dp radius). */
    fun gradientTile(glyph: String, sizeDp: Int = 52, glyphSize: Float = 22f, radiusDp: Int = 15): TextView =
        TextView(activity).apply {
            text = glyph; gravity = Gravity.CENTER
            setTextColor(Color.WHITE); textSize = glyphSize
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                colors = intArrayOf(heroStart, heroEnd)
                orientation = GradientDrawable.Orientation.TL_BR
                cornerRadius = dp(radiusDp).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        }

    /** Square tile with one solid color, like the tinted icons on the iOS backup rows. */
    fun colorTile(glyph: String, colorHex: String, sizeDp: Int = 36, glyphSize: Float = 18f, radiusDp: Int = 9): TextView =
        TextView(activity).apply {
            text = glyph; gravity = Gravity.CENTER
            setTextColor(Color.WHITE); textSize = glyphSize
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(try { Color.parseColor(colorHex) } catch (e: Exception) { accent })
                cornerRadius = dp(radiusDp).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        }

    /** Small grey capsule with the count in it, like the "Accounts (N)" badge on iOS. */
    fun countPill(s: String): TextView = TextView(activity).apply {
        text = s; textSize = 12f; gravity = Gravity.CENTER
        setTextColor(muted)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(line)
            cornerRadius = dp(12).toFloat()
        }
        setPadding(dp(8), dp(3), dp(8), dp(3))
    }

    /** Borderless accent text button, like iOS "Manage". */
    fun textButton(s: String, onClick: () -> Unit): TextView = TextView(activity).apply {
        text = s; textSize = 15f
        setTextColor(accent)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setPadding(dp(4), dp(4), dp(4), dp(4))
        isClickable = true; setOnClickListener { onClick() }
    }

    fun hairline(color: Int): View = View(activity).apply {
        setBackgroundColor(color)
        layoutParams = LinearLayout.LayoutParams(match, dp(1))
    }

    /** The white 25% divider inside the hero card on iOS. */
    fun dividerWhite(): View = hairline(Color.argb(64, 255, 255, 255))

    /** Hero-gradient card (iOS summary card): 20dp padding, no stroke. */
    fun heroCard(content: View): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = heroDrawable()
        setPadding(dp(20), dp(20), dp(20), dp(20))
        elevation = dp(1).toFloat()
        addView(content)
    }
}

/** Downloads + caches agent avatar images (through the account proxy). */
object AvatarLoader {
    private val memory = HashMap<String, android.graphics.Bitmap>()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    fun load(context: android.content.Context, acc: MuseAccount, url: String,
             cb: (android.graphics.Bitmap) -> Unit) {
        synchronized(memory) { memory[url]?.let { cb(it); return } }
        Thread {
            try {
                val dir = java.io.File(context.cacheDir, "avatars").apply { mkdirs() }
                val file = java.io.File(dir, acc.id + ".img")
                val meta = java.io.File(dir, acc.id + ".url")
                var bmp: android.graphics.Bitmap? = null
                if (file.exists() && meta.exists() && meta.readText() == url) {
                    bmp = android.graphics.BitmapFactory.decodeFile(file.absolutePath)
                }
                if (bmp == null) {
                    val bytes = download(acc, url) ?: return@Thread
                    file.writeBytes(bytes); meta.writeText(url)
                    bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }
                val b = bmp ?: return@Thread
                synchronized(memory) { memory[url] = b }
                main.post { cb(b) }
            } catch (e: Exception) { }
        }.start()
    }

    private fun download(acc: MuseAccount, url: String): ByteArray? {
        val settings = acc.proxy?.takeIf { it.isActive }
        val conn = if (settings != null) {
            val type = if (settings.type == ProxyType.SOCKS5) java.net.Proxy.Type.SOCKS
                else java.net.Proxy.Type.HTTP
            val proxy = java.net.Proxy(type,
                java.net.InetSocketAddress(settings.host, settings.port))
            (java.net.URL(url).openConnection(proxy) as java.net.HttpURLConnection).also { c ->
                if (type == java.net.Proxy.Type.HTTP) {
                    val password = ProxyPasswordCrypto.decrypt(settings.passwordCipher)
                        ?: if (RelayDefaults.isRelayHost(settings.host)) RelayDefaults.password else null
                    val user = settings.username
                    if (!user.isNullOrEmpty() && !password.isNullOrEmpty()) {
                        val creds = android.util.Base64.encodeToString(
                            "$user:$password".toByteArray(), android.util.Base64.NO_WRAP)
                        c.setRequestProperty("Proxy-Authorization", "Basic $creds")
                    }
                }
            }
        } else {
            java.net.URL(url).openConnection() as java.net.HttpURLConnection
        }
        conn.connectTimeout = 8000
        conn.readTimeout = 12000
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/136.0 Mobile Safari/537.36")
        if (conn.responseCode !in 200..299) return null
        return conn.inputStream.use { it.readBytes() }
    }
}
