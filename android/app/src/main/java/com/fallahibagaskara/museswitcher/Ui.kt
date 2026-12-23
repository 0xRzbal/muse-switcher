package com.fallahibagaskara.museswitcher

import android.app.Activity
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Programmatic Views UI — no XML layouts, so there are no resource
 * references to get wrong, and dark mode is one palette switch. Visual
 * language follows the iOS redesign: cards, coloured initial avatars,
 * green/orange/red quota bars.
 *
 * Design system v2 (rombak UI): one token set for surfaces, text,
 * accent and motion; ripple + soft scale on every tappable; vector
 * icons drawn in code (tintable, never emoji-coloured); focus rings on
 * inputs; tinted shadows in light mode, hairline-only depth in dark.
 */
class Ui(val activity: Activity) {
    companion object { private val animatedBarKeys = HashSet<String>() }
    val dark: Boolean =
        (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    // ---- Colour tokens ----
    val bg = if (dark) Color.parseColor("#0B0D12") else Color.parseColor("#F3F5F9")
    val card = if (dark) Color.parseColor("#151821") else Color.WHITE
    /** Raised / tinted surface: tracks, pressed fills, inset boxes. */
    val cardHi = if (dark) Color.parseColor("#1D2130") else Color.parseColor("#EEF1F7")
    val text = if (dark) Color.parseColor("#F2F4F8") else Color.parseColor("#11131A")
    val muted = if (dark) Color.parseColor("#8F96A8") else Color.parseColor("#687086")
    val line = if (dark) Color.parseColor("#252A3A") else Color.parseColor("#E3E7EF")
    val accent = if (dark) Color.parseColor("#4A7BFF") else Color.parseColor("#2F6BFF")
    val accentSoft = if (dark) Color.argb(46, 74, 123, 255) else Color.argb(28, 47, 107, 255)
    val success = Color.parseColor("#30D158")
    val danger = Color.parseColor("#FF453A")
    val warn = Color.parseColor("#FF9F0A")

    // Hero gradient: indigo -> blue -> sky, diagonal. Same identity as
    // the iOS AppTheme.heroGradient, with a third stop for depth.
    val heroStart = Color.parseColor("#5B4CFF")
    val heroMid = Color.parseColor("#3563FF")
    val heroEnd = Color.parseColor("#2A8CFF")
    val indigo = heroStart

    // ---- Type tokens ----
    val fontBold: Typeface = Typeface.create("sans-serif", Typeface.BOLD)
    val fontMedium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    val fontRegular: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)

