package com.allan.atools.tools.modulenotepad.manager

import com.allan.atools.richtext.codearea.MarkdownAttachments
import com.allan.atools.richtext.codearea.MarkdownClipboard
import com.allan.atools.richtext.codearea.MarkdownInlineFormatting
import com.allan.atools.richtext.codearea.MarkdownLinkEditing
import com.allan.atools.richtext.codearea.MarkdownShortcuts
import com.allan.atools.richtext.codearea.MarkdownTableDocumentState
import com.allan.atools.richtext.codearea.MarkdownTableParser
import com.allan.atools.richtext.codearea.keywordhelper.MarkdownInlineSnapshot
import com.allan.atools.ui.SnackbarUtils
import com.allan.atools.utils.Locales
import javafx.application.Platform
import javafx.beans.InvalidationListener
import javafx.event.EventHandler
import javafx.geometry.Insets
import javafx.scene.Node
import javafx.scene.control.ScrollBar
import javafx.scene.input.Clipboard
import javafx.scene.input.InputMethodEvent
import javafx.scene.input.KeyCode
import javafx.scene.input.KeyEvent
import javafx.scene.input.MouseEvent
import javafx.scene.input.ScrollEvent
import javafx.scene.layout.Pane
import javafx.scene.layout.StackPane
import java.util.function.Consumer

/** 处理单元格输入、焦点恢复、结构编辑与撤销，不持有布局调度器。 */
class MarkdownTableEditing(private val state: MarkdownTablePreviewState) {
    private var sizingInput = false

    companion object {
        fun isDescendant(target: Any?, ancestor: Node): Boolean {
            var node = target as? Node
            while (node != null) { if (node === ancestor) return true; node = node.parent }
            return false
        }
        private fun isDescendantOfType(target: Any?, type: Class<out Node>): Boolean {
            var node = target as? Node
            while (node != null) { if (type.isInstance(node)) return true; node = node.parent }
            return false
        }
    }
    val cancelCellEditorFocusRestore = EventHandler<MouseEvent> { event -> with(state) {
        if (activeTable != null && !isDescendant(event.target, cellEditor)) {
            cellEditorFocusPending = false
            // 用户主动点击优先于行重建和单元格激活时排队的焦点请求。
            cellActivationRevision++
            if (pendingInput.hasInput) {
                // 已经输入的文字仍属于原来的目标格，回放完成后不再抢回焦点。
                pendingInput.finishAfterReplay { endCellEditing(false) }
            } else if (structurePending) {
                structurePending = false
                endCellEditing(false)
                resumePendingUndo()
            }
        }
    } }

    fun configureCellEditor(): Unit = with(state) {
        cellEditor.styleClass.add("markdown-table-cell-editor")
        cellEditor.isWrapText = true
        cellEditor.prefRowCount = 1
        cellEditor.setMinSize(0.0, 0.0)
        cellEditor.textProperty().addListener { _, _, value -> writeActiveCell(value) }
        cellEditor.addEventFilter(InputMethodEvent.INPUT_METHOD_TEXT_CHANGED) { event ->
            val area = currentArea
            val revision = ++inputMethodRevision
            handlingInputMethod = true
            composingText = event.composed.isNotEmpty()
            Platform.runLater {
                if (destroyed || currentArea !== area || revision != inputMethodRevision) return@runLater
                handlingInputMethod = false
                if (composingText) { pendingInput.resume(); return@runLater }
                committingInputMethod = true
                try { writeActiveCell(cellEditor.text) } finally { committingInputMethod = false }
                if (layoutPending || layoutJobs.isNotEmpty() || presentationJobs.isNotEmpty()) rendering.layoutTimer.start()
                val action = afterComposition
                if (action != null) { afterComposition = null; action.run() }
                pendingInput.resume()
            }
        }
        cellEditor.caretPositionProperty().addListener(InvalidationListener { menus.hideCellMenu() })
        cellEditor.selectionProperty().addListener(InvalidationListener { menus.hideCellMenu() })
        cellEditor.addEventFilter(KeyEvent.KEY_PRESSED, ::onCellKeyPressed)
        cellEditor.addEventFilter(KeyEvent.KEY_TYPED) { event ->
            if (!composingText && !handlingInputMethod && structurePending) event.consume()
        }
        cellEditor.addEventFilter(ScrollEvent.SCROLL) { event ->
            val area = currentArea
            if (area != null && Math.abs(event.deltaY) > Math.abs(event.deltaX) && !event.isShiftDown) { area.scrollYBy(-event.deltaY); event.consume() }
        }
        cellEditor.contextMenu = null
        cellEditor.setOnContextMenuRequested { event ->
            val table = activeTable
            if (table != null && activeRow >= 0 && activeColumn >= 0) {
                menus.showCellMenu(table, activeRow, activeColumn, event.screenX, event.screenY)
                event.consume()
            }
        }
        cellEditor.sceneProperty().addListener { _, previous, scene ->
            // 正文替换会回收虚拟段落，暂时脱离场景不代表用户结束格内编辑。
            if (previous != null && previous.focusOwner === cellEditor && activeTable != null) cellEditorFocusPending = true
            if (scene != null) {
                if (cellEditorFocusScene !== scene) {
                    cellEditorFocusScene?.removeEventFilter(MouseEvent.MOUSE_PRESSED, cancelCellEditorFocusRestore)
                    cellEditorFocusScene = scene
                    scene.addEventFilter(MouseEvent.MOUSE_PRESSED, cancelCellEditorFocusRestore)
                }
                scheduleCellEditorFocusRestore()
            }
        }
        cellEditor.focusedProperty().addListener { _, _, focused ->
            if (focused) cellEditorFocusPending = false else {
                if (activeTable != null && (movingCellEditor || writingCell || writingRow != null || cellEditor.scene == null)) cellEditorFocusPending = true
                val activation = cellActivationRevision
                Platform.runLater {
                    if (activation != cellActivationRevision) return@runLater
                    restoreCellEditorFocus()
                    if (currentArea?.isFocused == true && !cellEditor.isFocused && !cellEditorFocusPending && !structurePending && !pendingInput.leaving) endCellEditing(false)
                    menus.updateToolbar()
                }
            }
        }
    }

