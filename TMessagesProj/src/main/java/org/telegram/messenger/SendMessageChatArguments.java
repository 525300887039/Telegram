package org.telegram.messenger;

public class SendMessageChatArguments {
    public static final SendMessageChatArguments EMPTY = new SendMessageChatArguments.Builder().build();

    /** In-memory only. Never authorize a delayed item under a different login. */
    public final String confirmedLogin;
    public final Utilities.Callback0Return<Boolean> stillCurrent;
    public final long confirmedSenderId;
    public final boolean rejectPaidMessages;
    public final long welcomeMessageChatId;
    public final String quickReplyShortcut;
    public final int quickReplyShortcutId;

    private SendMessageChatArguments(Builder builder) {
        confirmedLogin = builder.confirmedLogin;
        stillCurrent = builder.stillCurrent;
        confirmedSenderId = builder.confirmedSenderId;
        rejectPaidMessages = builder.rejectPaidMessages;
        this.welcomeMessageChatId = builder.welcomeMessageChatId;
        this.quickReplyShortcut = builder.quickReplyShortcut;
        this.quickReplyShortcutId = builder.quickReplyShortcutId;
    }

    public static class Builder {
        private String confirmedLogin;
        private Utilities.Callback0Return<Boolean> stillCurrent;
        private long confirmedSenderId;
        private boolean rejectPaidMessages;

        public void setRejectPaidMessages(boolean reject) {
            rejectPaidMessages = reject;
        }

        public void setConfirmedSender(String login, long senderId) {
            confirmedLogin = login;
            confirmedSenderId = senderId;
        }

        public void setCurrentCheck(Utilities.Callback0Return<Boolean> check) {
            stillCurrent = check;
        }

        private long welcomeMessageChatId;
        private String quickReplyShortcut;
        private int quickReplyShortcutId;

        public void setWelcomeMessageChatId(long welcomeMessageChatId) {
            this.welcomeMessageChatId = welcomeMessageChatId;
        }

        public void setQuickReplyShortcut(String quickReplyShortcut, int quickReplyShortcutId) {
            this.quickReplyShortcut = quickReplyShortcut;
            this.quickReplyShortcutId = quickReplyShortcutId;
        }

        public SendMessageChatArguments build() {
            return new SendMessageChatArguments(this);
        }
    }
}