    // ---- Motion tokens ----
    val easeOut = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)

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
    fun dpf(v: Float): Float = v * activity.resources.displayMetrics.density

    fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

    private fun lighten(color: Int, amount: Int): Int = Color.rgb(
        minOf(255, Color.red(color) + amount),
        minOf(255, Color.green(color) + amount),
        minOf(255, Color.blue(color) + amount))

    fun rounded(fill: Int, radiusDp: Int = 16, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            if (stroke != null) setStroke(maxOf(1, dp(1) * 3 / 4 + 1), stroke)
        }

    /** Accent fill with a soft diagonal sheen (primary buttons, selection). */
    fun accentFill(radiusDp: Int): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(lighten(accent, 22), accent)).apply {
            cornerRadius = dp(radiusDp).toFloat()
        }

    /** Hero gradient fill (nav indicator, tiles). */
    fun heroFill(radiusDp: Int, orientation: GradientDrawable.Orientation =
        GradientDrawable.Orientation.TL_BR): GradientDrawable =
        GradientDrawable(orientation, intArrayOf(heroStart, heroMid, heroEnd)).apply {
            cornerRadius = dp(radiusDp).toFloat()
        }

    /** Material ripple over [content], clipped to a rounded mask. */
    fun ripple(content: Drawable?, radiusDp: Int, onColor: Boolean = false): Drawable {
        val c = if (onColor || dark) Color.argb(46, 255, 255, 255) else Color.argb(26, 17, 19, 40)
        return RippleDrawable(ColorStateList.valueOf(c), content, rounded(Color.WHITE, radiusDp))
    }

    /** Light mode: soft, blue-tinted shadow. Dark mode: no shadow (it
     *  vanishes on near-black anyway); hairline strokes carry depth. */
    fun elevate(v: View, levelDp: Int) {
        v.elevation = if (dark) 0f else dp(levelDp).toFloat()
        if (Build.VERSION.SDK_INT >= 28 && !dark) {
            v.outlineSpotShadowColor = Color.argb(70, 40, 60, 140)
            v.outlineAmbientShadowColor = Color.argb(40, 40, 60, 140)
        }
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
        letterSpacing = if (size >= 24f) -0.025f else -0.012f
        typeface = fontBold
        includeFontPadding = false
    }

    fun label(s: String, size: Float = 15f, color: Int = text, bold: Boolean = false): TextView =
        TextView(activity).apply {
            text = s; textSize = size; setTextColor(color)
            typeface = if (bold) fontMedium else fontRegular
            if (bold && size >= 16f) letterSpacing = -0.01f
            setLineSpacing(0f, 1.28f)
        }

    fun mutedLabel(s: String, size: Float = 13f): TextView = label(s, size, muted)

    private fun surfaceCard(content: View, onClick: (() -> Unit)?, padV: Int, level: Int): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(card, 22, line)
            setPadding(dp(16), dp(padV), dp(16), dp(padV))
            elevate(this, level)
            addView(content)
            if (onClick != null) {
                foreground = ripple(null, 22)
                isClickable = true; isFocusable = true
                pressFeedback(this, 0.985f)
                setOnClickListener { onClick() }
            }
        }

    fun cardView(content: View, onClick: (() -> Unit)? = null): LinearLayout =
        surfaceCard(content, onClick, 16, 2)

    /** Tighter card for dense lists (account cards, manage rows). */
    fun compactCard(content: View, onClick: (() -> Unit)? = null): LinearLayout =
        surfaceCard(content, onClick, 14, 1)

    /** Chat bubble background: rounded with a small tail corner. */
    fun bubbleBg(mine: Boolean): Drawable {
        val r = dp(20).toFloat(); val t = dp(6).toFloat()
        val d = if (mine) GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(lighten(accent, 18), accent)) else GradientDrawable()
        return d.apply {
            shape = GradientDrawable.RECTANGLE
            if (!mine) setColor(card)
            cornerRadii = if (mine)
                floatArrayOf(r, r, r, r, t, t, r, r)
            else
                floatArrayOf(r, r, r, r, r, r, t, t)
            if (!mine) setStroke(dp(1), line)
        }
    }

    /** Small caps section heading. */
    fun sectionLabel(s: String): TextView = TextView(activity).apply {
        text = s.uppercase(); textSize = 11.5f
        typeface = fontMedium
        setTextColor(muted)
        letterSpacing = 0.09f
    }

    private fun styleButtonBg(b: TextView, primary: Boolean, dangerBtn: Boolean, radius: Int) {
        when {
            primary -> { b.background = ripple(accentFill(radius), radius, true); b.setTextColor(Color.WHITE) }
            dangerBtn -> { b.background = ripple(rounded(withAlpha(danger, if (dark) 30 else 20), radius,
                withAlpha(danger, 70)), radius); b.setTextColor(danger) }
            else -> { b.background = ripple(rounded(card, radius, line), radius); b.setTextColor(text) }
        }
    }

    fun button(s: String, primary: Boolean = false, dangerBtn: Boolean = false, onClick: () -> Unit): Button =
        Button(activity).apply {
            text = s; isAllCaps = false; textSize = 15f
            typeface = fontMedium
            letterSpacing = 0f
            stateListAnimator = null
            styleButtonBg(this, primary, dangerBtn, 16)
            if (primary) elevate(this, 3)
            setPadding(dp(20), dp(13), dp(20), dp(13))
            minHeight = dp(50); minimumHeight = dp(50)
            pressFeedback(this)
            setOnClickListener { onClick() }
        }

    /** Restyle an existing pill button in place (no screen rebuild). */
    fun restyleButton(btn: Button, s: String, primary: Boolean) {
        btn.text = s
        styleButtonBg(btn, primary, false, 16)
    }

    /** Soft press: tiny scale + fade, never a jump. */
    fun pressFeedback(v: View, scale: Float = 0.965f) {
        // Press animation only; must never swallow the click. The
        // listener returns false so click dispatch stays on Android's
        // default path (ripple included).
        v.setOnTouchListener { view, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN ->
                    view.animate().scaleX(scale).scaleY(scale)
                        .setDuration(110).setInterpolator(easeOut).start()
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL ->
                    view.animate().scaleX(1f).scaleY(1f)
                        .setDuration(220).setInterpolator(android.view.animation.OvershootInterpolator(2f)).start()
            }
            false
        }
        v.isClickable = true
    }

    fun chip(s: String, selected: Boolean, onClick: () -> Unit): Button = Button(activity).apply {
        text = s; isAllCaps = false; textSize = 12.5f
        typeface = fontMedium
        stateListAnimator = null
        background = if (selected) ripple(accentFill(16), 16, true) else ripple(rounded(card, 16, line), 16)
        setTextColor(if (selected) Color.WHITE else this@Ui.text)
        setPadding(dp(13), dp(4), dp(13), dp(4))
        minHeight = dp(32); minimumHeight = dp(32)
        pressFeedback(this)
        setOnClickListener { onClick() }
    }

    private fun inputBg(radiusDp: Int): Drawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE; setColor(card)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(2), accent)
        })
        addState(intArrayOf(), rounded(card, radiusDp, line))
    }

    /** Focus-ring background for any EditText (composer etc.). */
    fun focusBg(radiusDp: Int): Drawable = inputBg(radiusDp)

    fun input(hintText: String, value: String = "", multiline: Boolean = false, minLines: Int = 1): EditText =
        EditText(activity).apply {
            hint = hintText; setText(value)
            textSize = 15f; setTextColor(this@Ui.text); setHintTextColor(muted)
            typeface = fontRegular
            background = inputBg(16)
            highlightColor = accentSoft
            if (Build.VERSION.SDK_INT >= 29) {
                textCursorDrawable = GradientDrawable().apply {
                    setColor(accent); setSize(dp(2), dp(20))
                }
            }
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
        val ring = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
            setStroke(dp(1), if (dark) Color.argb(40, 255, 255, 255) else Color.argb(22, 0, 0, 0))
        }
        if (acc.avatarSeed >= 0) {
            // Generated Muse avatar: unique per account, always present.
            val img = ImageView(activity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL; setColor(line)
                }
                foreground = ring
                val bmp = if (acc.avatarSeed < AvatarGen.ASSET_COUNT)
                    AvatarGen.assetBitmap(activity, acc.avatarSeed)
                        ?: AvatarGen.bitmap(acc.avatarSeed, size * 2)
                else AvatarGen.bitmap(acc.avatarSeed, size * 2)
                setImageBitmap(bmp)
            }
            frame.addView(img, android.widget.FrameLayout.LayoutParams(size, size))
        } else if (!url.isNullOrEmpty()) {
            val img = ImageView(activity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL; setColor(line)
                    setStroke(dp(2), try { Color.parseColor(acc.colorHex) } catch (e: Exception) { accent })
                }
                clipToOutline = true
                foreground = ring
            }
            frame.addView(img, android.widget.FrameLayout.LayoutParams(size, size))
            AvatarLoader.load(activity, acc, url) { bmp -> img.setImageBitmap(bmp) }
        }
        return frame
    }

    /** Compact square icon button (text glyph; reorder, @ mention). */
    fun iconBtn(glyph: String, primary: Boolean = false, sizeDp: Int = 40, onClick: () -> Unit): Button =
        Button(activity).apply {
            text = glyph; isAllCaps = false; textSize = 16f
            typeface = fontBold
            stateListAnimator = null
            background = if (primary) ripple(accentFill(14), 14, true) else ripple(rounded(card, 14, line), 14)
            setTextColor(if (primary) Color.WHITE else this@Ui.text)
            setPadding(0, 0, 0, 0)
            minWidth = dp(sizeDp); minimumWidth = dp(sizeDp)
            minHeight = dp(sizeDp); minimumHeight = dp(sizeDp)
            pressFeedback(this)
            setOnClickListener { onClick() }
        }

    // ---- Vector icons (drawn in code, tintable) ----

    enum class Icon { BACK, CHEVRON_RIGHT, MENU, GEAR, PLUS, REFRESH, CHAT, GROUP, UP, DOWN, BOLT, SEND, CHECK }

    /** Lucide-style stroke icon on a 24-unit grid; [color] is mutable
     *  so a tab can recolour its icon without rebuilding. */
    inner class IconDrawable(val icon: Icon, color: Int, private val sizeDp: Int = 20) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 2f
            this.color = color
        }
        var color: Int
            get() = paint.color
            set(v) { paint.color = v; invalidateSelf() }

        override fun getIntrinsicWidth(): Int = dp(sizeDp)
        override fun getIntrinsicHeight(): Int = dp(sizeDp)

        override fun draw(canvas: Canvas) {
            val b = bounds
            val s = minOf(b.width(), b.height()) / 24f
            canvas.save()
            canvas.translate(b.left + (b.width() - 24f * s) / 2f, b.top + (b.height() - 24f * s) / 2f)
            canvas.scale(s, s)
            paint.style = Paint.Style.STROKE
            val p = Path()
            when (icon) {
                Icon.BACK -> { p.moveTo(15f, 5.5f); p.lineTo(8.5f, 12f); p.lineTo(15f, 18.5f) }
                Icon.CHEVRON_RIGHT -> { p.moveTo(9f, 5.5f); p.lineTo(15.5f, 12f); p.lineTo(9f, 18.5f) }
                Icon.UP, Icon.SEND -> { p.moveTo(12f, 19f); p.lineTo(12f, 5f); p.moveTo(5.5f, 11.5f); p.lineTo(12f, 5f); p.lineTo(18.5f, 11.5f) }
                Icon.DOWN -> { p.moveTo(12f, 5f); p.lineTo(12f, 19f); p.moveTo(5.5f, 12.5f); p.lineTo(12f, 19f); p.lineTo(18.5f, 12.5f) }
                Icon.MENU -> { for (y in floatArrayOf(7f, 12f, 17f)) { p.moveTo(4.5f, y); p.lineTo(19.5f, y) } }
                Icon.PLUS -> { p.moveTo(12f, 5f); p.lineTo(12f, 19f); p.moveTo(5f, 12f); p.lineTo(19f, 12f) }
                Icon.CHECK -> { p.moveTo(5f, 12.5f); p.lineTo(10f, 17.5f); p.lineTo(19f, 7f) }
                Icon.BOLT -> {
                    p.moveTo(13f, 2.5f); p.lineTo(4.5f, 13.5f); p.lineTo(11f, 13.5f)
                    p.lineTo(10.5f, 21.5f); p.lineTo(19.5f, 10f); p.lineTo(13f, 10f); p.close()
                }
                Icon.CHAT -> {
                    p.moveTo(7.5f, 16.5f); p.lineTo(7.5f, 20.2f); p.lineTo(11.8f, 16.5f)
                    p.lineTo(16.5f, 16.5f)
                    p.arcTo(RectF(12.5f, 8.5f, 20.5f, 16.5f), 90f, -90f)
                    p.lineTo(20.5f, 8.5f)
                    p.arcTo(RectF(12.5f, 4.5f, 20.5f, 12.5f), 0f, -90f)
                    p.lineTo(7.5f, 4.5f)
                    p.arcTo(RectF(3.5f, 4.5f, 11.5f, 12.5f), 270f, -90f)
                    p.lineTo(3.5f, 12.5f)
                    p.arcTo(RectF(3.5f, 8.5f, 11.5f, 16.5f), 180f, -90f)
                    p.close()
                }
                Icon.GROUP -> {
                    p.addCircle(9f, 8f, 3.4f, Path.Direction.CW)
                    p.addArc(RectF(2.5f, 14f, 15.5f, 27f), 180f, 180f)
                    p.addArc(RectF(13.2f, 4.6f, 19.8f, 11.2f), 220f, 260f)
                    p.addArc(RectF(14f, 14.5f, 22f, 22.5f), 270f, 90f)
                }
                Icon.GEAR -> {
                    p.addCircle(12f, 12f, 3f, Path.Direction.CW)
                    p.addCircle(12f, 12f, 6.6f, Path.Direction.CW)
                    for (i in 0 until 8) {
                        val a = Math.toRadians(i * 45.0)
                        val c = Math.cos(a).toFloat(); val sn = Math.sin(a).toFloat()
                        p.moveTo(12f + c * 7.4f, 12f + sn * 7.4f)
                        p.lineTo(12f + c * 9.6f, 12f + sn * 9.6f)
                    }
                }
                Icon.REFRESH -> {
                    val start = -70f; val sweep = 290f
                    p.addArc(RectF(4.5f, 4.5f, 19.5f, 19.5f), start, sweep)
                    // Arrowhead at the clockwise end of the arc.
                    val e = Math.toRadians((start + sweep).toDouble())
                    val ex = 12f + 7.5f * Math.cos(e).toFloat()
                    val ey = 12f + 7.5f * Math.sin(e).toFloat()
                    val tx = -Math.sin(e).toFloat(); val ty = Math.cos(e).toFloat()
                    for (rot in doubleArrayOf(Math.toRadians(150.0), Math.toRadians(-150.0))) {
                        val cx = (tx * Math.cos(rot) - ty * Math.sin(rot)).toFloat()
                        val cy = (tx * Math.sin(rot) + ty * Math.cos(rot)).toFloat()
                        p.moveTo(ex, ey); p.lineTo(ex + cx * 4f, ey + cy * 4f)
                    }
                }
            }
            if (icon == Icon.GEAR) {
                // Teeth read better a touch heavier than the body.
                paint.strokeWidth = 2f
                canvas.drawPath(p, paint)
            } else canvas.drawPath(p, paint)
            canvas.restore()
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    fun iconView(icon: Icon, color: Int = text, sizeDp: Int = 20): ImageView = ImageView(activity).apply {
        setImageDrawable(IconDrawable(icon, color, sizeDp))
        scaleType = ImageView.ScaleType.CENTER
    }

    /** Round icon button with a vector icon. [primary] = accent fill. */
    fun iconButton(icon: Icon, primary: Boolean = false, sizeDp: Int = 40,
                   description: String = icon.name.lowercase(), onClick: () -> Unit): ImageButton =
        ImageButton(activity).apply {
            val fg = if (primary) Color.WHITE else this@Ui.text
            setImageDrawable(IconDrawable(icon, fg, if (sizeDp >= 40) 20 else 18))
            scaleType = ImageView.ScaleType.CENTER
            val r = sizeDp / 2
            background = if (primary) ripple(accentFill(r), r, true) else ripple(rounded(card, r, line), r)
            if (primary) elevate(this, 3)
            contentDescription = description
            setPadding(0, 0, 0, 0)
            minimumWidth = dp(sizeDp); minimumHeight = dp(sizeDp)
            pressFeedback(this, 0.92f)
            setOnClickListener { onClick() }
        }

    /** Equal-width action pill for card action rows. */
    fun actionChip(s: String, primary: Boolean = false, onClick: () -> Unit): Button =
        Button(activity).apply {
            text = s; isAllCaps = false; textSize = 13f; maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            typeface = fontMedium
            stateListAnimator = null
            background = if (primary) ripple(accentFill(21), 21, true) else ripple(rounded(cardHi, 21), 21)
            setTextColor(if (primary) Color.WHITE else this@Ui.text)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            minHeight = dp(42); minimumHeight = dp(42)
            pressFeedback(this)
            setOnClickListener { onClick() }
        }

    private fun stateChipBg(on: Boolean): Drawable =
        if (on) rounded(accentSoft, 12, withAlpha(accent, 90)) else rounded(cardHi, 12)

    /** Restyle an existing state pill in place (no screen rebuild). */
    fun restyleStateChip(chip: TextView, s: String, on: Boolean) {
        chip.text = s
        chip.setTextColor(if (on) accent else muted)
        chip.background = stateChipBg(on)
        chip.animate().cancel()
        chip.scaleX = 0.9f; chip.scaleY = 0.9f
        chip.animate().scaleX(1f).scaleY(1f).setDuration(220)
            .setInterpolator(android.view.animation.OvershootInterpolator(2.2f)).start()
    }

    /** Restyle an existing action pill in place (no screen rebuild). */
    fun restyleActionChip(chip: Button, s: String, primary: Boolean) {
        chip.text = s
        chip.background = if (primary) ripple(accentFill(21), 21, true) else ripple(rounded(cardHi, 21), 21)
        chip.setTextColor(if (primary) Color.WHITE else text)
        chip.animate().cancel()
        chip.scaleX = 0.94f; chip.scaleY = 0.94f
        chip.animate().scaleX(1f).scaleY(1f).setDuration(220)
            .setInterpolator(android.view.animation.OvershootInterpolator(2f)).start()
    }

    /** Small state pill: accent-tinted when on, muted when off. */
    fun stateChip(s: String, on: Boolean): TextView = TextView(activity).apply {
        text = s; textSize = 12f; maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        typeface = fontMedium
        setTextColor(if (on) accent else muted)
        background = stateChipBg(on)
        setPadding(dp(10), dp(4), dp(10), dp(4))
    }

    /** Hairline divider in the theme line colour. */
    fun divider(): View = View(activity).apply {
        setBackgroundColor(line)
        layoutParams = LinearLayout.LayoutParams(match, maxOf(1, dp(1) * 3 / 4))
    }

    /** Open/closed state of collapsible sections, kept across screen
     *  rebuilds so toggling something inside a section never snaps it
     *  shut or jumps the scroll position. */
    private val sectionStates = HashMap<String, Boolean>()

    /** Section card: icon tile + title + subtitle; collapsible keeps long screens short. */
    fun sectionCard(glyph: String, colorHex: String, title: String, subtitle: String,
                    content: View, collapsible: Boolean = false, startExpanded: Boolean = true,
                    onClick: (() -> Unit)? = null): LinearLayout {
        val expanded0 = if (collapsible) sectionStates.getOrPut(title) { startExpanded } else true
        val inner = column()
        val head = row()
        head.addView(colorTile(glyph, colorHex, 40, 18f, 12))
        val tc = column()
        tc.addView(label(title, 16f, text, true))
        tc.addView(mutedLabel(subtitle, 12.5f))
        head.addView(tc, lp(0, weight = 1f, start = 12))
        val chev = iconView(Icon.CHEVRON_RIGHT, muted, 18)
        chev.rotation = if (expanded0) 90f else 0f
        if (collapsible) head.addView(chev, lp(dp(28), dp(28)))
        inner.addView(head)
        val body = column()
        body.addView(spacer(14))
        body.addView(content)
        if (collapsible && !expanded0) body.visibility = View.GONE
        inner.addView(body)
        if (collapsible) {
            head.isClickable = true
            head.background = ripple(null, 14)
            head.setOnClickListener {
                val open = body.visibility != View.VISIBLE
                sectionStates[title] = open
                chev.animate().rotation(if (open) 90f else 0f).setDuration(220).setInterpolator(easeOut).start()
                if (open) {
                    body.visibility = View.VISIBLE
                    body.alpha = 0f; body.translationY = -dp(6).toFloat()
                    body.animate().alpha(1f).translationY(0f).setDuration(240).setInterpolator(easeOut).start()
                } else {
                    body.visibility = View.GONE
                }
            }
        }
        return cardView(inner, onClick)
    }

    /** Small capsule badge, like the iOS proxy badge on account cards. */
    fun badge(s: String, active: Boolean): TextView = TextView(activity).apply {
        text = s; textSize = 11.5f
        typeface = fontMedium
        setTextColor(if (active) accent else muted)
        background = rounded(if (active) accentSoft else cardHi, 10)
        setPadding(dp(8), dp(3), dp(8), dp(3))
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    fun check(s: String, checked: Boolean): CheckBox = CheckBox(activity).apply {
        text = s; isChecked = checked; textSize = 15f; setTextColor(this@Ui.text)
        typeface = fontRegular
        buttonTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(accent, muted))
        setPadding(dp(6), dp(4), 0, dp(4))
    }

    fun avatar(name: String, colorHex: String, sizeDp: Int = 44): TextView = TextView(activity).apply {
        text = name.trim().take(1).uppercase().ifEmpty { "?" }
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        textSize = sizeDp * 0.42f
        typeface = fontBold
        val base = try { Color.parseColor(colorHex) } catch (e: Exception) { accent }
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(lighten(base, 30), base)).apply { shape = GradientDrawable.OVAL }
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    fun spacer(h: Int): View = View(activity).apply {
        layoutParams = LinearLayout.LayoutParams(match, dp(h))
    }

    fun scroll(content: View): ScrollView = ScrollView(activity).apply {
        setBackgroundColor(bg)
        isFillViewport = true
        overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        isVerticalScrollBarEnabled = false
        addView(content)
    }

    fun page(vararg children: View): ScrollView {
        val col = column(*children)
        col.setPadding(dp(20), dp(16), dp(20), dp(36))
        return scroll(col)
    }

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
                duration = 700
                interpolator = easeOut
                addUpdateListener { shownF = it.animatedValue as Float; invalidate() }
                start()
            }
        }
        override fun onDetachedFromWindow() { barAnimator?.cancel(); super.onDetachedFromWindow() }
        override fun onDraw(canvas: Canvas) {
            drawBar(canvas, this, shownF, barColor, paint)
        }
    }

    /** Shared bar painter: tinted track, gradient fill, white knob. */
    private fun drawBar(canvas: Canvas, v: View, shown: Float, color: Int, paint: Paint) {
        val h = v.height.toFloat(); val w0 = v.width.toFloat()
        val r = h / 2f
        paint.shader = null
        paint.color = if (dark) withAlpha(color, 34) else withAlpha(color, 30)
        canvas.drawRoundRect(RectF(0f, 0f, w0, h), r, r, paint)
        if (shown <= 0f) return
        val w = maxOf(h, w0 * shown / 100f)
        paint.shader = LinearGradient(0f, 0f, w, 0f, color, lighten(color, 50), Shader.TileMode.CLAMP)
        canvas.drawRoundRect(RectF(0f, 0f, w, h), r, r, paint)
        paint.shader = null
        if (h >= dp(7)) {
            paint.color = Color.WHITE
            paint.alpha = 235
            canvas.drawCircle(w - r, r, r * 0.38f, paint)
            paint.alpha = 255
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
                duration = 750
                interpolator = easeOut
                addUpdateListener { shown = it.animatedValue as Float; invalidate() }
                start()
            }
        }
        override fun onDetachedFromWindow() { animator?.cancel(); super.onDetachedFromWindow() }
        override fun onDraw(canvas: Canvas) {
            val pct = remainingPercent.coerceIn(0, 100)
            drawBar(canvas, this, shown, colorOverride ?: quotaColor(pct), paint)
        }
    }.apply { layoutParams = LinearLayout.LayoutParams(match, dp(heightDp)) }

    /**
     * The hero gradient (indigo -> blue -> sky, diagonal) with soft
     * translucent orbs at the top-right and bottom-right corners and a
     * faint top sheen. A custom Drawable, not a plain GradientDrawable,
     * because programmatic Views has no built-in way to layer shapes.
     */
    fun heroDrawable(): Drawable = object : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun draw(canvas: Canvas) {
            val b = bounds
            val rect = RectF(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
            val r = dp(24).toFloat()
            paint.shader = LinearGradient(
                rect.left, rect.top, rect.right, rect.bottom,
                intArrayOf(heroStart, heroMid, heroEnd), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(rect, r, r, paint)
            canvas.save()
            val clip = Path().apply { addRoundRect(rect, r, r, Path.Direction.CW) }
            canvas.clipPath(clip)
            paint.shader = null
            paint.color = Color.argb(34, 255, 255, 255)
            canvas.drawCircle(b.right - dp(30).toFloat(), b.top + dp(6).toFloat(), dp(92).toFloat(), paint)
            paint.color = Color.argb(20, 255, 255, 255)
            canvas.drawCircle(b.right - dp(20).toFloat(), b.bottom.toFloat(), dp(60).toFloat(), paint)
            paint.color = Color.argb(14, 255, 255, 255)
            canvas.drawCircle(b.left + dp(10).toFloat(), b.bottom + dp(30).toFloat(), dp(80).toFloat(), paint)
            // Top sheen.
            paint.shader = LinearGradient(0f, rect.top, 0f, rect.top + rect.height() * 0.5f,
                Color.argb(30, 255, 255, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            canvas.drawRect(rect, paint)
            paint.shader = null
            canvas.restore()
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /** White label for use on the hero gradient (alpha 217 = iOS white 85%). */
    fun whiteLabel(s: String, size: Float = 15f, alpha: Int = 255, bold: Boolean = false): TextView =
        TextView(activity).apply {
            text = s; textSize = size
            setTextColor(Color.argb(alpha, 255, 255, 255))
            typeface = if (bold) fontMedium else fontRegular
            setLineSpacing(0f, 1.25f)
        }

    /** White capsule button with indigo text — the "Open" pill on the iOS summary card. */
    fun whitePillButton(s: String, onClick: () -> Unit): TextView = TextView(activity).apply {
        text = s; textSize = 14f; gravity = Gravity.CENTER
        setTextColor(heroMid)
        typeface = fontMedium
        background = ripple(rounded(Color.WHITE, 20), 20)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        pressFeedback(this)
        isClickable = true; setOnClickListener { onClick() }
    }

    /** Translucent-white capsule with white text — the "↻ Quota" pill on the iOS summary card. */
    fun ghostPillButton(s: String, onClick: () -> Unit): TextView = TextView(activity).apply {
        text = s; textSize = 12.5f; gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        typeface = fontMedium
        background = ripple(rounded(Color.argb(46, 255, 255, 255), 20, Color.argb(50, 255, 255, 255)), 20, true)
        setPadding(dp(12), dp(7), dp(12), dp(7))
        pressFeedback(this)
        isClickable = true; setOnClickListener { onClick() }
    }

    /** Translucent-white circle icon, like the bolt badge on the iOS summary card. */
    fun ghostCircle(glyph: String, sizeDp: Int = 36, glyphSize: Float = 16f): TextView = TextView(activity).apply {
        text = glyph; gravity = Gravity.CENTER
        setTextColor(Color.WHITE); textSize = glyphSize
        typeface = fontBold
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.argb(51, 255, 255, 255))
        }
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    /** Translucent-white circle holding a vector icon. */
    fun ghostIcon(icon: Icon, sizeDp: Int = 40): ImageView = ImageView(activity).apply {
        setImageDrawable(IconDrawable(icon, Color.WHITE, 20))
        scaleType = ImageView.ScaleType.CENTER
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
            background = heroFill(radiusDp)
            elevate(this, 4)
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        }

    /** Square tile tinted by one colour, like the icons on the iOS backup rows. */
    fun colorTile(glyph: String, colorHex: String, sizeDp: Int = 36, glyphSize: Float = 18f, radiusDp: Int = 9): TextView =
        TextView(activity).apply {
            text = glyph; gravity = Gravity.CENTER
            setTextColor(Color.WHITE); textSize = glyphSize
            val base = try { Color.parseColor(colorHex) } catch (e: Exception) { accent }
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(lighten(base, 28), base)).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(radiusDp).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        }

    /** Small grey capsule with the count in it, like the "Accounts (N)" badge on iOS. */
    fun countPill(s: String): TextView = TextView(activity).apply {
        text = s; textSize = 12f; gravity = Gravity.CENTER
        setTextColor(muted)
        typeface = fontMedium
        fontFeatureSettings = "tnum"
        background = rounded(cardHi, 12)
        setPadding(dp(9), dp(3), dp(9), dp(3))
    }

    /** Borderless accent text button, like iOS "Manage". */
    fun textButton(s: String, onClick: () -> Unit): TextView = TextView(activity).apply {
        text = s; textSize = 15f
        setTextColor(accent)
        typeface = fontMedium
        setPadding(dp(10), dp(6), dp(10), dp(6))
        background = ripple(null, 12)
        isClickable = true; setOnClickListener { onClick() }
    }

    fun hairline(color: Int): View = View(activity).apply {
        setBackgroundColor(color)
        layoutParams = LinearLayout.LayoutParams(match, maxOf(1, dp(1) * 3 / 4))
    }

    /** The white 25% divider inside the hero card on iOS. */
    fun dividerWhite(): View = hairline(Color.argb(56, 255, 255, 255))

    /** Hero-gradient card (iOS summary card): 20dp padding, no stroke. */
    fun heroCard(content: View): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = heroDrawable()
        setPadding(dp(20), dp(20), dp(20), dp(20))
        elevation = dp(if (dark) 0 else 6).toFloat()
        if (Build.VERSION.SDK_INT >= 28) {
            outlineSpotShadowColor = heroMid
            outlineAmbientShadowColor = heroStart
        }
        outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(24).toFloat())
            }
        }
        addView(content)
    }

    /** Big-number stat for the hero card: value over a caption. */
    fun heroStat(value: String, caption: String): Pair<LinearLayout, TextView> {
        val col = column()
        val v = whiteLabel(value, 22f, 255, true).apply {
            typeface = fontBold; fontFeatureSettings = "tnum"; letterSpacing = -0.02f
            includeFontPadding = false
        }
        col.addView(v)
        col.addView(spacer(4))
        col.addView(whiteLabel(caption, 11.5f, 210))
        return col to v
    }

    /** Large screen title block used by the two tab roots. */
    fun screenTitle(titleText: String, subtitle: String): LinearLayout {
        val c = column()
        c.addView(title(titleText, 30f))
        c.addView(spacer(4))
        c.addView(mutedLabel(subtitle, 13f).apply { typeface = fontMedium })
        return c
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
