package com.allan.atools.richtext.codearea

import com.allan.atools.richtext.codearea.keywordhelper.MarkdownStructureSnapshot
import com.allan.atools.utils.Locales
import com.allan.uilibs.richtexts.CodeArea
import javafx.scene.input.KeyCode
import javafx.scene.input.KeyEvent
import javafx.scene.input.MouseEvent

/** Markdown 结构操作只修改主文档，每个用户操作形成独立的撤销边界。 */
class MarkdownEditingActions(private val area: EditorArea) {
    private val quote = Regex("^[ \\t]*(?:>[ \\t]?)+[ \\t]*")
    private val item = Regex("^([ \\t]*)([-+*]|[0-9]{1,9}[.)])([ \\t]+)(\\[[ xX]](?:[ \\t]+|$))?")

    private fun change(start: Int, end: Int, replacement: String, selectStart: Int, selectEnd: Int = selectStart) {
        if (!area.isEditable || area.markdownComposing) return
        area.undoManager.preventMerge()
        area.replaceText(start, end, replacement)
        area.selectRange(selectStart, selectEnd)
        area.undoManager.preventMerge()
        area.requestFollowCaret()
    }

    fun canFormat(block: Boolean = false, inlineCode: Boolean = false): Boolean {
        if (!MarkdownEditorSupport.supportsMarkdown(area) || !area.isEditable || area.markdownComposing
            || area.editor.isRealtimeProcessingLimitReached) return false
        val state = area.markdownCommands.snapshot()
        if (if (block) state.intersectsLiteralBlocks(area.selection.start, area.selection.end)
            else state.intersectsLiteral(area.selection.start, area.selection.end, inlineCode)) {
            com.allan.atools.ui.SnackbarUtils.show(Locales.str("markdown.literalFormat"))
            return false
        }
        return true
    }

    fun handleKey(event: KeyEvent): Boolean {
        if (area.markdownCommands.nativeKey || !MarkdownEditorSupport.supportsMarkdown(area) || area.markdownComposing) return false
        val shortcut = MarkdownShortcuts.match(event)
        if (shortcut != null) {
            if (shortcut == MarkdownShortcuts.SOURCE) {
                area.toggleMarkdownPreview()
                return true
            }
            if (shortcut == MarkdownShortcuts.PASTE_PLAIN) {
                if (area.isEditable) area.markdownClipboard.paste(true)
                return true
            }
            // 降级和只读状态仍消费已识别的格式键，避免落入其他编辑器默认行为。
            if (!area.isEditable || area.editor.isRealtimeProcessingLimitReached) return true
            if (area.markdownCommands.deferKey(event)) return true
            when (shortcut) {
                MarkdownShortcuts.BOLD -> wrap("**")
                MarkdownShortcuts.ITALIC -> wrap("*")
                MarkdownShortcuts.INLINE_CODE -> wrap("`")
                MarkdownShortcuts.LINK -> editLink()
                MarkdownShortcuts.STRIKE -> wrap("~~")
                MarkdownShortcuts.PASTE_PLAIN -> area.markdownClipboard.paste(true)
                MarkdownShortcuts.QUOTE -> prefixLines("> ")
                MarkdownShortcuts.LIST -> prefixLines("- ")
                else -> heading(shortcut.heading)
            }
            return true
        }
        if (!area.isEditable || area.editor.isRealtimeProcessingLimitReached) return false
        if (event.isAltDown || event.isControlDown || event.isMetaDown) return false
        if (event.code != KeyCode.ENTER && event.code != KeyCode.TAB && event.code != KeyCode.BACK_SPACE) return false
        if (event.code == KeyCode.TAB) {
            if (area.markdownCommands.deferKey(event)) return true
            indent(event.isShiftDown)
            return true
        }
        if (event.code == KeyCode.ENTER && plainEnter()) {
            if (event.isShiftDown) {
                change(area.selection.start, area.selection.end, "  \n", area.selection.start + 3)
                return true
            }
            return false
        }
        // 普通退格不依赖全文结构，只有命中列表或引用前缀边界时才查询 AST。
        if (event.code == KeyCode.BACK_SPACE) {
            if (area.selection.length > 0) return false
            val paragraph = area.getParagraph(area.currentParagraph).text
            val quotes = quote.find(paragraph)?.value.orEmpty()
            val marker = item.find(paragraph.substring(quotes.length))
            val prefixEnd = quotes.length + (marker?.value?.length ?: 0)
            if (prefixEnd == 0 || area.caretPosition - area.getAbsolutePosition(area.currentParagraph, 0) != prefixEnd) return false
        }
        if (area.markdownCommands.deferKey(event)) return true
        val state = area.markdownCommands.snapshot()
        val line = state.lines[state.lineAt(area.caretPosition)]
        if ((line.frontMatter || state.isLiteral(area.caretPosition)) && !line.code) return false
        when (event.code) {
            KeyCode.ENTER -> {
                if (event.isShiftDown && !line.code) {
                    val prefix = quote.find(area.getText(line.start, line.end))?.value.orEmpty()
                    change(area.selection.start, area.selection.end, "  \n$prefix", area.selection.start + 3 + prefix.length)
                    return true
                }
                if (!event.isShiftDown) return enter(state, line)
            }
            KeyCode.BACK_SPACE -> if (area.selection.length == 0 && !line.code) {
                val content = area.getText(line.start, line.end)
                val quotes = quote.find(content)?.value.orEmpty()
                val marker = if (line.listDepth > 0) item.find(content.substring(quotes.length)) else null
                val end = quotes.length + (marker?.value?.length ?: 0)
                if (end > 0 && area.caretPosition == line.start + end) {
                    val from = if (marker != null) line.start + quotes.length else line.start + quotes.lastIndexOf('>')
                    change(from, line.start + end, "", from)
                    return true
                }
            }
            else -> Unit
        }
        return false
    }

