package org.telegram.messenger;

import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;

import androidx.annotation.NonNull;

import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_iv;

import java.util.ArrayList;

/** UI-free reply quote model extracted from ChatActivity.ReplyQuote. */
public class ReplyQuote {

    public final long peerId;
    public MessageObject message;
    public int start;
    public int end;
    public int task_id;
    public byte[] option_id;
    public boolean outdated;
    public boolean todo;
    public boolean poll;

    public String text;
    public ArrayList<TLRPC.MessageEntity> entities;
    public int offset;
    public int length;

    public TLRPC.TodoItem task;
    public TLRPC.PollAnswer answer;

    // Rich-message quotes (upstream 13.x) need the rich layout, which the standalone client does not render:
    // quotes are always plain here, the fields exist for the shared send/draft code.
    public boolean isRich;
    public ArrayList<TL_iv.RichText> rich;

    public int getQuoteOffset() {
        return start;
    }

    private ReplyQuote(long peerId, @NonNull MessageObject message, int start, int end) {
        this.peerId = peerId;
        this.message = message;
        this.start = start;
        this.end = end;
        this.todo = false;
        this.task_id = -1;
        update();
    }

    private ReplyQuote(long peerId, @NonNull MessageObject message, int task_id) {
        this.peerId = peerId;
        this.message = message;
        this.start = -1;
        this.end = -1;
        this.todo = true;
        this.task_id = task_id;
        update();
    }

    private ReplyQuote(long peerId, @NonNull MessageObject message, byte[] option_id) {
        this.peerId = peerId;
        this.message = message;
        this.start = -1;
        this.end = -1;
        this.poll = true;
        this.option_id = option_id;
        update();
    }

    public static ReplyQuote from(MessageObject messageObject, String text, int offset) {
        if (messageObject == null || messageObject.messageOwner == null || messageObject.messageOwner.message == null || text == null) {
            return null;
        }
        int start = MessageObject.findQuoteStart(messageObject.messageOwner.message, text, offset);
        if (start < 0) {
            return null;
        }
        return new ReplyQuote(messageObject.getDialogId(), messageObject, start, start + text.length());
    }

    public static ReplyQuote from(MessageObject messageObject, int task_id) {
        if (messageObject == null || messageObject.messageOwner == null || !(messageObject.messageOwner.media instanceof TLRPC.TL_messageMediaToDo)) {
            return null;
        }
        return new ReplyQuote(messageObject.getDialogId(), messageObject, task_id);
    }

    public static ReplyQuote fromPollOption(MessageObject messageObject, byte[] option_id) {
        if (messageObject == null || messageObject.messageOwner == null || !(messageObject.messageOwner.media instanceof TLRPC.TL_messageMediaPoll)) {
            return null;
        }
        return new ReplyQuote(messageObject.getDialogId(), messageObject, option_id);
    }

