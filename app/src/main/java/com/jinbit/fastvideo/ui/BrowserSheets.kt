package com.jinbit.fastvideo.ui

import android.content.Context
import android.view.View
import com.jinbit.fastvideo.model.BookmarkItem
import com.jinbit.fastvideo.model.VideoFolderBucket
import com.jinbit.fastvideo.net.AppUpdater

/**
 * Unified public entry-point facade for FastVideo's popovers and sheets, delegating by domain:
 * - [PopoverHost]: multi-page popover navigation stack, shared UI rows, and vector icons
 * - [SettingsAndAboutSheets]: browser 3-dots menu, Settings Center, About & auto-update dialogs
 * - [BookmarkSheets]: tabs switcher and bookmark manager / reorder / quick actions
 * - [MediaActionSheets]: video library scope/sort, download task actions, and file confirmations
 */
object BrowserSheets {

    data class TabUiEntry(
        val id: Int,
        val title: String,
        val url: String,
        val isHome: Boolean,
        val isActive: Boolean,
        val sniffCount: Int
    )

    fun bookmarkBadgeHex(url: String): String =
        PopoverHost.bookmarkBadgeHex(url)

    fun showTabsSheet(
        context: Context,
        anchorView: View,
        entriesProvider: () -> List<TabUiEntry>,
        onSelectTab: (Int) -> Unit,
        onCloseTab: (Int) -> Boolean,
        onCloseOtherTabs: () -> Unit,
        onNewTab: () -> Unit
    ) = BookmarkSheets.showTabsSheet(
        context, anchorView, entriesProvider, onSelectTab, onCloseTab, onCloseOtherTabs, onNewTab
    )

    fun showBrowserMenuSheet(
        context: Context,
        anchorView: View,
        sniffCount: Int,
        sniffSubtitle: String,
        isWebPageActive: Boolean,
        isDesktopSite: Boolean,
        onDesktopSiteToggled: (Boolean) -> Unit,
        onOpenSniffSheet: () -> Unit,
        onOpenUrl: (String) -> Unit,
        onBookmarksChanged: () -> Unit,
        onAdBlockToggled: (Boolean) -> Unit,
        onClearWebCache: () -> Unit,
        onClearWebCacheQuietly: () -> Unit,
        onLanguageChanged: () -> Unit = {},
        onOpenAboutUrl: (String) -> Unit = onOpenUrl
    ) = SettingsAndAboutSheets.showBrowserMenuSheet(
        context, anchorView, sniffCount, sniffSubtitle,
        isWebPageActive, isDesktopSite, onDesktopSiteToggled,
        onOpenSniffSheet, onOpenUrl, onBookmarksChanged, onAdBlockToggled, onClearWebCache,
        onClearWebCacheQuietly, onLanguageChanged, onOpenAboutUrl
    )

    fun showSettingsPage(
        context: Context,
        onAdBlockChanged: (Boolean) -> Unit,
        onClearWebCacheQuietly: () -> Unit,
        onLanguageChanged: () -> Unit = {},
        onOpenUrl: (String) -> Unit = {}
    ) = SettingsAndAboutSheets.showSettingsPage(
        context, onAdBlockChanged, onClearWebCacheQuietly, onLanguageChanged, onOpenUrl
    )

    fun showAboutPopover(
        context: Context,
        anchorView: View?,
        onOpenUrl: (String) -> Unit
    ) = SettingsAndAboutSheets.showAboutPopover(context, anchorView, onOpenUrl)

    fun showUpdatePromptPopover(
        context: Context,
        info: AppUpdater.ReleaseInfo,
        onOpenUrl: (String) -> Unit
    ) = SettingsAndAboutSheets.showUpdatePromptPopover(context, info, onOpenUrl)

    fun showBookmarkManagerSheet(
        context: Context,
        anchorView: View,
        onOpenUrl: (String) -> Unit,
        onBookmarksChanged: () -> Unit
    ) = BookmarkSheets.showBookmarkManagerSheet(context, anchorView, onOpenUrl, onBookmarksChanged)

