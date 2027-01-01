package org.telegram.messenger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Shared SQL templates, chunking, and result-assembly helpers for batched
 * {@code messages_v2} album queries indexed by {@code uid_groupid_mid_messages_v2}.
 */
final class AlbumBatchQueryHelper {

    static final int GROUP_ID_BATCH_SIZE = 500;

    static final String GROUP_ID_INDEX_NAME = "uid_groupid_mid_messages_v2";
    static final String DROP_LEGACY_GROUP_ID_INDEX_SQL = "DROP INDEX IF EXISTS uid_mid_groupid_messages_v2;";
    static final String CREATE_GROUP_ID_INDEX_SQL = "CREATE INDEX IF NOT EXISTS uid_groupid_mid_messages_v2 ON messages_v2(uid, group_id, mid) WHERE group_id IS NOT NULL;";

    interface ChunkExecutor<E extends Exception> {
        void run(int start, int count) throws E;
    }

    interface GroupIdExtractor<T> {
        long getGroupId(T item);
    }

    static final class SavedTagEntry<T> {
        final long groupId;
        final T message;

        private SavedTagEntry(long groupId, T message) {
            this.groupId = groupId;
            this.message = message;
        }

        static <T> SavedTagEntry<T> forGroup(long groupId) {
            return new SavedTagEntry<>(groupId, null);
        }

        static <T> SavedTagEntry<T> forMessage(T message) {
            return new SavedTagEntry<>(0L, message);
        }
    }

    private AlbumBatchQueryHelper() {
    }

    static String buildInPlaceholders(int count) {
        if (count <= 0) {
            throw new IllegalArgumentException("count must be positive: " + count);
        }
        StringBuilder sb = new StringBuilder(count * 2 - 1);
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('?');
        }
        return sb.toString();
    }

    static String buildTopicGroupedMessagesQuery(int chunkSize) {
        return "SELECT data, group_id FROM messages_v2 WHERE uid = ? AND group_id IN ("
                + buildInPlaceholders(chunkSize)
                + ") ORDER BY +date DESC, +mid DESC";
    }

    static String buildSavedTagGroupedMessagesQuery(int chunkSize) {
        return "SELECT data, replydata, group_id FROM messages_v2 WHERE uid = ? AND group_id IN ("
                + buildInPlaceholders(chunkSize)
                + ") ORDER BY +mid DESC";
    }

    static String buildMediaGroupedMessagesQuery(int chunkSize) {
        return "SELECT data, mid, group_id FROM messages_v2 WHERE uid = ? AND group_id IN ("
                + buildInPlaceholders(chunkSize)
                + ") ORDER BY +mid DESC";
    }

    static Object[] buildDialogGroupArgs(long dialogId, List<Long> groupIds, int start, int count) {
        Object[] args = new Object[1 + count];
        args[0] = dialogId;
        for (int i = 0; i < count; i++) {
            args[1 + i] = groupIds.get(start + i);
        }
        return args;
    }

    static <E extends Exception> void forEachChunk(int totalCount, int chunkSize, ChunkExecutor<E> executor) throws E {
        if (chunkSize <= 0) {
            throw new IllegalArgumentException("chunkSize must be positive: " + chunkSize);
        }
        for (int start = 0; start < totalCount; start += chunkSize) {
            int count = Math.min(chunkSize, totalCount - start);
            executor.run(start, count);
        }
    }

    static <T> ArrayList<T> assembleSavedTagMessages(List<SavedTagEntry<T>> entries, Map<Long, List<T>> groupedMessagesById) {
        ArrayList<T> result = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            SavedTagEntry<T> entry = entries.get(i);
            if (entry.groupId != 0L) {
                List<T> groupMessages = groupedMessagesById.get(entry.groupId);
                if (groupMessages != null) {
                    result.addAll(groupMessages);
                }
            } else if (entry.message != null) {
                result.add(entry.message);
            }
        }
        return result;
    }

    static <T> void spliceGroupedMessages(
            List<T> messages,
            Collection<Long> groupIds,
            Map<Long, List<T>> groupedMessagesById,
            boolean reverseMessages,
            GroupIdExtractor<T> groupIdExtractor
    ) {
        for (long groupedId : groupIds) {
            int index = -1;
            for (int i = 0; i < messages.size(); ++i) {
                if (groupIdExtractor.getGroupId(messages.get(i)) == groupedId) {
                    index = i;
                    break;
                }
            }
            if (index < 0) {
                continue;
            }
            List<T> groupMessages = groupedMessagesById.get(groupedId);
            messages.remove(index);
            if (groupMessages != null && !groupMessages.isEmpty()) {
                if (reverseMessages) {
                    ArrayList<T> reversed = new ArrayList<>(groupMessages);
                    Collections.reverse(reversed);
                    messages.addAll(index, reversed);
                } else {
                    messages.addAll(index, groupMessages);
                }
            }
        }
    }
}
