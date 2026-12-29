package com.sevan.icity

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Bottom panel shown when a picked photo exceeds the site's 5 MB upload limit (or is in a
 * format the site does not take).
 *
 * Every value here is lifted from the site's own icty.css so the panel reads as part of the
 * webpage rather than a separate modern sheet:
 *  - flat buttons `.btn-flat`: 4 px radius, 14 px text, no border, no shadow, no gradient;
 *    default `#F6F6F6` bg / `#8C8C8C` text (pressed `#E2E2E2` / `#333`), primary `#8BACDB`
 *    bg / white text (pressed `#6C96D1`).
 *  - cards `.mw-box`: white, 5 px radius, `#F7F6F6` inset blocks; the sheet itself is a
 *    full-bleed bottom sheet with only the top corners rounded, like the page's boxes rising
 *    from the bottom edge; box head gradient
 *    `#FFF -> #F5F5F5` with a 1 px `#EEEEEE` hairline and 16 px `#555` title.
 *  - links `#4F7AC4`, body text `#333`, secondary `#777`.
 *  - progress bar like Bootstrap `.progress`: 4 px radius, `#F5F5F5` track.
 * Purely a shell-side helper — the webpage below stays untouched.
 */
internal class CompressSheet(
    private val activity: Activity,
    private val source: ImageCompressor.Source,
    thumb: Bitmap?,
    private val onCancel: () -> Unit,
    private val onConfirm: (ImageCompressor.OutFormat) -> Unit,
) {
    val view: FrameLayout
    private val card: LinearLayout
    private val primary: TextView
    private val cancel: TextView
    private val jpgChip: TextView
    private val pngChip: TextView
    private val formatHint: TextView
    private val progressBar: ProgressBar
    private val status: TextView
    private val error: TextView

    private var selected = ImageCompressor.suggestedFormat(source)
    private var busy = false
    private var leaving = false
    private val verb = if (source.overLimit) "正在压缩" else "正在转换"
    private val primaryLabel = if (source.overLimit) "压缩并上传" else "转换并上传"

    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density + 0.5f).roundToInt()
    private fun dpf(v: Float) = v * density

    // Exact values from icty.css (2015 Bootstrap 3 theme).
    private val flatBlue = Color.parseColor("#8BACDB")
    private val flatBluePressed = Color.parseColor("#6C96D1")
    private val flatGray = Color.parseColor("#F6F6F6")
    private val flatGrayPressed = Color.parseColor("#E2E2E2")
    private val flatGrayText = Color.parseColor("#8C8C8C")
    private val textDark = Color.parseColor("#333333")
    private val headingGray = Color.parseColor("#555555")
    private val secondaryText = Color.parseColor("#777777")
    private val linkBlue = Color.parseColor("#4F7AC4")
    private val hairline = Color.parseColor("#EEEEEE")
    private val pagePaper = Color.parseColor("#F7F6F6")
    private val errorRed = Color.parseColor("#C0392B")

    init {
        view =
            FrameLayout(activity).apply {
                isClickable = true
                setOnClickListener { requestCancel() }
            }
        // Bootstrap 3 .modal-backdrop: 50% black, drawn from under the status bar down to the
        // bottom of the window.
        val scrim = View(activity).apply { setBackgroundColor(Color.argb(0x80, 0, 0, 0)) }
        view.addView(scrim, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        card =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                // Edge-to-edge bottom sheet: white all the way to the side and bottom screen
                // edges (so curved display corners never show a detached floating card), with
                // only the top corners rounded like the page's .mw-box.
                background =
                    box(
                        color = Color.WHITE,
                        radii = floatArrayOf(dpf(5f), dpf(5f), dpf(5f), dpf(5f), 0f, 0f, 0f, 0f),
                    )
                isClickable = true
            }
        view.addView(
            card,
            FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM),
        )
        // On Android 11+ the window draws edge to edge: let the scrim start below the status
        // bar, let the sheet's white run under the gesture bar, and keep its content above it.
        if (Build.VERSION.SDK_INT >= 30) {
            view.setOnApplyWindowInsetsListener { _, insets ->
                val bars =
                    insets.getInsets(
                        WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                    )
                view.setPadding(0, bars.top, 0, 0)
                card.setPadding(bars.left, 0, bars.right, bars.bottom)
                insets
            }
        }

        // .box-head: #fff -> #f5f5f5 gradient, 1 px #eee hairline, 16 px #555 title, 30 px line.
        val header =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        orientation = GradientDrawable.Orientation.TOP_BOTTOM
                        colors = intArrayOf(Color.WHITE, Color.parseColor("#F5F5F5"))
                        cornerRadii = floatArrayOf(dpf(4f), dpf(4f), dpf(4f), dpf(4f), 0f, 0f, 0f, 0f)
                    }
                setPadding(dp(15), 0, dp(4), 0)
            }
        val title =
            TextView(activity).apply {
                text = if (source.overLimit) "图片超过 5MB" else "转换为常用格式"
                textSize = 16f
                setTextColor(headingGray)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
        header.addView(
            title,
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        // Bootstrap .close: 21 px bold ×, black at ~25% opacity.
        val close =
            TextView(activity).apply {
                text = "×"
                textSize = 21f
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
                gravity = Gravity.CENTER
                setTextColor(
                    ColorStateList(
                        arrayOf(
                            intArrayOf(android.R.attr.state_pressed),
                            intArrayOf(),
                        ),
                        intArrayOf(
                            Color.argb(150, 0, 0, 0),
                            Color.argb(64, 0, 0, 0),
                        ),
                    )
                )
                contentDescription = "关闭"
                setOnClickListener { requestCancel() }
            }
        header.addView(close, LinearLayout.LayoutParams(dp(40), dp(40)))
        card.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, dp(48)))
        card.addView(
            View(activity).apply { setBackgroundColor(hairline) },
            LinearLayout.LayoutParams(MATCH_PARENT, 1),
        )

        // .modal-body: 15 px padding, 14 px base text.
        val body =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(15), dp(12), dp(15), dp(16))
            }
        card.addView(body, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val subtitle =
            TextView(activity).apply {
                text =
                    if (source.overLimit) "网站限制单张不超过 5MB，可以先在本机压缩再上传"
                    else "当前格式可能无法直接上传，转换后即可正常发布"
                textSize = 13f
                setTextColor(secondaryText)
                setLineSpacing(0f, 1.25f)
            }
        body.addView(subtitle, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Flat inset block on the page paper colour (like the composer's photo queue).
        val preview =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = box(color = pagePaper, radius = dpf(5f))
                setPadding(dp(10), dp(10), dp(10), dp(10))
            }
        val thumbView =
            ImageView(activity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = box(color = Color.parseColor("#E8E8E8"), radius = dpf(4f))
                clipToOutline = true
                if (thumb != null) setImageBitmap(thumb)
                contentDescription = "原图预览"
            }
        preview.addView(thumbView, LinearLayout.LayoutParams(dp(60), dp(60)))
        val info =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, 0, 0)
            }
        val dims =
            TextView(activity).apply {
                text =
                    if (source.width > 0 && source.height > 0) "${source.width} × ${source.height}"
                    else source.name
                textSize = 15f
                setTextColor(textDark)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }
        info.addView(dims, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val meta =
            TextView(activity).apply {
                text =
                    "原图 ${ImageCompressor.formatBytes(source.size)} · ${source.label}" +
                        if (source.overLimit) "" else " · 小于 5MB"
                textSize = 12.5f
                setTextColor(secondaryText)
                setPadding(0, dp(2), 0, 0)
            }
        info.addView(meta, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val targetNote =
            TextView(activity).apply {
                text =
                    if (source.overLimit) "压到 5MB 以下 · 优先保留原始分辨率"
                    else "转为 JPG 后即可上传"
                textSize = 12f
                setTextColor(linkBlue)
                setPadding(0, dp(3), 0, 0)
            }
        info.addView(targetNote, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        preview.addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        body.addView(
            preview,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) },
        )

        // Output format: two flat buttons identical to the page's 添加照片 / 发布 pair.
        body.addView(
            TextView(activity).apply {
                text = "输出格式"
                textSize = 13f
                setTextColor(headingGray)
            },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(14) },
        )
        val chipRow =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        jpgChip = chip("JPG")
        pngChip = chip("PNG")
        chipRow.addView(
            jpgChip,
            LinearLayout.LayoutParams(dp(72), dp(36)).apply { marginEnd = dp(8) },
        )
        chipRow.addView(pngChip, LinearLayout.LayoutParams(dp(72), dp(36)))
        body.addView(
            chipRow,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(7) },
        )
        formatHint =
            TextView(activity).apply {
                textSize = 12.5f
                setTextColor(secondaryText)
                setLineSpacing(0f, 1.25f)
                minLines = 2
            }
        body.addView(
            formatHint,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) },
        )

        // Progress: Bootstrap .progress (4 px radius, #f5f5f5 track, flat primary fill).
        progressBar =
            ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progressDrawable = activity.getDrawable(R.drawable.compress_progress)
                visibility = View.GONE
            }
        body.addView(
            progressBar,
            LinearLayout.LayoutParams(MATCH_PARENT, dp(10)).apply { topMargin = dp(14) },
        )
        status =
            TextView(activity).apply {
                textSize = 12.5f
                setTextColor(secondaryText)
                visibility = View.GONE
            }
        body.addView(
            status,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) },
        )

        error =
            TextView(activity).apply {
                textSize = 13f
                setTextColor(errorRed)
                setLineSpacing(0f, 1.25f)
                visibility = View.GONE
            }
        body.addView(
            error,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) },
        )

        // Actions: cancel is the flat grey button, confirm is the flat blue button.
        val actions =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        cancel = flatButton("取消", primary = false) {
            if (busy) return@flatButton
            requestCancel()
        }
        primary = flatButton(primaryLabel, primary = true) {
            if (busy) return@flatButton
            if (leaving) return@flatButton
            startBusy()
            onConfirm(selected)
        }
        actions.addView(
            cancel,
            LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(10) },
        )
        actions.addView(primary, LinearLayout.LayoutParams(0, dp(40), 1.8f))
        body.addView(
            actions,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) },
        )

        jpgChip.setOnClickListener {
            if (!busy && !leaving) {
                selected = ImageCompressor.OutFormat.JPEG
                renderFormat()
            }
        }
        pngChip.setOnClickListener {
            if (!busy && !leaving) {
                selected = ImageCompressor.OutFormat.PNG
                renderFormat()
            }
        }
        renderFormat()
    }

    fun attachTo(parent: ViewGroup) {
        parent.addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        // Keep the system navigation bar white under the full-bleed sheet while it is up.
        @Suppress("DEPRECATION")
        activity.window.navigationBarColor = Color.WHITE
        view.alpha = 0f
        card.translationY = 40f * density
        view.animate()
            .alpha(1f)
            .setDuration(140L)
            .setInterpolator(DecelerateInterpolator())
            .start()
        card.animate()
            .translationY(0f)
            .setDuration(210L)
            .setInterpolator(DecelerateInterpolator(1.8f))
            .start()
    }

    /** Back press or scrim tap: close and let the activity drop the pending selection. */
    fun requestCancel() {
        if (leaving) return
        leaving = true
        onCancel()
        animateOut { removeFromParent() }
    }

    fun pressBack() = requestCancel()

    fun setProgress(percent: Int) {
        val p = percent.coerceIn(0, 100)
        progressBar.visibility = View.VISIBLE
        progressBar.progress = p
        status.visibility = View.VISIBLE
        status.text = "$verb… $p%"
    }

    fun showFailure(message: String) {
        busy = false
        card.animate().cancel()
        card.translationY = 0f
        view.alpha = 1f
        progressBar.visibility = View.GONE
        status.visibility = View.GONE
        error.text = message
        error.visibility = View.VISIBLE
        primary.isEnabled = true
        primary.alpha = 1f
        primary.text = primaryLabel
        cancel.isEnabled = true
        cancel.alpha = 1f
        setChipsEnabled(true)
    }

    fun dismissNow(after: () -> Unit) {
        if (leaving) return
        leaving = true
        animateOut {
            removeFromParent()
            after()
        }
    }

    fun detachNow() {
        leaving = true
        animateOut {}
        removeFromParent()
    }

    private fun startBusy() {
        busy = true
        error.visibility = View.GONE
        primary.isEnabled = false
        // Bootstrap .btn[disabled] uses opacity 0.65.
        primary.alpha = 0.65f
        primary.text = "$verb…"
        cancel.isEnabled = true
        setChipsEnabled(false)
        progressBar.progress = 0
        progressBar.visibility = View.VISIBLE
        status.visibility = View.VISIBLE
        status.text = "$verb… 0%"
    }

    private fun setChipsEnabled(enabled: Boolean) {
        for (chip in arrayOf(jpgChip, pngChip)) {
            chip.isEnabled = enabled
            chip.alpha = if (enabled) 1f else 0.65f
        }
    }

    private fun renderFormat() {
        styleChip(jpgChip, active = selected == ImageCompressor.OutFormat.JPEG)
        styleChip(pngChip, active = selected == ImageCompressor.OutFormat.PNG)
        formatHint.text =
            if (selected == ImageCompressor.OutFormat.PNG) {
                "PNG 无损保存画面，但文件更大；为了压到 5MB 以下，必要时会缩小分辨率。"
            } else {
                "JPG 适合照片：同体积画质更好，也是网站最常用的上传格式。"
            }
    }

    /** Flat .btn-flat look: solid fill only, colour change on press, no ripple or outline. */
    private fun styleChip(chip: TextView, active: Boolean) {
        val normal = box(color = if (active) flatBlue else flatGray, radius = dpf(4f))
        val pressed =
            box(
                color = if (active) flatBluePressed else flatGrayPressed,
                radius = dpf(4f),
            )
        chip.background = pressState(normal, pressed)
        chip.setTextColor(
            if (active) {
                ColorStateList.valueOf(Color.WHITE)
            } else {
                ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf()),
                    intArrayOf(textDark, flatGrayText),
                )
            }
        )
    }

    private fun chip(label: String): TextView =
        TextView(activity).apply {
            text = label
            textSize = 14f
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            isFocusable = true
        }

    private fun flatButton(label: String, primary: Boolean, onClick: () -> Unit): TextView {
        val normal = box(color = if (primary) flatBlue else flatGray, radius = dpf(4f))
        val pressed =
            box(
                color = if (primary) flatBluePressed else flatGrayPressed,
                radius = dpf(4f),
            )
        return TextView(activity).apply {
            text = label
            textSize = 14f
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            isFocusable = true
            background = pressState(normal, pressed)
            setTextColor(
                if (primary) {
                    ColorStateList.valueOf(Color.WHITE)
                } else {
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf()),
                        intArrayOf(textDark, flatGrayText),
                    )
                }
            )
            setOnClickListener { onClick() }
        }
    }

    private fun pressState(normal: GradientDrawable, pressed: GradientDrawable): StateListDrawable =
        StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }

    private fun box(
        color: Int,
        radius: Float = 0f,
        radii: FloatArray? = null,
        strokeColor: Int? = null,
        strokeWidth: Int = 0,
    ): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            if (radii != null) cornerRadii = radii else cornerRadius = radius
            setColor(color)
            if (strokeColor != null && strokeWidth > 0) setStroke(strokeWidth, strokeColor)
        }

    private fun animateOut(after: () -> Unit) {
        val alreadyGone = view.parent == null
        if (alreadyGone) {
            after()
            return
        }
        val dy = 32f * density
        card.animate().cancel()
        card.animate()
            .translationY(dy)
            .setDuration(120L)
            .setInterpolator(DecelerateInterpolator())
            .start()
        view.animate()
            .alpha(0f)
            .setDuration(120L)
            .withEndAction { after() }
            .start()
    }

    private fun removeFromParent() {
        view.animate().cancel()
        card.animate().cancel()
        @Suppress("DEPRECATION")
        activity.window.navigationBarColor = PAPER
        val parent = view.parent as? ViewGroup ?: return
        parent.removeView(view)
    }
}
