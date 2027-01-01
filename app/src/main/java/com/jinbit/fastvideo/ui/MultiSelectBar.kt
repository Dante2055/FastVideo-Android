package com.jinbit.fastvideo.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import com.jinbit.fastvideo.model.StoragePaths

internal data class SelectionSummary(val bytes: Long, val unfinished: Int = 0) {
    val sizeText get() = if (bytes > 0) StoragePaths.formatBytes(bytes) else "0 B"
}

/** Shared contextual controls. Each page owns its own selection, sources and deletion policy. */
internal class MultiSelectBar<T : Any>(
    private val context: Context,
    private val library: Boolean,
    keyOf: (T) -> String,
    private val summarize: (List<T>) -> SelectionSummary,
    private val onModeChanged: (Boolean) -> Unit,
    private val rebindRows: () -> Unit,
    private val confirm: (View, List<T>) -> Unit
) {
    private val state = ListSelection(keyOf)
    val active get() = state.active
    private val green = Color.parseColor("#09834C")
    private val ink = Color.parseColor("#1A1D1F")
    private val secondary = Color.parseColor("#626E79")
    private val title = label(17f, ink, bold = true)
    private val count = label(16f, ink, bold = true)
    private val detail = label(12f, secondary)
    private val close = command(secondary) { finish() }
    private val all = command(green) { change { state.toggleAll() } }
    private val invert = command(green) { change { state.invert() } }
    private val delete = command(Color.WHITE) {
        val selected = state.selected
        if (ready && selected.isNotEmpty()) confirm(it, selected)
    }.apply {
        setPadding(dp(17), dp(9), dp(17), dp(9))
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(Color.parseColor("#D82F45"))
        }
        setCompoundDrawablesWithIntrinsicBounds(
            PopoverHost.createSheetVectorDrawable(context, SheetIconKind.DELETE_TRASH, Color.WHITE),
            null, null, null
        )
        compoundDrawablePadding = dp(5)
    }

    val header = row().apply {
        // The library's existing header supplies the outer padding around its search box.
        if (!library) setPadding(dp(12), dp(10), dp(10), dp(10))
        addView(close)
        addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(8) })
        addView(all)
        addView(invert)
    }
    val footer = row().apply {
        setPadding(dp(16), dp(10), dp(16), dp(10))
        val info = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(count)
            addView(detail.apply { maxLines = 2 })
        }
        addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        addView(delete)
    }

    // A search query can change while the previous results are still on screen.
    var ready = true
        set(value) {
            if (field == value) return
            field = value
            if (active) render()
        }

    fun begin(key: String, items: List<T>) {
        if (ready && state.begin(key, items)) {
            close.text = tr("取消", "Cancel")
            title.text = if (library) tr("本地视频库", "Library") else tr("下载队列", "Downloads")
            invert.text = tr("反选", "Invert")
            delete.text = tr("删除", "Delete")
            setMode(true)
        }
    }

    fun finish(): Boolean {
        if (!active) return false
        state.clear()
        setMode(false)
        return true
    }

    fun update(items: List<T>) {
        if (!active) return
        state.update(items)
        render()
    }

    fun toggle(key: String) = change { state.toggle(key) }
    fun isChecked(key: String) = key in state

    fun checkConfirmation(items: List<T>, sameItem: (T, T) -> Boolean): Boolean {
        if (ready && state.stillSelected(items, sameItem)) return true
        Toast.makeText(context, tr("列表已变化，请重新确认", "List changed. Check your selection again."), Toast.LENGTH_SHORT).show()
        return false
    }

    private fun setMode(enabled: Boolean) {
        header.isVisible = enabled
        footer.isVisible = enabled
        onModeChanged(enabled)
        if (enabled) render()
        rebindRows()
    }

    private inline fun change(action: () -> Unit) {
        if (!active || !ready) return
        action()
        render()
        rebindRows()
    }

    private fun render() {
        val selected = state.selected
        val n = selected.size
        val info = summarize(selected)
        all.text = if (state.allSelected) tr("取消全选", "Clear") else tr("全选", "All")
        all.isEnabled = ready && state.hasItems
        invert.isEnabled = all.isEnabled
        all.alpha = if (all.isEnabled) 1f else 0.4f
        invert.alpha = all.alpha
        delete.isEnabled = ready && n > 0
        delete.alpha = if (delete.isEnabled) 1f else 0.4f
        count.text = if (library) tr("已选 ${n} 部", "$n selected") else tr("已选 ${n} 项", "$n selected")
        detail.text = when {
            !ready -> tr("正在更新列表…", "Updating list…")
            n == 0 -> tr("轻点卡片选择", "Tap to select")
            library -> tr("文件大小 ${info.sizeText}", "Size ${info.sizeText}")
            else -> tr("已下载 ${info.sizeText}", "Downloaded ${info.sizeText}") +
                if (info.unfinished > 0) tr(" · ${info.unfinished} 项未完成", " · ${info.unfinished} unfinished") else ""
        }
    }

    private fun label(sp: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun command(color: Int, action: (View) -> Unit) = label(14f, color, bold = true).apply {
        gravity = Gravity.CENTER
        minHeight = dp(44)
        minWidth = dp(44)
        setPadding(dp(7), 0, dp(7), 0)
        isFocusable = true
        setOnClickListener(action)
    }

    private fun row() = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Color.WHITE)
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        visibility = View.GONE
    }

    private fun dp(value: Int) = PopoverHost.dp(value, context)
}

/** The entire card owns the tap target and the accessibility state. */
internal class SelectionIndicator(private val card: View, private val library: Boolean) : ImageView(card.context) {
    private val check = PopoverHost.createSheetVectorDrawable(context, SheetIconKind.CHECK_MARK, Color.WHITE)
    private val circle = GradientDrawable().apply { shape = GradientDrawable.OVAL }

    init {
        val size = PopoverHost.dp(23, context)
        layoutParams = LinearLayout.LayoutParams(size, size).apply {
            setMargins(PopoverHost.dp(3, context), 0, PopoverHost.dp(2, context), 0)
        }
        scaleType = ScaleType.CENTER
        background = circle
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = GONE
    }

    fun bind(selecting: Boolean, checked: Boolean) {
        if (isVisible == selecting && card.isSelected == checked) return
        isVisible = selecting
        card.isSelected = checked
        val description = when {
            !selecting -> null
            checked -> tr("已选中", "Selected")
            else -> tr("未选中", "Not selected")
        }
        ViewCompat.setStateDescription(card, description)
        val background = card.background as GradientDrawable
        background.setColor(if (checked) Color.parseColor("#F3FDF7") else Color.WHITE)
        background.setStroke(
            if (checked || library) PopoverHost.dp(1, context) else 0,
            Color.parseColor(if (checked) "#81D9AD" else "#ECEFF3")
        )
        if (selecting) {
            circle.setColor(if (checked) Color.parseColor("#14AE68") else Color.TRANSPARENT)
            circle.setStroke(if (checked) 0 else (1.5f * resources.displayMetrics.density).toInt(), Color.parseColor("#91A0AA"))
            setImageDrawable(if (checked) check else null)
        }
    }
}
