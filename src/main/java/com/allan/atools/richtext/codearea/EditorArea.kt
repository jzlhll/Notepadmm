package com.allan.atools.richtext.codearea

import com.allan.atools.FontTheme
import com.allan.atools.UIContext
import com.allan.atools.tools.modulenotepad.Highlight
import com.allan.atools.tools.modulenotepad.bottom.BottomSearchBtnsMgr
import com.allan.atools.tools.modulenotepad.session.EditorSessionManager
import com.allan.atools.tools.modulenotepad.session.SaveResult
import com.allan.atools.tools.modulenotepad.manager.AllEditorsManager
import com.allan.atools.ui.JfoenixDialogUtils
import com.allan.atools.utils.Locales
import com.allan.atools.utils.Log
import com.allan.baseparty.Action
import com.allan.baseparty.memory.RefWatcher
import com.allan.uilibs.richtexts.CodeArea
import javafx.animation.PauseTransition
import javafx.beans.property.ReadOnlyBooleanProperty
import javafx.beans.property.SimpleBooleanProperty
import javafx.beans.value.ChangeListener
import javafx.beans.value.ObservableValue
import javafx.scene.control.Tab
import javafx.scene.control.TextInputControl
import javafx.scene.web.WebView
import javafx.scene.input.KeyCode
import javafx.scene.input.KeyEvent
import javafx.scene.input.MouseButton
import javafx.scene.input.InputMethodEvent
import javafx.scene.input.MouseEvent
import javafx.scene.layout.Region
import javafx.util.Duration
import java.io.File

