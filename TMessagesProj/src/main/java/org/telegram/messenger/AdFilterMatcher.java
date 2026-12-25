package org.telegram.messenger;

import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_keyboard;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure message feature extraction and rule matching for the local ad filter.
 * There is deliberately no UI or database code in this class so it can be exercised by JVM tests.
 */
public final class AdFilterMatcher {
    public static final int KIND_HASHTAG = 1;
    public static final int KIND_LINK_TARGET = 2;
    public static final int KIND_MENTION = 3;
    public static final int KIND_FORWARD_FROM = 4;
    public static final int KIND_VIA_BOT = 5;
    public static final int KIND_SENDER = 6;
    public static final int KIND_TEXT_SIMILAR = 7;
    public static final int KIND_KEYWORD = 8;

    private static final Set<String> AD_HASHTAGS = new HashSet<>(Arrays.asList(
            "广告", "推广", "ad", "ads", "sponsored", "商务", "合作", "返利", "抽奖"
    ));
    private static final Set<String> PUBLIC_HOSTS = new HashSet<>(Arrays.asList(
            "t.me", "telegram.me", "telegram.dog", "github.com", "youtube.com", "youtu.be",
            "x.com", "twitter.com", "b23.tv", "bilibili.com", "mp.weixin.qq.com", "weibo.com",
            "reddit.com", "instagram.com", "facebook.com", "tiktok.com", "bit.ly", "tinyurl.com", "goo.gl"
    ));
    private static final Set<String> TELEGRAM_TWO_SEGMENT_PREFIXES = new HashSet<>(Arrays.asList(
            "+", "s", "joinchat", "c", "addlist", "addstickers", "addemoji", "boost", "invoice"
    ));
    private static final Pattern URL_PATTERN = Pattern.compile("(?i)(?:https?://|(?:t\\.me|telegram\\.me|telegram\\.dog)/)[^\\s<>\"，。！？]+");
    private static final Pattern HASHTAG_PATTERN = Pattern.compile("(?<![\\p{L}\\p{N}_])#([\\p{L}\\p{N}_]+)");
    private static final Pattern MENTION_PATTERN = Pattern.compile("(?<![\\p{L}\\p{N}_])@([A-Za-z0-9_]{1,64})");
    private static final Pattern ZERO_WIDTH_PATTERN = Pattern.compile("[\u200B-\u200F\u2060\uFEFF]");
    private static final Pattern URL_IN_TEXT_PATTERN = Pattern.compile("(?i)(?:https?://|www\\.|(?:t\\.me|telegram\\.me|telegram\\.dog)/)[^\\s，。！？]+");
    private static final Pattern NUMBER_TOKEN_PATTERN = Pattern.compile("(?<![\\p{L}\\p{N}_])\\d+(?:[./:-]\\d+)*(?![\\p{L}\\p{N}_])");
    private static final Pattern SPACE_PATTERN = Pattern.compile("[\\p{Z}\\s]+");

    private AdFilterMatcher() {
    }

    public static final class Rule {
        public final long id;
        public final long scopeDialogId;
        public final int kind;
        public final String pattern;
        public final String displayLabel;
        public final long simhash;
        public final boolean enabled;
        public final int hitCount;
        public final long createdAt;
        private final String needle;

        public Rule(long scopeDialogId, int kind, String pattern, String displayLabel) {
            this(0L, scopeDialogId, kind, pattern, displayLabel, 0L, true, 0, 0L);
        }

        public Rule(long scopeDialogId, int kind, String pattern, String displayLabel, long simhash) {
            this(0L, scopeDialogId, kind, pattern, displayLabel, simhash, true, 0, 0L);
        }

        public Rule(long id, long scopeDialogId, int kind, String pattern, String displayLabel,
                    long simhash, boolean enabled, int hitCount, long createdAt) {
            this.id = id;
            this.scopeDialogId = scopeDialogId;
            this.kind = kind;
            this.pattern = pattern == null ? "" : pattern;
            this.displayLabel = displayLabel == null ? this.pattern : displayLabel;
            this.simhash = simhash;
            this.enabled = enabled;
            this.hitCount = hitCount;
            this.createdAt = createdAt;
            needle = kind == KIND_LINK_TARGET ? normalizeLinkTarget(this.pattern) :
                    kind == KIND_KEYWORD ? foldForKeyword(this.pattern).trim() : this.pattern.trim();
        }

