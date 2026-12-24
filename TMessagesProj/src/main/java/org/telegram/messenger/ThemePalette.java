package org.telegram.messenger;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;

import org.telegram.tgnet.TLRPC;

/**
 * Minimal UI-free theme/color/paint palette replacing legacy Theme inside
 * org.telegram.messenger and org.telegram.messenger.spans.
 */
public final class ThemePalette {

    public interface ResourcesProvider {
        int getColor(int key);

        default int getColorOrDefault(int key) {
            return getColor(key);
        }

        default Paint getPaint(String key) {
            return null;
        }

        default boolean isDark() {
            return isCurrentThemeDark();
        }
    }

    public static final int RIPPLE_MASK_ROUNDRECT_6DP = 0x00000001;

    private static volatile boolean darkTheme;

    public static final TextPaint chat_msgTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    public static final TextPaint chat_msgGameTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    public static final TextPaint chat_msgBotButtonPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    public static final TextPaint chat_actionTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    public static final TextPaint chat_audioTitlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    public static final TextPaint chat_explanationTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    public static final TextPaint chat_msgTextCodePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    public static final TextPaint chat_msgTextCode2Paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    public static final TextPaint chat_msgTextCode3Paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    public static final TextPaint chat_timePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    public static final TextPaint[] dialogs_messageNamePaint = new TextPaint[] {
            new TextPaint(Paint.ANTI_ALIAS_FLAG),
            new TextPaint(Paint.ANTI_ALIAS_FLAG)
    };

    public static final TextPaint[] chat_msgTextPaintEmoji = new TextPaint[10];
    static {
        float px16 = 48f;
        chat_msgTextPaint.setTextSize(px16);
        chat_msgGameTextPaint.setTextSize(px16);
        chat_actionTextPaint.setTextSize(42f);
        for (int i = 0; i < chat_msgTextPaintEmoji.length; i++) {
            chat_msgTextPaintEmoji[i] = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            chat_msgTextPaintEmoji[i].setTextSize(px16);
        }
    }

    public static final int key_actionBarBrowser = 1;
    public static final int key_actionBarDefaultSubmenuItem = 2;
    public static final int key_chat_inArticleCodeBackground = 3;
    public static final int key_chat_inArticleCodeScrollbar = 4;
    public static final int key_chat_inArticleCodeScrollbarBackground = 5;
    public static final int key_chat_inArticleDetailsArrow = 6;
    public static final int key_chat_inArticleDetailsLine = 7;
    public static final int key_chat_inAudioCacheSeekbar = 8;
    public static final int key_chat_inAudioSeekbar = 9;
    public static final int key_chat_inAudioSeekbarFill = 10;
    public static final int key_chat_inAudioSeekbarSelected = 11;
    public static final int key_chat_inDivider = 12;
    public static final int key_chat_inFileBackground = 13;
    public static final int key_chat_inFileNameText = 14;
    public static final int key_chat_inFileProgress = 15;
    public static final int key_chat_inLoader = 16;
    public static final int key_chat_inLoaderSelected = 17;
    public static final int key_chat_inLocationBackground = 18;
    public static final int key_chat_inMediaIcon = 19;
    public static final int key_chat_inMediaIconSelected = 20;
    public static final int key_chat_inPreviewInstantText = 21;
    public static final int key_chat_inReplyNameText = 22;
    public static final int key_chat_inTableBackground = 23;
    public static final int key_chat_inTableBorder = 24;
    public static final int key_chat_inTimeText = 25;
    public static final int key_chat_mediaLoaderPhoto = 26;
    public static final int key_chat_mediaLoaderPhotoIcon = 27;
    public static final int key_chat_mediaLoaderPhotoIconSelected = 28;
    public static final int key_chat_mediaLoaderPhotoSelected = 29;
    public static final int key_chat_mediaProgress = 30;
    public static final int key_chat_messageLinkIn = 31;
    public static final int key_chat_messageLinkOut = 32;
    public static final int key_chat_messageTextIn = 33;
    public static final int key_chat_messageTextOut = 34;
    public static final int key_chat_outArticleCodeBackground = 35;
    public static final int key_chat_outArticleCodeScrollbar = 36;
    public static final int key_chat_outArticleCodeScrollbarBackground = 37;
    public static final int key_chat_outArticleDetailsArrow = 38;
    public static final int key_chat_outArticleDetailsLine = 39;
    public static final int key_chat_outAudioCacheSeekbar = 40;
    public static final int key_chat_outAudioSeekbar = 41;
    public static final int key_chat_outAudioSeekbarFill = 42;
    public static final int key_chat_outAudioSeekbarSelected = 43;
    public static final int key_chat_outBubbleGradient1 = 44;
    public static final int key_chat_outBubbleGradient2 = 45;
    public static final int key_chat_outBubbleGradient3 = 46;
    public static final int key_chat_outDivider = 47;
    public static final int key_chat_outFileBackground = 48;
    public static final int key_chat_outFileNameText = 49;
    public static final int key_chat_outFileProgress = 50;
    public static final int key_chat_outLoader = 51;
    public static final int key_chat_outLoaderSelected = 52;
    public static final int key_chat_outMediaIcon = 53;
    public static final int key_chat_outMediaIconSelected = 54;
    public static final int key_chat_outPreviewInstantText = 55;
    public static final int key_chat_outReplyNameText = 56;
    public static final int key_chat_outTableBackground = 57;
    public static final int key_chat_outTableBorder = 58;
    public static final int key_chat_outTimeText = 59;
    public static final int key_chat_serviceBackground = 60;
    public static final int key_chats_archivePullDownBackground = 61;
    public static final int key_chats_attachMessage = 62;
    public static final int key_chats_nameMessage = 63;
    public static final int key_chats_secretName = 64;
    public static final int key_checkboxCheck = 65;
    public static final int key_code_comment = 66;
    public static final int key_code_constant = 67;
    public static final int key_code_function = 68;
    public static final int key_code_keyword = 69;
    public static final int key_code_number = 70;
    public static final int key_code_operator = 71;
    public static final int key_code_string = 72;
    public static final int key_dialogButton = 73;
    public static final int key_dialogButtonSelector = 74;
    public static final int key_dialogCheckboxSquareDisabled = 75;
    public static final int key_dialogSearchHint = 76;
    public static final int key_dialogTextBlack = 77;
    public static final int key_dialogTextLink = 78;
    public static final int key_dialogTopBackground = 79;
    public static final int key_divider = 80;
    public static final int key_drawable_botInvite = 81;
    public static final int key_drawable_msgOutMenu = 82;
    public static final int key_featuredStickers_addButton = 83;
    public static final int key_featuredStickers_buttonText = 84;
    public static final int key_groupcreate_hintText = 85;
    public static final int key_telegram_color = 86;
    public static final int key_text_RedBold = 87;
    public static final int key_text_RedRegular = 88;
    public static final int key_undo_background = 89;
    public static final int key_undo_cancelColor = 90;
    public static final int key_undo_infoColor = 91;
    public static final int key_windowBackgroundWhite = 92;
    public static final int key_windowBackgroundWhiteBlackText = 93;
    public static final int key_windowBackgroundWhiteBlueText = 94;
    public static final int key_windowBackgroundWhiteBlueText4 = 95;
    public static final int key_windowBackgroundWhiteGrayIcon = 96;
    public static final int key_windowBackgroundWhiteGreenText = 97;
    public static final int key_windowBackgroundWhiteInputField = 98;
    public static final int key_windowBackgroundWhiteInputFieldActivated = 99;
    public static final int key_windowBackgroundWhiteLinkText = 100;

