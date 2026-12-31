package com.jinbit.fastvideo.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.SwitchCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

internal fun Context.findHostActivity(): Activity? {
    var cur: Context? = this
    var depth = 0
    while (cur != null && depth++ < 12) {
        if (cur is Activity) return cur
        cur = (cur as? ContextWrapper)?.baseContext
    }
    return null
}

internal fun Context.isUiContextAlive(): Boolean {
    val act = findHostActivity() ?: return true
    return !act.isFinishing && !act.isDestroyed
}

internal enum class SheetIconKind {
    STAR, BOOKMARKS, SHIELD, BROOM, SETTINGS,
    THREADS, STREAM_MUX, SELF_HEAL, CHIP_DECODER, LOOP, SPEED_BOLT, FILTER, FOLDER,
    PIN_TOP, EDIT_PEN, DELETE_TRASH, DRAG_HANDLE, PLAY_TRIANGLE,
    HOME_TAB, PLUS, CLOSE_X, BACK_CHEVRON, FORWARD_CHEVRON, BACK_ARROW, CHECK_MARK,
    INFO_CIRCLE, SHARE_NODES, GLOBE_LANG, UPDATE_SYNC, SNIFF_BULB, DESKTOP_MONITOR,
    QUEUE_LIST, PAUSE_BARS
}

internal class PopoverPage(
    val widthDp: Int,
    val hasTextInput: Boolean,
    val builder: (PopoverSession) -> View
) {
    val cleanupHooks = ArrayList<() -> Unit>()

    fun runAndClearCleanup() {
        for (hook in cleanupHooks) {
            runCatching { hook() }
        }
        cleanupHooks.clear()
    }
}

internal class PopoverSession(
    val context: Context,
    val dialog: Dialog,
    private val cardOuter: LinearLayout,
    private val baseYTop: Int,
    private val availHeight: Int
) {
    private val stack = ArrayList<PopoverPage>()

    val canPop: Boolean
        get() = stack.size > 1

    fun addCleanupHook(hook: () -> Unit) {
        stack.lastOrNull()?.cleanupHooks?.add(hook)
    }

    fun cleanupAllPages() {
        for (i in stack.indices.reversed()) {
            stack[i].runAndClearCleanup()
        }
    }

    fun push(widthDp: Int, hasTextInput: Boolean = false, builder: (PopoverSession) -> View) {
        hideKeyboard()
        stack.add(PopoverPage(widthDp, hasTextInput, builder))
        renderCurrent()
    }

    fun pop() {
        hideKeyboard()
        if (stack.size > 1) {
            val popped = stack.removeAt(stack.lastIndex)
            popped.runAndClearCleanup()
            renderCurrent()
        } else {
            runCatching { if (dialog.isShowing) dialog.dismiss() }
        }
    }

    fun refreshCurrent() {
        if (stack.isNotEmpty()) {
            stack.last().runAndClearCleanup()
            renderCurrent()
        }
    }

    fun dismiss() {
        hideKeyboard()
        runCatching { if (dialog.isShowing) dialog.dismiss() }
    }

    private fun hideKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(cardOuter.windowToken, 0)
    }

    private fun renderCurrent() {
        val top = stack.lastOrNull() ?: return
        val dm = context.resources.displayMetrics
        val targetWidth = minOf(PopoverHost.dp(top.widthDp, context), dm.widthPixels - PopoverHost.dp(20, context))

        val contentView = top.builder(this)
        cardOuter.removeAllViews()
        cardOuter.addView(contentView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        cardOuter.measure(
            View.MeasureSpec.makeMeasureSpec(targetWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((availHeight * 0.88f).toInt(), View.MeasureSpec.AT_MOST)
        )
        val measuredH = cardOuter.measuredHeight
        val safeMaxTop = (availHeight - measuredH - PopoverHost.dp(24, context)).coerceAtLeast(PopoverHost.dp(48, context))

        val desiredTop = if (top.hasTextInput) {
            minOf(baseYTop, (dm.heightPixels * 0.16f).toInt().coerceAtLeast(PopoverHost.dp(52, context)))
        } else {
            baseYTop
        }
        val targetTop = minOf(desiredTop, safeMaxTop)
        val lp = cardOuter.layoutParams as? FrameLayout.LayoutParams
        if (lp != null && (lp.width != targetWidth || lp.topMargin != targetTop)) {
            lp.width = targetWidth
            lp.topMargin = targetTop
            cardOuter.layoutParams = lp
        }
    }
}

internal class CappedScrollView(context: Context, private val maxHeightPx: Int) : ScrollView(context) {
    init {
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST))
    }
}

internal fun View.applyBorderlessRipple(context: Context) {
    isClickable = true
    isFocusable = true
    val outVal = TypedValue()
    if (context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outVal, true)) {
        setBackgroundResource(outVal.resourceId)
    }
}

internal object PopoverHost {

    fun dp(v: Int, context: Context): Int = (v * context.resources.displayMetrics.density).toInt()