        public Rule withEnabled(boolean value) {
            return new Rule(id, scopeDialogId, kind, pattern, displayLabel, simhash, value, hitCount, createdAt);
        }

        public Rule withScope(long scope) {
            return new Rule(id, scope, kind, pattern, displayLabel, simhash, enabled, hitCount, createdAt);
        }
    }

    public static final class RuleDraft {
        public final long scopeDialogId;
        public final int kind;
        public final String pattern;
        public final String displayLabel;
        public final long simhash;

        public RuleDraft(long scopeDialogId, int kind, String pattern, String displayLabel) {
            this(scopeDialogId, kind, pattern, displayLabel, 0L);
        }

        public RuleDraft(long scopeDialogId, int kind, String pattern, String displayLabel, long simhash) {
            this.scopeDialogId = scopeDialogId;
            this.kind = kind;
            this.pattern = pattern == null ? "" : pattern;
            this.displayLabel = displayLabel == null ? this.pattern : displayLabel;
            this.simhash = simhash;
        }

        public RuleDraft(int kind, String pattern, String displayLabel) {
            this(0L, kind, pattern, displayLabel, 0L);
        }

        public RuleDraft withScope(long scope) {
            return new RuleDraft(scope, kind, pattern, displayLabel, simhash);
        }
    }

    public static final class Candidate {
        public final int kind;
        public final String pattern;
        public final String displayLabel;
        public final long simhash;

        public Candidate(int kind, String pattern, String displayLabel) {
            this(kind, pattern, displayLabel, 0L);
        }

        public Candidate(int kind, String pattern, String displayLabel, long simhash) {
            this.kind = kind;
            this.pattern = pattern == null ? "" : pattern;
            this.displayLabel = displayLabel == null ? this.pattern : displayLabel;
            this.simhash = simhash;
        }

        public RuleDraft toRuleDraft(long scopeDialogId) {
            return new RuleDraft(scopeDialogId, kind, pattern, displayLabel, simhash);
        }

        public RuleDraft toRuleDraft() {
            return toRuleDraft(0L);
        }
    }

    public static final class MessageFeatures {
        public final String text;
        private final String foldedText;
        public final String normalizedText;
        public final String normalizedHash;
        public final long simhash;
        public final int normalizedLength;
        public final List<String> hashtags;
        public final List<String> linkTargets;
        public final List<String> mentions;
        public final List<Long> forwardFrom;
        public final List<Long> viaBots;
        public final List<Long> senders;

        private MessageFeatures(String text, String normalizedText, String normalizedHash, long simhash,
                                List<String> hashtags, List<String> linkTargets, List<String> mentions,
                                List<Long> forwardFrom, List<Long> viaBots, List<Long> senders) {
            this.text = text;
            this.foldedText = foldForKeyword(text);
            this.normalizedText = normalizedText;
            this.normalizedHash = normalizedHash;
            this.simhash = simhash;
            this.normalizedLength = normalizedText.length();
            this.hashtags = immutable(hashtags);
            this.linkTargets = immutable(linkTargets);
            this.mentions = immutable(mentions);
            this.forwardFrom = immutable(forwardFrom);
            this.viaBots = immutable(viaBots);
            this.senders = immutable(senders);
        }

        private static <T> List<T> immutable(List<T> value) {
            return Collections.unmodifiableList(new ArrayList<>(value));
        }
    }

    public static final class MatchResult {
        public final boolean matched;
        public final Rule rule;
        public final long ruleId;

        private MatchResult(boolean matched, Rule rule) {
            this.matched = matched;
            this.rule = rule;
            this.ruleId = rule == null ? 0L : rule.id;
        }

        public static MatchResult none() {
            return new MatchResult(false, null);
        }

        public static MatchResult of(Rule rule) {
            return new MatchResult(true, rule);
        }