    public static final int[] keys_avatar_background = new int[] {
            101, 102, 103, 104, 105, 106, 107
    };
    public static final int[] keys_avatar_background2 = new int[] {
            108, 109, 110, 111, 112, 113, 114
    };
    public static final int[] keys_avatar_nameInMessage = new int[] {
            115, 116, 117, 118, 119, 120, 121
    };

    // Those who have no picture, by the order of the keys: red, orange, violet, green, cyan, blue and pink. They are the same by day and night.
    private static final int[] AVATAR_COLORS = {
            0xFFFF845E, 0xFFFEBB5B, 0xFFB694F9, 0xFF9AD164, 0xFF5BCBE3, 0xFF5CAFFA, 0xFFFF8AAC,
            0xFFD45246, 0xFFF68136, 0xFF6C61DF, 0xFF46BA43, 0xFF359AD4, 0xFF408ACF, 0xFFD95574,
            0xFFCC5049, 0xFFD67722, 0xFF955CDB, 0xFF40A920, 0xFF309EBA, 0xFF368AD1, 0xFFC7508B
    };

    private ThemePalette() {
    }

    public static boolean isCurrentThemeDark() {
        return darkTheme;
    }

    public static void setCurrentThemeDark(boolean dark) {
        darkTheme = dark;
    }

    public static int getColor(int key) {
        return getColor(key, null);
    }

    public static int getColor(int key, ResourcesProvider resourcesProvider) {
        if (resourcesProvider != null) {
            int c = resourcesProvider.getColor(key);
            if (c != 0) {
                return c;
            }
        }
        return getDefaultColor(key);
    }

