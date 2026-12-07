package org.telegram.messenger;

import android.text.Layout;
import android.text.Spanned;
import android.text.TextUtils;

import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_iv;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;

/**
 * Quoting a fragment of a rich message: quote_rich is a list of RichText fragments, one per quoted text node
 * of the original in document order. The first fragment may be a suffix of its node, the last one a prefix,
 * the ones in between are the original nodes as they are.
 */
public class RichQuote {

    public static final int MAX_FRAGMENTS = 32;

    public final ArrayList<TL_iv.RichText> fragments;
    public final int offset;

    private RichQuote(ArrayList<TL_iv.RichText> fragments, int offset) {
        this.fragments = fragments;
        this.offset = offset;
    }

    /* ---------- quotable nodes ---------- */

    public static ArrayList<TL_iv.RichText> collectNodes(TL_iv.RichMessage message) {
        final ArrayList<TL_iv.RichText> out = new ArrayList<>();
        if (message != null) {
            collect(message.blocks, out);
        }
        return out;
    }

    private static void collect(ArrayList<TL_iv.PageBlock> blocks, ArrayList<TL_iv.RichText> out) {
        if (blocks == null) return;
        for (TL_iv.PageBlock block : blocks) {
            collect(block, out);
        }
    }

    private static void collect(TL_iv.PageBlock block, ArrayList<TL_iv.RichText> out) {
        if (
            block instanceof TL_iv.pageBlockParagraph ||
            block instanceof TL_iv.pageBlockHeading1 || block instanceof TL_iv.pageBlockHeading2 ||
            block instanceof TL_iv.pageBlockHeading3 || block instanceof TL_iv.pageBlockHeading4 ||
            block instanceof TL_iv.pageBlockHeading5 || block instanceof TL_iv.pageBlockHeading6 ||
            block instanceof TL_iv.pageBlockFooter || block instanceof TL_iv.pageBlockThinking ||
            block instanceof TL_iv.pageBlockPreformatted
        ) {
            add(block.text, out);
        } else if (block instanceof TL_iv.pageBlockMath) {
            final String source = ((TL_iv.pageBlockMath) block).source;
            if (!TextUtils.isEmpty(source)) {
                final TL_iv.textMath math = new TL_iv.textMath();
                math.source = source;
                out.add(math);
            }
        } else if (block instanceof TL_iv.pageBlockBlockquote) {
            add(block.text, out);
            add(((TL_iv.pageBlockBlockquote) block).caption, out);
        } else if (block instanceof TL_iv.pageBlockBlockquoteBlocks) {
            collect(((TL_iv.pageBlockBlockquoteBlocks) block).blocks, out);
            add(((TL_iv.pageBlockBlockquoteBlocks) block).caption, out);
        } else if (block instanceof TL_iv.pageBlockPullquote) {
            add(block.text, out);
            add(((TL_iv.pageBlockPullquote) block).caption, out);
        } else if (block instanceof TL_iv.pageBlockList) {
            for (TL_iv.PageListItem item : ((TL_iv.pageBlockList) block).items) {
                if (item instanceof TL_iv.TL_pageListItemText) {
                    add(((TL_iv.TL_pageListItemText) item).text, out);
                } else if (item instanceof TL_iv.TL_pageListItemBlocks) {
                    collect(((TL_iv.TL_pageListItemBlocks) item).blocks, out);
                }
            }
        } else if (block instanceof TL_iv.pageBlockOrderedList) {
            for (TL_iv.PageListOrderedItem item : ((TL_iv.pageBlockOrderedList) block).items) {
                if (item instanceof TL_iv.TL_pageListOrderedItemText) {
                    add(((TL_iv.TL_pageListOrderedItemText) item).text, out);
                } else if (item instanceof TL_iv.TL_pageListOrderedItemBlocks) {
                    collect(((TL_iv.TL_pageListOrderedItemBlocks) item).blocks, out);
                }
            }
        } else if (block instanceof TL_iv.pageBlockTable) {
            final TL_iv.pageBlockTable table = (TL_iv.pageBlockTable) block;
            add(table.title, out);
            for (TL_iv.pageTableRow row : table.rows) {
                for (TL_iv.pageTableCell cell : row.cells) {
                    add(cell.text, out);
                }
            }
        } else if (block instanceof TL_iv.pageBlockDetails) {
            add(((TL_iv.pageBlockDetails) block).title, out);
            collect(((TL_iv.pageBlockDetails) block).blocks, out);
        } else if (
            block instanceof TL_iv.pageBlockPhoto || block instanceof TL_iv.pageBlockVideo ||
            block instanceof TL_iv.pageBlockAudio || block instanceof TL_iv.pageBlockMap
        ) {
            addCaption(block.caption, out);
        } else if (block instanceof TL_iv.pageBlockCollage) {
            collect(((TL_iv.pageBlockCollage) block).items, out);
            addCaption(block.caption, out);
        } else if (block instanceof TL_iv.pageBlockSlideshow) {
            collect(((TL_iv.pageBlockSlideshow) block).items, out);
            addCaption(block.caption, out);
        }
    }