        public boolean isMatched() {
            return matched;
        }
    }

    public static List<Candidate> extractCandidates(long dialogId, List<TLRPC.Message> messages) {
        return extractCandidates(dialogId, messages, null);
    }

    public static List<Candidate> extractCandidates(List<TLRPC.Message> messages, long dialogId) {
        return extractCandidates(dialogId, messages, null);
    }

    public static List<Candidate> extractCandidates(long dialogId, TLRPC.Message... messages) {
        return extractCandidates(dialogId, messages == null ? Collections.emptyList() : Arrays.asList(messages), null);
    }

    public static List<Candidate> extractCandidates(long dialogId, List<TLRPC.Message> messages, TLRPC.Chat currentChat) {
        MessageFeatures features = extractFeatures(dialogId, messages, currentChat);
        ArrayList<Candidate> result = new ArrayList<>();
        for (String hashtag : features.hashtags) {
            result.add(new Candidate(KIND_HASHTAG, hashtag, "#" + hashtag));
        }
        for (String link : features.linkTargets) {
            result.add(new Candidate(KIND_LINK_TARGET, link, link));
        }
        for (String mention : features.mentions) {
            result.add(new Candidate(KIND_MENTION, mention, "@" + mention));
        }
        for (Long source : features.forwardFrom) {
            result.add(new Candidate(KIND_FORWARD_FROM, String.valueOf(source), "转发来源 " + source));
        }
        for (Long bot : features.viaBots) {
            result.add(new Candidate(KIND_VIA_BOT, String.valueOf(bot), "机器人 " + bot));
        }
        for (Long sender : features.senders) {
            result.add(new Candidate(KIND_SENDER, String.valueOf(sender), "发送人 " + sender));
        }
        if (features.normalizedLength >= 12) {
            result.add(new Candidate(KIND_TEXT_SIMILAR, features.normalizedHash, "相似文案", features.simhash));
        }
        return Collections.unmodifiableList(result);
    }

    public static MessageFeatures extractFeatures(long dialogId, List<TLRPC.Message> messages) {
        return extractFeatures(dialogId, messages, null);
    }

    public static MessageFeatures extractFeatures(long dialogId, List<TLRPC.Message> messages, TLRPC.Chat currentChat) {
        return extractFeatures(dialogId, messages, currentChat, true);
    }