    private static int getDefaultColor(int key) {
        if (key >= keys_avatar_background[0] && key < keys_avatar_background[0] + AVATAR_COLORS.length) {
            return AVATAR_COLORS[key - keys_avatar_background[0]];
        }
        switch (key) {
            case key_text_RedBold:
            case key_text_RedRegular:
                return 0xFFCC2929;
            case key_telegram_color:
            case key_featuredStickers_addButton:
            case key_windowBackgroundWhiteBlueText:
            case key_windowBackgroundWhiteBlueText4:
            case key_dialogTextLink:
            case key_windowBackgroundWhiteLinkText:
            case key_chat_messageLinkIn:
            case key_chat_messageLinkOut:
                return 0xFF6750A4;
            case key_windowBackgroundWhite:
                return darkTheme ? 0xFF141218 : 0xFFFFFFFF;
            case key_chat_messageTextIn:
            case key_chat_messageTextOut:
            case key_dialogTextBlack:
            case key_windowBackgroundWhiteBlackText:
                return darkTheme ? 0xFFE6E0E9 : 0xFF1D1B20;
            case key_windowBackgroundWhiteGrayIcon:
                return darkTheme ? 0xFFCAC4D0 : 0xFF49454F;
            case key_divider:
                return darkTheme ? 0x33FFFFFF : 0x1F000000;
            case key_actionBarBrowser:
                return darkTheme ? 0xFF1D1B20 : 0xFFFFFFFF;
            case key_code_comment:
                return 0xFF708090;
            case key_code_keyword:
                return 0xFFAF52DE;
            case key_code_string:
                return 0xFF2E7D32;
            case key_code_number:
            case key_code_constant:
                return 0xFF1976D2;
            case key_code_function:
                return 0xFFE65100;
            case key_code_operator:
                return darkTheme ? 0xFFD0BCFF : 0xFF5D4037;
            default:
                return darkTheme ? 0xFFE6E0E9 : 0xFF1D1B20;
        }
    }

    public static int multAlpha(int color, float alpha) {
        return (color & 0x00FFFFFF) | (Math.min(255, Math.max(0, Math.round(Color.alpha(color) * alpha))) << 24);
    }

    public static void createCommonMessageResources() {
    }

    public static void createCommonChatResources() {
    }

    public static class OverrideWallpaperInfo {
        public String fileName = "";
        public String originalFileName = "";
        public String slug = "";
        public int color;
        public int gradientColor1;
        public int gradientColor2;
        public int gradientColor3;
        public int rotation;
        public boolean isBlurred;
        public boolean isMotion;
        public float intensity;
        public long wallpaperId;
        public long accessHash;
        public long dialogId;
        public boolean forBoth;
    }

    public static int getAvatarColorIndex(long id) {
        return (int) Math.abs(id % keys_avatar_background.length);
    }

    public static void getAvatarSymbols(String firstName, String lastName, String custom, StringBuilder result) {
        result.setLength(0);
        if (custom != null) {
            result.append(custom);
        } else {
            if (firstName != null && firstName.length() > 0) {
                result.append(takeFirstCharacter(firstName));
            }
            if (lastName != null && lastName.length() > 0) {
                String lastNameLastWord = lastName;
                int index;
                if ((index = lastNameLastWord.lastIndexOf(' ')) >= 0) {
                    lastNameLastWord = lastNameLastWord.substring(index + 1);
                }
                if (android.os.Build.VERSION.SDK_INT > 17) {
                    result.append("\u200C");
                }
                result.append(takeFirstCharacter(lastNameLastWord));
            } else if (firstName != null && firstName.length() > 0) {
                for (int a = firstName.length() - 1; a >= 0; a--) {
                    if (firstName.charAt(a) == ' ') {
                        if (a != firstName.length() - 1 && firstName.charAt(a + 1) != ' ') {
                            int index = result.length();
                            if (android.os.Build.VERSION.SDK_INT > 17) {
                                result.append("\u200C");
                            }
                            result.append(takeFirstCharacter(firstName.substring(index)));
                            break;
                        }
                    }
                }
            }
        }
    }

    private static String takeFirstCharacter(String text) {
        java.util.ArrayList<Emoji.EmojiSpanRange> ranges = Emoji.parseEmojis(text);
        if (ranges != null && !ranges.isEmpty() && ranges.get(0).start == 0) {
            return text.substring(0, ranges.get(0).end);
        }
        return text.substring(0, text.offsetByCodePoints(0, Math.min(text.codePointCount(0, text.length()), 1)));
    }

    public static void createDialogsResources(Context context) {
    }

    public static void createDialogsResources() {
    }

    public static void unrefAudioVisualizeDrawable(MessageObject messageObject) {
    }

    public static Drawable getCurrentAudiVisualizerDrawable() {
        return null;
    }

    public static Drawable createSelectorDrawable(int color) {
        return new ColorDrawable(Color.TRANSPARENT);
    }

    public static Drawable createSelectorDrawable(int color, int maskType) {
        return new ColorDrawable(Color.TRANSPARENT);
    }

    public static Drawable createRadSelectorDrawable(int color, int topRad, int bottomRad) {
        return new ColorDrawable(Color.TRANSPARENT);
    }

    public static Drawable getSelectorDrawable(boolean whiteBackground) {
        return new ColorDrawable(Color.TRANSPARENT);
    }

    public static void setSelectorDrawableColor(Drawable drawable, int color, boolean selected) {
    }

    public static String getBaseThemeKey(TLRPC.ThemeSettings settings) {
        if (settings == null || settings.base_theme == null) {
            return "Blue";
        }
        if (settings.base_theme instanceof TLRPC.TL_baseThemeNight) {
            return "Dark Blue";
        } else if (settings.base_theme instanceof TLRPC.TL_baseThemeTinted) {
            return "Dark Blue";
        } else if (settings.base_theme instanceof TLRPC.TL_baseThemeArctic) {
            return "Arctic Blue";
        }
        return "Blue";
    }
}