    private static void addCaption(TL_iv.PageCaption caption, ArrayList<TL_iv.RichText> out) {
        if (caption == null) return;
        add(caption.text, out);
        add(caption.credit, out);
    }

    private static void add(TL_iv.RichText text, ArrayList<TL_iv.RichText> out) {
        if (text != null && flatLength(text) > 0) {
            out.add(text);
        }
    }

    /* ---------- flat text ---------- */

    public static String flatText(TL_iv.RichText text) {
        final StringBuilder sb = new StringBuilder();
        appendFlat(text, sb, null);
        return sb.toString();
    }

    public static int flatLength(TL_iv.RichText text) {
        return flatText(text).length();
    }

    /** Fragments joined with \n, as plain text with entities, for displaying the quote. */
    public static String flatText(ArrayList<TL_iv.RichText> fragments, ArrayList<TLRPC.MessageEntity> entities) {
        final StringBuilder sb = new StringBuilder();
        if (fragments != null) {
            for (int i = 0; i < fragments.size(); ++i) {
                if (i > 0) sb.append('\n');
                appendFlat(fragments.get(i), sb, entities);
            }
        }
        return sb.toString();
    }

    private static void appendFlat(TL_iv.RichText text, StringBuilder sb, ArrayList<TLRPC.MessageEntity> entities) {
        if (text == null || text instanceof TL_iv.textEmpty || text instanceof TL_iv.textImage) {
            return;
        }
        if (text instanceof TL_iv.textPlain) {
            final String s = ((TL_iv.textPlain) text).text;
            if (s != null) sb.append(s);
            return;
        }
        if (text instanceof TL_iv.textMath) {
            final String s = ((TL_iv.textMath) text).source;
            if (s != null) sb.append(s);
            return;
        }
        final int start = sb.length();
        if (text instanceof TL_iv.textCustomEmoji) {
            final TL_iv.textCustomEmoji emoji = (TL_iv.textCustomEmoji) text;
            sb.append(TextUtils.isEmpty(emoji.alt) ? "😀" : emoji.alt);
            if (entities != null) {
                final TLRPC.TL_messageEntityCustomEmoji entity = new TLRPC.TL_messageEntityCustomEmoji();
                entity.document_id = emoji.document_id;
                addEntity(entities, entity, start, sb.length());
            }
            return;
        }
        if (text instanceof TL_iv.textConcat) {
            for (TL_iv.RichText child : text.texts) {
                appendFlat(child, sb, entities);
            }
            return;
        }
        if (text instanceof TL_iv.textDiff) {
            final TL_iv.textDiff diff = (TL_iv.textDiff) text;
            appendFlat(isEmptyText(diff.text) ? diff.old_text : diff.text, sb, entities);
            return;
        }
        appendFlat(text.text, sb, entities);
        if (entities == null) return;
        final TLRPC.MessageEntity entity;
        if (text instanceof TL_iv.textBold) {
            entity = new TLRPC.TL_messageEntityBold();
        } else if (text instanceof TL_iv.textItalic) {
            entity = new TLRPC.TL_messageEntityItalic();
        } else if (text instanceof TL_iv.textUnderline) {
            entity = new TLRPC.TL_messageEntityUnderline();
        } else if (text instanceof TL_iv.textStrike) {
            entity = new TLRPC.TL_messageEntityStrike();
        } else if (text instanceof TL_iv.textFixed) {
            entity = new TLRPC.TL_messageEntityCode();
        } else if (text instanceof TL_iv.textSpoiler) {
            entity = new TLRPC.TL_messageEntitySpoiler();
        } else if (text instanceof TL_iv.textUrl) {
            entity = new TLRPC.TL_messageEntityTextUrl();
            entity.url = ((TL_iv.textUrl) text).url;
        } else {
            entity = null;
        }
        if (entity != null) {
            addEntity(entities, entity, start, sb.length());
        }
    }