    private static MessageFeatures extractFeatures(long dialogId, List<TLRPC.Message> messages, TLRPC.Chat currentChat, boolean fingerprint) {
        ArrayList<TLRPC.Message> safeMessages = new ArrayList<>();
        if (messages != null) {
            for (TLRPC.Message message : messages) if (message != null) safeMessages.add(message);
        }
        // History and push batches can present the same album in opposite orders.
        safeMessages.sort((a, b) -> Integer.compare(a.id, b.id));
        StringBuilder combined = new StringBuilder();
        LinkedHashSet<String> hashtags = new LinkedHashSet<>();
        LinkedHashSet<String> links = new LinkedHashSet<>();
        LinkedHashSet<String> mentions = new LinkedHashSet<>();
        LinkedHashSet<Long> forwardFrom = new LinkedHashSet<>();
        LinkedHashSet<Long> viaBots = new LinkedHashSet<>();
        LinkedHashSet<Long> senders = new LinkedHashSet<>();
        Set<String> ownUsernames = ownUsernames(currentChat);
        boolean broadcastChannel = currentChat != null && !currentChat.megagroup && (currentChat.broadcast || currentChat instanceof TLRPC.TL_channel || currentChat instanceof TLRPC.TL_channelForbidden);
        boolean groupLike = dialogId < 0L && !broadcastChannel;

        for (TLRPC.Message message : safeMessages) {
            String text = message.message == null ? "" : message.message;
            if (!text.isEmpty()) {
                if (combined.length() > 0) combined.append('\n');
                combined.append(text);
            }
            boolean hadEntities = message.entities != null && !message.entities.isEmpty();
            if (hadEntities) {
                for (TLRPC.MessageEntity entity : message.entities) {
                    if (entity == null) continue;
                    String entityText = substringByUtf16(text, entity.offset, entity.length);
                    if (entity instanceof TLRPC.TL_messageEntityHashtag) {
                        addHashtag(hashtags, entityText);
                    } else if (entity instanceof TLRPC.TL_messageEntityMention) {
                        addMention(mentions, entityText, ownUsernames);
                    } else if (entity instanceof TLRPC.TL_messageEntityUrl) {
                        addLink(links, entityText);
                    } else if (entity instanceof TLRPC.TL_messageEntityTextUrl) {
                        addLink(links, entity.url);
                    }
                }
            } else {
                extractRawFallback(text, hashtags, links, mentions, ownUsernames);
            }
            if (message.media instanceof TLRPC.TL_messageMediaWebPage) {
                TLRPC.WebPage page = ((TLRPC.TL_messageMediaWebPage) message.media).webpage;
                if (page != null) addLink(links, page.url);
            }
            if (message.reply_markup instanceof TLRPC.TL_replyInlineMarkup) {
                TLRPC.TL_replyInlineMarkup markup = (TLRPC.TL_replyInlineMarkup) message.reply_markup;
                if (markup.rows != null) {
                    for (TL_keyboard.KeyboardInlineButtonRow row : markup.rows) {
                        if (row == null || row.buttons == null) continue;
                        for (TL_keyboard.KeyboardInlineButton button : row.buttons) {
                            if (button == null || button.type == null) continue;
                            if (button.type instanceof TL_keyboard.TL_inlineButtonTypeUrl) {
                                addLink(links, ((TL_keyboard.TL_inlineButtonTypeUrl) button.type).url);
                            } else if (button.type instanceof TL_keyboard.TL_inlineButtonTypeUrlAuth) {
                                addLink(links, ((TL_keyboard.TL_inlineButtonTypeUrlAuth) button.type).url);
                            }
                        }
                    }
                }
            }
            if (message.fwd_from != null && message.fwd_from.from_id != null) {
                long source = DialogObject.getPeerDialogId(message.fwd_from.from_id);
                if (source != 0L) forwardFrom.add(source);
            }
            if (message.via_bot_id > 0L) viaBots.add(message.via_bot_id);
            long sender = DialogObject.getPeerDialogId(message.from_id);
            if (groupLike && !message.post && sender != 0L && !message.out && sender != dialogId) senders.add(sender);
        }
        ArrayList<String> orderedHashtags = new ArrayList<>(hashtags);
        orderedHashtags.sort(new Comparator<String>() {
            @Override
            public int compare(String left, String right) {
                boolean leftAd = AD_HASHTAGS.contains(left);
                boolean rightAd = AD_HASHTAGS.contains(right);
                if (leftAd != rightAd) return leftAd ? -1 : 1;
                return 0;
            }
        });
        String normalized = fingerprint ? normalizeText(combined.toString()) : "";
        String hash = normalized.isEmpty() ? "" : sha256(normalized);
        long simhash = normalized.length() >= 12 ? simHash(normalized) : 0L;
        return new MessageFeatures(combined.toString(), normalized, hash, simhash,
                orderedHashtags, new ArrayList<>(links), new ArrayList<>(mentions),
                new ArrayList<>(forwardFrom), new ArrayList<>(viaBots), new ArrayList<>(senders));
    }

    public static MatchResult match(long dialogId, List<TLRPC.Message> messages, List<Rule> rules) {
        return match(dialogId, messages, rules, null);
    }

    public static MatchResult match(long dialogId, List<TLRPC.Message> messages, Rule... rules) {
        return match(dialogId, messages, rules == null ? Collections.emptyList() : Arrays.asList(rules), null);
    }

    public static MatchResult match(long dialogId, List<TLRPC.Message> messages, List<Rule> rules, TLRPC.Chat currentChat) {
        if (rules == null || rules.isEmpty()) return MatchResult.none();
        boolean fingerprint = false;
        for (Rule rule : rules) {
            if (rule != null && rule.enabled && rule.kind == KIND_TEXT_SIMILAR && (rule.scopeDialogId == 0 || rule.scopeDialogId == dialogId)) {
                fingerprint = true;
                break;
            }
        }
        MessageFeatures features = null;
        for (Rule rule : rules) {
            if (rule == null || !rule.enabled || rule.scopeDialogId != 0L && rule.scopeDialogId != dialogId) continue;
            if (features == null) features = extractFeatures(dialogId, messages, currentChat, fingerprint);
            if (matches(rule, features)) return MatchResult.of(rule);
        }
        return MatchResult.none();
    }

