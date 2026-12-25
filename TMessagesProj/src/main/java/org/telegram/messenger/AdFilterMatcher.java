package org.telegram.messenger;

import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_keyboard;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
    /**
     * Sites that many share, where a rule needs the page of somebody. For any other one the site itself is enough. Each has its
     * words for the kind of page that follows, as in youtube.com/watch. Any single letter is one as well.
     */
    private static final Map<String, Set<String>> SHARED_SITES = new HashMap<>();

    static {
        share("joinchat addlist addstickers addemoji addtheme boost invoice bg setlanguage giftcode nft share proxy socks login iv contact confirmphone msg call",
                "t.me", "telegram.me", "telegram.dog");
        share("watch shorts live embed channel user playlist clip post hashtag results feed redirect", "youtube.com");
        share("web status spaces communities lists broadcasts events hashtag search intent share home explore", "x.com", "twitter.com");
        share("reel reels tv stories explore", "instagram.com");
        share("groups events watch reel stories media hashtag share sharer photo photos pages people marketplace photo.php story.php permalink.php profile.php", "facebook.com");
        share("tag music discover embed", "tiktok.com");
        share("videos directory category", "twitch.tv");
        share("user comments gallery", "reddit.com");
        share("invite channels events servers", "discord.com");
        share("message", "wa.me");
        share("orgs users topics sponsors apps marketplace", "github.com");
        share("document spreadsheets forms presentation drawings file folder folders drive open uc store apps details books dev view site maps place url search",
                "google.com", "goo.gl");
        share("app developer story", "apps.apple.com");
        share("video read opus bangumi play list medialist festival blackboard topic detail show audio mobile h5", "bilibili.com");
        share("mp profile_ext appmsgalbum", "mp.weixin.qq.com");
        share("detail status ttarticle show tv video profile", "weibo.com", "weibo.cn");
        share("question answer people org column pin zvideo topic", "zhihu.com");
        share("video user note share", "douyin.com");
        share("explore discovery item user profile", "xiaohongshu.com");
        share("share init link wap", "pan.baidu.com");
        share("", "telegra.ph", "graph.org", "youtu.be", "t.co", "threads.net", "threads.com", "fb.watch", "redd.it", "discord.gg", "linktr.ee", "forms.gle",
                "b23.tv", "xhslink.com", "pan.quark.cn", "alipan.com", "aliyundrive.com", "bit.ly", "tinyurl.com", "is.gd", "t.cn");
    }

    private static void share(String pageKinds, String... sites) {
        Set<String> words = new HashSet<>(Arrays.asList(pageKinds.split(" ")));
        for (String site : sites) SHARED_SITES.put(site, words);
    }

    /** Where the path does not get to anybody, one of these does. */
    private static final String[] PAGE_IDS = {"v", "list", "__biz", "id", "fbid", "surl", "server"};
    private static final Pattern LINK_PATTERN = Pattern.compile("(?i)^(?:https?://|(?![a-z][a-z0-9+.-]*://))(?:[^/?#@\\s]*@)?([^/?#:@\\s]+)(?::\\d*)?([^?#\\s]*)(?:\\?([^#\\s]*))?");
    private static final Pattern URL_PATTERN = Pattern.compile("(?i)(?:https?://|(?<![\\p{L}\\p{N}_.-])(?:t\\.me|telegram\\.me|telegram\\.dog)/)[^\\s<>\"，。！？]+");
    private static final Pattern HASHTAG_PATTERN = Pattern.compile("(?<![\\p{L}\\p{N}_])#([\\p{L}\\p{N}_]+)");
    private static final Pattern MENTION_PATTERN = Pattern.compile("(?<![\\p{L}\\p{N}_])@([A-Za-z0-9_]{1,64})");
    private static final Pattern ZERO_WIDTH_PATTERN = Pattern.compile("[\u200B-\u200F\u2060\uFEFF]");
    private static final Pattern URL_IN_TEXT_PATTERN = Pattern.compile("(?i)(?:https?://|www\\.|(?:t\\.me|telegram\\.me|telegram\\.dog)/)[^\\s，。！？]+");

    // Similar texts are compared by their runs of three letters. An ad with fewer of its own says too little to go by.
    private static final int MIN_RUNS = 10, KEPT_RUNS = 128;

    private AdFilterMatcher() {
    }

    public static final class Rule {
        public final long id;
        public final long scopeDialogId;
        public final int kind;
        public final String pattern;
        public final String displayLabel;
        public final boolean enabled;
        public final int hitCount;
        public final long createdAt;
        private final String needle;
        private final TextPrint print;

        public Rule(long scopeDialogId, int kind, String pattern, String displayLabel) {
            this(0L, scopeDialogId, kind, pattern, displayLabel, true, 0, 0L);
        }

        public Rule(long id, long scopeDialogId, int kind, String pattern, String displayLabel,
                    boolean enabled, int hitCount, long createdAt) {
            this.id = id;
            this.scopeDialogId = scopeDialogId;
            this.kind = kind;
            this.pattern = pattern == null ? "" : pattern;
            this.displayLabel = displayLabel == null ? this.pattern : displayLabel;
            this.enabled = enabled;
            this.hitCount = hitCount;
            this.createdAt = createdAt;
            needle = kind == KIND_LINK_TARGET ? normalizeLinkTarget(this.pattern) :
                    kind == KIND_KEYWORD ? foldForKeyword(this.pattern).trim() : this.pattern.trim();
            print = kind == KIND_TEXT_SIMILAR ? TextPrint.parse(needle) : null;
        }

        public Rule withEnabled(boolean value) {
            return new Rule(id, scopeDialogId, kind, pattern, displayLabel, value, hitCount, createdAt);
        }

        public Rule withScope(long scope) {
            return new Rule(id, scope, kind, pattern, displayLabel, enabled, hitCount, createdAt);
        }

        /** Whether the rule holds in this chat now. */
        public boolean covers(long dialogId) {
            return enabled && (scopeDialogId == 0L || scopeDialogId == dialogId);
        }
    }

    public static final class RuleDraft {
        public final long scopeDialogId;
        public final int kind;
        public final String pattern;
        public final String displayLabel;

        public RuleDraft(long scopeDialogId, int kind, String pattern, String displayLabel) {
            this.scopeDialogId = scopeDialogId;
            this.kind = kind;
            this.pattern = pattern == null ? "" : pattern;
            this.displayLabel = displayLabel == null ? this.pattern : displayLabel;
        }
    }

    public static final class Candidate {
        public final int kind;
        public final String pattern;
        public final String displayLabel;

        public Candidate(int kind, String pattern, String displayLabel) {
            this.kind = kind;
            this.pattern = pattern == null ? "" : pattern;
            this.displayLabel = displayLabel == null ? this.pattern : displayLabel;
        }

        public Candidate withLabel(String label) {
            return new Candidate(kind, pattern, label);
        }

        public RuleDraft toRuleDraft(long scopeDialogId) {
            return new RuleDraft(scopeDialogId, kind, pattern, displayLabel);
        }
    }

    /** What sets the text of an ad apart, and how long the whole text was. Kept as hashes: a rule does not hold the text. */
    private static final class TextPrint {
        final int length;
        final int[] runs;

        private TextPrint(int length, int[] runs) {
            this.length = length;
            this.runs = runs;
        }

        static TextPrint parse(String pattern) {
            String[] parts = pattern.split(" ");
            int[] runs = new int[parts.length - 1];
            try {
                for (int i = 0; i < runs.length; i++) runs[i] = Integer.parseInt(parts[i + 1], 36);
                return new TextPrint(Integer.parseInt(parts[0]), runs);
            } catch (NumberFormatException broken) {
                return new TextPrint(0, new int[0]);
            }
        }

        /** Most of it has to come back. In a text that is much longer that would mean little. */
        boolean isIn(int[] text) {
            int found = text.length > 3 * length ? 0 : shared(runs, text);
            return found >= MIN_RUNS && 5 * found >= 3 * runs.length;
        }
    }

    public static final class MessageFeatures {
        private final String foldedText;
        private final int[] runs;
        public final List<String> hashtags;
        public final List<String> linkTargets;
        public final List<String> mentions;
        public final List<Long> forwardFrom;
        public final List<Long> viaBots;
        public final List<Long> senders;

        private MessageFeatures(String foldedText, int[] runs,
                                List<String> hashtags, List<String> linkTargets, List<String> mentions,
                                List<Long> forwardFrom, List<Long> viaBots, List<Long> senders) {
            this.foldedText = foldedText;
            this.runs = runs;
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
    }

    public static List<Candidate> extractCandidates(long dialogId, List<TLRPC.Message> messages) {
        return extractCandidates(dialogId, messages, null, Collections.emptyList());
    }

    /** What a rule could go by. {@code others} are the {@link #textRuns} of other messages in the chat. */
    public static List<Candidate> extractCandidates(long dialogId, List<TLRPC.Message> messages, TLRPC.Chat currentChat, List<int[]> others) {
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
            result.add(new Candidate(KIND_FORWARD_FROM, String.valueOf(source), null));
        }
        for (Long bot : features.viaBots) {
            result.add(new Candidate(KIND_VIA_BOT, String.valueOf(bot), null));
        }
        for (Long sender : features.senders) {
            result.add(new Candidate(KIND_SENDER, String.valueOf(sender), null));
        }
        // The hashes would outlive a text that destroys itself.
        String print = DialogObject.isEncryptedDialog(dialogId) ? "" : printText(features.runs, others);
        if (!print.isEmpty()) result.add(new Candidate(KIND_TEXT_SIMILAR, print, null));
        return Collections.unmodifiableList(result);
    }

    public static MessageFeatures extractFeatures(long dialogId, List<TLRPC.Message> messages) {
        return extractFeatures(dialogId, messages, null);
    }

    public static MessageFeatures extractFeatures(long dialogId, List<TLRPC.Message> messages, TLRPC.Chat currentChat) {
        return extractFeatures(dialogId, messages, currentChat, -1);
    }

    /** {@code kinds} has a bit for each kind of rule that will be asked about. The rest is left empty. */
    private static MessageFeatures extractFeatures(long dialogId, List<TLRPC.Message> messages, TLRPC.Chat currentChat, int kinds) {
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
        boolean wantsHashtags = wants(kinds, KIND_HASHTAG), wantsLinks = wants(kinds, KIND_LINK_TARGET), wantsMentions = wants(kinds, KIND_MENTION);
        Set<String> ownNames = wantsLinks || wantsMentions ? ownNames(currentChat) : Collections.emptySet();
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
                    if (entity instanceof TLRPC.TL_messageEntityHashtag) {
                        if (wantsHashtags) addHashtag(hashtags, substringByUtf16(text, entity.offset, entity.length));
                    } else if (entity instanceof TLRPC.TL_messageEntityMention) {
                        if (wantsMentions) addMention(mentions, substringByUtf16(text, entity.offset, entity.length), ownNames);
                    } else if (entity instanceof TLRPC.TL_messageEntityUrl) {
                        if (wantsLinks) addLink(links, substringByUtf16(text, entity.offset, entity.length), ownNames);
                    } else if (entity instanceof TLRPC.TL_messageEntityTextUrl) {
                        if (wantsLinks) addLink(links, entity.url, ownNames);
                    }
                }
            } else {
                // A push has the text alone.
                if (wantsHashtags && text.indexOf('#') >= 0) {
                    Matcher found = HASHTAG_PATTERN.matcher(text);
                    while (found.find()) addHashtag(hashtags, found.group(1));
                }
                if (wantsMentions && text.indexOf('@') >= 0) {
                    Matcher found = MENTION_PATTERN.matcher(text);
                    while (found.find()) addMention(mentions, found.group(1), ownNames);
                }
                if (wantsLinks && text.indexOf('/') >= 0) {
                    Matcher found = URL_PATTERN.matcher(text);
                    while (found.find()) addLink(links, found.group(), ownNames);
                }
            }
            if (wantsLinks && message.media instanceof TLRPC.TL_messageMediaWebPage) {
                TLRPC.WebPage page = ((TLRPC.TL_messageMediaWebPage) message.media).webpage;
                if (page != null) addLink(links, page.url, ownNames);
            }
            if (wantsLinks && message.reply_markup instanceof TLRPC.TL_replyInlineMarkup) {
                TLRPC.TL_replyInlineMarkup markup = (TLRPC.TL_replyInlineMarkup) message.reply_markup;
                if (markup.rows != null) {
                    for (TL_keyboard.KeyboardInlineButtonRow row : markup.rows) {
                        if (row == null || row.buttons == null) continue;
                        for (TL_keyboard.KeyboardInlineButton button : row.buttons) {
                            if (button == null || button.type == null) continue;
                            if (button.type instanceof TL_keyboard.TL_inlineButtonTypeUrl) {
                                addLink(links, ((TL_keyboard.TL_inlineButtonTypeUrl) button.type).url, ownNames);
                            } else if (button.type instanceof TL_keyboard.TL_inlineButtonTypeUrlAuth) {
                                addLink(links, ((TL_keyboard.TL_inlineButtonTypeUrlAuth) button.type).url, ownNames);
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
        String text = combined.toString();
        return new MessageFeatures(wants(kinds, KIND_KEYWORD) ? foldForKeyword(text) : "", wants(kinds, KIND_TEXT_SIMILAR) ? textRuns(text) : new int[0],
                orderedHashtags, new ArrayList<>(links), new ArrayList<>(mentions),
                new ArrayList<>(forwardFrom), new ArrayList<>(viaBots), new ArrayList<>(senders));
    }

    private static boolean wants(int kinds, int kind) {
        return (kinds & 1 << kind) != 0;
    }

    public static MatchResult match(long dialogId, List<TLRPC.Message> messages, List<Rule> rules) {
        return match(dialogId, messages, rules, null);
    }

    public static MatchResult match(long dialogId, List<TLRPC.Message> messages, List<Rule> rules, TLRPC.Chat currentChat) {
        int kinds = 0;
        for (Rule rule : rules) if (rule.covers(dialogId)) kinds |= 1 << rule.kind;
        if (kinds == 0) return MatchResult.none();
        MessageFeatures features = extractFeatures(dialogId, messages, currentChat, kinds);
        for (Rule rule : rules) if (rule.covers(dialogId) && matches(rule, features)) return MatchResult.of(rule);
        return MatchResult.none();
    }

    private static boolean matches(Rule rule, MessageFeatures features) {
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
                return rule.print.isIn(features.runs);
            case KIND_KEYWORD:
                return pattern.length() >= 2 && features.foldedText.contains(pattern);
            default:
                return false;
        }
    }

    /**
     * The runs of three letters in a text, as sorted hashes. Links, names, numbers, signs and spaces are left out:
     * those are what one copy of an ad has different from the next.
     */
    public static int[] textRuns(String value) {
        String text = foldForKeyword(value);
        if (text.indexOf('/') >= 0 || text.contains("www.")) text = URL_IN_TEXT_PATTERN.matcher(text).replaceAll(" ");
        if (text.indexOf('@') >= 0) text = MENTION_PATTERN.matcher(text).replaceAll(" ");
        int[] runs = new int[text.length()];
        int letters = 0, count = 0;
        long last = 0L;
        for (int i = 0; i < text.length(); i++) {
            char letter = text.charAt(i);
            if (!Character.isLetter(letter)) continue;
            last = (last << 16 | letter) & 0xffffffffffffL;
            if (++letters >= 3) runs[count++] = hash(last);
        }
        Arrays.sort(runs, 0, count);
        int distinct = 0;
        for (int i = 0; i < count; i++) if (i == 0 || runs[i] != runs[i - 1]) runs[distinct++] = runs[i];
        return Arrays.copyOf(runs, distinct);
    }

    private static int hash(long run) {
        long hash = run * 0x9e3779b97f4a7c15L;
        hash = (hash ^ (hash >>> 32)) * 0xd6e8feb86659fd93L;
        return (int) (hash >>> 32);
    }

    /** How many hashes two sorted lists have in common. */
    private static int shared(int[] left, int[] right) {
        int count = 0;
        for (int i = 0, j = 0; i < left.length && j < right.length; ) {
            if (left[i] == right[j]) { count++; i++; j++; }
            else if (left[i] < right[j]) i++;
            else j++;
        }
        return count;
    }

    /**
     * The pattern of a rule about similar texts, or nothing where the text has too little of its own. What the other
     * messages of the chat say as well is not about this ad: a channel can sign each of its posts with several lines.
     */
    private static String printText(int[] text, List<int[]> others) {
        ArrayList<int[]> different = new ArrayList<>();
        for (int[] other : others) {
            int common = shared(text, other);
            // A copy of the ad says nothing about the chat.
            if (other.length > 0 && 4 * common < 3 * (text.length + other.length - common)) different.add(other);
        }
        int[] own = new int[text.length];
        int count = 0;
        for (int run : text) {
            int used = 0;
            if (different.size() >= 3) for (int[] other : different) if (Arrays.binarySearch(other, run) >= 0) used++;
            if (used < 2 || 3 * used < different.size()) own[count++] = run;
        }
        if (count < MIN_RUNS) return "";
        StringBuilder pattern = new StringBuilder().append(text.length);
        // Any part of the hashes is as good as another.
        for (int i = 0; i < Math.min(count, KEPT_RUNS); i++) pattern.append(' ').append(Integer.toString(own[i], 36));
        return pattern.toString();
    }

    private static void addHashtag(Set<String> hashtags, String raw) {
        String value = stripPrefix(raw == null ? "" : raw.trim(), '#').toLowerCase(Locale.ROOT);
        if (!value.isEmpty()) hashtags.add(value);
    }

    private static void addMention(Set<String> mentions, String raw, Set<String> ownNames) {
        String value = stripPrefix(raw == null ? "" : raw.trim(), '@').toLowerCase(Locale.ROOT);
        if (!value.isEmpty() && !ownNames.contains(value)) mentions.add(value);
    }

    private static void addLink(Set<String> links, String raw, Set<String> ownNames) {
        String target = normalizeLinkTarget(raw);
        if (target.isEmpty() || isTelegram(target) && ownNames.contains(target.substring(target.lastIndexOf('/') + 1))) return;
        links.add(target);
    }

    private static boolean isTelegram(String target) {
        return target.startsWith("t.me/") || target.startsWith("telegram.me/") || target.startsWith("telegram.dog/");
    }

    /** Where a link leads: to a site, or on one that many share to the page of somebody. Empty where it names neither. */
    public static String normalizeLinkTarget(String raw) {
        if (raw == null) return "";
        String value = raw.trim();
        int end = value.length();
        while (end > 0 && "),.;!?".indexOf(value.charAt(end - 1)) >= 0) end--;
        Matcher link = LINK_PATTERN.matcher(value.substring(0, end));
        if (!link.find()) return "";
        String host = link.group(1).toLowerCase(Locale.ROOT);
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.startsWith("www.")) host = host.substring(4);
        if (!host.contains(".")) return "";
        if (host.endsWith(".t.me")) return "t.me/" + host.substring(0, host.length() - 5);
        String site = host.startsWith("m.") ? host.substring(2) : host.startsWith("mobile.") ? host.substring(7) : host;
        Set<String> kinds = pageKinds(site);
        if (kinds == null) return host;
        // The App Store starts with a country.
        int shortest = site.equals("apps.apple.com") ? 3 : 2;
        StringBuilder target = new StringBuilder(site);
        for (String part : link.group(2).toLowerCase(Locale.ROOT).split("/")) {
            if (part.isEmpty()) continue;
            target.append('/').append(part);
            if (part.length() >= shortest && !kinds.contains(part)) return target.toString();
        }
        String query = link.group(3);
        if (query != null) {
            String[] parameters = query.toLowerCase(Locale.ROOT).split("&");
            for (String id : PAGE_IDS) {
                for (String parameter : parameters) {
                    if (parameter.length() > id.length() + 1 && parameter.startsWith(id + "=")) return target.append('?').append(parameter).toString();
                }
            }
        }
        return "";
    }

    /** The words of a site that many share, or of one that it is a part of, like space.bilibili.com. Null for any other site. */
    private static Set<String> pageKinds(String host) {
        for (String site = host; ; site = site.substring(site.indexOf('.') + 1)) {
            Set<String> kinds = SHARED_SITES.get(site);
            if (kinds != null || site.indexOf('.') < 0) return kinds;
        }
    }

    private static String substringByUtf16(String text, int offset, int length) {
        if (text == null || length <= 0 || offset < 0 || offset >= text.length()) return "";
        int end = offset + Math.min(text.length() - offset, length);
        return text.substring(offset, end);
    }

    /** What a mention or a link of Telegram calls the chat itself. */
    private static Set<String> ownNames(TLRPC.Chat chat) {
        HashSet<String> result = new HashSet<>();
        if (chat == null) return result;
        // Links to a private channel have its number: t.me/c/1234/5.
        result.add(String.valueOf(chat.id));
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
}