    public static ReplyQuote from(MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null || messageObject.messageOwner.message == null) {
            return null;
        }
        return from(messageObject, 0, Math.min(MessagesController.getInstance(messageObject.currentAccount).config.quoteLengthMax.get(), messageObject.messageOwner.message.length()));
    }

    public static ReplyQuote from(MessageObject messageObject, int start, int end) {
        if (messageObject == null) {
            return null;
        }
        return new ReplyQuote(messageObject.getDialogId(), messageObject, start, end);
    }

    private boolean update() {
        if (message == null || message.messageOwner == null || message.messageOwner.message == null) {
            return false;
        }
        if (todo) {
            final TLRPC.TodoItem foundItem = MessageObject.findTodoItem(message, task_id);
            if (foundItem == null) {
                return false;
            }
            task = foundItem;
            return true;
        } else if (poll) {
            final TLRPC.PollAnswer foundAnswer = MessageObject.findPollItem(message, option_id);
            if (foundAnswer == null) {
                return false;
            }
            this.answer = foundAnswer;
            return true;
        } else {
            if (end < start || end > message.messageOwner.message.length() || start > message.messageOwner.message.length() || start < 0 || end < 0) {
                return false;
            }
            final String fulltext = message.messageOwner.message;
            int realStart = Math.max(0, start);
            while (realStart < end && Character.isWhitespace(fulltext.charAt(realStart))) realStart++;
            int realEnd = Math.min(end, fulltext.length());
            while (realEnd > realStart && Character.isWhitespace(fulltext.charAt(realEnd - 1))) realEnd--;
            if (realStart == realEnd) {
                return false;
            }
            text = fulltext.substring(realStart, realEnd);
            if (entities != null) {
                entities.clear();
            }
            if (message.messageOwner.entities != null && !message.messageOwner.entities.isEmpty()) {
                for (int i = 0; i < message.messageOwner.entities.size(); ++i) {
                    TLRPC.MessageEntity entity = message.messageOwner.entities.get(i);
                    if (!AndroidUtilities.intersect1dInclusive(realStart, realEnd, entity.offset, entity.offset + entity.length)) {
                        continue;
                    }
                    TLRPC.MessageEntity newEntity;
                    if (entity instanceof TLRPC.TL_messageEntityBold) {
                        newEntity = new TLRPC.TL_messageEntityBold();
                    } else if (entity instanceof TLRPC.TL_messageEntityItalic) {
                        newEntity = new TLRPC.TL_messageEntityItalic();
                    } else if (entity instanceof TLRPC.TL_messageEntityUnderline) {
                        newEntity = new TLRPC.TL_messageEntityUnderline();
                    } else if (entity instanceof TLRPC.TL_messageEntityStrike) {
                        newEntity = new TLRPC.TL_messageEntityStrike();
                    } else if (entity instanceof TLRPC.TL_messageEntitySpoiler) {
                        newEntity = new TLRPC.TL_messageEntitySpoiler();
                    } else if (entity instanceof TLRPC.TL_messageEntityCustomEmoji) {
                        newEntity = new TLRPC.TL_messageEntityCustomEmoji();
                        ((TLRPC.TL_messageEntityCustomEmoji) newEntity).document_id = ((TLRPC.TL_messageEntityCustomEmoji) entity).document_id;
                        ((TLRPC.TL_messageEntityCustomEmoji) newEntity).document = ((TLRPC.TL_messageEntityCustomEmoji) entity).document;
                    } else {
                        continue;
                    }

                    int entityStart = entity.offset - realStart;
                    int entityEnd = entity.offset + entity.length - realStart;
                    if (entityStart < 0 && entityEnd < 0 || entityStart > realEnd && entityEnd > realEnd) {
                        continue;
                    }
                    newEntity.offset = Math.max(0, entityStart);
                    newEntity.length = Math.min(entityEnd, realEnd - realStart) - newEntity.offset;
                    if (entities == null) {
                        entities = new ArrayList<>();
                    }
                    entities.add(newEntity);
                }
            }
            offset = realStart;
            length = realEnd - realStart;
            return true;
        }
    }

    public boolean checkEdit(MessageObject message) {
        if (message == null || message.messageOwner == null || message.messageOwner.message == null) {
            return outdated = false;
        }
        if (end < start || end > message.messageOwner.message.length() || start > message.messageOwner.message.length() || start < 0 || end < 0) {
            return outdated = false;
        }
        String newText = message.messageOwner.message.substring(start, end);
        if (TextUtils.equals(text, newText)) {
            this.message = message;
            update();
            return outdated = false;
        } else {
            return outdated = true;
        }
    }

    public String getText() {
        if (poll && answer != null) {
            return answer.text != null ? answer.text.text : "";
        }
        if (todo && task != null) {
            return task.title != null ? task.title.text : "";
        }
        return text;
    }

    public Spannable getTextSpannable() {
        if (todo && task != null && task.title != null) {
            SpannableStringBuilder ssb = new SpannableStringBuilder(task.title.text);
            MessageObject.addEntitiesToText(ssb, task.title.entities, false, false, false, false);
            return ssb;
        }
        if (text == null) {
            return null;
        }
        SpannableStringBuilder ssb = new SpannableStringBuilder(text);
        if (entities != null) {
            MessageObject.addEntitiesToText(ssb, entities, false, false, false, false);
        }
        return ssb;
    }

    public ArrayList<TLRPC.MessageEntity> getEntities() {
        return entities;
    }
}