    fun showEditBookmarkDialog(
        context: Context,
        anchorView: View,
        initial: BookmarkItem?,
        dialogTitle: String = if (initial == null) tr("添加书签", "Add Bookmark") else tr("编辑书签", "Edit Bookmark"),
        defaultTitle: String = initial?.title.orEmpty(),
        defaultUrl: String = initial?.url.orEmpty(),
        onRemove: (() -> Unit)? = null,
        onSaved: (BookmarkItem) -> Unit
    ) = BookmarkSheets.showEditBookmarkDialog(
        context, anchorView, initial, dialogTitle, defaultTitle, defaultUrl, onRemove, onSaved
    )

    fun showBookmarkQuickActionsPopover(
        context: Context,
        anchorView: View,
        items: List<BookmarkItem>,
        idx: Int,
        onOpenUrl: (String) -> Unit,
        onBookmarksChanged: () -> Unit
    ) = BookmarkSheets.showBookmarkQuickActionsPopover(
        context, anchorView, items, idx, onOpenUrl, onBookmarksChanged
    )

    fun showThreadPickerPopover(context: Context, anchorView: View) =
        MediaActionSheets.showThreadPickerPopover(context, anchorView)

    fun showSingleChoicePopover(
        context: Context,
        anchorView: View?,
        title: String,
        options: List<String>,
        selectedIndex: Int,
        widthDp: Int = 296,
        onSelected: (Int) -> Unit
    ) = MediaActionSheets.showSingleChoicePopover(
        context, anchorView, title, options, selectedIndex, widthDp, onSelected
    )

    fun showVideoItemActionsPopover(
        context: Context,
        anchorView: View,
        videoName: String,
        fileDisplayName: String,
        fileSizeLabel: String,
        onPlay: () -> Unit,
        onRename: (String) -> Unit,
        onDelete: () -> Unit
    ) = MediaActionSheets.showVideoItemActionsPopover(
        context, anchorView, videoName, fileDisplayName, fileSizeLabel, onPlay, onRename, onDelete
    )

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
    ) = MediaActionSheets.showDownloadTaskActionsPopover(
        context, anchorView, taskTitle, originUrl, onSelect, onOpenOrigin,
        onPrioritize, resumableCount, onResumeAll, pausableCount, onPauseAll,
        onDeleteWithFile, onRemoveRecordOnly
    )

    fun showDeleteDownloadTaskPopover(
        context: Context,
        anchorView: View,
        taskTitle: String,
        onDeleteWithFile: () -> Unit,
        onRemoveRecordOnly: () -> Unit,
        unfinishedCount: Int = 0
    ) = MediaActionSheets.showDeleteDownloadTaskPopover(
        context, anchorView, taskTitle, onDeleteWithFile, onRemoveRecordOnly, unfinishedCount
    )

    fun showExistingDownloadPopover(
        context: Context,
        anchorView: View?,
        fileName: String,
        onPlayExisting: () -> Unit,
        onRedownload: () -> Unit
    ) = MediaActionSheets.showExistingDownloadPopover(
        context, anchorView, fileName, onPlayExisting, onRedownload
    )

    fun showVideoSortPopover(
        context: Context,
        anchorView: View?,
        selectedField: Int,
        isAscending: Boolean,
        onSelected: (fieldIndex: Int, ascending: Boolean) -> Unit
    ) = MediaActionSheets.showVideoSortPopover(
        context, anchorView, selectedField, isAscending, onSelected
    )

    fun showRenamePopover(
        context: Context,
        anchorView: View?,
        title: String,
        initialValue: String,
        onSaved: (String) -> Unit
    ) = MediaActionSheets.showRenamePopover(
        context, anchorView, title, initialValue, onSaved
    )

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
    ) = MediaActionSheets.showVideoLibraryScopePopover(
        context, anchorView, currentModeProvider, selectedFolderProvider,
        allBucketsProvider, hiddenFoldersProvider, onSelectDownloaded,
        onSelectAllEnabled, onSelectSingleFolder, onSaveHiddenFolders
    )
}