    fun openPopoverSession(
        context: Context,
        anchorView: View?,
        initialWidthDp: Int,
        initialHasTextInput: Boolean = false,
        alignToAnchorRight: Boolean = false,
        initialBuilder: (PopoverSession) -> View
    ) {
        if (!context.isUiContextAlive()) return
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val dm = context.resources.displayMetrics
        val initWidth = minOf(dp(initialWidthDp, context), dm.widthPixels - dp(20, context))

        val visibleFrame = Rect()
        anchorView?.rootView?.getWindowVisibleDisplayFrame(visibleFrame)
        val availH = visibleFrame.height().takeIf { it > dp(240, context) } ?: dm.heightPixels

        val maxTop = (availH * 0.52f).toInt().coerceAtLeast(dp(56, context))
        val anchorLoc = IntArray(2)
        if (anchorView != null) {
            anchorView.getLocationOnScreen(anchorLoc)
        }
        val yTop = if (anchorView != null) {
            val frameTop = if (visibleFrame.height() > 0) visibleFrame.top else 0
            val rawBelow = anchorLoc[1] + anchorView.height - frameTop + dp(6, context)
            rawBelow.coerceIn(dp(48, context), maxTop)
        } else {
            (availH * 0.22f).toInt().coerceAtLeast(dp(56, context))
        }
        val resolvedRightMargin = if (alignToAnchorRight && anchorView != null && anchorView.width > 0) {
            val rawRight = dm.widthPixels - (anchorLoc[0] + anchorView.width)
            val maxRight = (dm.widthPixels - initWidth - dp(10, context)).coerceAtLeast(dp(10, context))
            rawRight.coerceIn(dp(10, context), maxRight)
        } else {
            dp(10, context)
        }

        val scrim = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#1E000000"))
            clipChildren = false
            clipToPadding = false
        }