class EditorArea @JvmOverloads constructor(
    sourceFile: File?,
    tab: Tab?,
    text: String,
    documentState: EditorDocumentState? = null
) :
    CodeArea(text, true) {

    val editor: EditorAreaMgr
    var largeLog: com.allan.atools.tools.modulenotepad.log.LargeLogController? = null
    val bottomSearchBtnsMgr: BottomSearchBtnsMgr
    val fontThemeChanged: ChangeListener<Number>
    val multiSelections: EditorAreaMultiSelectionsMgr
    val markdownTableDocumentState = MarkdownTableDocumentState()
    val viewPosition: EditorViewPosition
    private var followZoomCaretRequested = false
    private var taskPointerDown = false
    private val lineNumberBackground = Region().apply {
        styleClass.add("editor-line-number-background")
        isManaged = false
        isMouseTransparent = true
    }
    val documentLayout = MarkdownDocumentLayout(this)
    private val paragraphWrapping = MarkdownParagraphWrapSupport(this)
    val markdownPresentation = MarkdownPresentation(this)
    val markdownSyntax = MarkdownSyntaxPresentation(this)
    val markdownImageActions = MarkdownImageActions(this)
    val markdownCommands: MarkdownCommandRunner
    val markdownEditing: MarkdownEditingActions
    val markdownAttachments by lazy { MarkdownAttachments(this) }
    val markdownClipboard by lazy { MarkdownClipboard(this) }
    val markdownCodeActions by lazy { MarkdownCodeActions(this) }
    private val afterMarkdownComposition = ArrayDeque<Runnable>()
    var markdownComposing = false
        private set
    var markdownPreviewEnabled = true
        private set

    fun runAfterMarkdownComposition(action: Runnable) {
        if (markdownComposing) afterMarkdownComposition.add(action) else action.run()
    }

    /** 按已有文本段精确比较，避免段落缓存未命中时复制超长行；文本段与样式片段独立。 */
    fun matchesSavedText(savedText: String): Boolean {
        if (length != savedText.length) return false
        var offset = 0
        for ((index, paragraph) in paragraphs.withIndex()) {
            if (index > 0) {
                if (savedText[offset] != '\n') return false
                offset++
            }
            for (segment in paragraph.segments) {
                if (!savedText.regionMatches(offset, segment, 0, segment.length)) return false
                offset += segment.length
            }
        }
        return offset == savedText.length
    }

    /** 格式化等整篇编辑保留保存基线，并作为一次独立操作进入撤销历史。 */
    fun replaceDocumentText(value: String) {
        if (editor.isDestroyed() || !isEditable || isDisabled || markdownComposing || text == value) return
        val previousAnchor = anchor
        val previousCaret = caretPosition
        undoManager.preventMerge()
        try {
            replaceText(value)
            selectRange(Math.min(previousAnchor, length), Math.min(previousCaret, length))
        } finally {
            undoManager.preventMerge()
        }
    }

    fun reloadWithEncoding(encoding: String) {
        if (editor.isDestroyed() || isDisabled) return
        val source = editor.sourceFile ?: return
        if (!source.isFile) return
        val reload = Runnable {
            if (!editor.isDestroyed() && !isDisabled && editor.sourceFile == source) {
                AllEditorsManager.Instance
                    .reOpenCurrentFile(editor.tab, source, encoding)
            }
        }
        if (!editor.documentState.isDirty) {
            reload.run()
            return
        }
        JfoenixDialogUtils.confirm(
            Locales.ALERT(), Locales.str("confirmReloadUnsaved"), 0, 0,
            JfoenixDialogUtils.DialogActionInfo(
                JfoenixDialogUtils.ConfirmMode.Accept, Locales.str("save")
            ) {
                editor.save().whenComplete { result, error ->
                    javafx.application.Platform.runLater {
                        if (!editor.isDestroyed()) {
                            if (error != null) {
                                JfoenixDialogUtils.alert(
                                    Locales.ALERT(), Locales.str("saveFileFailed"))
                            } else if (result == SaveResult.SUCCESS_CLEAN
                                && !editor.documentState.isDirty) reload.run()
                        }
                    }
                }
            },
            JfoenixDialogUtils.DialogActionInfo(
                JfoenixDialogUtils.ConfirmMode.Extra, Locales.str("notSave"), reload::run),
            JfoenixDialogUtils.DialogActionInfo(
                JfoenixDialogUtils.ConfirmMode.Cancel, null, null)
        )
    }

    fun toggleMarkdownPreview() {
        val top = if (visibleParagraphs.isEmpty()) -1 else firstVisibleParToAllParIndex()
        markdownPreviewEnabled = !markdownPreviewEnabled
        if (!markdownPreviewEnabled) markdownPresentation.clear()
        else markdownPresentation.snapshot?.let { if (it.text == text) markdownPresentation.apply(it) }
        (editor as EditorAreaMgrCode).refreshMarkdownPresentation()
        UIContext.context().refreshCurrentDocumentInfo()
        if (top >= 0) javafx.application.Platform.runLater {
            if (!editor.isDestroyed() && top < paragraphs.size) showParagraphAtTop(top)
        }
    }

    companion object {
        private val startupInputReady = SimpleBooleanProperty(false)

        /** 主窗口首次显示后开始计时，所有标签共用这三秒的输入保护。 */
        @JvmStatic
        fun enableEditingAfterStartupDelay() {
            PauseTransition(Duration.seconds(3.0)).apply {
                setOnFinished { startupInputReady.set(true) }
                play()
            }
        }

        @JvmStatic
        private val TAG = "EditorAreaImpl"

        @JvmField
        val DEBUG_EDITOR = true && UIContext.DEBUG

    }

    fun bindEditability(documentReadOnly: ReadOnlyBooleanProperty) {
        editableProperty().bind(startupInputReady.and(documentReadOnly.not()).and(disabledProperty().not()))
    }

    private fun createEditorAreaMgr(
        area: EditorArea,
        sourceFile: File?,
        tab: Tab?,
        documentState: EditorDocumentState?
    ): EditorAreaMgr {
        return EditorAreaMgrCode(area, sourceFile, tab, documentState)
    }

    init {
        styleClass.add("editor-area")
        children.add(0, lineNumberBackground)
        editor = createEditorAreaMgr(this, sourceFile, tab, documentState)
        markdownCommands = MarkdownCommandRunner(this)
        markdownEditing = MarkdownEditingActions(this)
        multiSelections = EditorAreaMultiSelectionsMgr(this)
        bottomSearchBtnsMgr = BottomSearchBtnsMgr(this)
        Highlight.initGenericAreaFont(this)
        //Editor的Fontsize不是那样来的。所以不用。设置fontSize监听
        fontThemeChanged =
            ChangeListener { _: ObservableValue<out Number>?, oldValue: Number, _: Number? ->
                val newfm = FontTheme.styleClassName()
                val fm = FontTheme.styleClassName(oldValue.toInt())
                Log.d(TAG, "update font theme : old is : $fm, newOne: $newfm")
                Highlight.updateGenericAreaFont(this, newfm, fm)
            }
        UIContext.getFontThemeProperty().addListener(fontThemeChanged)

        //setUseInitialStyleForInsertion(false);
        Highlight.jumpToHead(this)
        viewPosition = EditorViewPosition(this)
        markdownSyntax.install()

        addEventFilter(MouseEvent.MOUSE_PRESSED) { event ->
            if (event.button != MouseButton.PRIMARY) return@addEventFilter
            var node = event.target as? javafx.scene.Node
            var task = false
            while (node != null && node !== this) {
                if (CodeArea.MARKDOWN_TASK_RENDERED_CLASS in node.styleClass && "markdown-task-example" !in node.styleClass) { task = true; break }
                node = node.parent
            }
            taskPointerDown = task && isEditable && !markdownComposing && markdownPreviewEnabled
                && !editor.isRealtimeProcessingLimitReached && !event.isShortcutDown && !event.isAltDown && !event.isShiftDown
            // 复选框点击不交给文本拖选行为，保留点击前的光标和选区。
            if (taskPointerDown) event.consume()
        }
        addEventFilter(MouseEvent.MOUSE_RELEASED) { event ->
            if (event.button == MouseButton.PRIMARY && taskPointerDown) {
                taskPointerDown = false
                event.consume()
            }
        }
        addEventFilter(MouseEvent.MOUSE_CLICKED) { event ->
            var target = event.target as? javafx.scene.Node
            while (target != null && target !== this) {
                if ("markdown-embedded-graphic" in target.styleClass) return@addEventFilter
                target = target.parent
            }
            if (event.target !is TextInputControl && event.button == MouseButton.PRIMARY && !event.isShortcutDown
                && !event.isAltDown && !event.isShiftDown
                && event.clickCount == 1 && event.isStillSincePress && markdownEditing.toggleTask(event)) {
                event.consume()
                return@addEventFilter
            }
            if (event.target is TextInputControl || !MarkdownEditorSupport.supportsMarkdown(this) || event.button != MouseButton.PRIMARY
                || !event.isShortcutDown || event.isAltDown || event.isShiftDown
                || event.clickCount != 1 || !event.isStillSincePress
            ) {
                return@addEventFilter
            }
            val position = hit(event.x, event.y).characterIndex
            if (position.isPresent && getStyleOfChar(position.asInt).contains("markdown-link")) {
                event.consume()
                (editor as EditorAreaMgrCode).openMarkdownLinkAt(position.asInt)
            }
        }

        addEventFilter(MouseEvent.MOUSE_PRESSED) {
            bottomSearchBtnsMgr.cancelPendingSearchJump()
        }
        focusedProperty().addListener { _, _, focused ->
            if (focused) bottomSearchBtnsMgr.cancelPendingSearchJump()
        }
        caretPositionProperty().addListener { _, _, _ ->
            if (isFocused) bottomSearchBtnsMgr.cancelPendingSearchJump()
        }
        addEventFilter(InputMethodEvent.INPUT_METHOD_TEXT_CHANGED) {
            if (!startupInputReady.get()) {
                it.consume()
                return@addEventFilter
            }
            markdownComposing = it.composed.isNotEmpty()
            if (!markdownComposing) javafx.application.Platform.runLater {
                if (!markdownComposing) while (afterMarkdownComposition.isNotEmpty()) afterMarkdownComposition.removeFirst().run()
            }
            bottomSearchBtnsMgr.cancelPendingSearchJump()
            markdownSyntax.requestRefresh()
        }

        addEventFilter(KeyEvent.KEY_PRESSED) { event ->
            bottomSearchBtnsMgr.cancelPendingSearchJump()
            if (event.target is TextInputControl || event.target is WebView) return@addEventFilter
            if (markdownComposing) return@addEventFilter
            if (markdownEditing.handleKey(event)) {
                event.consume()
                return@addEventFilter
            }
            if (!isEditable) return@addEventFilter
            if (event.isAltDown && !event.isControlDown && !event.isMetaDown && !event.isShiftDown
                && (event.code == KeyCode.UP || event.code == KeyCode.DOWN)
            ) {
                event.consume()
                moveSelectedLines(event.code == KeyCode.UP)
                return@addEventFilter
            }

        }

        addEventFilter(javafx.scene.input.DragEvent.DRAG_OVER) { event ->
            if (isEditable && MarkdownEditorSupport.supportsMarkdown(this) && event.dragboard.hasFiles()
                && event.dragboard.files.all(MarkdownAttachments::isImage)) {
                event.acceptTransferModes(javafx.scene.input.TransferMode.COPY)
                event.consume()
            }
        }
        addEventFilter(javafx.scene.input.DragEvent.DRAG_DROPPED) { event ->
            if (isEditable && MarkdownEditorSupport.supportsMarkdown(this) && event.dragboard.hasFiles()
                && event.dragboard.files.all(MarkdownAttachments::isImage)) {
                markdownAttachments.importFiles(event.dragboard.files)
                event.isDropCompleted = true
                event.consume()
            }
        }

        RefWatcher.watchs(this, editor.sourceFile?.path.orEmpty())
        EditorSessionManager.getInstance().track(this)
    }

    override fun copy() {
        MarkdownClipboard.cancelPendingCopy()
        super.copy()
    }

    override fun paste() {
        if (!isEditable || markdownComposing) return
        if (!MarkdownEditorSupport.supportsMarkdown(this) || !markdownClipboard.paste()) super.paste()
    }

    override fun requestFollowCaret() {
        followZoomCaretRequested = true
        super.requestFollowCaret()
    }

    /** 布局脉冲结束后识别新挂载的 Markdown 段落，调整仅安排到下一轮布局。 */
    fun refreshMarkdownParagraphWrapping() {
        paragraphWrapping.refresh(MarkdownEditorSupport.supportsMarkdown(this) && !editor.isRealtimeProcessingLimitReached)
    }

    override fun layoutChildren() {
        if (documentLayout.refresh()) {
            // 留白计算发生在 CSS 阶段之后，段落内联样式须先应用再测量正文。
            applyCss()
        }
        val followZoomCaret = followZoomCaretRequested
        followZoomCaretRequested = false
        val wrapMarkdown = MarkdownEditorSupport.supportsMarkdown(this) && !editor.isRealtimeProcessingLimitReached
        paragraphWrapping.refresh(wrapMarkdown, collect = false)
        super.layoutChildren()
        // 将行号底色铺满编辑区高度，正文上下留白仍由编辑器 padding 控制。
        val lineNumberWidth = documentLayout.lineNumberWidth()
        lineNumberBackground.resizeRelocate(insets.left, 0.0, lineNumberWidth, height)
        // 等原有光标跟随完成布局，再处理缩放视口的横向裁剪。
        if (followZoomCaret) {
            (parent as? EditorZoomViewport)?.followCaret()
        }
    }

    private fun moveSelectedLines(up: Boolean) {
        val contentText = text
        val range = selectedLineRange(contentText)
        val blockStart = range.first
        val blockEnd = range.second
        val block = contentText.substring(blockStart, blockEnd)
        val selectionStartOffset = selection.start - blockStart
        val selectionEnd = if (selection.end < blockEnd) selection.end else blockEnd
        val selectionEndOffset = selectionEnd - blockStart
        val hadSelection = selection.length > 0
        val newStart: Int
        if (up) {
            if (blockStart == 0) return
            val previousStart = contentText.lastIndexOf('\n', blockStart - 2) + 1
            val previous = contentText.substring(previousStart, blockStart - 1)
            replaceText(previousStart, blockEnd, block + "\n" + previous)
            newStart = previousStart
        } else {
            if (blockEnd == contentText.length) return
            val nextStart = blockEnd + 1
            val nextLineEnd = contentText.indexOf('\n', nextStart)
            val nextEnd = if (nextLineEnd < 0) contentText.length else nextLineEnd
            val next = contentText.substring(nextStart, nextEnd)
            replaceText(blockStart, nextEnd, next + "\n" + block)
            newStart = blockStart + next.length + 1
        }
        if (hadSelection) {
            selectRange(newStart + selectionStartOffset, newStart + selectionEndOffset)
        } else {
            moveTo(newStart + selectionStartOffset)
        }
    }

    private fun selectedLineRange(text: String): Pair<Int, Int> {
        val start = selection.start
        val end = selection.end
        val effectiveEnd = if (end > start && text[end - 1] == '\n') end - 1 else end
        val lineStart = text.lastIndexOf('\n', start - 1) + 1
        val nextLineEnd = text.indexOf('\n', effectiveEnd)
        val lineEnd = if (nextLineEnd < 0) text.length else nextLineEnd
        return lineStart to lineEnd
    }

    fun destroy() {
        (parent as? EditorZoomViewport)?.clearEmojiRendering()
        contextMenu?.hide()
        contextMenu = null
        largeLog?.close()
        largeLog = null
//        try {
//            CaretNode node = (CaretNode) ReflectionUtils.getPrivateField(getCaretSelectionBind(), "delegateCaret");
//            node.dispose();
//        } catch (NoSuchFieldException | IllegalAccessException e) {
//            e.printStackTrace();
//        }
        markdownClipboard.destroy()
        markdownCommands.destroy()
        viewPosition.destroy()
        markdownSyntax.destroy()
        paragraphWrapping.clear()
        markdownPresentation.destroy()
        markdownImageActions.destroy()
        dispose()
        // RichTextFX.dispose() 不清空撤销历史，需单独释放。
        undoManager.forgetHistory()
        UIContext.getFontThemeProperty().removeListener(fontThemeChanged)
        multiSelections.destroy()
        editor.destroy()
        while (afterMarkdownComposition.isNotEmpty()) afterMarkdownComposition.removeFirst().run()
        bottomSearchBtnsMgr.destroy()
    }
}
