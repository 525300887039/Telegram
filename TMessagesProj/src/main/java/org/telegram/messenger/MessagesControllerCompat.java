package org.telegram.messenger;

import android.graphics.Color;
import android.text.TextUtils;

import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_stars;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Fork-owned helpers used by {@link MessagesController}. Upstream keeps these in org.telegram.ui classes
 * that this fork deleted; they live here instead of inside MessagesController to keep the upstream file's
 * merge surface small. MessagesController static-imports them.
 */
final class MessagesControllerCompat {

    private MessagesControllerCompat() {
    }

    static final int SWIPE_GESTURE_FOLDERS = 5;
    static final int CHAT_REACTIONS_SELECT_TYPE_ALL = 0;
    static final int CHAT_REACTIONS_SELECT_TYPE_NONE = 2;

    static <T extends TL_stars.StarGiftAttribute> T findAttribute(ArrayList<TL_stars.StarGiftAttribute> attributes, Class<T> clazz) {
        if (attributes == null) {
            return null;
        }
        for (TL_stars.StarGiftAttribute attribute : attributes) {
            if (clazz.isInstance(attribute)) {
                return clazz.cast(attribute);
            }
        }
        return null;
    }

    static int[] getDefaultTiers() {
        return new int[] {
            10_000,     3600,        400,         20,          0xFF5B6676, 0xFF7B899D, 0xFF252C36,
            2_000,      1800,        280,         10,          0xFFE14741, 0xFFE96139, 0xFF8B0503,
            500,        900,         200,         7,           0xFFED771E, 0xFFED771E, 0xFF9B3100,
            250,        600,         150,         4,           0xFFE29A09, 0xFFE29A09, 0xFF9A3E00,
            100,        300,         110,         3,           0xFF40A920, 0xFF40A920, 0xFF176200,
            50,         120,         80,          2,           0xFF46A3EB, 0xFF46A3EB, 0xFF00508E,
            10,         60,          60,          1,           0xFF955CDB, 0xFF955CDB, 0xFF49079B,
            0,          30,          30,          0,           0xFF955CDB, 0xFF955CDB, 0xFF49079B
        };
    }

    static int[] parseTiers(TLRPC.TL_jsonArray arr) {
        final int[] tiers = new int[arr.value.size() * 7];
        for (int i = 0; i < arr.value.size(); ++i) {
            final TLRPC.JSONValue value = arr.value.get(i);
            if (!(value instanceof TLRPC.TL_jsonObject)) continue;
            final TLRPC.TL_jsonObject obj = (TLRPC.TL_jsonObject) value;
            for (TLRPC.TL_jsonObjectValue kv : obj.value) {
                if (kv.value instanceof TLRPC.TL_jsonNumber) {
                    final int num = (int) ((TLRPC.TL_jsonNumber) kv.value).value;
                    int option = -1;
                    switch (kv.key) {
                        case "stars":           option = 0; break;
                        case "pin_period":      option = 1; break;
                        case "text_length_max": option = 2; break;
                        case "emoji_max":       option = 3; break;
                    }
                    if (option >= 0) {
                        tiers[i * 7 + option] = num;
                    }
                } else if (kv.value instanceof TLRPC.TL_jsonString) {
                    final String str = ((TLRPC.TL_jsonString) kv.value).value;
                    int option = -1;
                    switch (kv.key) {
                        case "color1":   option = 4; break;
                        case "color2":   option = 5; break;
                        case "color_bg": option = 6; break;
                    }
                    if (option >= 0) {
                        try {
                            int color = (int) Long.parseLong("FF" + str, 16);
                            tiers[i * 7 + option] = color;
                        } catch (Exception e) {
                            FileLog.e(e);
                        }
                    }
                }
            }
        }
        return tiers;
    }