    public static boolean matches(Rule rule, MessageFeatures features) {
        if (rule == null || features == null || !rule.enabled) return false;
        String pattern = rule.needle;
        switch (rule.kind) {
            case KIND_HASHTAG:
                return features.hashtags.contains(stripPrefix(pattern, '#').toLowerCase(Locale.ROOT));
            case KIND_LINK_TARGET:
                return features.linkTargets.contains(pattern);
            case KIND_MENTION:
                return features.mentions.contains(stripPrefix(pattern, '@').toLowerCase(Locale.ROOT));
            case KIND_FORWARD_FROM:
                return containsLong(features.forwardFrom, parseLong(pattern));
            case KIND_VIA_BOT:
                return containsLong(features.viaBots, parseLong(pattern));
            case KIND_SENDER:
                return containsLong(features.senders, parseLong(pattern));
            case KIND_TEXT_SIMILAR:
                if (features.normalizedLength < 12) return false;
                if (!pattern.isEmpty() && pattern.equals(features.normalizedHash)) return true;
                long wantedSimhash = rule.simhash;
                return wantedSimhash != 0L && features.simhash != 0L &&
                        Long.bitCount(wantedSimhash ^ features.simhash) <= 4;
            case KIND_KEYWORD:
                return pattern.length() >= 2 && features.foldedText.contains(pattern);
            default:
                return false;
        }
    }

    public static String normalizeText(String value) {
        if (value == null || value.isEmpty()) return "";
        String text = Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        text = ZERO_WIDTH_PATTERN.matcher(text).replaceAll("");
        text = URL_IN_TEXT_PATTERN.matcher(text).replaceAll(" ");
        text = NUMBER_TOKEN_PATTERN.matcher(text).replaceAll(" ");
        text = SPACE_PATTERN.matcher(text).replaceAll(" ").trim();
        return text;
    }

    public static long simHash(String normalizedText) {
        if (normalizedText == null || normalizedText.length() < 2) return 0L;
        int[] scores = new int[64];
        String value = normalizedText;
        for (int i = 0; i < value.length(); i++) {
            if (i + 2 <= value.length()) addSimHashToken(scores, value.substring(i, i + 2));
            if (i + 3 <= value.length()) addSimHashToken(scores, value.substring(i, i + 3));
        }
        long result = 0L;
        for (int bit = 0; bit < 64; bit++) if (scores[bit] >= 0) result |= 1L << bit;
        return result;
    }

    private static void addSimHashToken(int[] scores, String token) {
        long digest = fnv1a64(token);
        for (int bit = 0; bit < 64; bit++) scores[bit] += (digest & (1L << bit)) == 0 ? -1 : 1;
    }

    private static long fnv1a64(String value) {
        long hash = 0xcbf29ce484222325L;
        for (int i = 0; i < value.length(); i++) {
            hash ^= value.charAt(i);
            hash *= 0x100000001b3L;
        }
        // Mix short adjacent n-grams before voting so high bits contribute too.
        hash = (hash ^ (hash >>> 33)) * 0xff51afd7ed558ccdL;
        hash = (hash ^ (hash >>> 33)) * 0xc4ceb9fe1a85ec53L;
        return hash ^ (hash >>> 33);
    }

    private static void extractRawFallback(String text, Set<String> hashtags, Set<String> links, Set<String> mentions, Set<String> ownUsernames) {
        if (text == null || text.isEmpty()) return;
        Matcher hashtagMatcher = HASHTAG_PATTERN.matcher(text);
        while (hashtagMatcher.find()) addHashtag(hashtags, hashtagMatcher.group(1));
        Matcher mentionMatcher = MENTION_PATTERN.matcher(text);
        while (mentionMatcher.find()) addMention(mentions, mentionMatcher.group(1), ownUsernames);
        Matcher urlMatcher = URL_PATTERN.matcher(text);
        while (urlMatcher.find()) addLink(links, urlMatcher.group());
    }