    fun activateCell(table: PreviewTable, row: Int, column: Int, atEnd: Boolean = false,
                     afterActivation: (() -> Unit)? = null): Unit = with(state) {
        if (structurePending || deferWhileComposing { activateCell(table, row, column, atEnd, afterActivation) }) return
        val latest = session.latestTable(table)
        if (latest !== table) { if (latest != null) activateCell(latest, row, column, atEnd, afterActivation); return }
        val layout = layouts[table.id()]
        val cells = layout?.cells
        if (!table.valid() || searchPresentation.mode(table) != MarkdownTableDocumentState.Mode.TABLE || layout == null || cells == null
            || row !in cells.indices || column !in layout.widths.indices) return
        val area = currentArea!!
        menus.hideCellMenu()
        val previousTable = activeTable
        val previousRow = activeRow
        val sameCell = previousTable === table && activeRow == row && activeColumn == column
        if (!sameCell) {
            area.undoManager.preventMerge()
            finishInputSizing()
            activeTable = table
            activeRow = row
            activeColumn = column
            updatingCellEditor = true
            cellEditor.text = MarkdownTableCellText.decode(table.rows()[row].cells()[column].source())
            updatingCellEditor = false
            cellEditor.positionCaret(if (atEnd) cellEditor.length else 0)
        }
        cellEditor.isEditable = area.isEditable && !structurePending
        if (previousTable != null && (previousTable !== table || previousRow != row)) updateRowHeight(previousTable, previousRow)
        updateActiveCellLayout()
        if (pendingInput.leaving) return
        area.showParagraphInViewport(table.rows()[row].line())
        var left = 0.0
        for (index in 0 until column) left += layout.widths[index]
        val right = left + layout.widths[column]
        var offset = table.horizontalOffset()
        if (left < offset) offset = left else if (right > offset + layout.viewportWidth) offset = right - layout.viewportWidth
        offset = Math.max(0.0, Math.min(offset, Math.max(0.0, layout.totalWidth - layout.viewportWidth)))
        table.setHorizontalOffset(offset)
        layout.applyOffset(offset)
        val activation = ++cellActivationRevision
        val version = area.editor.contentVersion
        Platform.runLater {
            val active = activeTable
            if (!destroyed && currentArea === area && version == area.editor.contentVersion && !composingText && !handlingInputMethod
                && activation == cellActivationRevision && active?.id() == table.id() && activeRow == row && activeColumn == column) {
                area.applyCss()
                area.layout()
                rendering.refreshRowGraphics(active, row)
                cellEditor.requestFocus()
                afterActivation?.invoke()
            }
        }
        menus.updateToolbar()
    }

