package org.telegram.ui.expressive

import org.telegram.messenger.RichQuote
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_iv

/** A message made of blocks, such as headings, lists and tables, as the text and the formatting that a bubble can show. */
internal class RichMessageText(message: TL_iv.RichMessage) {
    private val out = StringBuilder()
    private val marks = ArrayList<TLRPC.MessageEntity>()

    /** Stands before the next text: the bullet or the number of the list item that it begins. */
    private var prefix = ""
    private var depth = 0

    init { blocks(message.blocks) }

    val text: String = out.toString()
    val entities: List<TLRPC.MessageEntity> = marks

    private fun blocks(list: ArrayList<TL_iv.PageBlock>?) = TL_iv.pageBlockGroup.unwrap(list)?.forEach(::block)

    private fun block(block: TL_iv.PageBlock) {
        when (block) {
            is TL_iv.pageBlockTitle, is TL_iv.pageBlockSubtitle, is TL_iv.pageBlockHeader, is TL_iv.pageBlockSubheader, is TL_iv.pageBlockKicker,
            is TL_iv.pageBlockHeading1, is TL_iv.pageBlockHeading2, is TL_iv.pageBlockHeading3,
            is TL_iv.pageBlockHeading4, is TL_iv.pageBlockHeading5, is TL_iv.pageBlockHeading6 -> add(block.text, TLRPC.TL_messageEntityBold())
            is TL_iv.pageBlockPreformatted -> add(block.text, TLRPC.TL_messageEntityPre())
            is TL_iv.pageBlockMath -> add(block.source.orEmpty(), mark = TLRPC.TL_messageEntityCode())
            is TL_iv.pageBlockBlockquote -> { add(block.text, TLRPC.TL_messageEntityBlockquote()); add(block.caption) }
            is TL_iv.pageBlockPullquote -> { add(block.text, TLRPC.TL_messageEntityBlockquote()); add(block.caption) }
            is TL_iv.pageBlockBlockquoteBlocks -> {
                val start = if (out.isEmpty()) 0 else out.length + gap().length
                blocks(block.blocks)
                if (out.length > start) mark(TLRPC.TL_messageEntityBlockquote(), start)
                add(block.caption)
            }
            is TL_iv.pageBlockList -> block.items.forEach { item ->
                item(sign(item.checkbox, item.checked, "• ")) {
                    when (item) {
                        is TL_iv.TL_pageListItemText -> add(item.text)
                        is TL_iv.TL_pageListItemBlocks -> blocks(item.blocks)
                    }
                }
            }
            is TL_iv.pageBlockOrderedList -> block.items.forEachIndexed { index, item ->
                val number = item.num?.trim()?.trimEnd('.')?.ifEmpty { null } ?: "${(if (block.start > 0) block.start else 1) + index}"
                item(sign(item.checkbox, item.checked, "${number}. ")) {
                    when (item) {
                        is TL_iv.TL_pageListOrderedItemText -> add(item.text)
                        is TL_iv.TL_pageListOrderedItemBlocks -> blocks(item.blocks)
                    }
                }
            }
            is TL_iv.pageBlockTable -> {
                add(block.title, TLRPC.TL_messageEntityBold())
                depth++ // Rows stand below each other without a gap.
                block.rows.forEach { row -> add(row.cells.joinToString(" | ") { RichQuote.flatText(it.text).replace('\n', ' ') }) }
                depth--
            }
            is TL_iv.pageBlockDetails -> { add(block.title, TLRPC.TL_messageEntityBold()); blocks(block.blocks) }
            is TL_iv.pageBlockDivider -> add("———")
            is TL_iv.pageBlockPhoto -> media(ExChat.photo2, block)
            is TL_iv.pageBlockVideo -> media(ExChat.video2, block)
            is TL_iv.pageBlockAudio -> media(ExChat.audio, block)
            is TL_iv.pageBlockDocument -> media(ExChat.file2, block)
            is TL_iv.pageBlockMap -> media(ExChat.location2, block)
            is TL_iv.pageBlockCollage -> { blocks(block.items); caption(block) }
            is TL_iv.pageBlockSlideshow -> { blocks(block.items); caption(block) }
            else -> add(block.text)
        }
    }

    private fun sign(box: Boolean, checked: Boolean, other: String) = if (!box) other else if (checked) "☑ " else "☐ "

    private fun item(sign: String, content: () -> Unit) {
        prefix = "  ".repeat(depth) + sign
        depth++
        content()
        depth--
        prefix = ""
    }

    private fun media(name: String, block: TL_iv.PageBlock) {
        add(name)
        caption(block)
    }

    private fun caption(block: TL_iv.PageBlock) {
        add(block.caption?.text)
        add(block.caption?.credit)
    }

    private fun gap() = if (depth > 0) "\n" else "\n\n"

    private fun add(text: TL_iv.RichText?, mark: TLRPC.MessageEntity? = null) {
        if (text == null) return
        val own = ArrayList<TLRPC.MessageEntity>()
        add(RichQuote.flatText(arrayListOf(text), own), own, mark)
    }

    private fun add(plain: String, own: List<TLRPC.MessageEntity> = emptyList(), mark: TLRPC.MessageEntity? = null) {
        if (plain.isBlank()) return
        if (out.isNotEmpty()) out.append(gap())
        out.append(prefix)
        prefix = ""
        val start = out.length
        out.append(plain)
        own.forEach { it.offset += start }
        marks.addAll(own)
        mark?.let { mark(it, start) }
    }

    private fun mark(entity: TLRPC.MessageEntity, start: Int) {
        entity.offset = start
        entity.length = out.length - start
        marks.add(entity)
    }
}