    /** 已完成的当前版本可直接判断；缺少快照时由命令队列在后台准备。 */
    private fun plainEnter(): Boolean {
        if (area.selection.length != 0) return false
        val state = area.markdownCommands.current() ?: return false
        val index = area.currentParagraph
        val line = state.lines.getOrNull(index) ?: return false
        return line.heading == 0 && line.listDepth == 0 && line.quoteDepth == 0 && !line.code &&
            !line.frontMatter && !line.rule && !state.isEmbeddedLine(index) &&
            !state.intersectsLiteralBlocks(line.start, line.end) && !state.isLiteral(area.caretPosition)
    }

    private fun enter(state: MarkdownStructureSnapshot, line: MarkdownStructureSnapshot.Line): Boolean {
        val content = area.getText(line.start, line.end)
        val quotes = if (line.quoteDepth > 0) quote.find(content)?.value.orEmpty() else ""
        if (line.code) {
            if (area.markdownCodeActions.completeFence(state, line)) return true
            val opening = state.elements.firstOrNull {
                it.node is org.commonmark.node.FencedCodeBlock && it.node.sourceSpans.firstOrNull()?.lineIndex == state.lineAt(line.start)
            }?.node?.sourceSpans?.firstOrNull()
            val prefix = if (opening != null) {
                val fence = Regex("(?:`{3,}|~{3,})").find(content, opening.inputIndex - line.start)
                area.markdownCodeActions.continuationPrefix(content.substring(0, fence?.range?.first ?: content.length))
            } else quotes + Regex("^[ \\t]*").find(content.substring(quotes.length))!!.value
            change(area.selection.start, area.selection.end, "\n$prefix", area.selection.start + prefix.length + 1)
            return true
        }
        if (area.markdownPreviewEnabled && line.heading > 0 && area.selection.length == 0 && area.caretPosition == line.end) {
            val heading = state.elements.firstOrNull { it.node is org.commonmark.node.Heading && it.ranges.any { range -> line.end in range.start..range.end } }
            val spans = heading?.node?.sourceSpans
            if (spans != null && spans.last().lineIndex > state.lineAt(line.end)) {
                val end = state.lines[spans.last().lineIndex].end
                val openingLine = state.lines[spans.first().lineIndex]
                val openingSource = area.getText(openingLine.start, openingLine.end)
                val container = quote.find(openingSource)?.value.orEmpty()
                val prefix = container + " ".repeat(Math.max(0, spans.first().inputIndex - openingLine.start - container.length))
                change(end, end, "\n$prefix", end + prefix.length + 1)
                return true
            }
        }
        val direct = if (line.listDepth > 0) item.find(content.substring(quotes.length)) else null
        val owner = if (line.listDepth > 0) state.elements.lastOrNull {
            it.node is org.commonmark.node.ListItem && it.ranges.any { range -> area.caretPosition in range.start..range.end }
        }?.node else null
        val opening = owner?.sourceSpans?.firstOrNull()?.lineIndex?.let { state.lines[it] }
            ?.let { area.getText(it.start, it.end) }
        val marker = direct ?: opening?.let { item.find(it.substring(quote.find(it)?.value.orEmpty().length)) }
        if (marker != null) {
            val start = line.start + quotes.length
            val bodyStart = start + (direct?.value?.length ?: Regex("^[ \t]*").find(content.substring(quotes.length))!!.value.length)
            if (content.substring(bodyStart - line.start).isBlank()) {
                var parent = owner?.parent
                while (parent != null && parent !is org.commonmark.node.ListItem) parent = parent.parent
                val parentLine = parent?.sourceSpans?.firstOrNull()?.lineIndex?.let { state.lines[it] }
                    ?.let { area.getText(it.start, it.end) }
                val parentContainer = parentLine?.let { quote.find(it)?.value }.orEmpty()
                val parentMarker = parentLine?.let { item.find(it.substring(parentContainer.length)) }
                if (parentMarker == null) change(start, line.end, "", start)
                else {
                    val token = parentMarker.groupValues[2]
                    val number = if (token[0].isDigit()) token.dropLast(1).toLong() + 1 else 0
                    val next = if (number in 1..999_999_999) "$number${token.last()}" else token
                    val prefix = parentContainer + parentMarker.groupValues[1] + next + parentMarker.groupValues[3] +
                        if (parentMarker.groupValues[4].isEmpty()) "" else "[ ] "
                    change(line.start, line.end, prefix, line.start + prefix.length)
                }
            } else {
                val token = marker.groupValues[2]
                val next = if (token[0].isDigit()) {
                    val number = token.dropLast(1).toLong() + 1
                    if (number <= 999_999_999) "$number${token.last()}" else token
                } else token
                val container = if (quotes.isNotEmpty() || line.quoteDepth == 0) quotes else opening?.let { quote.find(it)?.value }.orEmpty()
                val prefix = container + marker.groupValues[1] + next + marker.groupValues[3] +
                    if (marker.groupValues[4].isEmpty()) "" else "[ ] "
                if (area.selection.start < bodyStart) return false
                change(area.selection.start, area.selection.end, "\n$prefix", area.selection.start + 1 + prefix.length)
            }
            return true
        }
        if (line.quoteDepth > 0) {
            val prefix = if (quotes.isEmpty()) "> ".repeat(line.quoteDepth) else quotes
            if (content.substring(quotes.length).isBlank()) {
                val from = line.start + quotes.lastIndexOf('>')
                if (from >= line.start) change(from, line.end, "", from)
            } else change(area.selection.start, area.selection.end, "\n$prefix", area.selection.start + prefix.length + 1)
            return true
        }
        return false
    }

