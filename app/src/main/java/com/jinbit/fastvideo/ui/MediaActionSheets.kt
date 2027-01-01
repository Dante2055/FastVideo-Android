package com.jinbit.fastvideo.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.model.StoragePaths
import com.jinbit.fastvideo.model.VideoFolderBucket
import com.jinbit.fastvideo.ui.PopoverHost.buildCompactMenuRow
import com.jinbit.fastvideo.ui.PopoverHost.buildConfirmView
import com.jinbit.fastvideo.ui.PopoverHost.buildIconBadge
import com.jinbit.fastvideo.ui.PopoverHost.buildPillButton
import com.jinbit.fastvideo.ui.PopoverHost.buildPopoverHeader
import com.jinbit.fastvideo.ui.PopoverHost.buildSingleChoiceView
import com.jinbit.fastvideo.ui.PopoverHost.buildSingleInputView
import com.jinbit.fastvideo.ui.PopoverHost.createSheetVectorDrawable
import com.jinbit.fastvideo.ui.PopoverHost.dp
import com.jinbit.fastvideo.ui.PopoverHost.openPopoverSession

internal object MediaActionSheets {

    fun showThreadPickerPopover(context: Context, anchorView: View) {
        val opts = intArrayOf(1, 4, 8, 16, 24, 32)
        val labels = opts.map { n ->
            when (n) {
                1 -> tr("1 线程顺序下载（防限流）", "1 Thread (Anti-throttle)")
                24 -> tr("24 线程并发（推荐）", "24 Threads (Recommended)")
                else -> tr("$n 线程并发", "$n Threads")
            }
        }
        val checked = opts.indexOf(DownloadRepository.threadCount.value).let { if (it >= 0) it else -1 }
        openPopoverSession(context, anchorView, initialWidthDp = 308) { session ->
            buildSingleChoiceView(session, tr("并发下载线程数", "Concurrent Threads"), labels, checked) { which ->
                DownloadRepository.setThreadCount(opts[which])
            }
        }
    }

    fun showSingleChoicePopover(
        context: Context,
        anchorView: View?,
        title: String,
        options: List<String>,
        selectedIndex: Int,
        widthDp: Int = 296,
        onSelected: (Int) -> Unit
    ) {
        openPopoverSession(context, anchorView, initialWidthDp = widthDp) { session ->
            buildSingleChoiceView(session, title, options, selectedIndex, onSelected)
        }
    }

