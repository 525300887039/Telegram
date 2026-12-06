package org.telegram.messenger;

/** Canonical chat/storage mode identifiers matching upstream ChatActivity.MODE_* values. */
public final class ChatMode {
    public static final int MODE_DEFAULT = 0;
    public static final int MODE_SCHEDULED = 1;
    public static final int MODE_PINNED = 2;
    public static final int MODE_SAVED = 3;
    public static final int MODE_QUICK_REPLIES = 5;
    public static final int MODE_EDIT_BUSINESS_LINK = 6;
    public static final int MODE_SEARCH = 7;
    public static final int MODE_SUGGESTIONS = 8;
    public static final int MODE_WELCOME_MESSAGES = 9;

    private ChatMode() {
    }
}