    static boolean tiersEqual(int[] a, int[] b) {
        if (a == null && b == null) return true;
        if (a == null || b == null) return false;
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; ++i) {
            if (a[i] != b[i]) {
                return false;
            }
        }
        return true;
    }

    static int[] parseTiersString(String str) {
        if (str == null || str.length() == 0) {
            return getDefaultTiers();
        }
        try {
            return Arrays.stream(str.split(","))
                .mapToInt(Integer::parseInt)
                .toArray();
        } catch (Exception e) {
            FileLog.e(e);
        }
        return getDefaultTiers();
    }

    static String tiersToString(int[] tiers) {
        return Arrays.stream(tiers)
                .mapToObj(String::valueOf)
                .collect(Collectors.joining(","));
    }

    static int serverStringToFeatureType(String s) {
        switch (s) {
            case "double_limits": return 0;
            case "more_upload": return 1;
            case "faster_download": return 2;
            case "no_ads": return 3;
            case "infinite_reactions": return 4;
            case "premium_stickers": return 5;
            case "profile_badge": return 6;
            case "animated_userpics": return 7;
            case "voice_to_text": return 8;
            case "advanced_chat_management": return 9;
            case "app_icons": return 10;
            case "animated_emoji": return 11;
            case "emoji_status": return 12;
            case "translations": return 13;
            case "stories": return 14;
            case "stories__stealth_mode": return 15;
            case "stories__permanent_views_history": return 16;
            case "stories__expiration_durations": return 17;
            case "stories__save_stories_to_gallery": return 18;
            case "stories__links_and_formatting": return 19;
            case "stories__priority_order": return 20;
            case "stories__caption": return 21;
            case "wallpapers": return 22;
            case "peer_colors": return 23;
            case "saved_tags": return 24;
            case "stories__quality": return 25;
            case "last_seen": return 26;
            case "message_privacy": return 27;
            case "business": return 28;
            case "business_location": return 29;
            case "business_hours": return 30;
            case "quick_replies": return 31;
            case "greeting_message": return 32;
            case "away_message": return 33;
            case "business_bots": return 34;
            case "folder_tags": return 35;
            case "business_intro": return 36;
            case "business_links": return 37;
            case "effects": return 38;
            case "todo": return 39;
            case "gifts": return 40;
            case "pm_noforwards": return 41;
            case "ai_compose": return 42;
            case "rich_formatting": return 43;
        }
        return -1;
    }

    static TLRPC.TL_chatAdminRights emptyAdminRights(boolean value) {
        TLRPC.TL_chatAdminRights adminRights = new TLRPC.TL_chatAdminRights();
        adminRights.change_info = adminRights.post_messages = adminRights.edit_messages
            = adminRights.delete_messages = adminRights.ban_users = adminRights.invite_users
            = adminRights.pin_messages = adminRights.add_admins = adminRights.manage_call
            = adminRights.manage_topics = adminRights.post_stories = adminRights.edit_stories
            = adminRights.delete_stories
            = adminRights.manage_direct_messages
            = adminRights.manage_welcome_messages
            = adminRights.manage_ranks = adminRights.manage_linked_peers = value;
        return adminRights;
    }

    static boolean isWallpaperDark(int color1, int color2, int color3, int color4) {
        int averageColor = AndroidUtilities.getAverageColor(color1, color2);
        if (color3 != 0) {
            averageColor = AndroidUtilities.getAverageColor(averageColor, color3);
        }
        if (color4 != 0) {
            averageColor = AndroidUtilities.getAverageColor(averageColor, color4);
        }
        float[] hsb = AndroidUtilities.RGBtoHSB(Color.red(averageColor), Color.green(averageColor), Color.blue(averageColor));
        return hsb[2] < 0.3f;
    }

    static final class MessageId {
        public final long did;
        public final int mid;

        private MessageId(long did, int mid) {
            this.did = did;
            this.mid = mid;
        }

        public static MessageId from(long did, int mid) {
            return new MessageId(did, mid);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof MessageId)) return false;
            MessageId that = (MessageId) o;
            return did == that.did && mid == that.mid;
        }

        @Override
        public int hashCode() {
            return Objects.hash(did, mid);
        }
    }

    static void showErrorToast(TLRPC.TL_error error) {
        if (error != null && !TextUtils.isEmpty(error.text)) {
            ExpressiveHostBridge.showToast(error.text);
        }
    }
}