    fun toggleTask(event: MouseEvent): Boolean {
        if (!area.isEditable || area.markdownComposing || !area.markdownPreviewEnabled
            || !MarkdownEditorSupport.supportsMarkdown(area) || area.editor.isRealtimeProcessingLimitReached) return false
        val hit = area.hit(event.x, event.y).characterIndex
        if (!hit.isPresent) return false
        // 点击正文不获取全文快照；只有确实命中已绘制的任务标记才继续。
        val hitStyles = area.getStyleOfChar(hit.asInt)
        if (CodeArea.MARKDOWN_TASK_MARKER_CLASS !in hitStyles || "markdown-task-example" in hitStyles) return false
        if (area.markdownCommands.defer { toggleTask(event) }) return true
        val state = area.markdownCommands.snapshot()
        val offset = state.lines[state.lineAt(hit.asInt)].taskOffset
        if (offset < 0 || hit.asInt !in offset - 1..offset + 1) return false
        setTaskChecked(offset, area.getText(offset, offset + 1) == " ")
        return true
    }

    fun setTaskChecked(offset: Int, checked: Boolean) {
        if (!area.isEditable || area.markdownComposing || offset < 1 || offset + 1 >= area.length) return
        val value = if (checked) "x" else " "
        if (area.getText(offset, offset + 1) == value) return
        val start = area.selection.start
        val end = area.selection.end
        val styles = area.getStyleOfChar(offset - 1)
        area.undoManager.preventMerge()
        area.replaceText(offset, offset + 1, value)
        // 字符插入会使用默认样式，立即恢复整段标记，使复选框状态无需等待后台高亮。
        if (CodeArea.MARKDOWN_TASK_MARKER_CLASS in styles) area.setStyle(offset - 1, offset + 2, styles)
        area.selectRange(start, end)
        area.undoManager.preventMerge()
    }

