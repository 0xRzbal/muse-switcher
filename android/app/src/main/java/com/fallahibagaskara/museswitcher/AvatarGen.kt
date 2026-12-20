package com.fallahibagaskara.museswitcher

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Procedural Muse-cat avatars: every account gets its own generated
 * Muse profile photo, and no two accounts share the same look.
 * Variations: fur color, accessory (glasses, cap, party hat, bow tie,
 * scarf, headphones, ...), shirt color + pattern, background, eye
 * style, tabby stripes, blush. The seed is stored per account; the
 * combination tuple is guaranteed unique across accounts.
 */
object AvatarGen {

    private val furColors = intArrayOf(
        0xFFF5A524.toInt(), // orange
        0xFFF3E5CF.toInt(), // cream
        0xFF9AA3AD.toInt(), // grey
        0xFFA9744F.toInt(), // brown
        0xFF55555F.toInt(), // charcoal
        0xFFF7F7F7.toInt()  // white
    )
    private val bgPairs = arrayOf(
        intArrayOf(0xFF2F6BFF.toInt(), 0xFF7FB2FF.toInt()),
        intArrayOf(0xFF30D158.toInt(), 0xFF9BE8B4.toInt()),
        intArrayOf(0xFFFF9F0A.toInt(), 0xFFFFD28A.toInt()),
        intArrayOf(0xFFBF5AF2.toInt(), 0xFFE3B8FF.toInt()),
        intArrayOf(0xFFFF375F.toInt(), 0xFFFFA3B5.toInt()),
        intArrayOf(0xFF64D2FF.toInt(), 0xFFC4EFFF.toInt()),
        intArrayOf(0xFF0A84FF.toInt(), 0xFF0D2B52.toInt()),
        intArrayOf(0xFFFFD60A.toInt(), 0xFFFFF3A6.toInt())
    )
    private val shirtColors = intArrayOf(
        0xFF2F6BFF.toInt(), 0xFFFF375F.toInt(), 0xFF30D158.toInt(),
        0xFFFF9F0A.toInt(), 0xFFBF5AF2.toInt(), 0xFF64D2FF.toInt(),
        0xFFFFD60A.toInt(), 0xFF1C1C1E.toInt()
    )
    private val accColors = intArrayOf(
        0xFF1C1C1E.toInt(), 0xFFFF375F.toInt(), 0xFF2F6BFF.toInt(),
        0xFFFFD60A.toInt(), 0xFF30D158.toInt(), 0xFFFF9F0A.toInt()
    )
    // 0 glasses, 1 sunglasses, 2 cap, 3 party hat, 4 beanie, 5 bow tie,
    // 6 scarf, 7 headphones, 8 flower, 9 mustache, 10 star clip, 11 monocle
    private const val ACCESSORY_COUNT = 12

    private data class Combo(
        val fur: Int, val accessory: Int, val shirt: Int, val pattern: Int,
        val bg: Int, val eyes: Int, val tabby: Boolean, val blush: Boolean,
        val accColor: Int
    ) {
        fun key() = "$fur|$accessory|$shirt|$pattern|$bg|$eyes|$tabby|$blush|$accColor"
    }

    private fun combo(seed: Int): Combo {
        val r = Random(seed.toLong() * 2654435761L)
        return Combo(
            fur = r.nextInt(furColors.size),
            accessory = r.nextInt(ACCESSORY_COUNT),
            shirt = r.nextInt(shirtColors.size),
            pattern = r.nextInt(3),
            bg = r.nextInt(bgPairs.size),
            eyes = r.nextInt(2),
            tabby = r.nextBoolean(),
            blush = r.nextBoolean(),
            accColor = r.nextInt(accColors.size)
        )
    }

    fun comboKey(seed: Int): String = combo(seed).key()

    /** First seed >= base whose look is not in [usedKeys]. */
    fun assignSeed(usedKeys: Set<String>, base: Int): Int {
        var s = if (base < 0) 0 else base
        while (comboKey(s) in usedKeys) s++
        return s
    }

    /** Number of generated avatar images bundled in assets/avatars. */
    const val ASSET_COUNT = 48

    private val assetCache = java.util.concurrent.ConcurrentHashMap<Int, Bitmap>()

    /** Bundled generated avatar image by index (0 until ASSET_COUNT). */
    fun assetBitmap(context: android.content.Context, index: Int): Bitmap? {
        assetCache[index]?.let { return it }
        return try {
            val name = "avatars/av%02d.webp".format(index)
            val bmp = context.assets.open(name).use {
                android.graphics.BitmapFactory.decodeStream(it)
            } ?: return null
            assetCache[index] = bmp
            bmp
        } catch (e: Exception) { null }
    }