    fun showVideoItemActionsPopover(
        context: Context,
        anchorView: View,
        videoName: String,
        fileDisplayName: String,
        fileSizeLabel: String,
        onPlay: () -> Unit,
        onRename: (String) -> Unit,
        onDelete: () -> Unit
    ) {
        openPopoverSession(context, anchorView, initialWidthDp = 296) { session ->
            val outer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dp(8, context))
            }
            outer.addView(buildPopoverHeader(context, session, title = videoName))
            outer.addView(View(context).apply {
                setBackgroundColor(Color.parseColor("#F1F4F8"))
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)).apply {
                bottomMargin = dp(4, context)
            })

            outer.addView(buildCompactMenuRow(context, SheetIconKind.PLAY_TRIANGLE, "#18B368", "#E6F8EE", tr("立即播放", "Play Now")) {
                session.dismiss()
                onPlay()
            })
            outer.addView(buildCompactMenuRow(context, SheetIconKind.EDIT_PEN, "#475569", "#F1F5F9", tr("重命名文件", "Rename File")) {
                session.push(332, hasTextInput = true) { sub ->
                    buildSingleInputView(
                        session = sub,
                        title = tr("重命名视频", "Rename Video"),
                        initialValue = videoName,
                        hintText = tr("输入新视频名称", "Enter new video name")
                    ) { newName ->
                        onRename(newName)
                        sub.dismiss()
                    }
                }
            })
            outer.addView(buildCompactMenuRow(context, SheetIconKind.DELETE_TRASH, "#E11D48", "#FFE4E6", tr("删除本地文件", "Delete File"), danger = true) {
                session.push(324) { sub ->
                    buildVideoDeleteConfirmation(
                        sub,
                        tr("确定从手机彻底删除该文件（释放 $fileSizeLabel）吗？\n\n$fileDisplayName", "Permanently delete this file ($fileSizeLabel)?\n\n$fileDisplayName"),
                        onDelete
                    )
                }
            })
            outer
        }
    }

    fun buildVideoDeleteConfirmation(session: PopoverSession, message: String, onDelete: () -> Unit) =
        buildConfirmView(session, tr("确认删除视频", "Delete Video"), message, tr("彻底删除", "Delete")) {
            onDelete()
            session.dismiss()
        }

    fun showDownloadTaskActionsPopover(
        context: Context,
        anchorView: View,
        taskTitle: String,
        originUrl: String,
        onSelect: () -> Unit,
        onOpenOrigin: () -> Unit,
        onPrioritize: (() -> Unit)? = null,
        resumableCount: Int = 0,
        onResumeAll: (() -> Unit)? = null,
        pausableCount: Int = 0,
        onPauseAll: (() -> Unit)? = null,
        onDeleteWithFile: () -> Unit,
        onRemoveRecordOnly: () -> Unit
    ) {
        openPopoverSession(context, anchorView, initialWidthDp = 296) { session ->
            val outer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dp(8, context))
            }
            outer.addView(buildPopoverHeader(context, session, title = taskTitle))
            outer.addView(View(context).apply {
                setBackgroundColor(Color.parseColor("#F1F4F8"))
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)).apply {
                bottomMargin = dp(4, context)
            })

            outer.addView(buildCompactMenuRow(context, SheetIconKind.CHECK_MARK, "#18B368", "#E6F8EE", tr("多选", "Select multiple")) {
                session.dismiss()
                onSelect()
            })

            if (onPrioritize != null) {
                outer.addView(buildCompactMenuRow(context, SheetIconKind.PIN_TOP, "#18B368", "#E6F8EE", tr("优先下载（插队）", "Download Now (Jump Queue)")) {
                    session.dismiss()
                    onPrioritize()
                })
            }

            if (onResumeAll != null && resumableCount > 0) {
                outer.addView(buildCompactMenuRow(context, SheetIconKind.PLAY_TRIANGLE, "#18B368", "#E6F8EE", tr("全部继续 ($resumableCount)", "Resume All ($resumableCount)")) {
                    session.dismiss()
                    onResumeAll()
                })
            }

            if (onPauseAll != null && pausableCount > 0) {
                outer.addView(buildCompactMenuRow(context, SheetIconKind.PAUSE_BARS, "#D97706", "#FEF3C7", tr("全部暂停 ($pausableCount)", "Pause All ($pausableCount)")) {
                    session.dismiss()
                    onPauseAll()
                })
            }

            if (originUrl.isNotBlank()) {
                outer.addView(buildCompactMenuRow(context, SheetIconKind.HOME_TAB, "#18B368", "#E6F8EE", tr("打开来源网页", "Open Source Page")) {
                    session.dismiss()
                    onOpenOrigin()
                })
                outer.addView(buildCompactMenuRow(context, SheetIconKind.BOOKMARKS, "#2563EB", "#DBEAFE", tr("复制来源链接", "Copy Source Link")) {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("FastVideo Source URL", originUrl))
                    Toast.makeText(context, tr("已复制来源链接", "Source link copied"), Toast.LENGTH_SHORT).show()
                    session.dismiss()
                })
            }

            outer.addView(buildCompactMenuRow(context, SheetIconKind.DELETE_TRASH, "#E11D48", "#FFE4E6", tr("删除下载项", "Delete Task"), danger = true) {
                session.push(324) { sub ->
                    buildDeleteDownloadTaskConfirmView(
                        session = sub,
                        taskTitle = taskTitle,
                        onDeleteWithFile = onDeleteWithFile,
                        onRemoveRecordOnly = onRemoveRecordOnly
                    )
                }
            })
            outer
        }
    }

    fun showDeleteDownloadTaskPopover(
        context: Context,
        anchorView: View,
        taskTitle: String,
        onDeleteWithFile: () -> Unit,
        onRemoveRecordOnly: () -> Unit,
        unfinishedCount: Int = 0
    ) {
        openPopoverSession(context, anchorView, initialWidthDp = 324) { session ->
            buildDeleteDownloadTaskConfirmView(
                session = session,
                taskTitle = taskTitle,
                onDeleteWithFile = onDeleteWithFile,
                onRemoveRecordOnly = onRemoveRecordOnly,
                unfinishedCount = unfinishedCount
            )
        }
    }

    private fun buildDeleteDownloadTaskConfirmView(
        session: PopoverSession,
        taskTitle: String,
        onDeleteWithFile: () -> Unit,
        onRemoveRecordOnly: () -> Unit,
        unfinishedCount: Int = 0
    ): View {
        val context = session.context
        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12, context))
        }
        outer.addView(buildPopoverHeader(context, session, title = tr("删除下载项", "Delete Task")))
        outer.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#F1F4F8"))
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)))

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14, context), dp(12, context), dp(14, context), 0)
        }
        body.addView(TextView(context).apply {
            text = tr("要同时删除手机存储中的视频文件吗？\n$taskTitle", "Also delete the local video file from storage?\n$taskTitle")
            setTextColor(Color.parseColor("#334155"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.4f)
        })

        if (unfinishedCount > 0) {
            body.addView(TextView(context).apply {
                text = tr(
                    "含 $unfinishedCount 项未完成的下载。「仅移除记录」也会停止这些任务并清除续传缓存。",
                    "$unfinishedCount unfinished. Removing records also stops these downloads and clears resume data."
                )
                setPadding(0, dp(6, context), 0, 0)
                setTextColor(Color.parseColor("#A8580D"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            })
        }

        body.addView(
            buildPillButton(context, tr("连文件一起删", "Delete Task & File"), bgHex = "#EF4444", textHex = "#FFFFFF") {
                onDeleteWithFile()
                session.dismiss()
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14, context) }
        )
        val secondRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8, context), 0, 0)
        }
        secondRow.addView(
            buildPillButton(context, tr("仅移除记录", "Remove Record Only"), bgHex = "#EEF2F6", textHex = "#334155") {
                onRemoveRecordOnly()
                session.dismiss()
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(8, context) }
        )
        secondRow.addView(
            buildPillButton(context, tr("取消", "Cancel"), bgHex = "#F8FAFC", textHex = "#64748B") {
                session.pop()
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
        body.addView(secondRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        outer.addView(body)
        return outer
    }

    fun showExistingDownloadPopover(
        context: Context,
        anchorView: View?,
        fileName: String,
        onPlayExisting: () -> Unit,
        onRedownload: () -> Unit
    ) {
        openPopoverSession(context, anchorView, initialWidthDp = 332) { session ->
            val outer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dp(12, context))
            }
            outer.addView(buildPopoverHeader(context, session, title = tr("该清晰度已下载", "Already Downloaded")))
            outer.addView(View(context).apply {
                setBackgroundColor(Color.parseColor("#F1F4F8"))
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)))

            val body = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14, context), dp(12, context), dp(14, context), 0)
            }
            body.addView(TextView(context).apply {
                text = tr("本地已存在：\n$fileName\n\n是否直接打开播放，还是重新下载覆盖？", "File already exists:\n$fileName\n\nPlay it directly or download again?")
                setTextColor(Color.parseColor("#334155"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.4f)
            })

            body.addView(
                buildPillButton(context, tr("直接播放", "Play Existing"), bgHex = "#18B368", textHex = "#FFFFFF") {
                    session.dismiss()
                    onPlayExisting()
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14, context) }
            )
            val secondRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8, context), 0, 0)
            }
            secondRow.addView(
                buildPillButton(context, tr("重新下载", "Re-download"), bgHex = "#EEF2F6", textHex = "#334155") {
                    session.dismiss()
                    onRedownload()
                },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(8, context) }
            )
            secondRow.addView(
                buildPillButton(context, tr("取消", "Cancel"), bgHex = "#F8FAFC", textHex = "#64748B") {
                    session.dismiss()
                },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            )
            body.addView(secondRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            outer.addView(body)
            outer
        }
    }

    fun showVideoSortPopover(
        context: Context,
        anchorView: View?,
        selectedField: Int,
        isAscending: Boolean,
        onSelected: (fieldIndex: Int, ascending: Boolean) -> Unit
    ) {
        openPopoverSession(context, anchorView, initialWidthDp = 208, alignToAnchorRight = true) { session ->
            val outer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(4, context), 0, dp(4, context))
            }

            fun addFullBleedHairline() {
                outer.addView(View(context).apply {
                    setBackgroundColor(Color.parseColor("#F1F4F8"))
                }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)))
            }

            fun buildMenuRow(label: String, checked: Boolean, onClick: () -> Unit): LinearLayout {
                return LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(16, context), dp(12, context), dp(15, context), dp(12, context))
                    isClickable = true
                    isFocusable = true
                    addView(TextView(context).apply {
                        text = label
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.2f)
                        typeface = if (checked) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                        setTextColor(Color.parseColor(if (checked) "#18B368" else "#1A1D1F"))
                    }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    if (checked) {
                        addView(ImageView(context).apply {
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.CHECK_MARK, Color.parseColor("#18B368")))
                        }, LinearLayout.LayoutParams(dp(17, context), dp(17, context)))
                    }
                    setOnClickListener {
                        onClick()
                        session.dismiss()
                    }
                }
            }

            val fields = listOf(
                Triple(0, tr("日期", "Date"), false),
                Triple(1, tr("大小", "Size"), false),
                Triple(2, tr("名称", "Name"), true)
            )
            fields.forEachIndexed { idx, (fieldIdx, label, defaultAsc) ->
                if (idx > 0) addFullBleedHairline()
                val isCurField = (selectedField == fieldIdx)
                outer.addView(buildMenuRow(label, checked = isCurField) {
                    val targetAsc = if (isCurField) !isAscending else defaultAsc
                    onSelected(fieldIdx, targetAsc)
                })
            }

            outer.addView(View(context).apply {
                setBackgroundColor(Color.parseColor("#F1F4F8"))
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(6, context)))

            val orderOptions: List<Pair<String, Boolean>> = when (selectedField) {
                0 -> listOf(
                    tr("最新的排最前", "Newest First") to false,
                    tr("最旧的排最前", "Oldest First") to true
                )
                1 -> listOf(
                    tr("最大的排最前", "Largest First") to false,
                    tr("最小的排最前", "Smallest First") to true
                )
                else -> listOf(
                    tr("从 A 到 Z", "A to Z") to true,
                    tr("从 Z 到 A", "Z to A") to false
                )
            }
            orderOptions.forEachIndexed { idx, (label, ascVal) ->
                if (idx > 0) addFullBleedHairline()
                outer.addView(buildMenuRow(label, checked = (isAscending == ascVal)) {
                    onSelected(selectedField, ascVal)
                })
            }

            outer
        }
    }

    fun showRenamePopover(
        context: Context,
        anchorView: View?,
        title: String,
        initialValue: String,
        onSaved: (String) -> Unit
    ) {
        openPopoverSession(context, anchorView, initialWidthDp = 336, initialHasTextInput = true) { session ->
            buildSingleInputView(
                session = session,
                title = title,
                initialValue = initialValue,
                hintText = tr("输入新名称", "Enter new name"),
                confirmLabel = tr("确定", "OK")
            ) { newVal ->
                onSaved(newVal)
                session.dismiss()
            }
        }
    }

    fun showVideoLibraryScopePopover(
        context: Context,
        anchorView: View,
        currentModeProvider: () -> String,
        selectedFolderProvider: () -> String,
        allBucketsProvider: () -> List<VideoFolderBucket>,
        hiddenFoldersProvider: () -> Set<String>,
        onSelectDownloaded: () -> Unit,
        onSelectAllEnabled: () -> Unit,
        onSelectSingleFolder: (VideoFolderBucket) -> Unit,
        onSaveHiddenFolders: (Set<String>) -> Unit
    ) {
        val dm = context.resources.displayMetrics
        openPopoverSession(context, anchorView, initialWidthDp = 344) { session ->
            val mode = currentModeProvider()
            val selectedCanon = selectedFolderProvider()
            val allBuckets = allBucketsProvider()
            val hiddenSet = hiddenFoldersProvider()
            val enabledBuckets = allBuckets.filter { it.canonicalPath !in hiddenSet }

            val outer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dp(10, context))
            }
            outer.addView(buildPopoverHeader(context, session, title = tr("视频显示范围", "Video Scope")))
            outer.addView(View(context).apply {
                setBackgroundColor(Color.parseColor("#F1F4F8"))
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)).apply {
                bottomMargin = dp(8, context)
            })

            val body = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12, context), 0, dp(12, context), 0)
            }

            fun scopeMainOption(
                icon: SheetIconKind,
                iconTint: String,
                iconBg: String,
                title: String,
                subtitle: String,
                selected: Boolean,
                onClick: () -> Unit
            ): LinearLayout {
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(11, context), dp(10, context), dp(11, context), dp(10, context))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor(if (selected) "#F2FBF6" else "#F8FAFC"))
                        cornerRadius = dp(13, context).toFloat()
                        setStroke(
                            dp(if (selected) 2 else 1, context),
                            Color.parseColor(if (selected) "#18B368" else "#EEF2F6")
                        )
                    }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onClick() }
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        topMargin = dp(3, context)
                        bottomMargin = dp(3, context)
                    }
                }
                card.addView(buildIconBadge(context, icon, iconTint, iconBg, sizeDp = 34))
                val textCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10, context), 0, dp(6, context), 0)
                }
                textCol.addView(TextView(context).apply {
                    text = title
                    setTextColor(Color.parseColor(if (selected) "#138A4E" else "#1A1D1F"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = Typeface.DEFAULT_BOLD
                })
                textCol.addView(TextView(context).apply {
                    text = subtitle
                    setTextColor(Color.parseColor("#7A828C"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
                    setPadding(0, dp(1, context), 0, 0)
                })
                card.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                if (selected) {
                    card.addView(
                        ImageView(context).apply {
                            scaleType = ImageView.ScaleType.CENTER
                            setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.CHECK_MARK, Color.parseColor("#18B368")))
                        },
                        LinearLayout.LayoutParams(dp(20, context), dp(20, context))
                    )
                }
                return card
            }

            body.addView(
                scopeMainOption(
                    icon = SheetIconKind.STREAM_MUX,
                    iconTint = "#18B368",
                    iconBg = "#E6F8EE",
                    title = tr("FastVideo 下载", "FastVideo Downloads"),
                    subtitle = tr("仅显示本应用默认下载目录中的视频", "Only videos in FastVideo download folder"),
                    selected = (mode == "downloaded")
                ) {
                    onSelectDownloaded()
                    session.dismiss()
                }
            )

            val allSubText = if (allBuckets.isEmpty()) {
                tr("扫描并汇总设备与外接存储中的视频", "All videos across device & USB storage")
            } else {
                tr("汇总已启用目录（已启用 ${enabledBuckets.size}/${allBuckets.size} 个目录）", "Enabled folders (${enabledBuckets.size}/${allBuckets.size} active)")
            }
            body.addView(
                scopeMainOption(
                    icon = SheetIconKind.FOLDER,
                    iconTint = "#2563EB",
                    iconBg = "#DBEAFE",
                    title = tr("所有视频", "All Videos"),
                    subtitle = allSubText,
                    selected = (mode == "all_enabled")
                ) {
                    onSelectAllEnabled()
                    session.dismiss()
                }
            )

            val folderHeaderRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2, context), dp(10, context), dp(2, context), dp(6, context))
            }
            folderHeaderRow.addView(TextView(context).apply {
                text = tr("按文件夹查看 (${enabledBuckets.size})", "Folders (${enabledBuckets.size})")
                setTextColor(Color.parseColor("#6F767E"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

            val btnManageFolders = TextView(context).apply {
                text = tr("管理/隐藏目录 (${allBuckets.size}) ›", "Manage (${allBuckets.size}) ›")
                setTextColor(Color.parseColor("#18B368"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(9, context), dp(4, context), dp(9, context), dp(4, context))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#E8F8F0"))
                    cornerRadius = dp(11, context).toFloat()
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (allBuckets.isEmpty()) {
                        Toast.makeText(context, tr("暂未扫描到本地视频文件夹", "No video folders found"), Toast.LENGTH_SHORT).show()
                    } else {
                        session.push(356) { sub ->
                            buildManageVideoFoldersView(
                                session = sub,
                                allBuckets = allBuckets,
                                initialHidden = hiddenFoldersProvider(),
                                onApply = { updatedHidden ->
                                    onSaveHiddenFolders(updatedHidden)
                                    sub.dismiss()
                                }
                            )
                        }
                    }
                }
            }
            folderHeaderRow.addView(btnManageFolders)
            body.addView(folderHeaderRow)

            val maxListH = (dm.heightPixels * 0.34f).toInt().coerceAtLeast(dp(140, context))
            val folderScroll = CappedScrollView(context, maxListH)
            val folderCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }

            if (enabledBuckets.isEmpty()) {
                folderCol.addView(TextView(context).apply {
                    text = if (allBuckets.isEmpty()) {
                        tr("设备中暂无视频文件夹", "No video folders on device")
                    } else {
                        tr("全部目录均已隐藏，点击右上角「管理/隐藏目录」勾选恢复", "All folders hidden · Tap Manage above to restore")
                    }
                    setTextColor(Color.parseColor("#8A9099"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
                    gravity = Gravity.CENTER
                    setPadding(dp(12, context), dp(16, context), dp(12, context), dp(14, context))
                })
            } else {
                enabledBuckets.forEach { bucket ->
                    val isSelFolder = (mode == "single_folder" && selectedCanon == bucket.canonicalPath)
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(11, context), dp(8, context), dp(10, context), dp(8, context))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor(if (isSelFolder) "#F2FBF6" else "#F8FAFC"))
                            cornerRadius = dp(11, context).toFloat()
                            setStroke(
                                dp(if (isSelFolder) 2 else 1, context),
                                Color.parseColor(if (isSelFolder) "#18B368" else "#EEF2F6")
                            )
                        }
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            onSelectSingleFolder(bucket)
                            session.dismiss()
                        }
                        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                            topMargin = dp(2, context)
                            bottomMargin = dp(2, context)
                        }
                    }

                    val textCol = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(0, 0, dp(8, context), 0)
                    }
                    textCol.addView(TextView(context).apply {
                        text = bucket.folderName
                        setTextColor(Color.parseColor(if (isSelFolder) "#138A4E" else "#1A1D1F"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.2f)
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    textCol.addView(TextView(context).apply {
                        text = bucket.displayPath
                        setTextColor(Color.parseColor("#7A828C"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.6f)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.MIDDLE
                    })
                    row.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

                    row.addView(TextView(context).apply {
                        text = tr("${bucket.videos.size} 部", "${bucket.videos.size}")
                        setTextColor(Color.parseColor("#18B368"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(0, 0, if (isSelFolder) dp(6, context) else 0, 0)
                    })

                    if (isSelFolder) {
                        row.addView(
                            ImageView(context).apply {
                                scaleType = ImageView.ScaleType.CENTER
                                setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.CHECK_MARK, Color.parseColor("#18B368")))
                            },
                            LinearLayout.LayoutParams(dp(18, context), dp(18, context))
                        )
                    }
                    folderCol.addView(row)
                }
            }

            folderScroll.addView(folderCol, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            body.addView(folderScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            outer.addView(body)
            outer
        }
    }

    private fun buildManageVideoFoldersView(
        session: PopoverSession,
        allBuckets: List<VideoFolderBucket>,
        initialHidden: Set<String>,
        onApply: (Set<String>) -> Unit
    ): View {
        val context = session.context
        val dm = context.resources.displayMetrics
        val workingHidden = LinkedHashSet<String>(initialHidden)

        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12, context))
        }

        val headerView = buildPopoverHeader(
            context = context,
            session = session,
            title = tr("显示/隐藏文件夹", "Show / Hide Folders"),
            badgeText = "${allBuckets.size - workingHidden.size}/${allBuckets.size}"
        )
        outer.addView(headerView)
        outer.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#F1F4F8"))
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)))

        val batchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14, context), dp(8, context), dp(12, context), dp(6, context))
        }
        val tvBatchSummary = TextView(context).apply {
            text = tr("已勾选 ${allBuckets.size - workingHidden.size} 个，隐藏 ${workingHidden.size} 个", "${allBuckets.size - workingHidden.size} shown · ${workingHidden.size} hidden")
            setTextColor(Color.parseColor("#6F767E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        batchRow.addView(tvBatchSummary, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        val rowUpdaters = ArrayList<() -> Unit>(allBuckets.size)
        fun refreshAllStates() {
            val enabledCnt = allBuckets.count { it.canonicalPath !in workingHidden }
            val hiddenCnt = allBuckets.size - enabledCnt
            (headerView.getChildAt(2) as? TextView)?.text = "$enabledCnt/${allBuckets.size}"
            tvBatchSummary.text = tr("已勾选 $enabledCnt 个，隐藏 $hiddenCnt 个", "$enabledCnt shown · $hiddenCnt hidden")
            rowUpdaters.forEach { it.invoke() }
        }

        fun miniBatchBtn(label: String, onClick: () -> Unit): TextView {
            return TextView(context).apply {
                text = label
                setTextColor(Color.parseColor("#475569"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(9, context), dp(4, context), dp(9, context), dp(4, context))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#EEF2F6"))
                    cornerRadius = dp(9, context).toFloat()
                }
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        }

        batchRow.addView(miniBatchBtn(tr("全选", "Show All")) {
            workingHidden.clear()
            refreshAllStates()
        })
        batchRow.addView(miniBatchBtn(tr("全隐藏", "Hide All")) {
            allBuckets.forEach { workingHidden.add(it.canonicalPath) }
            refreshAllStates()
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            leftMargin = dp(6, context)
        })
        outer.addView(batchRow)

        val maxScrollH = (dm.heightPixels * 0.46f).toInt().coerceAtLeast(dp(180, context))
        val listScroll = CappedScrollView(context, maxScrollH)
        val listCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12, context), dp(2, context), dp(12, context), dp(4, context))
        }

        allBuckets.forEach { bucket ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(11, context), dp(9, context), dp(11, context), dp(9, context))
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    topMargin = dp(3, context)
                    bottomMargin = dp(3, context)
                }
            }

            val checkBox = FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(22, context), dp(22, context))
            }
            val checkMarkIv = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER
                setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.CHECK_MARK, Color.WHITE))
            }
            checkBox.addView(checkMarkIv, FrameLayout.LayoutParams(dp(16, context), dp(16, context), Gravity.CENTER))

            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10, context), 0, dp(6, context), 0)
            }
            val tvFolder = TextView(context).apply {
                text = bucket.folderName
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val tvSub = TextView(context).apply {
                text = tr("${bucket.displayPath} · ${bucket.videos.size} 部 (${StoragePaths.formatBytes(bucket.totalBytes)})", "${bucket.displayPath} · ${bucket.videos.size} (${StoragePaths.formatBytes(bucket.totalBytes)})")
                setTextColor(Color.parseColor("#7A828C"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setPadding(0, dp(1, context), 0, 0)
            }
            textCol.addView(tvFolder)
            textCol.addView(tvSub)

            val tvHiddenBadge = TextView(context).apply {
                text = tr("已隐藏", "Hidden")
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(6, context), dp(2, context), dp(6, context), dp(2, context))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#F1F5F9"))
                    cornerRadius = dp(6, context).toFloat()
                }
            }

            row.addView(checkBox)
            row.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(tvHiddenBadge)

            val syncRow: () -> Unit = {
                val enabled = bucket.canonicalPath !in workingHidden
                checkBox.background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (enabled) "#18B368" else "#FFFFFF"))
                    cornerRadius = dp(6, context).toFloat()
                    if (!enabled) {
                        setStroke(dp(2, context), Color.parseColor("#CBD5E1"))
                    }
                }
                checkMarkIv.visibility = if (enabled) View.VISIBLE else View.GONE
                tvFolder.setTextColor(Color.parseColor(if (enabled) "#1A1D1F" else "#94A3B8"))
                tvHiddenBadge.visibility = if (enabled) View.GONE else View.VISIBLE
                row.background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (enabled) "#F8FAFC" else "#F4F6F8"))
                    cornerRadius = dp(11, context).toFloat()
                    setStroke(dp(1, context), Color.parseColor(if (enabled) "#E6ECF2" else "#EEF2F6"))
                }
            }
            rowUpdaters.add(syncRow)
            syncRow()

            row.setOnClickListener {
                if (!workingHidden.add(bucket.canonicalPath)) {
                    workingHidden.remove(bucket.canonicalPath)
                }
                refreshAllStates()
            }
            listCol.addView(row)
        }

        listScroll.addView(listCol, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        outer.addView(listScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val footerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12, context), dp(10, context), dp(12, context), 0)
        }
        val btnCancel = buildPillButton(context, tr("取消", "Cancel"), bgHex = "#F1F3F6", textHex = "#475569") {
            session.pop()
        }
        val btnSave = buildPillButton(context, tr("保存并查看", "Apply"), bgHex = "#18B368", textHex = "#FFFFFF") {
            onApply(workingHidden.toSet())
        }
        footerRow.addView(btnCancel, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            rightMargin = dp(8, context)
        })
        footerRow.addView(btnSave, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        outer.addView(footerRow)
        return outer
    }
}