    fun wrap(mark: String) {
        if (area.markdownCommands.defer { wrap(mark) }) return
        if (!canFormat(inlineCode = mark == "`")) return
        val edit = MarkdownInlineFormatting.toggle(area.markdownCommands.snapshot(), area.selection.start, area.selection.end, mark) ?: return
        change(edit.start, edit.end, edit.text, edit.selectionStart, edit.selectionEnd)
    }

    private fun lineRange(): Pair<Int, Int> {
        val source = area.text
        val start = area.selection.start
        val end = area.selection.end
        val effective = if (end > start && source[end - 1] == '\n') end - 1 else end
        val from = source.lastIndexOf('\n', start - 1) + 1
        val next = source.indexOf('\n', effective)
        return from to if (next < 0) source.length else next
    }

    /** 单行切换前缀时保留光标相对正文的位置，只有显式选区才继续选中整段。 */
    private fun changeLines(start: Int, end: Int, result: String, caret: Int) {
        if (area.getText(start, end) == result) return
        if (area.selection.length > 0) change(start, end, result, start, start + result.length)
        else change(start, end, result, Math.max(start, Math.min(caret, start + result.length)))
    }

    fun prefixLines(prefix: String) {
        if (area.markdownCommands.defer { prefixLines(prefix) }) return
        if (!canFormat(true)) return
        val (start, end) = lineRange()
        val state = area.markdownCommands.snapshot()
        val original = area.getText(start, end).split('\n')
        val hasContent = original.any { it.isNotBlank() }
        if (prefix == "> ") {
            val remove = hasContent && original.withIndex().all { (index, source) -> source.isBlank() || state.lines[state.lineAt(start) + index].quoteDepth > 0 && quote.find(source) != null }
            val result = original.joinToString("\n") { source ->
                if (remove) source.replaceFirst(Regex("^([ \\t]*)>[ \\t]?"), "$1") else prefix + source
            }
            changeLines(start, end, result, area.caretPosition + result.length - (end - start))
            return
        }
        val markers = original.mapIndexed { index, source ->
            val line = state.lines[state.lineAt(start) + index]
            val container = quote.find(source)?.value.orEmpty()
            if (line.listDepth > 0 && !line.code) item.find(source.substring(container.length)) else null
        }
        fun matches(marker: MatchResult?): Boolean = marker != null && when (prefix) {
            "1. " -> marker.groupValues[2][0].isDigit() && marker.groupValues[4].isEmpty()
            "- [ ] " -> marker.groupValues[4].isNotEmpty()
            else -> !marker.groupValues[2][0].isDigit() && marker.groupValues[4].isEmpty()
        }
        val remove = hasContent && original.indices.all { original[it].isBlank() || matches(markers[it]) }
        val result = original.mapIndexed { index, source ->
            val container = quote.find(source)?.value.orEmpty()
            val rest = source.substring(container.length)
            val marker = markers[index]
            val indentation = marker?.groupValues?.get(1) ?: Regex("^[ \\t]*").find(rest)!!.value
            val body = if (marker != null) rest.substring(marker.value.length) else rest.substring(indentation.length)
            val token = when {
                remove -> ""
                prefix == "1. " && marker != null && marker.groupValues[2][0].isDigit() -> marker.groupValues[2] + " "
                prefix == "- [ ] " && marker != null && marker.groupValues[4].isNotEmpty() -> "- " + marker.groupValues[4]
                else -> prefix
            }
            container + indentation + token + body
        }.joinToString("\n")
        changeLines(start, end, result, area.caretPosition + result.length - (end - start))
    }

