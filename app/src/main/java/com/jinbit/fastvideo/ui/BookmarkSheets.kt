package com.jinbit.fastvideo.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.model.BookmarkItem
import com.jinbit.fastvideo.ui.PopoverHost.bookmarkBadgeHex
import com.jinbit.fastvideo.ui.PopoverHost.buildCompactMenuRow
import com.jinbit.fastvideo.ui.PopoverHost.buildConfirmView
import com.jinbit.fastvideo.ui.PopoverHost.buildPillButton
import com.jinbit.fastvideo.ui.PopoverHost.buildPopoverHeader
import com.jinbit.fastvideo.ui.PopoverHost.createSheetVectorDrawable
import com.jinbit.fastvideo.ui.PopoverHost.dp
import com.jinbit.fastvideo.ui.PopoverHost.openPopoverSession
import java.util.Collections

internal object BookmarkSheets {

    fun showTabsSheet(
        context: Context,
        anchorView: View,
        entriesProvider: () -> List<BrowserSheets.TabUiEntry>,
        onSelectTab: (Int) -> Unit,
        onCloseTab: (Int) -> Boolean,
        onCloseOtherTabs: () -> Unit,
        onNewTab: () -> Unit
    ) {
        val dm = context.resources.displayMetrics
        openPopoverSession(context, anchorView, initialWidthDp = 312) { session ->
            val wrap = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12, context), dp(12, context), dp(12, context), dp(10, context))
            }

            val headerRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4, context), 0, dp(2, context), dp(10, context))
            }
            val tvTitle = TextView(context).apply {
                text = tr("标签页", "Tabs")
                setTextColor(Color.parseColor("#1A1D1F"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                typeface = Typeface.DEFAULT_BOLD
            }
            val tvCountBadge = TextView(context).apply {
                setTextColor(Color.parseColor("#18B368"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(7, context), dp(1, context), dp(7, context), dp(1, context))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#E6F8EE"))
                    cornerRadius = dp(9, context).toFloat()
                }
            }
            val btnCloseOthers = TextView(context).apply {
                text = tr("关闭其它", "Close others")
                setTextColor(Color.parseColor("#6F767E"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(8, context), dp(5, context), dp(8, context), dp(5, context))
                applyBorderlessRipple(context)
            }
            val btnNewTop = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp(11, context), dp(6, context), dp(12, context), dp(6, context))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#18B368"))
                    cornerRadius = dp(16, context).toFloat()
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    session.dismiss()
                    onNewTab()
                }
                addView(
                    ImageView(context).apply {
                        scaleType = ImageView.ScaleType.CENTER
                        setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.PLUS, Color.WHITE))
                    },
                    LinearLayout.LayoutParams(dp(15, context), dp(15, context))
                )
                addView(
                    TextView(context).apply {
                        text = tr("新建", "New")
                        setTextColor(Color.WHITE)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(dp(4, context), 0, 0, 0)
                    }
                )
            }

            headerRow.addView(tvTitle)
            headerRow.addView(tvCountBadge, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                leftMargin = dp(6, context)
            })
            headerRow.addView(View(context), LinearLayout.LayoutParams(0, dp(1, context), 1f))
            headerRow.addView(btnCloseOthers, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                rightMargin = dp(6, context)
            })
            headerRow.addView(btnNewTop)
            wrap.addView(headerRow)

            wrap.addView(View(context).apply {
                setBackgroundColor(Color.parseColor("#F1F4F8"))
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)).apply {
                bottomMargin = dp(6, context)
            })

            val maxScrollH = (dm.heightPixels * 0.50f).toInt()
            val listScroll = CappedScrollView(context, maxScrollH)
            val listCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }
            listScroll.addView(listCol, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            wrap.addView(listScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

            fun rebuildTabs() {
                listCol.removeAllViews()
                val items = entriesProvider()
                tvCountBadge.text = "${items.size}"
                btnCloseOthers.visibility = if (items.size > 1) View.VISIBLE else View.GONE

                items.forEachIndexed { idx, entry ->
                    val rowCard = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(10, context), dp(9, context), dp(6, context), dp(9, context))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor(if (entry.isActive) "#F2FBF6" else "#F8FAFC"))
                            cornerRadius = dp(13, context).toFloat()
                            setStroke(
                                dp(if (entry.isActive) 2 else 1, context),
                                Color.parseColor(if (entry.isActive) "#18B368" else "#EEF2F6")
                            )
                        }
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            session.dismiss()
                            onSelectTab(idx)
                        }
                        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                            topMargin = dp(3, context)
                            bottomMargin = dp(3, context)
                        }
                    }

                    val avatar = FrameLayout(context).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(36, context), dp(36, context))
                        if (entry.isHome) {
                            background = GradientDrawable().apply {
                                setColor(Color.parseColor("#E6F8EE"))
                                cornerRadius = dp(10, context).toFloat()
                            }
                            addView(
                                ImageView(context).apply {
                                    scaleType = ImageView.ScaleType.CENTER
                                    setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.HOME_TAB, Color.parseColor("#18B368")))
                                },
                                FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
                            )
                        } else {
                            background = GradientDrawable().apply {
                                setColor(Color.parseColor(bookmarkBadgeHex(entry.url)))
                                cornerRadius = dp(10, context).toFloat()
                            }
                            val initial = entry.title.trim().firstOrNull { !it.isWhitespace() }?.uppercaseChar()?.toString() ?: "W"
                            addView(
                                TextView(context).apply {
                                    text = initial
                                    setTextColor(Color.WHITE)
                                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                                    typeface = Typeface.DEFAULT_BOLD
                                    includeFontPadding = false
                                    gravity = Gravity.CENTER
                                },
                                FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
                            )
                        }
                    }
                    rowCard.addView(avatar)

                    val textCol = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(10, context), 0, dp(6, context), 0)
                    }
                    val titleLine = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val tvTabTitle = TextView(context).apply {
                        text = if (entry.isHome) tr("起始页", "Start Page") else entry.title.ifBlank { entry.url }
                        setTextColor(Color.parseColor("#1A1D1F"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f)
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    titleLine.addView(tvTabTitle, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    if (entry.isActive) {
                        val activeTag = TextView(context).apply {
                            text = tr("当前", "Active")
                            setTextColor(Color.parseColor("#18B368"))
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                            typeface = Typeface.DEFAULT_BOLD
                            setPadding(dp(5, context), dp(1, context), dp(5, context), dp(1, context))
                            background = GradientDrawable().apply {
                                setColor(Color.parseColor("#DCF5E7"))
                                cornerRadius = dp(5, context).toFloat()
                            }
                        }
                        titleLine.addView(activeTag, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            leftMargin = dp(6, context)
                        })
                    }

                    val subText = when {
                        entry.isHome -> tr("常用书签与网址导航", "Bookmarks & quick navigation")
                        entry.sniffCount > 0 -> {
                            val host = runCatching { android.net.Uri.parse(entry.url).host.orEmpty() }.getOrDefault("").ifBlank { entry.url }
                            tr("已嗅探 ${entry.sniffCount} 个视频 · $host", "${entry.sniffCount} videos detected · $host")
                        }
                        else -> entry.url
                    }
                    val tvSub = TextView(context).apply {
                        text = subText
                        setTextColor(Color.parseColor(if (!entry.isHome && entry.sniffCount > 0) "#18B368" else "#7A828C"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, dp(1, context), 0, 0)
                    }

                    textCol.addView(titleLine)
                    textCol.addView(tvSub)
                    rowCard.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

                    val canClose = items.size > 1 || !entry.isHome
                    if (canClose) {
                        val btnClose = ImageView(context).apply {
                            scaleType = ImageView.ScaleType.CENTER
                            setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.CLOSE_X, Color.parseColor("#8A939E")))
                            contentDescription = tr("关闭标签页", "Close tab")
                            applyBorderlessRipple(context)
                            layoutParams = LinearLayout.LayoutParams(dp(34, context), dp(34, context))
                            setOnClickListener {
                                val keepOpen = onCloseTab(idx)
                                if (keepOpen) rebuildTabs() else session.dismiss()
                            }
                        }
                        rowCard.addView(btnClose)
                    }

                    listCol.addView(rowCard)
                }
            }

            btnCloseOthers.setOnClickListener {
                onCloseOtherTabs()
                rebuildTabs()
            }
            rebuildTabs()
            wrap
        }
    }

    fun showBookmarkManagerSheet(
        context: Context,
        anchorView: View,
        onOpenUrl: (String) -> Unit,
        onBookmarksChanged: () -> Unit
    ) {
        openPopoverSession(context, anchorView, initialWidthDp = 366) { session ->
            buildBookmarkManagerView(session, onOpenUrl, onBookmarksChanged)
        }
    }

    fun showEditBookmarkDialog(
        context: Context,
        anchorView: View,
        initial: BookmarkItem?,
        dialogTitle: String = if (initial == null) tr("添加书签", "Add Bookmark") else tr("编辑书签", "Edit Bookmark"),
        defaultTitle: String = initial?.title.orEmpty(),
        defaultUrl: String = initial?.url.orEmpty(),
        onRemove: (() -> Unit)? = null,
        onSaved: (BookmarkItem) -> Unit
    ) {
        openPopoverSession(context, anchorView, initialWidthDp = 344, initialHasTextInput = true) { session ->
            buildEditBookmarkView(
                session = session,
                initial = initial,
                dialogTitle = dialogTitle,
                defaultTitle = defaultTitle,
                defaultUrl = defaultUrl,
                onRemove = if (onRemove != null) {
                    {
                        onRemove()
                        session.dismiss()
                    }
                } else null
            ) { saved ->
                onSaved(saved)
                session.dismiss()
            }
        }
    }

    fun showBookmarkQuickActionsPopover(
        context: Context,
        anchorView: View,
        items: List<BookmarkItem>,
        idx: Int,
        onOpenUrl: (String) -> Unit,
        onBookmarksChanged: () -> Unit
    ) {
        if (idx !in items.indices) return
        var trackedUrl = items[idx].url
        var trackedTitle = items[idx].title
        openPopoverSession(context, anchorView, initialWidthDp = 300) { session ->
            val liveItems = DownloadRepository.getBookmarks()
            val liveIdx = liveItems.indexOfFirst { it.url == trackedUrl }
                .takeIf { it >= 0 }
                ?: liveItems.indexOfFirst { it.title == trackedTitle && it.url == trackedUrl }.takeIf { it >= 0 }
            if (liveIdx == null) {
                return@openPopoverSession LinearLayout(context).also {
                    it.post { session.dismiss() }
                }
            }
            val liveItem = liveItems[liveIdx]
            trackedUrl = liveItem.url
            trackedTitle = liveItem.title

            val outer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dp(8, context))
            }
            outer.addView(buildPopoverHeader(context, session, title = liveItem.title))
            outer.addView(View(context).apply {
                setBackgroundColor(Color.parseColor("#F1F4F8"))
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)).apply {
                bottomMargin = dp(4, context)
            })

            if (liveIdx > 0) {
                outer.addView(buildCompactMenuRow(context, SheetIconKind.PIN_TOP, "#18B368", "#E6F8EE", tr("置顶到第一位", "Pin to Top")) {
                    val cur = DownloadRepository.getBookmarks().toMutableList()
                    val pos = cur.indexOfFirst { it.url == trackedUrl }
                    if (pos > 0) {
                        val moved = cur.removeAt(pos)
                        cur.add(0, moved)
                        DownloadRepository.saveBookmarks(cur)
                        onBookmarksChanged()
                        Toast.makeText(context, tr("已置顶：${moved.title}", "Pinned: ${moved.title}"), Toast.LENGTH_SHORT).show()
                    }
                    session.dismiss()
                })
                outer.addView(buildCompactMenuRow(context, SheetIconKind.BACK_CHEVRON, "#3B82F6", "#DBEAFE", tr("前移一位", "Move Left")) {
                    val cur = DownloadRepository.getBookmarks().toMutableList()
                    val pos = cur.indexOfFirst { it.url == trackedUrl }
                    if (pos > 0) {
                        Collections.swap(cur, pos, pos - 1)
                        DownloadRepository.saveBookmarks(cur)
                        onBookmarksChanged()
                    }
                    session.dismiss()
                })
            }
            if (liveIdx < liveItems.lastIndex) {
                outer.addView(buildCompactMenuRow(context, SheetIconKind.FORWARD_CHEVRON, "#3B82F6", "#DBEAFE", tr("后移一位", "Move Right")) {
                    val cur = DownloadRepository.getBookmarks().toMutableList()
                    val pos = cur.indexOfFirst { it.url == trackedUrl }
                    if (pos in 0 until cur.lastIndex) {
                        Collections.swap(cur, pos, pos + 1)
                        DownloadRepository.saveBookmarks(cur)
                        onBookmarksChanged()
                    }
                    session.dismiss()
                })
            }

            outer.addView(buildCompactMenuRow(context, SheetIconKind.EDIT_PEN, "#475569", "#F1F5F9", tr("编辑名称或网址", "Edit Bookmark")) {
                session.push(344, hasTextInput = true) { sub ->
                    buildEditBookmarkView(sub, liveItem) { updated ->
                        val cur = DownloadRepository.getBookmarks().toMutableList()
                        val pos = cur.indexOfFirst { it.url == trackedUrl }.takeIf { it >= 0 }
                            ?: liveIdx.takeIf { it in cur.indices }
                        if (pos != null) {
                            cur[pos] = updated
                            trackedUrl = updated.url
                            trackedTitle = updated.title
                            DownloadRepository.saveBookmarks(cur)
                            onBookmarksChanged()
                        }
                        sub.dismiss()
                    }
                }
            })

            outer.addView(buildCompactMenuRow(context, SheetIconKind.BOOKMARKS, "#0EA5E9", "#E0F2FE", tr("打开拖拽自由排序", "Reorder All Bookmarks")) {
                session.push(366) { sub ->
                    buildBookmarkManagerView(sub, onOpenUrl = onOpenUrl, onBookmarksChanged = onBookmarksChanged)
                }
            })

            outer.addView(buildCompactMenuRow(context, SheetIconKind.DELETE_TRASH, "#E11D48", "#FFE4E6", tr("删除该书签", "Delete Bookmark"), danger = true) {
                session.push(316) { sub ->
                    buildConfirmView(
                        session = sub,
                        title = tr("删除书签", "Delete Bookmark"),
                        message = tr("确定要删除书签「${liveItem.title}」吗？", "Delete bookmark \"${liveItem.title}\"?"),
                        confirmLabel = tr("删除", "Delete")
                    ) {
                        val cur = DownloadRepository.getBookmarks().toMutableList()
                        val pos = cur.indexOfFirst { it.url == trackedUrl }
                        if (pos in cur.indices) {
                            cur.removeAt(pos)
                            DownloadRepository.saveBookmarks(cur)
                            onBookmarksChanged()
                            Toast.makeText(context, tr("已删除：${liveItem.title}", "Deleted: ${liveItem.title}"), Toast.LENGTH_SHORT).show()
                        }
                        sub.dismiss()
                    }
                }
            })
            outer
        }
    }

    fun buildBookmarkManagerView(
        session: PopoverSession,
        onOpenUrl: (String) -> Unit,
        onBookmarksChanged: () -> Unit
    ): View {
        val context = session.context
        val dm = context.resources.displayMetrics
        val data = DownloadRepository.getBookmarks().toMutableList()

        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val btnAddPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(10, context), dp(5, context), dp(11, context), dp(5, context))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#18B368"))
                cornerRadius = dp(15, context).toFloat()
            }
            isClickable = true
            isFocusable = true
            addView(
                ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER
                    setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.PLUS, Color.WHITE))
                },
                LinearLayout.LayoutParams(dp(14, context), dp(14, context))
            )
            addView(
                TextView(context).apply {
                    text = tr("新增", "Add")
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(3, context), 0, 0, 0)
                }
            )
        }

        outer.addView(
            buildPopoverHeader(
                context = context,
                session = session,
                title = tr("管理书签", "Bookmarks"),
                badgeText = "${data.size}",
                trailingExtraView = btnAddPill
            )
        )

        outer.addView(TextView(context).apply {
            text = tr("按住右侧 ≡ 上下拖动排序 · 点击书签直接访问", "Drag ≡ to reorder · Tap bookmark to open")
            setTextColor(Color.parseColor("#7A828C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(14, context), 0, dp(14, context), dp(8, context))
        })

        outer.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#F1F4F8"))
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)))

        val emptyView = TextView(context).apply {
            text = tr("暂无书签，点击右上角「+ 新增」添加", "No bookmarks yet · Tap + Add above")
            setTextColor(Color.parseColor("#8A9099"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(dp(20, context), dp(32, context), dp(20, context), dp(32, context))
        }

        val maxRvHeight = (dm.heightPixels * 0.56f).toInt()
        val rv = object : RecyclerView(context) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(maxRvHeight, MeasureSpec.AT_MOST))
            }
        }.apply {
            layoutManager = LinearLayoutManager(context)
            setBackgroundColor(Color.parseColor("#F7F9FC"))
            setPadding(dp(10, context), dp(6, context), dp(10, context), dp(10, context))
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }

        fun syncEmptyState() {
            emptyView.visibility = if (data.isEmpty()) View.VISIBLE else View.GONE
            rv.visibility = if (data.isEmpty()) View.GONE else View.VISIBLE
        }

        fun persistNow() {
            DownloadRepository.saveBookmarks(data)
            onBookmarksChanged()
            syncEmptyState()
        }

        var touchHelperRef: ItemTouchHelper? = null

        class BookmarkVH(
            val card: LinearLayout,
            val badge: TextView,
            val tvTitle: TextView,
            val tvUrl: TextView,
            val textZone: LinearLayout,
            val btnPinTop: ImageView,
            val btnEdit: ImageView,
            val btnDelete: ImageView,
            val dragGrip: ImageView
        ) : RecyclerView.ViewHolder(card)

        val adapter = object : RecyclerView.Adapter<BookmarkVH>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BookmarkVH {
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10, context), dp(8, context), dp(4, context), dp(8, context))
                    background = GradientDrawable().apply {
                        setColor(Color.WHITE)
                        cornerRadius = dp(13, context).toFloat()
                        setStroke(dp(1, context), Color.parseColor("#ECEFF3"))
                    }
                    layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        topMargin = dp(3, context)
                        bottomMargin = dp(3, context)
                    }
                }

                val badge = TextView(context).apply {
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = Typeface.DEFAULT_BOLD
                    includeFontPadding = false
                    gravity = Gravity.CENTER
                }
                card.addView(badge, LinearLayout.LayoutParams(dp(34, context), dp(34, context)))

                val textZone = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(9, context), 0, dp(4, context), 0)
                    isClickable = true
                    isFocusable = true
                    val outVal = TypedValue()
                    if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outVal, true)) {
                        setBackgroundResource(outVal.resourceId)
                    }
                }
                val tvTitle = TextView(context).apply {
                    setTextColor(Color.parseColor("#1A1D1F"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.6f)
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val tvUrl = TextView(context).apply {
                    setTextColor(Color.parseColor("#7A828C"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(1, context), 0, 0)
                }
                textZone.addView(tvTitle)
                textZone.addView(tvUrl)
                card.addView(textZone, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

                fun iconBtn(kind: SheetIconKind, colorHex: String, wDp: Int = 30): ImageView {
                    return ImageView(context).apply {
                        scaleType = ImageView.ScaleType.CENTER
                        setImageDrawable(createSheetVectorDrawable(context, kind, Color.parseColor(colorHex)))
                        applyBorderlessRipple(context)
                        layoutParams = LinearLayout.LayoutParams(dp(wDp, context), dp(34, context))
                    }
                }

                val btnPinTop = iconBtn(SheetIconKind.PIN_TOP, "#18B368", 30)
                val btnEdit = iconBtn(SheetIconKind.EDIT_PEN, "#475569", 30)
                val btnDelete = iconBtn(SheetIconKind.DELETE_TRASH, "#EF4444", 30)
                val dragGrip = iconBtn(SheetIconKind.DRAG_HANDLE, "#94A3B8", 32)

                card.addView(btnPinTop)
                card.addView(btnEdit)
                card.addView(btnDelete)
                card.addView(dragGrip)

                return BookmarkVH(card, badge, tvTitle, tvUrl, textZone, btnPinTop, btnEdit, btnDelete, dragGrip)
            }

            @SuppressLint("ClickableViewAccessibility")
            override fun onBindViewHolder(holder: BookmarkVH, position: Int) {
                val item = data[position]
                holder.badge.text = item.title.trim().take(1).uppercase().ifBlank { "★" }
                holder.badge.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(10, context).toFloat()
                    setColor(Color.parseColor(bookmarkBadgeHex(item.url)))
                }
                holder.tvTitle.text = item.title
                holder.tvUrl.text = item.url

                holder.btnPinTop.visibility = if (position == 0) View.INVISIBLE else View.VISIBLE
                holder.btnPinTop.isEnabled = position > 0

                holder.textZone.setOnClickListener {
                    val pos = holder.bindingAdapterPosition
                    if (pos in data.indices) {
                        val targetUrl = data[pos].url
                        session.dismiss()
                        onOpenUrl(targetUrl)
                    }
                }

                holder.btnPinTop.setOnClickListener {
                    val pos = holder.bindingAdapterPosition
                    if (pos > 0 && pos < data.size) {
                        val moved = data.removeAt(pos)
                        data.add(0, moved)
                        notifyItemMoved(pos, 0)
                        notifyItemRangeChanged(0, pos + 1)
                        rv.scrollToPosition(0)
                        persistNow()
                        Toast.makeText(context, tr("已置顶：${moved.title}", "Pinned: ${moved.title}"), Toast.LENGTH_SHORT).show()
                    }
                }

                holder.btnEdit.setOnClickListener {
                    val pos = holder.bindingAdapterPosition
                    if (pos in data.indices) {
                        val editing = data[pos]
                        session.push(344, hasTextInput = true) { sub ->
                            buildEditBookmarkView(sub, editing) { updated ->
                                val list = DownloadRepository.getBookmarks().toMutableList()
                                if (pos in list.indices) {
                                    list[pos] = updated
                                    DownloadRepository.saveBookmarks(list)
                                    onBookmarksChanged()
                                }
                                sub.pop()
                            }
                        }
                    }
                }

                holder.btnDelete.setOnClickListener {
                    val pos = holder.bindingAdapterPosition
                    if (pos in data.indices) {
                        val target = data[pos]
                        session.push(316) { sub ->
                            buildConfirmView(
                                session = sub,
                                title = tr("删除书签", "Delete Bookmark"),
                                message = tr("确定删除「${target.title}」吗？", "Delete \"${target.title}\"?"),
                                confirmLabel = tr("删除", "Delete")
                            ) {
                                val list = DownloadRepository.getBookmarks().toMutableList()
                                if (pos in list.indices) {
                                    list.removeAt(pos)
                                    DownloadRepository.saveBookmarks(list)
                                    onBookmarksChanged()
                                }
                                sub.pop()
                            }
                        }
                    }
                }

                holder.dragGrip.setOnTouchListener { v, event ->
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        touchHelperRef?.startDrag(holder)
                    }
                    false
                }
            }

            override fun getItemCount(): Int = data.size
        }

        val callback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            0
        ) {
            override fun isLongPressDragEnabled(): Boolean = true

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val fromPos = viewHolder.bindingAdapterPosition
                val toPos = target.bindingAdapterPosition
                if (fromPos !in data.indices || toPos !in data.indices || fromPos == toPos) return false
                if (fromPos < toPos) {
                    for (i in fromPos until toPos) Collections.swap(data, i, i + 1)
                } else {
                    for (i in fromPos downTo toPos + 1) Collections.swap(data, i, i - 1)
                }
                adapter.notifyItemMoved(fromPos, toPos)
                DownloadRepository.saveBookmarks(data)
                onBookmarksChanged()
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder is BookmarkVH) {
                    viewHolder.card.elevation = dp(8, context).toFloat()
                    viewHolder.card.scaleX = 1.02f
                    viewHolder.card.scaleY = 1.02f
                    viewHolder.card.background = GradientDrawable().apply {
                        setColor(Color.parseColor("#F4FBF7"))
                        cornerRadius = dp(13, context).toFloat()
                        setStroke(dp(1, context), Color.parseColor("#18B368"))
                    }
                }
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                if (viewHolder is BookmarkVH) {
                    viewHolder.card.elevation = 0f
                    viewHolder.card.scaleX = 1f
                    viewHolder.card.scaleY = 1f
                    viewHolder.card.background = GradientDrawable().apply {
                        setColor(Color.WHITE)
                        cornerRadius = dp(13, context).toFloat()
                        setStroke(dp(1, context), Color.parseColor("#ECEFF3"))
                    }
                }
                adapter.notifyItemRangeChanged(0, data.size)
            }
        }

        val itemTouchHelper = ItemTouchHelper(callback)
        touchHelperRef = itemTouchHelper
        rv.adapter = adapter
        itemTouchHelper.attachToRecyclerView(rv)

        btnAddPill.setOnClickListener {
            session.push(344, hasTextInput = true) { sub ->
                buildEditBookmarkView(sub, null) { created ->
                    val list = DownloadRepository.getBookmarks().toMutableList()
                    list.add(created)
                    DownloadRepository.saveBookmarks(list)
                    onBookmarksChanged()
                    sub.pop()
                }
            }
        }

        syncEmptyState()
        outer.addView(emptyView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        outer.addView(rv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return outer
    }

    fun buildEditBookmarkView(
        session: PopoverSession,
        initial: BookmarkItem?,
        dialogTitle: String = if (initial == null) tr("添加书签", "Add Bookmark") else tr("编辑书签", "Edit Bookmark"),
        defaultTitle: String = initial?.title.orEmpty(),
        defaultUrl: String = initial?.url.orEmpty(),
        onRemove: (() -> Unit)? = null,
        onSaved: (BookmarkItem) -> Unit
    ): View {
        val context = session.context
        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12, context))
        }
        outer.addView(buildPopoverHeader(context, session, title = dialogTitle))
        outer.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#F1F4F8"))
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)).apply {
            bottomMargin = dp(12, context)
        })

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14, context), 0, dp(14, context), 0)
        }

        fun styledField(hintText: String, valueText: String): EditText {
            return EditText(context).apply {
                hint = hintText
                setText(valueText)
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
        }

        val etTitle = styledField(tr("书签名称（例如：Bilibili）", "Title (e.g. YouTube)"), defaultTitle)
        val etUrl = styledField(tr("网址 (https://...)", "URL (https://...)"), defaultUrl)
        body.addView(etTitle, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        body.addView(etUrl, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(10, context)
        })

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(14, context), 0, 0)
        }
        val btnLeft = if (onRemove != null) {
            buildPillButton(context, tr("移除书签", "Remove"), bgHex = "#FEF2F2", textHex = "#DC2626") {
                onRemove()
            }
        } else {
            buildPillButton(context, tr("取消", "Cancel"), bgHex = "#F1F3F6", textHex = "#475569") {
                session.pop()
            }
        }
        val btnSave = buildPillButton(
            context,
            if (onRemove != null) tr("保存修改", "Save") else tr("保存", "Save"),
            bgHex = "#18B368",
            textHex = "#FFFFFF"
        ) {
            val t = etTitle.text?.toString()?.trim().orEmpty()
            val u = etUrl.text?.toString()?.trim().orEmpty()
            if (u.isBlank()) {
                Toast.makeText(context, tr("请输入网址", "Please enter a URL"), Toast.LENGTH_SHORT).show()
                return@buildPillButton
            }
            val normalizedUrl = if (u.startsWith("http://") || u.startsWith("https://")) u else "https://$u"
            onSaved(BookmarkItem(t.ifBlank { normalizedUrl }, normalizedUrl))
        }
        btnRow.addView(btnLeft, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            rightMargin = dp(8, context)
        })
        btnRow.addView(btnSave, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        body.addView(btnRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        outer.addView(body)
        return outer
    }
}