        val cardOuter = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            clipToOutline = true
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(18, context).toFloat()
                setStroke(dp(1, context), Color.parseColor("#E6ECF2"))
            }
            elevation = dp(12, context).toFloat()
        }

        scrim.addView(
            cardOuter,
            FrameLayout.LayoutParams(initWidth, WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                topMargin = yTop
                rightMargin = resolvedRightMargin
            }
        )

        val session = PopoverSession(context, dialog, cardOuter, yTop, availH)
        val lifecycleOwner = (context.findHostActivity() as? LifecycleOwner) ?: (context as? LifecycleOwner)
        val destroyObserver = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                runCatching { if (dialog.isShowing) dialog.dismiss() }
            }
        }
        lifecycleOwner?.lifecycle?.addObserver(destroyObserver)
        scrim.setOnClickListener { session.dismiss() }
        dialog.setOnDismissListener {
            lifecycleOwner?.lifecycle?.removeObserver(destroyObserver)
            session.cleanupAllPages()
        }

        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && session.canPop) {
                session.pop()
                true
            } else {
                false
            }
        }

        dialog.setContentView(scrim, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        dialog.window?.let { win ->
            win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
            win.setLayout(MATCH_PARENT, MATCH_PARENT)
        }

        session.push(initialWidthDp, hasTextInput = initialHasTextInput, builder = initialBuilder)
        if (context.isUiContextAlive()) {
            runCatching { dialog.show() }
        } else {
            lifecycleOwner?.lifecycle?.removeObserver(destroyObserver)
            session.cleanupAllPages()
        }
    }

    fun buildPopoverHeader(
        context: Context,
        session: PopoverSession,
        title: String,
        badgeText: String? = null,
        trailingExtraView: View? = null,
        showCloseIcon: Boolean = true
    ): LinearLayout {
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                dp(if (session.canPop) 6 else 14, context),
                dp(10, context),
                dp(10, context),
                dp(8, context)
            )
        }

        if (session.canPop) {
            val backBtn = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER
                setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.BACK_CHEVRON, Color.parseColor("#1A1D1F")))
                contentDescription = tr("返回上一级", "Back")
                applyBorderlessRipple(context)
                setOnClickListener { session.pop() }
            }
            header.addView(backBtn, LinearLayout.LayoutParams(dp(32, context), dp(32, context)))
        }

        val tvTitle = TextView(context).apply {
            text = title
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            if (session.canPop) {
                setPadding(dp(2, context), 0, 0, 0)
                setOnClickListener { session.pop() }
            }
        }
        header.addView(tvTitle, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))

        if (!badgeText.isNullOrBlank()) {
            val tvBadge = TextView(context).apply {
                text = badgeText
                setTextColor(Color.parseColor("#18B368"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(7, context), dp(1, context), dp(7, context), dp(1, context))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#E6F8EE"))
                    cornerRadius = dp(9, context).toFloat()
                }
            }
            header.addView(tvBadge, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                leftMargin = dp(6, context)
            })
        }

        header.addView(View(context), LinearLayout.LayoutParams(0, dp(1, context), 1f))

        if (trailingExtraView != null) {
            header.addView(trailingExtraView)
        }

        if (showCloseIcon) {
            val btnClose = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER
                setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.CLOSE_X, Color.parseColor("#8A939E")))
                contentDescription = tr("关闭", "Close")
                applyBorderlessRipple(context)
                setOnClickListener { session.dismiss() }
            }
            header.addView(btnClose, LinearLayout.LayoutParams(dp(32, context), dp(32, context)).apply {
                if (trailingExtraView != null) leftMargin = dp(4, context)
            })
        }
        return header
    }

    fun bookmarkBadgeHex(url: String): String {
        val brandPalette = arrayOf(
            "#18B368", "#3B82F6", "#F97316", "#EC4899",
            "#8B5CF6", "#0EA5E9", "#E11D48", "#14B8A6"
        )
        val lowerUrl = url.lowercase()
        return when {
            lowerUrl.contains("bing") -> "#0284C7"
            lowerUrl.contains("duckduckgo") -> "#EA580C"
            lowerUrl.contains("google") -> "#2563EB"
            lowerUrl.contains("bilibili") -> "#FB7185"
            lowerUrl.contains("youtube") -> "#DC2626"
            lowerUrl.contains("cctv") -> "#E11D48"
            else -> brandPalette[kotlin.math.abs(url.hashCode()) % brandPalette.size]
        }
    }

    fun sectionHeader(context: Context, text: String): TextView {
        return TextView(context).apply {
            this.text = text
            setTextColor(Color.parseColor("#6F767E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4, context), dp(10, context), dp(4, context), dp(5, context))
        }
    }

    fun buildCardContainer(context: Context): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(14, context).toFloat()
                setStroke(dp(1, context), Color.parseColor("#ECEFF3"))
            }
            clipToOutline = true
        }
    }

    fun buildDivider(context: Context): View {
        return View(context).apply {
            setBackgroundColor(Color.parseColor("#F1F3F6"))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)).apply {
                leftMargin = dp(54, context)
                rightMargin = dp(12, context)
            }
        }
    }

    fun buildActionRow(
        context: Context,
        iconKind: SheetIconKind,
        iconTint: String,
        iconBg: String,
        title: String,
        subtitle: String,
        trailingValue: String?,
        onTrailingViewCreated: ((TextView) -> Unit)? = null,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12, context), dp(11, context), dp(12, context), dp(11, context))
            isClickable = true
            isFocusable = true
            val outVal = TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outVal, true)) {
                setBackgroundResource(outVal.resourceId)
            }
            setOnClickListener { onClick() }
        }

        row.addView(buildIconBadge(context, iconKind, iconTint, iconBg))

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10, context), 0, dp(6, context), 0)
        }
        textCol.addView(TextView(context).apply {
            text = title
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
        })
        textCol.addView(TextView(context).apply {
            text = subtitle
            setTextColor(Color.parseColor("#7A828C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            setPadding(0, dp(2, context), 0, 0)
        })
        row.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        if (!trailingValue.isNullOrBlank()) {
            val tvTrailing = TextView(context).apply {
                text = trailingValue
                setTextColor(Color.parseColor("#18B368"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, 0, dp(4, context), 0)
            }
            onTrailingViewCreated?.invoke(tvTrailing)
            row.addView(tvTrailing)
        }
        row.addView(TextView(context).apply {
            text = "›"
            setTextColor(Color.parseColor("#9AA2AC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        })
        return row
    }

    fun buildCompactMenuRow(
        context: Context,
        icon: SheetIconKind,
        tint: String,
        bg: String,
        label: String,
        danger: Boolean = false,
        onClick: () -> Unit
    ): View {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14, context), dp(10, context), dp(14, context), dp(10, context))
            isClickable = true
            isFocusable = true
            val outVal = TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outVal, true)) {
                setBackgroundResource(outVal.resourceId)
            }
            setOnClickListener { onClick() }
            addView(buildIconBadge(context, icon, tint, bg, sizeDp = 32))
            addView(TextView(context).apply {
                text = label
                setTextColor(Color.parseColor(if (danger) "#E11D48" else "#1A1D1F"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(11, context), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
    }

    fun buildSwitchRow(
        context: Context,
        iconKind: SheetIconKind,
        iconTint: String,
        iconBg: String,
        title: String,
        subtitle: String,
        checked: Boolean,
        onToggle: (Boolean) -> Unit
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12, context), dp(10, context), dp(10, context), dp(10, context))
        }
        row.addView(buildIconBadge(context, iconKind, iconTint, iconBg))

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10, context), 0, dp(8, context), 0)
        }
        textCol.addView(TextView(context).apply {
            text = title
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
        })
        textCol.addView(TextView(context).apply {
            text = subtitle
            setTextColor(Color.parseColor("#7A828C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            setPadding(0, dp(2, context), 0, 0)
        })
        row.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        val sw = SwitchCompat(context).apply {
            isChecked = checked
            val states = arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf(-android.R.attr.state_checked)
            )
            thumbTintList = ColorStateList(
                states,
                intArrayOf(Color.parseColor("#18B368"), Color.WHITE)
            )
            trackTintList = ColorStateList(
                states,
                intArrayOf(Color.parseColor("#9CE5BF"), Color.parseColor("#D5DCE4"))
            )
            setOnCheckedChangeListener { _, isNowChecked ->
                onToggle(isNowChecked)
            }
        }
        row.setOnClickListener { sw.toggle() }
        row.addView(sw)
        return row
    }

    fun buildSegmentedCapsuleRow(
        context: Context,
        iconKind: SheetIconKind,
        iconTint: String,
        iconBg: String,
        title: String,
        subtitle: String,
        options: List<String>,
        initialIndex: Int,
        onSelected: (Int) -> Unit
    ): LinearLayout {
        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12, context), dp(12, context), dp(12, context), dp(12, context))
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(buildIconBadge(context, iconKind, iconTint, iconBg))

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10, context), 0, dp(4, context), 0)
        }
        textCol.addView(TextView(context).apply {
            text = title
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.2f)
            typeface = Typeface.DEFAULT_BOLD
        })
        textCol.addView(TextView(context).apply {
            text = subtitle
            setTextColor(Color.parseColor("#7A828C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.3f)
            setPadding(0, dp(2, context), 0, 0)
        })
        headerRow.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        outer.addView(headerRow)

        val track = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(3, context), dp(3, context), dp(3, context), dp(3, context))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EEF2F6"))
                cornerRadius = dp(11, context).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(10, context)
            }
        }

        val pillViews = ArrayList<TextView>(options.size)
        var currentSelected = initialIndex.coerceIn(0, (options.size - 1).coerceAtLeast(0))

        fun applyCapsuleStyles() {
            pillViews.forEachIndexed { idx, tv ->
                val active = (idx == currentSelected)
                tv.setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#475569"))
                tv.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                tv.background = GradientDrawable().apply {
                    setColor(if (active) Color.parseColor("#18B368") else Color.TRANSPARENT)
                    cornerRadius = dp(9, context).toFloat()
                }
            }
        }

        val denseMode = options.size >= 8
        options.forEachIndexed { idx, label ->
            val pill = TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = if (denseMode) null else TextUtils.TruncateAt.END
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (denseMode) 12.2f else 13f)
                val hPad = dp(if (denseMode) 1 else 4, context)
                setPadding(hPad, 0, hPad, 0)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (currentSelected != idx) {
                        currentSelected = idx
                        applyCapsuleStyles()
                        onSelected(idx)
                    }
                }
            }
            pillViews.add(pill)
            track.addView(
                pill,
                LinearLayout.LayoutParams(0, dp(34, context), 1f).apply {
                    if (idx > 0) leftMargin = dp(if (denseMode) 1 else 2, context)
                }
            )
        }
        applyCapsuleStyles()
        outer.addView(track)
        return outer
    }

    fun buildSingleChoiceView(
        session: PopoverSession,
        title: String,
        options: List<String>,
        selectedIndex: Int,
        onSelected: (Int) -> Unit
    ): View {
        val context = session.context
        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(10, context))
        }
        outer.addView(buildPopoverHeader(context, session, title = title))
        outer.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#F1F4F8"))
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)).apply {
            bottomMargin = dp(8, context)
        })

        val listCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12, context), 0, dp(12, context), 0)
        }

        options.forEachIndexed { idx, label ->
            val sel = (idx == selectedIndex)
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14, context), dp(11, context), dp(12, context), dp(11, context))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (sel) "#F2FBF6" else "#F8FAFC"))
                    cornerRadius = dp(12, context).toFloat()
                    setStroke(
                        dp(if (sel) 2 else 1, context),
                        Color.parseColor(if (sel) "#18B368" else "#EEF2F6")
                    )
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    onSelected(idx)
                    session.pop()
                }
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    topMargin = dp(3, context)
                    bottomMargin = dp(3, context)
                }
            }

            val tv = TextView(context).apply {
                text = label
                setTextColor(Color.parseColor(if (sel) "#138A4E" else "#1A1D1F"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f)
                typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
            row.addView(tv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

            if (sel) {
                row.addView(
                    ImageView(context).apply {
                        scaleType = ImageView.ScaleType.CENTER
                        setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.CHECK_MARK, Color.parseColor("#18B368")))
                    },
                    LinearLayout.LayoutParams(dp(20, context), dp(20, context))
                )
            }
            listCol.addView(row)
        }

        outer.addView(listCol)
        return outer
    }

    fun buildSingleInputView(
        session: PopoverSession,
        title: String,
        initialValue: String,
        hintText: String,
        confirmLabel: String = tr("保存", "Save"),
        onSave: (String) -> Unit
    ): View {
        val context = session.context
        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12, context))
        }
        outer.addView(buildPopoverHeader(context, session, title = title))
        outer.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#F1F4F8"))
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)).apply {
            bottomMargin = dp(12, context)
        })

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14, context), 0, dp(14, context), 0)
        }
        val et = EditText(context).apply {
            hint = hintText
            setText(initialValue)
            setSelection(text?.length ?: 0)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor("#1A1D1F"))
            setHintTextColor(Color.parseColor("#8A9099"))
            isSingleLine = true
            setPadding(dp(13, context), dp(10, context), dp(13, context), dp(10, context))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F4F6F9"))
                cornerRadius = dp(12, context).toFloat()
                setStroke(dp(1, context), Color.parseColor("#E3E8EF"))
            }
        }
        body.addView(et, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14, context), 0, 0)
        }
        val btnCancel = buildPillButton(context, tr("取消", "Cancel"), bgHex = "#F1F3F6", textHex = "#475569") {
            session.pop()
        }
        val btnSave = buildPillButton(context, confirmLabel, bgHex = "#18B368", textHex = "#FFFFFF") {
            val v = et.text?.toString()?.trim().orEmpty()
            if (v.isBlank()) {
                Toast.makeText(context, tr("名称不能为空", "Name cannot be empty"), Toast.LENGTH_SHORT).show()
                return@buildPillButton
            }
            onSave(v)
        }
        btnRow.addView(btnCancel, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            rightMargin = dp(8, context)
        })
        btnRow.addView(btnSave, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        body.addView(btnRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        outer.addView(body)
        return outer
    }

    fun buildConfirmView(
        session: PopoverSession,
        title: String,
        message: String,
        confirmLabel: String,
        onConfirm: () -> Unit
    ): View {
        val context = session.context
        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12, context))
        }
        outer.addView(buildPopoverHeader(context, session, title = title))
        outer.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#F1F4F8"))
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)))

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16, context), dp(14, context), dp(16, context), 0)
        }
        body.addView(TextView(context).apply {
            text = message
            setTextColor(Color.parseColor("#334155"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f)
        })

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(16, context), 0, 0)
        }
        val btnCancel = buildPillButton(context, tr("取消", "Cancel"), bgHex = "#F1F3F6", textHex = "#475569") {
            session.pop()
        }
        val btnDanger = buildPillButton(context, confirmLabel, bgHex = "#EF4444", textHex = "#FFFFFF") {
            onConfirm()
        }
        btnRow.addView(btnCancel, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            rightMargin = dp(8, context)
        })
        btnRow.addView(btnDanger, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        body.addView(btnRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        outer.addView(body)
        return outer
    }

    fun buildPillButton(
        context: Context,
        label: String,
        bgHex: String,
        textHex: String,
        onClick: () -> Unit
    ): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.parseColor(textHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(14, context), dp(10, context), dp(14, context), dp(10, context))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(12, context).toFloat()
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    fun buildIconBadge(
        context: Context,
        kind: SheetIconKind,
        tintHex: String,
        bgHex: String,
        sizeDp: Int = 34
    ): FrameLayout {
        val tint = Color.parseColor(tintHex)
        return FrameLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(10, context).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp, context), dp(sizeDp, context))
            val iv = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER
                setImageDrawable(createSheetVectorDrawable(context, kind, tint))
            }
            addView(iv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
    }

    fun createSheetVectorDrawable(context: Context, kind: SheetIconKind, color: Int): Drawable {
        val density = context.resources.displayMetrics.density
        fun dpF(v: Float) = v * density

        return object : Drawable() {
            private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = dpF(1.85f)
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                this.color = color
            }
            private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                this.color = color
            }
            private val path = Path()
            private val rect = RectF()

            override fun getIntrinsicWidth(): Int = (20 * density).toInt()
            override fun getIntrinsicHeight(): Int = (20 * density).toInt()

            override fun draw(canvas: Canvas) {
                val cx = bounds.exactCenterX()
                val cy = bounds.exactCenterY()
                when (kind) {
                    SheetIconKind.STAR -> {
                        path.reset()
                        val outerR = dpF(7.4f)
                        val innerR = dpF(3.4f)
                        for (i in 0 until 10) {
                            val r = if (i % 2 == 0) outerR else innerR
                            val rad = Math.toRadians((-90.0 + i * 36.0))
                            val x = cx + (r * Math.cos(rad)).toFloat()
                            val y = cy + (r * Math.sin(rad)).toFloat()
                            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        }
                        path.close()
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.BOOKMARKS -> {
                        path.reset()
                        val w = dpF(5.4f)
                        val top = cy - dpF(6.8f)
                        val bot = cy + dpF(6.8f)
                        path.moveTo(cx - w, top)
                        path.lineTo(cx + w, top)
                        path.lineTo(cx + w, bot)
                        path.lineTo(cx, bot - dpF(3.5f))
                        path.lineTo(cx - w, bot)
                        path.close()
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.SHIELD -> {
                        path.reset()
                        path.moveTo(cx, cy - dpF(7.3f))
                        path.lineTo(cx + dpF(6.2f), cy - dpF(4.6f))
                        path.lineTo(cx + dpF(6.2f), cy + dpF(0.6f))
                        path.quadTo(cx + dpF(5.8f), cy + dpF(5.3f), cx, cy + dpF(7.6f))
                        path.quadTo(cx - dpF(5.8f), cy + dpF(5.3f), cx - dpF(6.2f), cy + dpF(0.6f))
                        path.lineTo(cx - dpF(6.2f), cy - dpF(4.6f))
                        path.close()
                        canvas.drawPath(path, stroke)
                        path.reset()
                        path.moveTo(cx - dpF(2.5f), cy + dpF(0.2f))
                        path.lineTo(cx - dpF(0.6f), cy + dpF(2.2f))
                        path.lineTo(cx + dpF(2.9f), cy - dpF(1.7f))
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.BROOM -> {
                        rect.set(cx - dpF(5.4f), cy - dpF(4.2f), cx + dpF(5.4f), cy + dpF(7.0f))
                        canvas.drawRoundRect(rect, dpF(1.6f), dpF(1.6f), stroke)
                        canvas.drawLine(cx - dpF(6.8f), cy - dpF(4.2f), cx + dpF(6.8f), cy - dpF(4.2f), stroke)
                        canvas.drawLine(cx - dpF(2.3f), cy - dpF(6.6f), cx + dpF(2.3f), cy - dpF(6.6f), stroke)
                        canvas.drawLine(cx - dpF(1.7f), cy - dpF(1.1f), cx - dpF(1.7f), cy + dpF(4.0f), stroke)
                        canvas.drawLine(cx + dpF(1.7f), cy - dpF(1.1f), cx + dpF(1.7f), cy + dpF(4.0f), stroke)
                    }
                    SheetIconKind.SETTINGS -> {
                        canvas.drawCircle(cx, cy, dpF(2.7f), stroke)
                        canvas.drawCircle(cx, cy, dpF(6.0f), stroke)
                        for (deg in 0 until 360 step 45) {
                            val rad = Math.toRadians(deg.toDouble())
                            val x1 = cx + (dpF(5.6f) * Math.cos(rad)).toFloat()
                            val y1 = cy + (dpF(5.6f) * Math.sin(rad)).toFloat()
                            val x2 = cx + (dpF(7.4f) * Math.cos(rad)).toFloat()
                            val y2 = cy + (dpF(7.4f) * Math.sin(rad)).toFloat()
                            canvas.drawLine(x1, y1, x2, y2, stroke)
                        }
                    }
                    SheetIconKind.THREADS, SheetIconKind.SPEED_BOLT -> {
                        path.reset()
                        path.moveTo(cx + dpF(1.2f), cy - dpF(7.4f))
                        path.lineTo(cx - dpF(4.6f), cy + dpF(0.6f))
                        path.lineTo(cx + dpF(0.4f), cy + dpF(0.6f))
                        path.lineTo(cx - dpF(1.2f), cy + dpF(7.4f))
                        path.lineTo(cx + dpF(4.6f), cy - dpF(0.6f))
                        path.lineTo(cx - dpF(0.4f), cy - dpF(0.6f))
                        path.close()
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.STREAM_MUX -> {
                        rect.set(cx - dpF(6.6f), cy - dpF(5.4f), cx + dpF(6.6f), cy + dpF(5.4f))
                        canvas.drawRoundRect(rect, dpF(2.0f), dpF(2.0f), stroke)
                        path.reset()
                        path.moveTo(cx - dpF(1.8f), cy - dpF(2.5f))
                        path.lineTo(cx + dpF(2.7f), cy)
                        path.lineTo(cx - dpF(1.8f), cy + dpF(2.5f))
                        path.close()
                        canvas.drawPath(path, fill)
                    }
                    SheetIconKind.SELF_HEAL -> {
                        rect.set(cx - dpF(6.2f), cy - dpF(6.2f), cx + dpF(6.2f), cy + dpF(6.2f))
                        canvas.drawArc(rect, 35f, 285f, false, stroke)
                        canvas.drawLine(cx, cy - dpF(2.5f), cx, cy + dpF(2.5f), stroke)
                        canvas.drawLine(cx - dpF(2.5f), cy, cx + dpF(2.5f), cy, stroke)
                    }
                    SheetIconKind.CHIP_DECODER -> {
                        rect.set(cx - dpF(4.6f), cy - dpF(4.6f), cx + dpF(4.6f), cy + dpF(4.6f))
                        canvas.drawRoundRect(rect, dpF(1.4f), dpF(1.4f), stroke)
                        for (o in floatArrayOf(-2.3f, 2.3f)) {
                            val d = dpF(o)
                            canvas.drawLine(cx + d, cy - dpF(7.0f), cx + d, cy - dpF(4.6f), stroke)
                            canvas.drawLine(cx + d, cy + dpF(4.6f), cx + d, cy + dpF(7.0f), stroke)
                            canvas.drawLine(cx - dpF(7.0f), cy + d, cx - dpF(4.6f), cy + d, stroke)
                            canvas.drawLine(cx + dpF(4.6f), cy + d, cx + dpF(7.0f), cy + d, stroke)
                        }
                    }
                    SheetIconKind.LOOP -> {
                        rect.set(cx - dpF(6.6f), cy - dpF(4.0f), cx + dpF(6.6f), cy + dpF(4.0f))
                        canvas.drawRoundRect(rect, dpF(4.0f), dpF(4.0f), stroke)
                    }
                    SheetIconKind.FILTER -> {
                        path.reset()
                        path.moveTo(cx - dpF(6.6f), cy - dpF(5.4f))
                        path.lineTo(cx + dpF(6.6f), cy - dpF(5.4f))
                        path.lineTo(cx + dpF(1.7f), cy + dpF(0.6f))
                        path.lineTo(cx + dpF(1.7f), cy + dpF(6.0f))
                        path.lineTo(cx - dpF(1.7f), cy + dpF(4.5f))
                        path.lineTo(cx - dpF(1.7f), cy + dpF(0.6f))
                        path.close()
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.FOLDER -> {
                        path.reset()
                        path.moveTo(cx - dpF(6.6f), cy - dpF(5.0f))
                        path.lineTo(cx - dpF(1.6f), cy - dpF(5.0f))
                        path.lineTo(cx + dpF(0.2f), cy - dpF(3.0f))
                        path.lineTo(cx + dpF(6.6f), cy - dpF(3.0f))
                        path.lineTo(cx + dpF(6.6f), cy + dpF(5.4f))
                        path.lineTo(cx - dpF(6.6f), cy + dpF(5.4f))
                        path.close()
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.PIN_TOP -> {
                        canvas.drawLine(cx - dpF(5.0f), cy - dpF(6.0f), cx + dpF(5.0f), cy - dpF(6.0f), stroke)
                        canvas.drawLine(cx, cy + dpF(6.2f), cx, cy - dpF(3.0f), stroke)
                        path.reset()
                        path.moveTo(cx - dpF(3.8f), cy + dpF(0.8f))
                        path.lineTo(cx, cy - dpF(3.2f))
                        path.lineTo(cx + dpF(3.8f), cy + dpF(0.8f))
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.EDIT_PEN -> {
                        path.reset()
                        path.moveTo(cx - dpF(5.4f), cy + dpF(5.4f))
                        path.lineTo(cx - dpF(4.4f), cy + dpF(1.7f))
                        path.lineTo(cx + dpF(2.7f), cy - dpF(5.4f))
                        path.lineTo(cx + dpF(5.4f), cy - dpF(2.7f))
                        path.lineTo(cx - dpF(1.7f), cy + dpF(4.4f))
                        path.close()
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.DELETE_TRASH -> {
                        canvas.drawLine(cx - dpF(5.8f), cy - dpF(4.2f), cx + dpF(5.8f), cy - dpF(4.2f), stroke)
                        canvas.drawLine(cx - dpF(2.1f), cy - dpF(6.2f), cx + dpF(2.1f), cy - dpF(6.2f), stroke)
                        rect.set(cx - dpF(4.4f), cy - dpF(4.2f), cx + dpF(4.4f), cy + dpF(6.0f))
                        canvas.drawRoundRect(rect, dpF(1.4f), dpF(1.4f), stroke)
                        canvas.drawLine(cx - dpF(1.5f), cy - dpF(1.5f), cx - dpF(1.5f), cy + dpF(3.5f), stroke)
                        canvas.drawLine(cx + dpF(1.5f), cy - dpF(1.5f), cx + dpF(1.5f), cy + dpF(3.5f), stroke)
                    }
                    SheetIconKind.DRAG_HANDLE -> {
                        for (dy in floatArrayOf(-4.0f, 0f, 4.0f)) {
                            canvas.drawLine(cx - dpF(5.5f), cy + dpF(dy), cx + dpF(5.5f), cy + dpF(dy), stroke)
                        }
                    }
                    SheetIconKind.PLAY_TRIANGLE -> {
                        path.reset()
                        path.moveTo(cx - dpF(3.8f), cy - dpF(5.4f))
                        path.lineTo(cx + dpF(5.2f), cy)
                        path.lineTo(cx - dpF(3.8f), cy + dpF(5.4f))
                        path.close()
                        canvas.drawPath(path, fill)
                    }
                    SheetIconKind.HOME_TAB -> {
                        path.reset()
                        path.moveTo(cx - dpF(6.6f), cy - dpF(0.6f))
                        path.lineTo(cx, cy - dpF(6.4f))
                        path.lineTo(cx + dpF(6.6f), cy - dpF(0.6f))
                        canvas.drawPath(path, stroke)
                        path.reset()
                        path.moveTo(cx - dpF(4.6f), cy - dpF(1.1f))
                        path.lineTo(cx - dpF(4.6f), cy + dpF(6.0f))
                        path.lineTo(cx + dpF(4.6f), cy + dpF(6.0f))
                        path.lineTo(cx + dpF(4.6f), cy - dpF(1.1f))
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.PLUS -> {
                        val r = dpF(5.6f)
                        canvas.drawLine(cx - r, cy, cx + r, cy, stroke)
                        canvas.drawLine(cx, cy - r, cx, cy + r, stroke)
                    }
                    SheetIconKind.CLOSE_X -> {
                        val r = dpF(4.4f)
                        canvas.drawLine(cx - r, cy - r, cx + r, cy + r, stroke)
                        canvas.drawLine(cx + r, cy - r, cx - r, cy + r, stroke)
                    }
                    SheetIconKind.BACK_CHEVRON -> {
                        path.reset()
                        path.moveTo(cx + dpF(2.6f), cy - dpF(5.8f))
                        path.lineTo(cx - dpF(3.2f), cy)
                        path.lineTo(cx + dpF(2.6f), cy + dpF(5.8f))
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.FORWARD_CHEVRON -> {
                        path.reset()
                        path.moveTo(cx - dpF(2.6f), cy - dpF(5.8f))
                        path.lineTo(cx + dpF(3.2f), cy)
                        path.lineTo(cx - dpF(2.6f), cy + dpF(5.8f))
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.BACK_ARROW -> {
                        canvas.drawLine(cx - dpF(6.2f), cy, cx + dpF(6.6f), cy, stroke)
                        path.reset()
                        path.moveTo(cx - dpF(1.0f), cy - dpF(5.4f))
                        path.lineTo(cx - dpF(6.4f), cy)
                        path.lineTo(cx - dpF(1.0f), cy + dpF(5.4f))
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.CHECK_MARK -> {
                        path.reset()
                        path.moveTo(cx - dpF(5.4f), cy + dpF(0.4f))
                        path.lineTo(cx - dpF(1.4f), cy + dpF(4.4f))
                        path.lineTo(cx + dpF(5.8f), cy - dpF(3.8f))
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.INFO_CIRCLE -> {
                        canvas.drawCircle(cx, cy, dpF(6.5f), stroke)
                        canvas.drawCircle(cx, cy - dpF(3.1f), dpF(1.05f), fill)
                        canvas.drawLine(cx, cy - dpF(0.5f), cx, cy + dpF(3.8f), stroke)
                    }
                    SheetIconKind.SHARE_NODES -> {
                        val lx = cx - dpF(4.2f)
                        val ly = cy
                        val rx = cx + dpF(3.8f)
                        val ty = cy - dpF(4.4f)
                        val by = cy + dpF(4.4f)
                        val rNode = dpF(2.1f)
                        canvas.drawLine(lx + dpF(1.6f), ly - dpF(0.9f), rx - dpF(1.6f), ty + dpF(0.9f), stroke)
                        canvas.drawLine(lx + dpF(1.6f), ly + dpF(0.9f), rx - dpF(1.6f), by - dpF(0.9f), stroke)
                        canvas.drawCircle(lx, ly, rNode, stroke)
                        canvas.drawCircle(rx, ty, rNode, stroke)
                        canvas.drawCircle(rx, by, rNode, stroke)
                    }
                    SheetIconKind.GLOBE_LANG -> {
                        val r = dpF(6.5f)
                        canvas.drawCircle(cx, cy, r, stroke)
                        rect.set(cx - dpF(3.1f), cy - r, cx + dpF(3.1f), cy + r)
                        canvas.drawOval(rect, stroke)
                        canvas.drawLine(cx - r, cy, cx + r, cy, stroke)
                    }
                    SheetIconKind.UPDATE_SYNC -> {
                        rect.set(cx - dpF(6.2f), cy - dpF(6.2f), cx + dpF(6.2f), cy + dpF(6.2f))
                        canvas.drawArc(rect, -135f, 270f, false, stroke)
                        canvas.drawLine(cx, cy - dpF(3.2f), cx, cy + dpF(2.8f), stroke)
                        path.reset()
                        path.moveTo(cx - dpF(2.6f), cy + dpF(0.4f))
                        path.lineTo(cx, cy + dpF(3.0f))
                        path.lineTo(cx + dpF(2.6f), cy + dpF(0.4f))
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.SNIFF_BULB -> {
                        val bulbCy = cy - dpF(1.8f)
                        val r = dpF(4.8f)
                        rect.set(cx - r, bulbCy - r, cx + r, bulbCy + r)
                        canvas.drawArc(rect, 138f, 264f, false, stroke)
                        val xLeft = cx - dpF(2.4f)
                        val xRight = cx + dpF(2.4f)
                        val neckTop = bulbCy + dpF(3.2f)
                        val neckBot = cy + dpF(4.2f)
                        canvas.drawLine(xLeft, neckTop, xLeft, neckBot, stroke)
                        canvas.drawLine(xRight, neckTop, xRight, neckBot, stroke)
                        canvas.drawLine(xLeft, neckBot, xRight, neckBot, stroke)
                        canvas.drawLine(cx - dpF(1.8f), cy + dpF(6.6f), cx + dpF(1.8f), cy + dpF(6.6f), stroke)
                    }
                    SheetIconKind.DESKTOP_MONITOR -> {
                        val screenW = dpF(6.8f)
                        val screenTop = cy - dpF(5.8f)
                        val screenBot = cy + dpF(2.4f)
                        rect.set(cx - screenW, screenTop, cx + screenW, screenBot)
                        canvas.drawRoundRect(rect, dpF(1.6f), dpF(1.6f), stroke)
                        canvas.drawLine(cx, screenBot, cx, cy + dpF(5.6f), stroke)
                        canvas.drawLine(cx - dpF(3.6f), cy + dpF(5.6f), cx + dpF(3.6f), cy + dpF(5.6f), stroke)
                    }
                    SheetIconKind.QUEUE_LIST -> {
                        for (dy in floatArrayOf(-4.4f, 0f, 4.4f)) {
                            val y = cy + dpF(dy)
                            canvas.drawCircle(cx - dpF(5.2f), y, dpF(1.15f), fill)
                            canvas.drawLine(cx - dpF(2.2f), y, cx + dpF(6.0f), y, stroke)
                        }
                    }
                    SheetIconKind.PAUSE_BARS -> {
                        rect.set(cx - dpF(4.4f), cy - dpF(5.2f), cx - dpF(1.6f), cy + dpF(5.2f))
                        canvas.drawRoundRect(rect, dpF(1.1f), dpF(1.1f), fill)
                        rect.set(cx + dpF(1.6f), cy - dpF(5.2f), cx + dpF(4.4f), cy + dpF(5.2f))
                        canvas.drawRoundRect(rect, dpF(1.1f), dpF(1.1f), fill)
                    }
                }
            }

            override fun setAlpha(alpha: Int) {
                stroke.alpha = alpha
                fill.alpha = alpha
            }

            override fun setColorFilter(colorFilter: ColorFilter?) {
                stroke.colorFilter = colorFilter
                fill.colorFilter = colorFilter
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }
}