    private static void addHashtag(Set<String> hashtags, String raw) {
        String value = stripPrefix(raw == null ? "" : raw.trim(), '#').toLowerCase(Locale.ROOT);
        if (!value.isEmpty()) hashtags.add(value);
    }

    private static void addMention(Set<String> mentions, String raw, Set<String> ownUsernames) {
        String value = stripPrefix(raw == null ? "" : raw.trim(), '@').toLowerCase(Locale.ROOT);
        if (!value.isEmpty() && !ownUsernames.contains(value)) mentions.add(value);
    }

    private static void addLink(Set<String> links, String raw) {
        String target = normalizeLinkTarget(raw);
        if (!target.isEmpty()) links.add(target);
    }

    /** Returns a stable host or host/path rule target, never a bare public host. */
    public static String normalizeLinkTarget(String raw) {
        if (raw == null) return "";
        String value = raw.trim().replaceAll("[),.;!?]+$", "");
        if (value.isEmpty()) return "";
        if (!value.matches("(?i)^[a-z][a-z0-9+.-]*://.*$")) value = "https://" + value;
        try {
            URI uri = new URI(value);
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return "";
            host = host.toLowerCase(Locale.ROOT);
            if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) return "";
            if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
            if (!host.contains(".")) return "";
            if (host.startsWith("www.")) host = host.substring(4);
            String path = uri.getRawPath();
            ArrayList<String> segments = new ArrayList<>();
            if (path != null) {
                for (String segment : path.split("/")) {
                    if (segment != null && !segment.isEmpty()) {
                        segments.add(segment.toLowerCase(Locale.ROOT));
                    }
                }
            }
            if (PUBLIC_HOSTS.contains(host)) {
                if (segments.isEmpty()) return "";
                int count = 1;
                if ((host.equals("t.me") || host.equals("telegram.me") || host.equals("telegram.dog")) &&
                        TELEGRAM_TWO_SEGMENT_PREFIXES.contains(segments.get(0))) {
                    if (segments.size() < 2) return "";
                    count = 2;
                }
                return host + "/" + joinSegments(segments, count);
            }
            return host;
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String joinSegments(List<String> values, int count) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < count && i < values.size(); i++) {
            if (i > 0) result.append('/');
            result.append(values.get(i));
        }
        return result.toString();
    }

    private static String substringByUtf16(String text, int offset, int length) {
        if (text == null || length <= 0 || offset < 0 || offset >= text.length()) return "";
        int end = offset + Math.min(text.length() - offset, length);
        return text.substring(offset, end);
    }

    private static Set<String> ownUsernames(TLRPC.Chat chat) {
        HashSet<String> result = new HashSet<>();
        if (chat == null) return result;
        if (chat.username != null && !chat.username.isEmpty()) result.add(chat.username.toLowerCase(Locale.ROOT));
        if (chat.usernames != null) {
            for (TLRPC.TL_username username : chat.usernames) {
                if (username != null && username.username != null && username.active) result.add(username.username.toLowerCase(Locale.ROOT));
            }
        }
        return result;
    }

    private static String stripPrefix(String value, char prefix) {
        return value != null && !value.isEmpty() && value.charAt(0) == prefix ? value.substring(1) : value;
    }

    private static boolean containsLong(List<Long> values, long wanted) {
        if (wanted == 0L) return false;
        for (Long value : values) if (value != null && value == wanted) return true;
        return false;
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value.trim());
        } catch (Exception ignored) {
            return 0L;
        }
    }

    public static String foldForKeyword(String value) {
        if (value == null) return "";
        return ZERO_WIDTH_PATTERN.matcher(Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)).replaceAll("");
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(64);
            for (byte item : digest) {
                result.append(Character.forDigit((item >>> 4) & 15, 16));
                result.append(Character.forDigit(item & 15, 16));
            }
            return result.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
