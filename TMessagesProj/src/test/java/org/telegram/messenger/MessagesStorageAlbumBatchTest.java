package org.telegram.messenger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Regression tests for partial {@code uid_groupid_mid_messages_v2} indexing and
 * batched {@code messages_v2} album queries across {@link MessagesStorage} and
 * {@link MediaDataController}.
 */
public class MessagesStorageAlbumBatchTest {

    private static final class FakeMsg {
        final int mid;
        final long uid;
        final int date;
        final long groupId;
        final boolean hasReactions;
        boolean isPrimaryGroupMessage;

        FakeMsg(int mid, long uid, int date, long groupId, boolean hasReactions) {
            this.mid = mid;
            this.uid = uid;
            this.date = date;
            this.groupId = groupId;
            this.hasReactions = hasReactions;
        }

        FakeMsg copy() {
            FakeMsg copy = new FakeMsg(mid, uid, date, groupId, hasReactions);
            copy.isPrimaryGroupMessage = isPrimaryGroupMessage;
            return copy;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof FakeMsg)) return false;
            FakeMsg other = (FakeMsg) o;
            return mid == other.mid
                    && uid == other.uid
                    && date == other.date
                    && groupId == other.groupId
                    && hasReactions == other.hasReactions
                    && isPrimaryGroupMessage == other.isPrimaryGroupMessage;
        }

        @Override
        public int hashCode() {
            return Objects.hash(mid, uid, date, groupId, hasReactions, isPrimaryGroupMessage);
        }

        @Override
        public String toString() {
            return "FakeMsg{mid=" + mid + ",uid=" + uid + ",date=" + date
                    + ",groupId=" + groupId + ",primary=" + isPrimaryGroupMessage + "}";
        }
    }

    @Test
    public void indexDdlAndQueryTemplatesHaveExpectedShape() {
        assertEquals("uid_groupid_mid_messages_v2", AlbumBatchQueryHelper.GROUP_ID_INDEX_NAME);
        assertEquals(
                "DROP INDEX IF EXISTS uid_mid_groupid_messages_v2;",
                AlbumBatchQueryHelper.DROP_LEGACY_GROUP_ID_INDEX_SQL
        );
        assertEquals(
                "CREATE INDEX IF NOT EXISTS uid_groupid_mid_messages_v2 ON messages_v2(uid, group_id, mid) WHERE group_id IS NOT NULL;",
                AlbumBatchQueryHelper.CREATE_GROUP_ID_INDEX_SQL
        );

        String topicSql = AlbumBatchQueryHelper.buildTopicGroupedMessagesQuery(3);
        assertEquals(
                "SELECT data, group_id FROM messages_v2 WHERE uid = ? AND group_id IN (?,?,?) ORDER BY +date DESC, +mid DESC",
                topicSql
        );
        assertFalse(topicSql.contains("INDEXED BY"));

        String savedSql = AlbumBatchQueryHelper.buildSavedTagGroupedMessagesQuery(2);
        assertEquals(
                "SELECT data, replydata, group_id FROM messages_v2 WHERE uid = ? AND group_id IN (?,?) ORDER BY +mid DESC",
                savedSql
        );
        assertFalse(savedSql.contains("INDEXED BY"));

        String mediaSql = AlbumBatchQueryHelper.buildMediaGroupedMessagesQuery(2);
        assertEquals(
                "SELECT data, mid, group_id FROM messages_v2 WHERE uid = ? AND group_id IN (?,?) ORDER BY +mid DESC",
                mediaSql
        );
        assertFalse(mediaSql.contains("INDEXED BY"));
    }

    @Test
    public void chunkingRespectsBatchSizeLimitAndQueryCounts() {
        int[] totals = {0, 1, 50, 500, 501, 1000, 1205};
        int[] expectedChunks = {0, 1, 1, 1, 2, 2, 3};

        for (int t = 0; t < totals.length; t++) {
            int total = totals[t];
            List<Integer> seenCounts = new ArrayList<>();
            int[] covered = {0};
            AlbumBatchQueryHelper.forEachChunk(total, AlbumBatchQueryHelper.GROUP_ID_BATCH_SIZE, (start, count) -> {
                assertEquals(covered[0], start);
                assertTrue(count > 0 && count <= AlbumBatchQueryHelper.GROUP_ID_BATCH_SIZE);
                seenCounts.add(count);
                covered[0] += count;
            });
            assertEquals("chunk count for total=" + total, expectedChunks[t], seenCounts.size());
            assertEquals("total items covered for total=" + total, total, covered[0]);
        }

        List<Long> groupIds = Arrays.asList(10L, 20L, 30L, 40L);
        Object[] args = AlbumBatchQueryHelper.buildDialogGroupArgs(-100123L, groupIds, 1, 2);
        assertEquals(3, args.length);
        assertEquals(-100123L, args[0]);
        assertEquals(20L, args[1]);
        assertEquals(30L, args[2]);
    }

    @Test
    public void topicAndTopicUpdateBatchingMatchesUnbatchedReference() {
        List<FakeMsg> table = Arrays.asList(
                new FakeMsg(101, -1001L, 1000, 500L, false),
                new FakeMsg(102, -1001L, 1000, 500L, false),
                new FakeMsg(103, -1001L, 1005, 500L, false),
                new FakeMsg(201, -1001L, 900, 600L, false),
                new FakeMsg(202, -1001L, 950, 600L, false),
                new FakeMsg(301, -1002L, 1200, 500L, false),
                new FakeMsg(302, -1002L, 1200, 500L, false)
        );

        // Simulated topic updates across two dialogs, including duplicate group_id and an empty group (999L).
        long[][] requests = {
                {-1001L, 500L},
                {-1001L, 600L},
                {-1001L, 500L}, // duplicate group_id in same dialog
                {-1001L, 999L}, // empty group (no rows in messages_v2)
                {-1002L, 500L}, // same group_id in a different dialog
        };

        // Unbatched N+1 reference:
        List<List<FakeMsg>> expectedPerRequest = new ArrayList<>();
        for (long[] req : requests) {
            List<FakeMsg> rows = queryTopicRows(table, req[0], Collections.singleton(req[1]));
            expectedPerRequest.add(rows.isEmpty() ? null : rows);
        }

        // Batched implementation (1 query per dialog):
        Map<Long, LinkedHashSet<Long>> groupsByDialog = new LinkedHashMap<>();
        for (long[] req : requests) {
            groupsByDialog.computeIfAbsent(req[0], k -> new LinkedHashSet<>()).add(req[1]);
        }
        int queryCount = 0;
        Map<Long, Map<Long, List<FakeMsg>>> batchedResults = new HashMap<>();
        for (Map.Entry<Long, LinkedHashSet<Long>> entry : groupsByDialog.entrySet()) {
            long dialogId = entry.getKey();
            List<Long> groupIds = new ArrayList<>(entry.getValue());
            Map<Long, List<FakeMsg>> byGroup = new HashMap<>();
            int[] perDialogQueries = {0};
            AlbumBatchQueryHelper.forEachChunk(groupIds.size(), AlbumBatchQueryHelper.GROUP_ID_BATCH_SIZE, (start, count) -> {
                perDialogQueries[0]++;
                HashSet<Long> chunkSet = new HashSet<>(groupIds.subList(start, start + count));
                for (FakeMsg row : queryTopicRows(table, dialogId, chunkSet)) {
                    byGroup.computeIfAbsent(row.groupId, k -> new ArrayList<>()).add(row);
                }
            });
            queryCount += perDialogQueries[0];
            batchedResults.put(dialogId, byGroup);
        }

        assertEquals(2, queryCount); // 1 query per dialog instead of 5
        for (int i = 0; i < requests.length; i++) {
            List<FakeMsg> actual = batchedResults.get(requests[i][0]).get(requests[i][1]);
            assertEquals("request " + i, expectedPerRequest.get(i), actual);
        }
        assertNull(batchedResults.get(-1001L).get(999L));
        // Verify +date DESC, +mid DESC order for group 500 in dialog -1001: 103 (date 1005), 102 (date 1000), 101 (date 1000)
        List<FakeMsg> g500 = batchedResults.get(-1001L).get(500L);
        assertNotNull(g500);
        assertEquals(Arrays.asList(103, 102, 101), Arrays.asList(g500.get(0).mid, g500.get(1).mid, g500.get(2).mid));
    }

    @Test
    public void searchSavedByTagBatchingPreservesOrderDuplicatesEmptyGroupsAndPrimaryFlag() {
        long selfId = 42L;
        List<FakeMsg> table = Arrays.asList(
                new FakeMsg(50, selfId, 100, 1000L, true),
                new FakeMsg(49, selfId, 100, 1000L, false),
                new FakeMsg(48, selfId, 100, 1000L, false),
                new FakeMsg(40, selfId, 90, 0L, true),
                new FakeMsg(30, selfId, 80, 2000L, false),
                new FakeMsg(29, selfId, 80, 2000L, true),
                new FakeMsg(10, selfId, 70, 0L, false)
        );

        // Outer tag query rows (ordered by m.mid DESC):
        // includes group 1000, standalone 40, duplicate group 1000, empty group 9999, group 2000, standalone 10.
        List<FakeMsg> outerRows = Arrays.asList(
                new FakeMsg(50, selfId, 100, 1000L, true),
                new FakeMsg(40, selfId, 90, 0L, true),
                new FakeMsg(49, selfId, 100, 1000L, false), // duplicate group_id in outer results
                new FakeMsg(35, selfId, 85, 9999L, false), // empty group (deleted/missing rows)
                new FakeMsg(29, selfId, 80, 2000L, true),
                new FakeMsg(10, selfId, 70, 0L, false)
        );

        for (boolean includeGroups : new boolean[]{true, false}) {
            // Unbatched N+1 reference:
            List<FakeMsg> expected = new ArrayList<>();
            for (FakeMsg row : outerRows) {
                if (row.groupId != 0 && includeGroups) {
                    for (FakeMsg gm : queryByMidDesc(table, selfId, Collections.singleton(row.groupId))) {
                        FakeMsg copy = gm.copy();
                        if (copy.hasReactions) {
                            copy.isPrimaryGroupMessage = true;
                        }
                        expected.add(copy);
                    }
                } else {
                    expected.add(row.copy());
                }
            }

            // Batched implementation:
            List<AlbumBatchQueryHelper.SavedTagEntry<FakeMsg>> entries = new ArrayList<>();
            List<Long> distinctGroupIds = new ArrayList<>();
            HashSet<Long> seen = new HashSet<>();
            for (FakeMsg row : outerRows) {
                if (row.groupId != 0 && includeGroups) {
                    entries.add(AlbumBatchQueryHelper.SavedTagEntry.forGroup(row.groupId));
                    if (seen.add(row.groupId)) {
                        distinctGroupIds.add(row.groupId);
                    }
                } else {
                    entries.add(AlbumBatchQueryHelper.SavedTagEntry.forMessage(row.copy()));
                }
            }
            Map<Long, List<FakeMsg>> groupedById = new HashMap<>();
            int[] queryCount = {0};
            AlbumBatchQueryHelper.forEachChunk(distinctGroupIds.size(), AlbumBatchQueryHelper.GROUP_ID_BATCH_SIZE, (start, count) -> {
                queryCount[0]++;
                HashSet<Long> chunkSet = new HashSet<>(distinctGroupIds.subList(start, start + count));
                for (FakeMsg gm : queryByMidDesc(table, selfId, chunkSet)) {
                    FakeMsg copy = gm.copy();
                    if (copy.hasReactions) {
                        copy.isPrimaryGroupMessage = true;
                    }
                    groupedById.computeIfAbsent(copy.groupId, k -> new ArrayList<>()).add(copy);
                }
            });

            List<FakeMsg> actual = AlbumBatchQueryHelper.assembleSavedTagMessages(entries, groupedById);
            assertEquals("includeGroups=" + includeGroups, expected, actual);
            assertEquals(includeGroups ? 1 : 0, queryCount[0]);
        }
    }

    @Test
    public void loadMediaDatabaseBatchingPreservesOrderReverseAndEmptyGroups() {
        long uid = 42L;
        List<FakeMsg> table = Arrays.asList(
                new FakeMsg(50, uid, 100, 1000L, false),
                new FakeMsg(49, uid, 100, 1000L, false),
                new FakeMsg(48, uid, 100, 1000L, false),
                new FakeMsg(30, uid, 80, 2000L, false),
                new FakeMsg(29, uid, 80, 2000L, false)
        );

        for (boolean reverseMessages : new boolean[]{false, true}) {
            // Initial res.messages from media_v4 cursor:
            List<FakeMsg> initial = Arrays.asList(
                    new FakeMsg(60, uid, 110, 0L, false),
                    new FakeMsg(50, uid, 100, 1000L, false),
                    new FakeMsg(40, uid, 90, 9999L, false), // empty group
                    new FakeMsg(35, uid, 85, 0L, false),
                    new FakeMsg(30, uid, 80, 2000L, false),
                    new FakeMsg(29, uid, 80, 2000L, false), // duplicate group_id in res.messages
                    new FakeMsg(10, uid, 70, 0L, false)
            );

            List<FakeMsg> expected = new ArrayList<>();
            LinkedHashSet<Long> groupsToLoad = new LinkedHashSet<>();
            for (FakeMsg m : initial) {
                if (m.groupId != 0) {
                    groupsToLoad.add(m.groupId);
                }
                if (reverseMessages) {
                    expected.add(0, m.copy());
                } else {
                    expected.add(m.copy());
                }
            }
            List<FakeMsg> actual = new ArrayList<>();
            for (FakeMsg m : expected) {
                actual.add(m.copy());
            }

            // Unbatched N+1 reference:
            for (long groupedId : groupsToLoad) {
                int index = -1;
                for (int i = 0; i < expected.size(); i++) {
                    if (expected.get(i).groupId == groupedId) {
                        index = i;
                        break;
                    }
                }
                if (index < 0) continue;
                List<FakeMsg> groupMessages = queryByMidDesc(table, uid, Collections.singleton(groupedId));
                if (reverseMessages) {
                    Collections.reverse(groupMessages);
                }
                expected.remove(index);
                expected.addAll(index, groupMessages);
            }

            // Batched implementation:
            List<Long> groupIds = new ArrayList<>(groupsToLoad);
            Map<Long, List<FakeMsg>> messagesByGroupId = new HashMap<>();
            int[] queryCount = {0};
            AlbumBatchQueryHelper.forEachChunk(groupIds.size(), AlbumBatchQueryHelper.GROUP_ID_BATCH_SIZE, (start, count) -> {
                queryCount[0]++;
                HashSet<Long> chunkSet = new HashSet<>(groupIds.subList(start, start + count));
                for (FakeMsg m : queryByMidDesc(table, uid, chunkSet)) {
                    messagesByGroupId.computeIfAbsent(m.groupId, k -> new ArrayList<>()).add(m.copy());
                }
            });
            AlbumBatchQueryHelper.spliceGroupedMessages(actual, groupIds, messagesByGroupId, reverseMessages, m -> m.groupId);

            assertEquals(1, queryCount[0]);
            assertEquals("reverseMessages=" + reverseMessages, expected, actual);
        }
    }

    @Test
    public void sqliteQueryPlansUsePartialGroupIdIndexAcrossAllSevenQueryShapes() throws Exception {
        if (!isSqlite3Available()) {
            return;
        }
        String schema = ""
                + "CREATE TABLE messages_v2(mid INTEGER, uid INTEGER, read_state INTEGER, send_state INTEGER, "
                + "date INTEGER, data BLOB, out INTEGER, ttl INTEGER, media INTEGER, replydata BLOB, imp INTEGER, "
                + "mention INTEGER, forwards INTEGER, replies_data BLOB, thread_reply_id INTEGER, is_channel INTEGER, "
                + "reply_to_message_id INTEGER, custom_params BLOB, group_id INTEGER, reply_to_story_id INTEGER, "
                + "PRIMARY KEY(mid, uid));\n"
                + "CREATE INDEX uid_mid_read_out_idx_messages_v2 ON messages_v2(uid, mid, read_state, out);\n"
                + "CREATE INDEX uid_date_mid_idx_messages_v2 ON messages_v2(uid, date, mid);\n"
                + "CREATE INDEX mid_out_idx_messages_v2 ON messages_v2(mid, out);\n"
                + "CREATE INDEX task_idx_messages_v2 ON messages_v2(uid, out, read_state, ttl, date, send_state);\n"
                + "CREATE INDEX send_state_idx_messages_v2 ON messages_v2(mid, send_state, date);\n"
                + "CREATE INDEX uid_mention_idx_messages_v2 ON messages_v2(uid, mention, read_state);\n"
                + "CREATE INDEX is_channel_idx_messages_v2 ON messages_v2(mid, is_channel);\n"
                + "CREATE INDEX reply_to_idx_messages_v2 ON messages_v2(mid, reply_to_message_id);\n"
                + "CREATE INDEX idx_to_reply_messages_v2 ON messages_v2(reply_to_message_id, mid);\n"
                + "CREATE INDEX uid_mid_groupid_messages_v2 ON messages_v2(uid, mid, group_id);\n"
                + "CREATE INDEX unread_idx_messages_v2 ON messages_v2(uid, mid, date) WHERE out = 0 AND read_state IN(0,2);\n"
                + "CREATE INDEX unsent_idx_messages_v2 ON messages_v2(send_state, mid) WHERE send_state IN (1,3);\n"
                // Simulate DEFERRED_INDEXES atomic upgrade transaction:
                + "BEGIN IMMEDIATE;\n"
                + AlbumBatchQueryHelper.DROP_LEGACY_GROUP_ID_INDEX_SQL + "\n"
                + AlbumBatchQueryHelper.CREATE_GROUP_ID_INDEX_SQL + "\n"
                + "COMMIT;\n";

        String[] queries = {
                // 1 & 2: loadGroupedMessagesForTopics & loadGroupedMessagesForTopicUpdates
                "SELECT data, group_id FROM messages_v2 WHERE uid = 1 AND group_id IN (10, 20, 30) ORDER BY +date DESC, +mid DESC",
                // 3: searchSavedByTag
                "SELECT data, replydata, group_id FROM messages_v2 WHERE uid = 1 AND group_id IN (10, 20, 30) ORDER BY +mid DESC",
                // 4: MediaDataController.loadMediaDatabase
                "SELECT data, mid, group_id FROM messages_v2 WHERE uid = 1 AND group_id IN (10, 20, 30) ORDER BY +mid DESC",
                // 5: getDialogs
                "SELECT uid, data, read_state, mid, send_state, date, replydata, group_id FROM messages_v2 WHERE uid = 1 AND group_id = 10 OR uid = 2 AND group_id = 20 ORDER BY date DESC",
                // 6: loadDialogsByIds
                "SELECT uid, data, read_state, mid, send_state, date, replydata FROM messages_v2 WHERE uid = 1 AND group_id = 10 OR uid = 2 AND group_id = 20 ORDER BY date DESC",
                // 7: updateDialogsWithDeletedMessagesInternal
                "SELECT uid, data, read_state, mid, send_state, date, group_id FROM messages_v2 WHERE uid = 1 AND group_id = 10 OR uid = 2 AND group_id = 20",
        };

        StringBuilder script = new StringBuilder(schema);
        script.append("SELECT name FROM sqlite_master WHERE type='index' AND name IN ('uid_mid_groupid_messages_v2', 'uid_groupid_mid_messages_v2');\n");
        for (int i = 0; i < queries.length; i++) {
            script.append("SELECT 'PLAN_").append(i).append("';\n");
            script.append("EXPLAIN QUERY PLAN ").append(queries[i]).append(";\n");
        }

        String output = runSqlite3(script.toString());
        assertTrue("partial index should exist after deferred upgrade", output.contains("uid_groupid_mid_messages_v2"));
        assertFalse("legacy index should be dropped after deferred upgrade", output.contains("uid_mid_groupid_messages_v2"));
        for (int i = 0; i < queries.length; i++) {
            String marker = "PLAN_" + i;
            int start = output.indexOf(marker);
            assertTrue("missing marker " + marker, start >= 0);
            int end = (i + 1 < queries.length) ? output.indexOf("PLAN_" + (i + 1), start) : output.length();
            String section = output.substring(start, end);
            assertTrue(
                    "query " + i + " must use uid_groupid_mid_messages_v2 (uid=? AND group_id=?), got:\n" + section,
                    section.contains("SEARCH messages_v2 USING INDEX uid_groupid_mid_messages_v2 (uid=? AND group_id=?)")
            );
            assertFalse(
                    "query " + i + " must not fall back to full-dialog uid=? scan, got:\n" + section,
                    section.contains("(uid=?)")
            );
        }

        // Negative check: removing uid_groupid_mid_messages_v2 causes fallback to a full-dialog uid=? scan.
        String droppedOutput = runSqlite3(schema
                + "DROP INDEX uid_groupid_mid_messages_v2;\n"
                + "EXPLAIN QUERY PLAN " + queries[0] + ";\n");
        assertFalse(droppedOutput.contains("uid_groupid_mid_messages_v2"));
        assertTrue("expected fallback to (uid=?) scan when partial index is missing, got:\n" + droppedOutput,
                droppedOutput.contains("(uid=?)"));
    }

    private static List<FakeMsg> queryTopicRows(List<FakeMsg> table, long uid, Set<Long> groupIds) {
        List<FakeMsg> out = new ArrayList<>();
        for (FakeMsg m : table) {
            if (m.uid == uid && groupIds.contains(m.groupId)) {
                out.add(m);
            }
        }
        out.sort((a, b) -> {
            int cmp = Integer.compare(b.date, a.date);
            return cmp != 0 ? cmp : Integer.compare(b.mid, a.mid);
        });
        return out;
    }

    private static List<FakeMsg> queryByMidDesc(List<FakeMsg> table, long uid, Set<Long> groupIds) {
        List<FakeMsg> out = new ArrayList<>();
        for (FakeMsg m : table) {
            if (m.uid == uid && groupIds.contains(m.groupId)) {
                out.add(m);
            }
        }
        out.sort((a, b) -> Integer.compare(b.mid, a.mid));
        return out;
    }

    private static boolean isSqlite3Available() {
        try {
            Process p = new ProcessBuilder("sqlite3", "--version").start();
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static String runSqlite3(String sql) throws Exception {
        Process p = new ProcessBuilder("sqlite3", ":memory:").redirectErrorStream(true).start();
        p.getOutputStream().write(sql.getBytes(StandardCharsets.UTF_8));
        p.getOutputStream().close();
        StringBuilder out = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                out.append(line).append('\n');
            }
        }
        int exit = p.waitFor();
        assertEquals("sqlite3 exited with error:\n" + out, 0, exit);
        return out.toString();
    }
}
