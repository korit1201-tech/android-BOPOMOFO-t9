package com.bopomofo.t9ime.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.ImageSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.DrawableCompat
import com.bopomofo.t9ime.R
import com.bopomofo.t9ime.theme.ThemeColors

/**
 * 統一產生「主功能 + 長按副功能（灰色置後／置下）」按鍵文字樣式：
 * - Enter 鍵：主符號 `↵` + 灰色單色放大鏡圖示（長按啟動搜尋）
 * - 繁簡切換鍵：主功能 `全鍵` / `9鍵` / `英文` + 目前字體 + 灰色 `→簡` / `→繁`
 */
object KeyLabelHelper {

    private class CenteredImageSpan(
        drawable: Drawable,
        private val compactLine: Boolean
    ) : ImageSpan(drawable) {

        override fun getSize(
            paint: Paint,
            text: CharSequence?,
            start: Int,
            end: Int,
            fm: Paint.FontMetricsInt?
        ): Int {
            val rect = drawable.bounds
            if (fm != null) {
                if (compactLine) {
                    // 直向第二行：緊貼圖示高度，避免吃掉整行文字高度導致上行 ↵ 被推高
                    fm.ascent = -rect.height()
                    fm.descent = 0
                    fm.top = fm.ascent
                    fm.bottom = 0
                } else {
                    val pfm = paint.fontMetricsInt
                    val fontHeight = pfm.descent - pfm.ascent
                    val drHeight = rect.height()
                    val centerY = pfm.ascent + fontHeight / 2
                    fm.ascent = minOf(pfm.ascent, centerY - drHeight / 2)
                    fm.top = minOf(pfm.top, fm.ascent)
                    fm.descent = maxOf(pfm.descent, centerY + drHeight / 2)
                    fm.bottom = maxOf(pfm.bottom, fm.descent)
                }
            }
            return rect.right
        }

        override fun draw(
            canvas: Canvas,
            text: CharSequence?,
            start: Int,
            end: Int,
            x: Float,
            top: Int,
            y: Int,
            bottom: Int,
            paint: Paint
        ) {
            val b = drawable
            canvas.save()
            val transY = if (compactLine) {
                y - b.bounds.bottom
            } else {
                val fm = paint.fontMetricsInt
                ((y + fm.descent + y + fm.ascent) / 2) - (b.bounds.height() / 2)
            }
            canvas.translate(x, transY.toFloat())
            b.draw(canvas)
            canvas.restore()
        }
    }

    /** 取得比主題次要文字再柔一點的灰色（用於「長按會變成」的次要提示） */
    fun secondaryHintColor(colors: ThemeColors, alpha: Int = 170): Int =
        ColorUtils.setAlphaComponent(colors.textSecondary, alpha)

    /**
     * 產生 Enter 鍵標籤：
     * - 直向：`↵` 在上，灰色單色放大鏡圖示在下
     * - 橫向：單行 `↵` + 灰色單色放大鏡圖示（避免垂直裁切）
     */
    fun formatEnterLabel(
        context: Context,
        colors: ThemeColors,
        isLandscape: Boolean,
        iconDp: Float = if (isLandscape) 11f else 12f
    ): CharSequence {
        val density = context.resources.displayMetrics.density
        val iconPx = (iconDp * density).toInt().coerceAtLeast(1)
        val icon = ContextCompat.getDrawable(context, R.drawable.ic_search_hint)?.mutate()
            ?: return "↵"
        val hintColor = secondaryHintColor(colors, alpha = 180)
        DrawableCompat.setTint(icon, hintColor)
        icon.setBounds(0, 0, iconPx, iconPx)

        return if (isLandscape) {
            val fullText = "↵  "
            SpannableString(fullText).apply {
                setSpan(StyleSpan(Typeface.BOLD), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(colors.textPrimary), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(RelativeSizeSpan(0.35f), 1, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(CenteredImageSpan(icon, compactLine = false), 2, 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        } else {
            val fullText = "↵\n "
            SpannableString(fullText).apply {
                setSpan(RelativeSizeSpan(0.92f), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(StyleSpan(Typeface.BOLD), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(colors.textPrimary), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(CenteredImageSpan(icon, compactLine = true), 2, 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }

    /**
     * 通用「主符號 + 長按副功能（灰色單色圖示）」標籤，與 Enter 鍵同一套樣式：
     * - 直向：主文字在上，灰色圖示在下
     * - 橫向：單行 主文字 + 灰色圖示
     */
    fun formatMainWithIconHint(
        context: Context,
        colors: ThemeColors,
        mainText: String,
        iconRes: Int,
        isLandscape: Boolean,
        iconDp: Float = if (isLandscape) 11f else 12f,
        mainScale: Float = 0.92f
    ): CharSequence {
        val density = context.resources.displayMetrics.density
        val iconPx = (iconDp * density).toInt().coerceAtLeast(1)
        val icon = ContextCompat.getDrawable(context, iconRes)?.mutate() ?: return mainText
        DrawableCompat.setTint(icon, secondaryHintColor(colors, alpha = 180))
        icon.setBounds(0, 0, iconPx, iconPx)
        val n = mainText.length

        return if (isLandscape) {
            SpannableString("$mainText  ").apply {
                setSpan(StyleSpan(Typeface.BOLD), 0, n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(colors.textPrimary), 0, n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(RelativeSizeSpan(0.35f), n, n + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(CenteredImageSpan(icon, compactLine = false), n + 1, n + 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        } else {
            SpannableString("$mainText\n ").apply {
                setSpan(RelativeSizeSpan(mainScale), 0, n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(StyleSpan(Typeface.BOLD), 0, n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(colors.textPrimary), 0, n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(CenteredImageSpan(icon, compactLine = true), n + 1, n + 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }

    /**
     * 產生「切換鍵盤 + 繁簡切換」按鍵標籤：
     * - 主文字（點按動作）：`全鍵` / `9鍵` / `英文`（粗體主色）
     * - 副文字：目前字體（`繁` / `簡`，主色）+ 長按會切換成的目標（`→簡` / `→繁`，灰色較小字置後）
     */
    fun formatLangToggleLabel(
        tapAction: String,
        isSimplified: Boolean,
        colors: ThemeColors,
        isLandscape: Boolean
    ): CharSequence {
        val currentScript = if (isSimplified) "簡" else "繁"
        val targetHint = if (isSimplified) "→繁" else "→簡"
        val sep = if (isLandscape) " " else "\n"
        val fullText = "$tapAction$sep$currentScript$targetHint"

        val actionEnd = tapAction.length
        val currentStart = actionEnd + sep.length
        val currentEnd = currentStart + currentScript.length
        val targetEnd = fullText.length
        val hintColor = secondaryHintColor(colors, alpha = 170)

        return SpannableString(fullText).apply {
            setSpan(RelativeSizeSpan(if (isLandscape) 0.95f else 0.96f), 0, actionEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(StyleSpan(Typeface.BOLD), 0, actionEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(colors.textPrimary), 0, actionEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            if (isLandscape) {
                setSpan(RelativeSizeSpan(0.35f), actionEnd, currentStart, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }

            setSpan(RelativeSizeSpan(if (isLandscape) 0.78f else 0.68f), currentStart, currentEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(StyleSpan(Typeface.BOLD), currentStart, currentEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(colors.textPrimary), currentStart, currentEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            setSpan(RelativeSizeSpan(if (isLandscape) 0.70f else 0.62f), currentEnd, targetEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(hintColor), currentEnd, targetEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
}