    fun reparentCellEditor(target: StackPane): Unit = with(state) {
        if (cellEditor.parent === target) return
        cellEditorFocusPending = cellEditorFocusPending || cellEditor.isFocused
        movingCellEditor = true
        try {
            (cellEditor.parent as? Pane)?.children?.remove(cellEditor)
            target.children.setAll(cellEditor)
            cellEditor.setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE)
            StackPane.setMargin(cellEditor, Insets(-10.0, -13.0, -10.0, -13.0))
            cellEditor.applyCss()
            // 禁用视口缓存，避免滚动到小数坐标时文字插值发虚。
            cellEditor.lookup(".scroll-pane > .viewport")?.isCache = false
        } finally { movingCellEditor = false }
        scheduleCellEditorFocusRestore()
    }
    private fun scheduleCellEditorFocusRestore(): Unit = with(state) {
        if (!cellEditorFocusPending) return
        val activation = cellActivationRevision
        Platform.runLater { if (activation == cellActivationRevision) restoreCellEditorFocus() }
    }
    private fun restoreCellEditorFocus(): Unit = with(state) {
        if (pendingInput.leaving || !cellEditorFocusPending || movingCellEditor || destroyed || currentArea == null || activeTable == null) return
        val scene = cellEditor.scene ?: return
        if (scene !== currentArea!!.scene) return
        // 节点暂时脱离场景时焦点可能转给任意控件，不能据此判断用户已离开。
        cellEditorFocusPending = false
        cellEditor.requestFocus()
    }

    fun endCellEditing(focusDocument: Boolean): Unit = with(state) {
        if (currentArea != null && deferWhileComposing { endCellEditing(focusDocument) }) return
        menus.hideCellMenu()
        pendingInput.clear()
        cellActivationRevision++
        cellEditorFocusPending = false
        val previousTable = activeTable
        val previousRow = activeRow
        finishInputSizing()
        activeTable = null
        activeRow = -1
        activeColumn = -1
        movingCellEditor = true
        (cellEditor.parent as? Pane)?.children?.remove(cellEditor)
        movingCellEditor = false
        pendingTableId = null
        pendingRow = -1
        pendingColumn = -1
        pendingSourceOffset = -1
        pendingUndoCaretOffset = -1
        if (previousTable != null && currentArea != null && !destroyed) {
            updateRowHeight(previousTable, previousRow)
        }
        if (focusDocument) currentArea?.requestFocus()
    }

    private fun writeActiveCell(value: String): Unit = with(state) {
        val table = activeTable ?: return
        val area = currentArea ?: return
        if (updatingCellEditor || handlingInputMethod || composingText || structurePending || !area.isEditable
            || !table.valid() || activeRow < 0 || activeRow >= table.rows().size) return
        val row = table.rows()[activeRow]
        if (activeColumn < 0 || activeColumn >= row.cells().size) return
        val cell = row.cells()[activeColumn]
        var encoded = MarkdownTableCellText.encode(value, cell.source())
        if (cell.startOffset() < 0 || cell.startOffset() > cell.endOffset() || cell.endOffset() > area.length) {
            endCellEditing(true)
            return
        }
        // 无外框行清空首尾格时，相邻分隔符会被 GFM 当成外框，表头甚至会失去整张表。
        val needsFrame = encoded.isBlank() && (
            activeColumn == 0 && '|' !in area.getText(row.startOffset() + row.prefix().length, cell.startOffset()) ||
            activeColumn == row.cells().lastIndex && '|' !in area.getText(cell.endOffset(), row.endOffset()))
        if (cell.synthetic() || needsFrame) {
            val replacement = MarkdownTableParser.materializeRow(row, activeColumn, encoded)
            cellEditorFocusPending = cellEditorFocusPending || cellEditor.isFocused
            writingRow = replacement.row
            try { replaceCellText(row.startOffset(), row.endOffset(), replacement.source); updateActiveCellLayout() }
            finally { writingRow = null; scheduleCellEditorFocusRestore() }
            return
        }
        // 紧邻分隔符时保留空白，末尾反斜线不能转义列分隔符。
        if (encoded.endsWith("\\") && cell.endOffset() < area.length && area.getText(cell.endOffset(), cell.endOffset() + 1) == "|") encoded += " "
        val current = area.getText(cell.startOffset(), cell.endOffset())
        if (current == encoded) return
        // 正文替换前记录焦点，脱离场景后可能无法读取原焦点归属。
        cellEditorFocusPending = cellEditorFocusPending || cellEditor.isFocused
        val replacement = cellEditor.activeReplacement
        val original = MarkdownTableCellText.decode(current)
        val change = if (replacement != null && original == replacement.original) {
            MarkdownTableCellText.change(current, encoded, MarkdownTableCellText.editorOffset(current, replacement.start), MarkdownTableCellText.editorOffset(current, replacement.end))
        } else if (committingInputMethod) {
            val delta = value.length - original.length
            val start = Math.max(0, cellEditor.caretPosition - Math.max(0, delta))
            val end = Math.min(original.length, start + Math.max(0, -delta))
            MarkdownTableCellText.change(current, encoded, MarkdownTableCellText.editorOffset(current, start), MarkdownTableCellText.editorOffset(current, end))
        } else MarkdownTableCellText.change(current, encoded)
        writingCell = true
        try {
            replaceCellText(cell.startOffset() + change.start, cell.startOffset() + change.end, change.text)
            cell.setSource(encoded)
            updateActiveCellLayout()
        } finally { writingCell = false; scheduleCellEditorFocusRestore() }
    }

    private fun replaceCellText(start: Int, end: Int, text: String): Unit = with(state) {
        val area = currentArea ?: return
        if (!pendingInput.leaving) {
            area.replaceText(start, end, text)
            return
        }
        // 排队输入晚于正文点击写入，RichTextFX 替换后会移动光标，需按差量恢复用户的新选区。
        fun shifted(position: Int) = when {
            position <= start -> position
            position >= end -> position + text.length - (end - start)
            else -> start + text.length
        }
        val anchor = shifted(area.anchor)
        val caret = shifted(area.caretPosition)
        area.replaceText(start, end, text)
        area.selectRange(anchor, caret)
    }

    private fun updateActiveCellLayout(): Unit = with(state) {
        val table = activeTable ?: return
        if (composingText || handlingInputMethod || activeRow < 0 || font == null) return
        val layout = layouts[table.id()] ?: return
        val cells = layout.cells ?: return
        if (activeRow >= cells.size || activeColumn < 0 || activeColumn >= layout.widths.size) return
        val source = table.rows()[activeRow].cells()[activeColumn].source()
        val previous = cells[activeRow][activeColumn]
        if (previous.source != source) {
            sizingInput = true
            val runs = inlineContents[source] ?: listOf(MarkdownTableLayout.Run(MarkdownTableCellText.decode(source), false, false, false, false, false))
            val cell = MarkdownTableLayout.Cell(source, runs, layout.font, activeRow == 0)
            cell.measureNatural(measureFlow, editorMeasureText)
            cells[activeRow][activeColumn] = cell
            // 只有原先最宽的格子变窄时，才需要从同列已测量的值中找出新的最大值。
            val widest = layout.naturalWidths[activeColumn]
            val next = when {
                cell.natural > widest -> cell.natural
                previous.natural == widest && cell.natural < widest -> cells.maxOf { it[activeColumn].natural }
                else -> widest
            }
            val hadImage = previous.runs.any { it.image() != null }
            val hasImage = runs.any { it.image() != null }
            layout.naturalWidths[activeColumn] = next
            if (hadImage != hasImage) {
                layout.hasImage[activeColumn] = hasImage || cells.any { row -> row[activeColumn].runs.any { it.image() != null } }
            }
            if (next != widest || hadImage != hasImage || previous.plainText == null || cell.plainText != cellEditor.text) {
                updateVisibleWidths(layout)
            }
        }
        updateRowHeight(table, activeRow)
    }

    // 链接、行内代码等在编辑时显示源码，解析回填后仍需给正在输入的标记留出宽度。
    fun distributeWidths(table: PreviewTable, cells: List<List<MarkdownTableLayout.Cell>>, natural: DoubleArray,
                         hasImage: BooleanArray, characterWidth: Double, available: Double): DoubleArray = with(state) {
        val cell = if (sizingInput && activeTable === table && !structurePending)
            cells.getOrNull(activeRow)?.getOrNull(activeColumn) else null
        val widths = if (cell != null && cell.plainText != cellEditor.text) {
            val raw = MarkdownTablePlainText.measureWidth(editorMeasureText, cellEditor.text, cell.textFont)
            if (raw > natural[activeColumn]) natural.copyOf().also { it[activeColumn] = raw } else natural
        } else natural
        MarkdownTableLayout.distribute(widths, hasImage, characterWidth, available)
    }

    private fun finishInputSizing(): Unit = with(state) {
        val wasSizing = sizingInput
        sizingInput = false
        val table = activeTable ?: return
        val layout = layouts[table.id()] ?: return
        if (currentArea == null || destroyed || !table.valid() || layout.table !== table) return
        val cell = layout.cells?.getOrNull(activeRow)?.getOrNull(activeColumn)
        if (wasSizing && cell != null && cell.plainText != cellEditor.text) updateVisibleWidths(layout)
        if (layout.pendingRowHeights || wasSizing && layoutJobs.isNotEmpty()) rendering.queueLayouts(false)
    }

    private fun updateVisibleWidths(layout: MarkdownTableMeasuredLayout) {
        val cells = layout.cells ?: return
        val widths = distributeWidths(layout.table, cells, layout.naturalWidths, layout.hasImage,
            MarkdownTableLayout.characterWidth(layout.font), layout.viewportWidth)
        if (widths.contentEquals(layout.widths)) return
        layout.applyWidths(widths)
        // 输入时同步可见行，离屏行由下一轮分帧布局补齐。
        layout.pendingRowHeights = true
        for (graphic in layout.graphics.toList()) {
            if (graphic.scene == null || graphic.row < 0 || graphic.row == state.activeRow || !graphic.ready()) continue
            updateRowHeight(layout.table, graphic.row, graphic)
        }
    }

    private fun updateRowHeight(table: PreviewTable, row: Int, graphic: MarkdownTableRendering.RowGraphic? = null): Unit = with(state) {
        val layout = layouts[table.id()] ?: return
        val cells = layout.cells ?: return
        if (row < 0 || row >= cells.size || row >= table.rows().size) return
        var height = layout.font.size + MarkdownTableLayout.VERTICAL_INSETS
        for (column in cells[row].indices) height = Math.max(height, measuredCellHeight(table, row, column, cells[row][column], layout.widths[column]))
        val line = table.rows()[row].line()
        val nextHeight = Math.ceil(height)
        val previousHeight = layout.rowHeights.put(row, nextHeight)
        if (currentArea != null && table.valid() && searchPresentation.mode(table) == MarkdownTableDocumentState.Mode.TABLE) {
            if (graphic == null || previousHeight != nextHeight || line == table.lastLine()) {
                rendering.setPreviewStyle(line, rendering.paragraphHeight(table, line), false)
            }
            if (graphic != null) graphic.refresh() else rendering.refreshRowGraphics(table, row)
        }
    }
    fun measuredCellHeight(table: PreviewTable, row: Int, column: Int, cell: MarkdownTableLayout.Cell, width: Double): Double = with(state) {
        cell.measureHeight(measureFlow, editorMeasureText, width)
        if (activeTable?.id() != table.id() || activeRow != row || activeColumn != column) return cell.height
        if (cell.plainText != null && cell.plainText == cellEditor.text) return cell.height
        MarkdownTablePlainText.measureHeight(editorMeasureText, cellEditor.text, cell.textFont, width)
    }

    fun syncEditorFromDocument(): Unit = with(state) {
        val table = activeTable ?: return
        if (composingText || handlingInputMethod || structurePending || !table.valid() || activeRow < 0 || activeRow >= table.rows().size) return
        val row = table.rows()[activeRow]
        if (activeColumn < 0 || activeColumn >= row.cells().size) { endCellEditing(false); return }
        val cell = row.cells()[activeColumn]
        val area = currentArea!!
        if (cell.startOffset() < 0 || cell.endOffset() > area.length || cell.startOffset() > cell.endOffset()) { endCellEditing(false); return }
        val value = MarkdownTableCellText.decode(area.getText(cell.startOffset(), cell.endOffset()))
        if (cellEditor.text != value) {
            val caret = cellEditor.caretPosition
            updatingCellEditor = true
            cellEditor.text = value
            cellEditor.positionCaret(Math.min(caret, value.length))
            updatingCellEditor = false
            updateActiveCellLayout()
        }
    }

    private fun onCellKeyPressed(event: KeyEvent): Unit = with(state) {
        if (composingText || handlingInputMethod || event.isAltDown || event.isControlDown && event.isMetaDown) return
        if (event.isShortcutDown && (event.code == KeyCode.Z || event.code == KeyCode.Y && !event.isShiftDown)) {
            event.consume(); performUndoRedo(event.isShiftDown || event.code == KeyCode.Y); return
        }
        if (structurePending) { event.consume(); return }
        if (event.code == KeyCode.ESCAPE) { event.consume(); exitTable(activeTable, 1); return }
        if (event.isShortcutDown && event.code == KeyCode.V && event.isShiftDown) { event.consume(); pastePlainText(); return }
        if (event.isShortcutDown && !event.isShiftDown && event.code == KeyCode.ENTER) {
            event.consume()
            val row = activeRow
            val column = activeColumn
            applyTableEdit(activeTable) { MarkdownTableEdits.insertRow(it, row + 1, column) }
            return
        }
        if (!event.isShortcutDown && event.code == KeyCode.TAB) { event.consume(); moveCell(if (event.isShiftDown) -1 else 1); return }
        val mark = when (MarkdownShortcuts.match(event)) {
            MarkdownShortcuts.BOLD -> "**"
            MarkdownShortcuts.ITALIC -> "*"
            MarkdownShortcuts.STRIKE -> "~~"
            MarkdownShortcuts.INLINE_CODE -> "`"
            else -> return
        }
        event.consume()
        wrapCellSelection(mark)
    }

    fun wrapCellSelection(mark: String): Unit = with(state) {
        val area = currentArea ?: return
        if (!area.isEditable || structurePending || composingText || handlingInputMethod) return
        val edit = MarkdownInlineFormatting.toggle(MarkdownInlineSnapshot.create(cellEditor.text), cellEditor.selection.start, cellEditor.selection.end, mark) ?: return
        area.undoManager.preventMerge()
        cellEditor.replaceText(edit.start, edit.end, edit.text)
        cellEditor.selectRange(edit.selectionStart, edit.selectionEnd)
        area.undoManager.preventMerge()
    }
    private fun moveCell(direction: Int): Unit = with(state) {
        val table = activeTable ?: return
        val columns = table.alignments().size
        val index = activeRow * columns + activeColumn + direction
        currentArea!!.undoManager.preventMerge()
        if (index < 0 || index >= table.rows().size * columns) { leaveTable(table, direction); return }
        activateCell(table, index / columns, index % columns, atEnd = direction < 0)
    }
    fun exitTable(table: PreviewTable?, direction: Int): Unit = with(state) {
        if (deferWhileComposing { exitTable(table, direction) } || structurePending) return
        val target = session.latestTable(table)
        if (target != null && target.valid() && currentArea != null) leaveTable(target, direction)
    }
    private fun leaveTable(table: PreviewTable, direction: Int): Unit = with(state) {
        val area = currentArea!!
        val adjacent = if (direction > 0) table.lastLine() + 1 else table.firstLine() - 1
        val paragraph = adjacent + direction
        fun blank(line: Int) = line in area.paragraphs.indices && area.getParagraph(line).text.isBlank()
        val separator = blank(adjacent)
        val snapshot = area.markdownCommands.current()
        val body = snapshot?.lines?.getOrNull(paragraph)
        val regular = snapshot != null && body != null && (if (direction > 0) body.blockStart else body.blockEnd) &&
            body.heading == 0 && body.listDepth == 0 && body.quoteDepth == 0 && !body.code && !body.rule &&
            paragraph !in tableByLine && !snapshot.isEmbeddedLine(paragraph)
        endCellEditing(false)
        val target = when {
            separator && paragraph in area.paragraphs.indices && (blank(paragraph) || regular) ->
                area.getAbsolutePosition(paragraph, if (direction > 0) 0 else area.getParagraph(paragraph).length())
            !area.isEditable -> if (adjacent in area.paragraphs.indices) area.getAbsolutePosition(adjacent, 0)
                else if (direction > 0) area.length else 0
            else -> {
                // 保留一行分隔符，再落到独立可输入行。已有空白时只补缺少的换行。
                val after = direction > 0
                val position = when {
                    !separator -> if (after) table.endOffset() else table.startOffset()
                    after -> area.getAbsolutePosition(adjacent, area.getParagraph(adjacent).length())
                    else -> area.getAbsolutePosition(adjacent, 0)
                }
                val insertion = table.lineEnding().repeat(if (separator) 1 else 2)
                area.undoManager.preventMerge()
                try { area.insertText(position, insertion) } finally { area.undoManager.preventMerge() }
                if (after) position + insertion.length else position
            }
        }
        area.moveTo(target)
        area.requestFollowCaret()
        area.requestFocus()
    }

    fun resumePendingUndo(): Unit = with(state) {
        if (structurePending || pendingUndo.isEmpty() || currentArea == null) return
        val area = currentArea
        Platform.runLater {
            if (currentArea === area && !structurePending && pendingUndo.isNotEmpty()) {
                performUndoRedo(pendingUndo.removeFirst())
                if (!structurePending) resumePendingUndo()
            }
        }
    }
    fun performUndoRedo(redo: Boolean): Unit = with(state) {
        val area = currentArea ?: return
        if (!area.isEditable) return
        if (structurePending) { pendingUndo.addLast(redo); return }
        if (!(if (redo) area.undoManager.isRedoAvailable else area.undoManager.isUndoAvailable)) return
        if (deferWhileComposing { performUndoRedo(redo) }) return
        area.undoManager.preventMerge()
        activeTable?.let { pendingTableId = it.id(); pendingRow = activeRow; pendingColumn = activeColumn }
        structurePending = true
        cellEditorFocusPending = cellEditorFocusPending || cellEditor.isFocused
        pendingUndoCaretOffset = -1
        undoChangesInCells = true
        applyingUndoRedo = true
        writingStructure = true
        try { if (redo) area.undoManager.redo() else area.undoManager.undo() }
        finally { applyingUndoRedo = false; writingStructure = false }
        area.undoManager.preventMerge()
        val target = if (undoChangesInCells && pendingUndoCaretOffset >= 0) MarkdownTableUndoSupport.findCell(area.markdownTableDocumentState, pendingUndoCaretOffset) else null
        if (target != null) {
            val cell = target.table.rows()[target.row].cells()[target.column]
            val caret = MarkdownTableCellText.sourceOffset(cell.source(), pendingUndoCaretOffset - cell.startOffset())
            pendingUndoCaretOffset = -1
            pendingTableId = null
            pendingRow = -1
            pendingColumn = -1
            pendingSourceOffset = -1
            structurePending = false
            activateCell(target.table, target.row, target.column)
            syncEditorFromDocument()
            cellEditor.positionCaret(caret)
            updateActiveCellLayout()
            resumePendingUndo()
        } else cellEditor.isEditable = false
        session.refreshNow()
    }

    fun onAreaMouseDragged(event: MouseEvent): Unit = with(state) {
        // 拖动目标仍属于按下时的节点；表格内开始的操作不能沿用正文的旧 anchor。
        if (!event.isPrimaryButtonDown || isDescendantOfType(event.target, MarkdownTableRendering.RowGraphic::class.java)
            || isDescendant(event.target, cellEditor) || isDescendantOfType(event.target, ScrollBar::class.java)
            || isDescendantOfType(event.target, MarkdownTableToolbar::class.java)) return
        val area = currentArea
        if (!MarkdownTableRendering.hasVisibleParagraph(area)) return
        area!!
        val point = area.screenToLocal(event.screenX, event.screenY)
        val hit = area.hit(point.x, point.y).characterIndex
        if (hit.isEmpty) return
        val table = tables.firstOrNull { hit.asInt >= it.startOffset() && hit.asInt <= it.endOffset() } ?: return
        if (searchPresentation.mode(table) != MarkdownTableDocumentState.Mode.TABLE) return
        val anchor = area.anchor
        if (anchor < table.startOffset()) { area.selectRange(anchor, table.startOffset()); event.consume() }
        else if (anchor > table.endOffset()) { area.selectRange(anchor, table.endOffset()); event.consume() }
    }
    fun selectedCell(): MarkdownTableUndoSupport.Target? = with(state) {
        val area = currentArea!!
        val selection = area.selection
        if (selection.length == 0) return null
        val line = area.offsetToPosition(selection.start, org.fxmisc.richtext.model.TwoDimensional.Bias.Forward).major
        val table = tableByLine[line]
        val row = rowIndexByLine[line] ?: -1
        if (table == null || !table.valid() || searchPresentation.mode(table) != MarkdownTableDocumentState.Mode.TABLE || row < 0) return null
        for ((column, cell) in table.rows()[row].cells().withIndex()) {
            if (selection.start >= cell.startOffset() && selection.end <= cell.endOffset()) return MarkdownTableUndoSupport.Target(table, row, column)
        }
        null
    }
    fun selectionHitsCell(table: PreviewTable): Boolean = with(state) {
        val selection = currentArea!!.selection
        var low = 0
        var high = table.rows().size
        while (low < high) {
            val middle = (low + high) ushr 1
            val cells = table.rows()[middle].cells()
            if (cells.last().endOffset() <= selection.start) low = middle + 1 else high = middle
        }
        for (row in low until table.rows().size) for (cell in table.rows()[row].cells()) {
            if (cell.startOffset() >= selection.end) return false
            if (selection.start < cell.endOffset()) return true
        }
        false
    }

    fun toggleMode(table: PreviewTable?): Unit = with(state) {
        if (deferWhileComposing { toggleMode(table) }) return
        if (table == null || structurePending || searchPresentation.isExpanded(table)) return
        val latest = session.latestTable(table)
        if (latest !== table) { if (latest != null) toggleMode(latest); return }
        if (table.mode() == MarkdownTableDocumentState.Mode.SOURCE && !table.valid()) return
        val area = currentArea ?: return
        if (table.mode() == MarkdownTableDocumentState.Mode.TABLE) {
            val cell = if (activeTable?.id() == table.id()) table.rows().getOrNull(activeRow)?.cells()?.getOrNull(activeColumn) else null
            fun offset(index: Int): Int {
                if (cell == null) return table.startOffset()
                val source = cell.source()
                val raw = if ('|' in cellEditor.text) MarkdownTableCellText.encode(cellEditor.text.substring(0, index), source).length
                    else MarkdownTableCellText.editorOffset(source, index)
                return cell.startOffset() + Math.min(raw, source.length)
            }
            val anchor = offset(cellEditor.anchor)
            val caret = offset(cellEditor.caretPosition)
            table.setMode(MarkdownTableDocumentState.Mode.SOURCE)
            endCellEditing(false)
            area.selectRange(anchor, caret)
            area.requestFocus()
            area.requestFollowCaret()
        } else {
            if (!rendering.hasTableLayout(table)) return
            table.setMode(MarkdownTableDocumentState.Mode.TABLE)
            if (area.caretPosition in table.startOffset()..table.endOffset()) activateSourcePosition(table)
        }
        area.markdownSyntax.requestRefresh()
        rendering.updatePresentation()
    }

    fun activateSourcePosition(table: PreviewTable): Unit = with(state) {
        val area = currentArea ?: return
        val caret = area.caretPosition
        val target = MarkdownTableUndoSupport.nearestCell(table, caret)
        val cell = table.rows()[target.row].cells()[target.column]
        val position = MarkdownTableCellText.sourceOffset(cell.source(), caret - cell.startOffset())
        val anchor = if (area.anchor in cell.startOffset()..cell.endOffset())
            MarkdownTableCellText.sourceOffset(cell.source(), area.anchor - cell.startOffset()) else position
        if (area.selection.length > 0) area.moveTo(caret)
        activateCell(table, target.row, target.column)
        cellEditor.selectRange(anchor, position)
    }

    fun editLink(): Unit = with(state) {
        val area = currentArea ?: return
        if (!canModify(activeTable) || composingText || handlingInputMethod) return
        val activation = cellActivationRevision
        val version = area.editor.contentVersion
        val source = cellEditor.text
        val selection = cellEditor.selection
        val caret = cellEditor.caretPosition
        fun valid() = currentArea === area && activation == cellActivationRevision && canModify(activeTable) &&
            !composingText && !handlingInputMethod && area.editor.contentVersion == version && cellEditor.text == source
        area.markdownCommands.run {
            if (!valid()) return@run
            val edit = MarkdownLinkEditing.request(source, selection.start, selection.end, caret, area.markdownCommands.snapshot()) ?: return@run
            if (!valid()) return@run
            area.undoManager.preventMerge()
            cellEditor.replaceText(edit.start, edit.end, edit.text)
            cellEditor.selectRange(edit.start, edit.start + edit.text.length)
            area.undoManager.preventMerge()
        }
    }
    fun applyTableEdit(table: PreviewTable?, operation: (PreviewTable) -> MarkdownTableEdits.Edit?): Unit = with(state) {
        if (deferWhileComposing { applyTableEdit(table, operation) }) return
        val target = session.latestTable(table)
        if (!canModify(target)) return
        val edit = operation(target!!)
        if (edit != null) replaceTable(target, edit)
    }
    fun pastePlainText(): Unit = with(state) {
        if (deferWhileComposing(::pastePlainText)) return
        if (canModify(activeTable) && Clipboard.getSystemClipboard().hasString()) cellEditor.replaceSelection(Clipboard.getSystemClipboard().string)
    }
    private fun importCellImages(importer: (Consumer<String>) -> Unit): Unit = with(state) {
        val area = currentArea ?: return
        val table = activeTable ?: return
        val row = activeRow
        val column = activeColumn
        val activation = cellActivationRevision
        val selection = cellEditor.selection
        val version = area.editor.contentVersion
        importer(Consumer { markdown ->
            if (currentArea === area && activeTable?.id() == table.id() && activeRow == row && activeColumn == column
                && cellActivationRevision == activation && version == area.editor.contentVersion && canModify(activeTable) && !composingText && !handlingInputMethod) {
                cellEditor.replaceText(selection.start, selection.end, markdown)
                cellEditor.positionCaret(selection.start + markdown.length)
            } else SnackbarUtils.show(Locales.str("markdown.imageInsertChanged"))
        })
    }
    fun pasteClipboard(forceCells: Boolean): Unit = with(state) {
        if (deferWhileComposing { pasteClipboard(forceCells) } || !canModify(activeTable)) return
        val clipboard = Clipboard.getSystemClipboard()
        val markdownCells = markdownClipboardCells(clipboard)
        if (markdownCells != null) { pasteTableValues(markdownCells, true); return }
        val tsv = tableClipboardTsv(clipboard)
        if (tsv == null && hasTableCells(clipboard)) { SnackbarUtils.show(Locales.str("markdown.tablePasteLimit")); return }
        val value = tsv ?: clipboard.string
        if (value != null && (forceCells || tsv != null || '\t' in value)) {
            val matrix = MarkdownTableEdits.parseTsv(value)
            if (matrix != null) pasteTableValues(matrix, false) else SnackbarUtils.show(Locales.str("markdown.tablePasteLimit"))
            return
        }
        if (!forceCells) {
            if (clipboard.hasImage()) { importCellImages { currentArea!!.markdownAttachments.importClipboardImage(clipboard.image, it) }; return }
            if (clipboard.hasFiles() && clipboard.files.all(MarkdownAttachments::isImage)) {
                importCellImages { currentArea!!.markdownAttachments.importFiles(clipboard.files, it) }; return
            }
            if (clipboard.hasHtml() && clipboard.html.length <= 2 * 1024 * 1024) {
                val cells = MarkdownClipboard.htmlTableCells(clipboard.html)
                if (cells != null) pasteTableValues(cells, true) else cellEditor.replaceSelection(MarkdownClipboard.fromHtml(clipboard.html))
                return
            }
        }
        if (value != null) cellEditor.replaceSelection(value)
    }
    private fun pasteTableValues(values: List<List<String>>, markdown: Boolean): Unit = with(state) {
        val target = session.latestTable(activeTable)
        if (!canModify(target)) return
        val edit = if (markdown) MarkdownTableEdits.pasteMarkdown(target!!, activeRow, activeColumn, values)
            else MarkdownTableEdits.paste(target!!, activeRow, activeColumn, values)
        if (edit == null) SnackbarUtils.show(Locales.str("markdown.tablePasteLimit"))
        else replaceTable(target, edit)
    }
    fun optimize(table: PreviewTable?): Unit = with(state) {
        if (deferWhileComposing { optimize(table) }) return
        val latest = session.latestTable(table)
        if (latest !== table) { if (latest != null) optimize(latest); return }
        if (!canModify(table)) return
        val source = currentArea!!.getText(table!!.startOffset(), table.endOffset())
        val formatted = MarkdownTableOptimizeManager.format(currentArea, source) ?: return
        replaceTable(table, MarkdownTableEdits.Edit(table.startOffset(), table.endOffset(), formatted, activeRow, activeColumn))
    }
    private fun canModify(table: PreviewTable?): Boolean = with(state) {
        table != null && table.valid() && currentArea?.isEditable == true && !structurePending
    }
    fun deferWhileComposing(action: Runnable): Boolean = with(state) {
        if (!composingText && !handlingInputMethod) return false
        afterComposition = action
        true
    }
    private fun replaceTable(table: PreviewTable, edit: MarkdownTableEdits.Edit): Unit = with(state) {
        val area = currentArea ?: return
        if (!canModify(table) || edit.start < table.startOffset() || edit.end > table.endOffset() ||
            edit.end > area.length || edit.start > edit.end || area.getText(edit.start, edit.end) == edit.source) return
        finishInputSizing()
        structurePending = true
        cellEditor.isEditable = false
        pendingTableId = table.id()
        pendingRow = edit.row
        pendingColumn = edit.column
        pendingSourceOffset = if (searchPresentation.mode(table) == MarkdownTableDocumentState.Mode.SOURCE) area.caretPosition - table.startOffset() else -1
        area.undoManager.preventMerge()
        activeTable = table
        writingStructure = true
        try { area.replaceText(edit.start, edit.end, edit.source) } finally { writingStructure = false }
        area.undoManager.preventMerge()
        session.refreshNow()
    }

    fun restorePendingCell(): Unit = with(state) {
        if (pendingTableId == null) { syncActiveCellAfterParse(); return }
        for (table in tables) {
            if (table.id() != pendingTableId || !table.valid()) continue
            val layout = layouts[table.id()]
            if (searchPresentation.mode(table) == MarkdownTableDocumentState.Mode.TABLE
                && (layout == null || layout.cells == null || layout.table !== table)) return
            structurePending = false
            cellEditor.isEditable = currentArea!!.isEditable
            resumePendingUndo()
            var row = pendingRow
            var column = pendingColumn
            pendingTableId = null
            pendingRow = -1
            pendingColumn = -1
            val sourceOffset = pendingSourceOffset
            pendingSourceOffset = -1
            val undoCaretOffset = pendingUndoCaretOffset
            pendingUndoCaretOffset = -1
            if (row >= 0 && table.rows().isNotEmpty()) {
                if (row >= table.rows().size) row = table.rows().size - 1
                if (column < 0) column = 0 else if (column >= table.alignments().size) column = table.alignments().size - 1
                if (searchPresentation.mode(table) == MarkdownTableDocumentState.Mode.TABLE) {
                    activateCell(table, row, column)
                    if (undoCaretOffset >= 0) {
                        val cell = table.rows()[row].cells()[column]
                        cellEditor.positionCaret(MarkdownTableCellText.sourceOffset(cell.source(), undoCaretOffset - cell.startOffset()))
                    }
                } else {
                    endCellEditing(false)
                    currentArea!!.moveTo(table.rows()[row].cells()[column].startOffset())
                    currentArea!!.requestFocus()
                }
            } else {
                val target = if (sourceOffset < 0) table.startOffset() else table.startOffset() + Math.min(sourceOffset, table.endOffset() - table.startOffset())
                endCellEditing(false)
                currentArea!!.moveTo(Math.min(target, currentArea!!.length))
                currentArea!!.requestFocus()
            }
            pendingInput.resume()
            return
        }
        pendingTableId = null
        pendingRow = -1
        pendingColumn = -1
        pendingSourceOffset = -1
        structurePending = false
        endCellEditingAtFallback()
        resumePendingUndo()
    }
    fun syncActiveCellAfterParse(): Unit = with(state) {
        val active = activeTable ?: return
        for (table in tables) {
            if (table.id() == active.id() && table.valid() && activeRow in table.rows().indices && activeColumn in table.alignments().indices) {
                activeTable = table
                if (searchPresentation.isExpanded(table)) { endCellEditing(cellEditor.isFocused); return }
                val previous = active.rows().getOrNull(activeRow)?.cells()?.getOrNull(activeColumn)
                val cell = table.rows()[activeRow].cells()[activeColumn]
                if (!active.valid() || previous == null || !retainInput(previous, cell)) syncEditorFromDocument()
                return
            }
        }
        endCellEditingAtFallback()
    }
    /** 相同源码不能反向重置输入框。解析裁去的首尾空格仍属于正在编辑的内容。 */
    private fun retainInput(previous: MarkdownTableDocumentState.Cell, cell: MarkdownTableDocumentState.Cell): Boolean {
        if (previous.synthetic() || cell.synthetic()) return false
        val area = state.currentArea ?: return false
        val raw = previous.source()
        val start = previous.startOffset()
        val end = previous.endOffset()
        if (start == cell.startOffset() && end == cell.endOffset() && raw == cell.source()) return true
        if (start < 0 || end !in start..area.length || area.getText(start, end) != raw) return false
        val trimmed = raw.trim(' ', '\t')
        if (cell.source() != trimmed) return false
        if (trimmed.isEmpty()) {
            if (end > cell.startOffset() || !area.getText(end, cell.startOffset()).isBlank()) return false
        } else if (start + raw.indexOf(trimmed) != cell.startOffset()) return false
        cell.retainEditingRange(previous)
        return true
    }

    fun endCellEditingAtFallback(): Unit = with(state) {
        var target = currentArea?.caretPosition ?: 0
        val table = activeTable ?: return
        if (activeRow in table.rows().indices && activeColumn in table.alignments().indices) {
            target = table.rows()[activeRow].cells()[activeColumn].startOffset()
        }
        val restoreFocus = !pendingInput.leaving
        endCellEditing(false)
        if (!restoreFocus) return
        currentArea?.let {
            if (target < 0) target = 0 else if (target > it.length) target = it.length
            it.moveTo(target)
            it.requestFocus()
        }
    }
}
