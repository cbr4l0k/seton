package com.seton.app.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.seton.app.R
import org.commonmark.ext.autolink.AutolinkExtension
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.task.list.items.TaskListItemMarker
import org.commonmark.ext.task.list.items.TaskListItemsExtension
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.Parser

private val parser: Parser = Parser.builder()
    .extensions(
        listOf(
            AutolinkExtension.create(),
            // One tilde is more often "about" than a deletion.
            StrikethroughExtension.builder().requireTwoTildes(true).build(),
            TaskListItemsExtension.create(),
        )
    )
    // Each open block nests the layout one deeper.
    .maxOpenBlockParsers(24)
    .build()

/** [text] rendered as Markdown, in the editor's typography so switching modes doesn't jump. */
@Composable
internal fun Markdown(text: String, onOpenLink: (String) -> Unit, modifier: Modifier = Modifier) {
    val document = remember(text) { parser.parse(text) }
    SelectionContainer(modifier) { Blocks(document, onOpenLink) }
}

@Composable
private fun Blocks(parent: Node, onOpenLink: (String) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        parent.children().forEach { Block(it, onOpenLink) }
    }
}

@Composable
private fun Block(node: Node, onOpenLink: (String) -> Unit) {
    val prose = MaterialTheme.typography.bodyLarge
    when (node) {
        is Paragraph -> Text(inline(node, onOpenLink), style = prose)
        is Heading -> Text(
            inline(node, onOpenLink),
            Modifier.padding(top = if (node.previous == null) 0.dp else 6.dp).semantics { heading() },
            style = prose.heading(node.level),
        )
        is BulletList -> Items(node, node.isTight, onOpenLink) { "•" }
        is OrderedList -> {
            val first = node.markerStartNumber ?: 1
            Items(node, node.isTight, onOpenLink) { "${first + it}${node.markerDelimiter ?: "."}" }
        }
        is BlockQuote -> Blocks(node, onOpenLink, Modifier.quoteRule())
        is FencedCodeBlock -> CodeBlock(node.literal)
        is IndentedCodeBlock -> CodeBlock(node.literal)
        is HtmlBlock -> CodeBlock(node.literal)
        is ThematicBreak -> HorizontalDivider(Modifier.padding(vertical = 6.dp))
    }
}

/** The desktop's heading sizes. */
private fun TextStyle.heading(level: Int): TextStyle {
    val scale = when (level) {
        1 -> 1.6f
        2 -> 1.3f
        3 -> 1.12f
        else -> 1f
    }
    return copy(fontSize = fontSize * scale, lineHeight = fontSize * scale * 1.35f, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun Items(list: Node, tight: Boolean, onOpenLink: (String) -> Unit, marker: (Int) -> String) {
    Column(verticalArrangement = Arrangement.spacedBy(if (tight) 4.dp else 12.dp)) {
        list.children().forEachIndexed { index, item ->
            Row {
                DisableSelection {
                    val task = item.firstChild as? TaskListItemMarker
                    if (task != null) {
                        Checkbox(task.isChecked)
                    } else {
                        Text(
                            marker(index),
                            Modifier.widthIn(min = 28.dp).padding(end = 8.dp),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Column(
                    Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(if (tight) 4.dp else 12.dp),
                ) { item.children().forEach { Block(it, onOpenLink) } }
            }
        }
    }
}

@Composable
private fun Checkbox(checked: Boolean) {
    val firstLine = with(LocalDensity.current) { MaterialTheme.typography.bodyLarge.lineHeight.toDp() }
    Box(Modifier.padding(end = 8.dp).height(firstLine), Alignment.Center) {
        Icon(
            painterResource(if (checked) R.drawable.ic_checkbox_checked else R.drawable.ic_checkbox),
            stringResource(if (checked) R.string.task_done else R.string.task_to_do),
            Modifier.size(20.dp),
            tint = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
        )
    }
}

/** Long lines scroll sideways: wrapping changes how code reads. */
@Composable
private fun CodeBlock(code: String) {
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Text(
            code.trimEnd('\n'),
            style = MaterialTheme.typography.bodyMedium.copy(
                fontFamily = FontFamily.Monospace,
                lineHeight = 21.sp,
                letterSpacing = 0.sp,
            ),
            softWrap = false,
        )
    }
}

/** The rule beside someone else's words. */
@Composable
internal fun Modifier.quoteRule(color: Color = MaterialTheme.colorScheme.outline): Modifier =
    drawBehind {
        val width = 2.dp.toPx()
        val x = if (layoutDirection == LayoutDirection.Ltr) 0f else size.width - width
        drawRect(color, Offset(x, 0f), Size(width, size.height))
    }.padding(start = 14.dp)

@Composable
private fun inline(block: Node, onOpenLink: (String) -> Unit): AnnotatedString {
    val colors = MaterialTheme.colorScheme
    return remember(block, colors, onOpenLink) {
        val link = TextLinkStyles(SpanStyle(colors.primary, textDecoration = TextDecoration.Underline))
        val code = SpanStyle(
            fontFamily = FontFamily.Monospace, fontSize = 15.sp, background = colors.surfaceContainer,
        )
        buildAnnotatedString { InlineWriter(this, link, code, onOpenLink).write(block) }
    }
}

private class InlineWriter(
    private val out: AnnotatedString.Builder,
    private val linkStyles: TextLinkStyles,
    private val code: SpanStyle,
    private val onOpenLink: (String) -> Unit,
) {
    fun write(parent: Node): Unit = parent.children().forEach { node ->
        when (node) {
            is org.commonmark.node.Text -> out.append(node.literal)
            // CommonMark joins these lines, but in a note a new line was meant.
            is SoftLineBreak, is HardLineBreak -> out.append('\n')
            is Emphasis -> styled(SpanStyle(fontStyle = FontStyle.Italic), node)
            is StrongEmphasis -> styled(SpanStyle(fontWeight = FontWeight.Bold), node)
            is Strikethrough -> styled(SpanStyle(textDecoration = TextDecoration.LineThrough), node)
            is Code -> out.withStyle(code) { append(node.literal) }
            is Link -> link(node.destination) { write(node) }
            // The app can't fetch it, so it becomes a link, unless it is already inside one.
            is Image -> if (node.parent is Link) write(node) else link(node.destination) {
                if (node.firstChild == null) out.append(node.destination) else write(node)
            }
            is HtmlInline -> out.append(node.literal)
            else -> write(node)
        }
    }

    private fun styled(style: SpanStyle, node: Node) {
        out.withStyle(style) { write(node) }
    }

    private fun link(url: String, text: () -> Unit) {
        out.withLink(LinkAnnotation.Url(url, linkStyles) { onOpenLink(url) }) { text() }
    }
}

private fun Node.children(): Sequence<Node> = generateSequence(firstChild) { it.next }