    fun heading(level: Int) {
        if (area.markdownCommands.defer { heading(level) }) return
        if (level !in 0..6 || !canFormat(true)) return
        var (start, end) = lineRange()
        val state = area.markdownCommands.snapshot()
        val entries = state.elements.filter { it.node is org.commonmark.node.Heading }
        val setext = entries.filter { entry ->
            val spans = entry.node.sourceSpans
            spans.size > 1 && entry.ranges.any { it.start <= end && it.end >= start } &&
                area.getText(spans.last().inputIndex, spans.last().inputIndex + spans.last().length).trim().matches(Regex("[=-]+"))
        }
        for (entry in setext) {
            start = Math.min(start, state.lines[entry.node.sourceSpans.first().lineIndex].start)
            end = Math.max(end, state.lines[entry.node.sourceSpans.last().lineIndex].end)
        }
        val groups = state.syntaxGroups.associateBy { it.start to it.end }
        val headingMarkers = entries.flatMap { entry ->
            val first = entry.ranges.firstOrNull()
            val last = entry.ranges.lastOrNull()
            if (first == null || last == null) emptyList() else groups[first.start to last.end]?.markers.orEmpty()
        }
        val underlines = setext.mapTo(HashSet()) { it.node.sourceSpans.last().lineIndex }
        val firstLine = state.lineAt(start)
        val source = area.getText(start, end)
        var caret = area.caretPosition
        val result = source.split('\n').mapIndexedNotNull { index, content ->
            val line = state.lines[firstLine + index]
            if (line.code || content.isBlank() && (area.selection.length > 0 || level == 0)) return@mapIndexedNotNull content
            if (firstLine + index in underlines) return@mapIndexedNotNull null
            val stripped = StringBuilder(content)
            headingMarkers.filter { it.start >= line.start && it.end <= line.end }.sortedByDescending { it.start }
                .forEach { marker ->
                    val until = Math.min(marker.end, line.start + stripped.length)
                    stripped.delete(marker.start - line.start, until - line.start)
                    if (caret > marker.start) caret -= Math.min(caret, until) - marker.start
                }
            val container = quote.find(stripped)?.value.orEmpty()
            val rest = stripped.substring(container.length)
            val body = if (line.heading > 0) rest else rest.replace(Regex("^ {0,3}#{1,6}(?:[ \\t]+|$)"), "")
            val prefix = if (level == 0) "" else "#".repeat(level) + " "
            if (line.start <= area.caretPosition) caret += prefix.length + body.length - rest.length
            container + prefix + body
        }.joinToString("\n")
        // 光标位于 Setext 下划线时，转换后落在标题末尾。
        changeLines(start, end, result, if (area.currentParagraph in underlines) start + result.length else caret)
    }

    fun indent(outdent: Boolean) {
        if (area.markdownCommands.defer { indent(outdent) }) return
        val (start, end) = lineRange()
        val hadSelection = area.selection.length > 0
        val caret = area.caretPosition
        val original = area.getText(start, end)
        val transformed = original.split('\n').joinToString("\n") { content ->
            val prefix = quote.find(content)?.value.orEmpty()
            val rest = content.substring(prefix.length)
            prefix + if (outdent) rest.replace(Regex("^(?: {1,4}|\\t)"), "") else "    $rest"
        }
        val insertAtCaret = if (!hadSelection && !outdent) {
            val state = area.markdownCommands.snapshot()
            state.lines[state.lineAt(caret)].listDepth == 0
        } else false
        if (insertAtCaret) {
            change(caret, caret, "    ", caret + 4)
        } else change(start, end, transformed, if (hadSelection) start else Math.max(start, caret + transformed.length - original.length),
            if (hadSelection) start + transformed.length else Math.max(start, caret + transformed.length - original.length))
    }

    fun editLink() {
        if (area.markdownCommands.defer { editLink() }) return
        if (!canFormat()) return
        val source = area.text
        val edit = MarkdownLinkEditing.request(source, area.selection.start, area.selection.end, area.caretPosition, area.markdownCommands.snapshot()) ?: return
        if (source != area.text || !area.isEditable || area.markdownComposing) return
        change(edit.start, edit.end, edit.text, edit.start, edit.start + edit.text.length)
    }

}