    private static void addEntity(ArrayList<TLRPC.MessageEntity> entities, TLRPC.MessageEntity entity, int start, int end) {
        if (end <= start) return;
        entity.offset = start;
        entity.length = end - start;
        entities.add(entity);
    }

    /** Fills quote_text and quote_entities from quote_rich, so the reply header can be displayed like a plain quote. */
    public static void fillFlat(TLRPC.MessageReplyHeader header) {
        if (header == null || header.quote_rich == null || header.quote_text != null || ApplicationLoader.isAndroidTestEnvironment()) {
            return;
        }
        final ArrayList<TLRPC.MessageEntity> entities = new ArrayList<>();
        header.quote_text = flatText(header.quote_rich, entities);
        header.flags |= 64;
        header.quote_entities = entities;
        if (!entities.isEmpty()) {
            header.flags |= 128;
        }
    }

    /* ---------- standalone client ----------
     * Quoting from a selection and locating quotes need the rich message layout, which the
     * standalone client does not render: only the flat-text and copy helpers are kept. */

    private static boolean isEmptyText(TL_iv.RichText rt) {
        if (rt == null || rt instanceof TL_iv.textEmpty) {
            return true;
        }
        if (rt instanceof TL_iv.textPlain) {
            String text = ((TL_iv.textPlain) rt).text;
            return text == null || text.isEmpty();
        }
        if (rt instanceof TL_iv.textCustomEmoji) {
            return false;
        }
        if (rt instanceof TL_iv.textMath) {
            String source = ((TL_iv.textMath) rt).source;
            return source == null || source.isEmpty();
        }
        if (rt instanceof TL_iv.textConcat) {
            for (TL_iv.RichText child : ((TL_iv.textConcat) rt).texts) {
                if (!isEmptyText(child)) {
                    return false;
                }
            }
            return true;
        }
        if (rt instanceof TL_iv.textDiff) {
            TL_iv.textDiff diff = (TL_iv.textDiff) rt;
            return isEmptyText(diff.text) && isEmptyText(diff.old_text);
        }
        return isEmptyText(rt.text);
    }

    private static TL_iv.RichText copy(TL_iv.RichText text) {
        try {
            return TLObject.deepCopy(text, TL_iv.RichText::TLdeserialize);
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }

    /** textButton can't be sent in a quote, its label is quoted as plain text instead */
    private static TL_iv.RichText withoutButtons(TL_iv.RichText text) {
        if (text == null || !hasButtons(text)) {
            return text;
        }
        if (text instanceof TL_iv.textButton) {
            final TL_iv.textPlain plain = new TL_iv.textPlain();
            plain.text = flatText(text.text);
            return plain;
        }
        if (text instanceof TL_iv.textConcat) {
            final TL_iv.textConcat concat = new TL_iv.textConcat();
            for (TL_iv.RichText child : text.texts) {
                concat.texts.add(withoutButtons(child));
            }
            return concat;
        }
        final TL_iv.RichText copy = copy(text);
        if (copy == null) return null;
        copy.text = withoutButtons(text.text);
        return copy;
    }

    private static boolean hasButtons(TL_iv.RichText text) {
        if (text == null) return false;
        if (text instanceof TL_iv.textButton) return true;
        if (text instanceof TL_iv.textConcat) {
            for (TL_iv.RichText child : text.texts) {
                if (hasButtons(child)) return true;
            }
            return false;
        }
        return hasButtons(text.text);
    }

    public static ArrayList<TL_iv.RichText> copyList(ArrayList<TL_iv.RichText> list) {
        return list == null ? null : new ArrayList<>(list);
    }

    public static boolean equals(ArrayList<TL_iv.RichText> a, ArrayList<TL_iv.RichText> b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return TextUtils.equals(flatText(a, null), flatText(b, null));
    }
}