    private val cache = java.util.concurrent.ConcurrentHashMap<Long, Bitmap>()

    fun bitmap(seed: Int, sizePx: Int): Bitmap {
        val key = seed.toLong() * 100000L + sizePx
        cache[key]?.let { return it }
        val bmp = draw(seed, sizePx)
        if (cache.size > 64) cache.clear()
        cache[key] = bmp
        return bmp
    }

    private fun lighten(c: Int, f: Float): Int {
        val r = (Color.red(c) + (255 - Color.red(c)) * f).toInt()
        val g = (Color.green(c) + (255 - Color.green(c)) * f).toInt()
        val b = (Color.blue(c) + (255 - Color.blue(c)) * f).toInt()
        return Color.rgb(r, g, b)
    }

    private fun darken(c: Int, f: Float): Int =
        Color.rgb((Color.red(c) * f).toInt(), (Color.green(c) * f).toInt(), (Color.blue(c) * f).toInt())

    private fun draw(seed: Int, size: Int): Bitmap {
        val c = combo(seed)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val cv = Canvas(bmp)
        val u = size / 256f
        fun x(v: Float) = v * u
        val p = Paint(Paint.ANTI_ALIAS_FLAG)

        // background gradient
        val pair = bgPairs[c.bg]
        p.shader = LinearGradient(0f, 0f, 0f, size.toFloat(), pair[0], pair[1], Shader.TileMode.CLAMP)
        cv.drawRect(0f, 0f, size.toFloat(), size.toFloat(), p)
        p.shader = null

        val fur = furColors[c.fur]
        val furLight = lighten(fur, 0.45f)
        val furDark = darken(fur, 0.78f)
        val shirt = shirtColors[c.shirt]
        val acc = accColors[c.accColor]
        val cx = 128f

        // shirt / body
        p.color = shirt
        cv.drawRoundRect(RectF(x(52f), x(196f), x(204f), x(262f)), x(30f), x(30f), p)
        when (c.pattern) {
            1 -> { // stripes
                p.color = lighten(shirt, 0.35f)
                for (i in 0..2) cv.drawRect(x(52f), x(214f + i * 16f), x(204f), x(220f + i * 16f), p)
            }
            2 -> { // dots
                p.color = lighten(shirt, 0.4f)
                for (i in 0..3) for (j in 0..1)
                    cv.drawCircle(x(80f + i * 32f), x(220f + j * 22f), x(5f), p)
            }
        }
        // collar
        p.color = darken(shirt, 0.8f)
        val collar = Path().apply {
            moveTo(x(108f), x(198f)); lineTo(x(148f), x(198f)); lineTo(x(128f), x(218f)); close()
        }
        cv.drawPath(collar, p)

        // ears
        p.color = fur
        val earL = Path().apply {
            moveTo(x(64f), x(74f)); lineTo(x(78f), x(30f)); lineTo(x(106f), x(58f)); close()
        }
        val earR = Path().apply {
            moveTo(x(192f), x(74f)); lineTo(x(178f), x(30f)); lineTo(x(150f), x(58f)); close()
        }
        cv.drawPath(earL, p); cv.drawPath(earR, p)
        p.color = 0xFFFFB3C1.toInt()
        val inL = Path().apply {
            moveTo(x(74f), x(68f)); lineTo(x(81f), x(44f)); lineTo(x(96f), x(60f)); close()
        }
        val inR = Path().apply {
            moveTo(x(182f), x(68f)); lineTo(x(175f), x(44f)); lineTo(x(160f), x(60f)); close()
        }
        cv.drawPath(inL, p); cv.drawPath(inR, p)

        // head
        p.color = fur
        cv.drawCircle(x(cx), x(122f), x(76f), p)
        // muzzle
        p.color = furLight
        cv.drawOval(RectF(x(94f), x(132f), x(162f), x(180f)), p)
        // tabby forehead stripes
        if (c.tabby) {
            p.color = furDark; p.strokeWidth = x(6f); p.strokeCap = Paint.Cap.ROUND
            p.style = Paint.Style.STROKE
            for (dx in floatArrayOf(-20f, 0f, 20f))
                cv.drawLine(x(cx + dx), x(58f), x(cx + dx), x(76f), p)
            p.style = Paint.Style.FILL
        }

        // eyes
        val eyeY = 118f
        if (c.eyes == 0) {
            p.color = 0xFF1C1C1E.toInt()
            cv.drawCircle(x(100f), x(eyeY), x(8f), p)
            cv.drawCircle(x(156f), x(eyeY), x(8f), p)
            p.color = Color.WHITE
            cv.drawCircle(x(103f), x(eyeY - 3f), x(2.6f), p)
            cv.drawCircle(x(159f), x(eyeY - 3f), x(2.6f), p)
        } else { // happy closed arcs
            p.color = 0xFF1C1C1E.toInt(); p.style = Paint.Style.STROKE
            p.strokeWidth = x(5f); p.strokeCap = Paint.Cap.ROUND
            cv.drawArc(RectF(x(88f), x(eyeY - 8f), x(112f), x(eyeY + 10f)), 200f, 140f, false, p)
            cv.drawArc(RectF(x(144f), x(eyeY - 8f), x(168f), x(eyeY + 10f)), 200f, 140f, false, p)
            p.style = Paint.Style.FILL
        }

        // nose + mouth
        p.color = 0xFFFF7B9C.toInt()
        val nose = Path().apply {
            moveTo(x(120f), x(142f)); lineTo(x(136f), x(142f)); lineTo(x(128f), x(151f)); close()
        }
        cv.drawPath(nose, p)
        p.color = 0xFF1C1C1E.toInt(); p.style = Paint.Style.STROKE
        p.strokeWidth = x(3.5f); p.strokeCap = Paint.Cap.ROUND
        cv.drawArc(RectF(x(116f), x(148f), x(128f), x(160f)), 20f, 110f, false, p)
        cv.drawArc(RectF(x(128f), x(148f), x(140f), x(160f)), 50f, 110f, false, p)
        p.style = Paint.Style.FILL

        // blush
        if (c.blush) {
            p.color = Color.argb(90, 255, 120, 150)
            cv.drawOval(RectF(x(70f), x(138f), x(94f), x(152f)), p)
            cv.drawOval(RectF(x(162f), x(138f), x(186f), x(152f)), p)
        }

        // whiskers (skipped when mustache accessory)
        if (c.accessory != 9) {
            p.color = Color.argb(160, 255, 255, 255); p.style = Paint.Style.STROKE
            p.strokeWidth = x(2.5f); p.strokeCap = Paint.Cap.ROUND
            for (i in 0..2) {
                val wy = 140f + i * 9f
                cv.drawLine(x(58f), x(wy), x(90f), x(wy + 2f), p)
                cv.drawLine(x(198f), x(wy), x(166f), x(wy + 2f), p)
            }
            p.style = Paint.Style.FILL
        }

        // accessories
        when (c.accessory) {
            0 -> { // round glasses
                p.color = acc; p.style = Paint.Style.STROKE; p.strokeWidth = x(5f)
                cv.drawCircle(x(100f), x(eyeY), x(20f), p)
                cv.drawCircle(x(156f), x(eyeY), x(20f), p)
                cv.drawLine(x(120f), x(eyeY), x(136f), x(eyeY), p)
                cv.drawLine(x(80f), x(eyeY - 4f), x(58f), x(eyeY - 10f), p)
                cv.drawLine(x(176f), x(eyeY - 4f), x(198f), x(eyeY - 10f), p)
                p.style = Paint.Style.FILL
            }
            1 -> { // sunglasses
                p.color = 0xFF1C1C1E.toInt()
                cv.drawRoundRect(RectF(x(76f), x(eyeY - 13f), x(124f), x(eyeY + 13f)), x(10f), x(10f), p)
                cv.drawRoundRect(RectF(x(132f), x(eyeY - 13f), x(180f), x(eyeY + 13f)), x(10f), x(10f), p)
                p.strokeWidth = x(5f); p.style = Paint.Style.STROKE
                cv.drawLine(x(124f), x(eyeY - 4f), x(132f), x(eyeY - 4f), p)
                p.style = Paint.Style.FILL
                p.color = Color.argb(70, 255, 255, 255)
                cv.drawRoundRect(RectF(x(84f), x(eyeY - 9f), x(104f), x(eyeY - 2f)), x(4f), x(4f), p)
                cv.drawRoundRect(RectF(x(140f), x(eyeY - 9f), x(160f), x(eyeY - 2f)), x(4f), x(4f), p)
            }
            2 -> { // cap
                p.color = acc
                cv.drawArc(RectF(x(62f), x(28f), x(194f), x(104f)), 180f, 180f, true, p)
                p.color = darken(acc, 0.75f)
                cv.drawRoundRect(RectF(x(96f), x(62f), x(196f), x(76f)), x(7f), x(7f), p)
                p.color = lighten(acc, 0.3f)
                cv.drawCircle(x(128f), x(30f), x(7f), p)
            }
            3 -> { // party hat
                p.color = acc
                val hat = Path().apply {
                    moveTo(x(104f), x(64f)); lineTo(x(128f), x(8f)); lineTo(x(152f), x(64f)); close()
                }
                cv.drawPath(hat, p)
                p.color = lighten(acc, 0.45f); p.style = Paint.Style.STROKE; p.strokeWidth = x(5f)
                cv.drawLine(x(113f), x(46f), x(143f), x(46f), p)
                cv.drawLine(x(120f), x(30f), x(136f), x(30f), p)
                p.style = Paint.Style.FILL
                p.color = 0xFFFFD60A.toInt()
                cv.drawCircle(x(128f), x(10f), x(8f), p)
            }
            4 -> { // beanie
                p.color = acc
                cv.drawArc(RectF(x(60f), x(26f), x(196f), x(112f)), 180f, 180f, true, p)
                p.color = lighten(acc, 0.3f)
                cv.drawRoundRect(RectF(x(58f), x(62f), x(198f), x(80f)), x(9f), x(9f), p)
                p.color = Color.WHITE
                cv.drawCircle(x(128f), x(24f), x(10f), p)
            }
            5 -> { // bow tie
                p.color = acc
                val bl = Path().apply {
                    moveTo(x(128f), x(200f)); lineTo(x(102f), x(190f)); lineTo(x(102f), x(210f)); close()
                }
                val br = Path().apply {
                    moveTo(x(128f), x(200f)); lineTo(x(154f), x(190f)); lineTo(x(154f), x(210f)); close()
                }
                cv.drawPath(bl, p); cv.drawPath(br, p)
                p.color = darken(acc, 0.75f)
                cv.drawCircle(x(128f), x(200f), x(7f), p)
            }
            6 -> { // scarf
                p.color = acc
                cv.drawRoundRect(RectF(x(76f), x(182f), x(180f), x(204f)), x(11f), x(11f), p)
                cv.drawRoundRect(RectF(x(150f), x(200f), x(172f), x(238f)), x(8f), x(8f), p)
                p.color = lighten(acc, 0.35f); p.style = Paint.Style.STROKE; p.strokeWidth = x(4f)
                cv.drawLine(x(152f), x(228f), x(170f), x(228f), p)
                p.style = Paint.Style.FILL
            }
            7 -> { // headphones
                p.color = acc; p.style = Paint.Style.STROKE; p.strokeWidth = x(9f)
                cv.drawArc(RectF(x(56f), x(40f), x(200f), x(190f)), 180f, 180f, false, p)
                p.style = Paint.Style.FILL
                cv.drawRoundRect(RectF(x(44f), x(108f), x(66f), x(146f)), x(9f), x(9f), p)
                cv.drawRoundRect(RectF(x(190f), x(108f), x(212f), x(146f)), x(9f), x(9f), p)
                p.color = lighten(acc, 0.35f)
                cv.drawRoundRect(RectF(x(50f), x(118f), x(60f), x(136f)), x(5f), x(5f), p)
                cv.drawRoundRect(RectF(x(196f), x(118f), x(206f), x(136f)), x(5f), x(5f), p)
            }
            8 -> { // flower on ear
                p.color = acc
                for (i in 0..4) {
                    val a = Math.toRadians((i * 72 - 90).toDouble())
                    cv.drawCircle(x(84f + (cos(a) * 11).toFloat()), x(52f + (sin(a) * 11).toFloat()), x(8f), p)
                }
                p.color = 0xFFFFD60A.toInt()
                cv.drawCircle(x(84f), x(52f), x(6f), p)
            }
            9 -> { // mustache
                p.color = 0xFF3A2A20.toInt()
                cv.drawOval(RectF(x(100f), x(152f), x(128f), x(166f)), p)
                cv.drawOval(RectF(x(128f), x(152f), x(156f), x(166f)), p)
            }
            10 -> { // star clip
                p.color = 0xFFFFD60A.toInt()
                val star = Path()
                val scx = 176f; val scy = 62f
                for (i in 0..9) {
                    val a = Math.toRadians((i * 36 - 90).toDouble())
                    val rad = if (i % 2 == 0) 14f else 6f
                    val px = scx + (cos(a) * rad).toFloat(); val py = scy + (sin(a) * rad).toFloat()
                    if (i == 0) star.moveTo(x(px), x(py)) else star.lineTo(x(px), x(py))
                }
                star.close()
                cv.drawPath(star, p)
            }
            11 -> { // monocle
                p.color = 0xFFFFD60A.toInt(); p.style = Paint.Style.STROKE; p.strokeWidth = x(4f)
                cv.drawCircle(x(156f), x(eyeY), x(21f), p)
                p.strokeWidth = x(2f)
                cv.drawLine(x(170f), x(eyeY + 16f), x(186f), x(170f), p)
                p.style = Paint.Style.FILL
                p.color = Color.argb(50, 255, 255, 255)
                cv.drawCircle(x(156f), x(eyeY), x(19f), p)
            }
        }
        return bmp
    }
}
