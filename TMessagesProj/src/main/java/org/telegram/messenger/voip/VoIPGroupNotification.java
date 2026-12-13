package org.telegram.messenger.voip;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Person;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.os.Build;
import android.os.SystemClock;
import android.text.SpannableString;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.ExpressiveEntryIntent;
import org.telegram.messenger.ExpressiveHostBridge;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_phone;

import java.util.ArrayList;

public class VoIPGroupNotification {

    public static final class State implements VoIPServiceState {

        private final int currentAccount;
        private final long userId;
        private final int loginTime;
        private final long expiresAt;
        private final String token = java.util.UUID.randomUUID().toString();
        public final long dialogId;
        public final long call_id;
        public final int msg_id;
        final TLRPC.InputGroupCall inputGroupCall;
        private final boolean video;
        private final TLRPC.GroupCall groupCall;
        private final ArrayList<TLRPC.GroupCallParticipant> participants;
        private boolean destroyed;

        public State(int currentAccount, long userId, int loginTime, long dialogId, long call_id, int msg_id,
                     boolean video, long expiresAt, TLRPC.GroupCall groupCall, ArrayList<TLRPC.GroupCallParticipant> participants) {
            this.currentAccount = currentAccount;
            this.userId = userId;
            this.loginTime = loginTime;
            this.expiresAt = expiresAt;
            this.dialogId = dialogId;
            this.call_id = call_id;
            this.msg_id = msg_id;
            this.inputGroupCall = new TLRPC.TL_inputGroupCallInviteMessage();
            this.inputGroupCall.msg_id = msg_id;
            this.groupCall = groupCall;
            this.participants = participants;
            this.video = video;
        }

        @Override
        public int getAccount() { return currentAccount; }

        public boolean matchesInvite(int account, long callId, int messageId) {
            return !destroyed && SystemClock.elapsedRealtime() < expiresAt && currentAccount == account &&
                    callId != 0 && call_id == callId && messageId > 0 && msg_id == messageId &&
                    groupCall instanceof TLRPC.TL_groupCall && groupCall.conference && groupCall.id == callId;
        }

        public boolean matchesLogin(long userId, int loginTime) {
            return userId > 0 && this.userId == userId && this.loginTime == loginTime;
        }

        boolean isCurrentLogin() {
            UserConfig config = UserConfig.getInstance(currentAccount);
            return matchesLogin(config.getClientUserId(), config.loginTime);
        }

        public boolean matchesAction(Intent intent) {
            return token.equals(intent.getStringExtra("groupInviteToken")) && matchesInvite(
                    intent.getIntExtra("currentAccount", -1), intent.getLongExtra("call_id", 0),
                    intent.getIntExtra("group_call_invite_msg_id", 0));
        }

        private Intent bind(Intent intent) {
            return intent.putExtra("currentAccount", currentAccount).putExtra("call_id", call_id)
                    .putExtra("group_call_invite_msg_id", msg_id).putExtra("groupInviteToken", token);
        }

        public Intent answerIntent(Context context) {
            return bind(ExpressiveEntryIntent.createCallAnswerIntent(context, currentAccount, call_id));
        }

        public Intent joinIntent(Context context, boolean audioOnly) {
            return bind(new Intent(context, VoIPService.class)).putExtra("account", currentAccount)
                    .putExtra("is_outgoing", true).putExtra("can_video_call", true).putExtra("video_call", video && !audioOnly);
        }

        @Override
        public TLRPC.User getUser() {
            return MessagesController.getInstance(currentAccount).getUser(dialogId);
        }

        @Override
        public boolean isOutgoing() {
            return false;
        }

        @Override
        public int getCallState() {
            return destroyed ? VoIPService.STATE_ENDED : VoIPService.STATE_WAITING_INCOMING;
        }

        @Override
        public TL_phone.PhoneCall getPrivateCall() {
            return null;
        }

        @Override
        public boolean isCallingVideo() {
            return video;
        }

        @Override
        public void acceptIncomingCall() {
            if (this != currentState || !isCurrentLogin() || !matchesInvite(currentAccount, call_id, msg_id)) return;
            Activity activity = ExpressiveHostBridge.getCurrentActivity();
            if (activity != null && ExpressiveHostBridge.isForeground()) {
                activity.startActivity(answerIntent(activity));
            }
        }

        @Override
        public void declineIncomingCall() {
            if (this != currentState || destroyed) return;
            hide(ApplicationLoader.applicationContext);
            if (!isCurrentLogin()) return;
            TL_phone.declineConferenceCallInvite req = new TL_phone.declineConferenceCallInvite();
            req.msg_id = msg_id;
            ConnectionsManager.getInstance(currentAccount).sendRequest(req, (res, err) -> {
                if (res instanceof TLRPC.Updates && isCurrentLogin()) {
                    MessagesController.getInstance(currentAccount).processUpdates((TLRPC.Updates) res, false);
                }
            });
        }

        @Override
        public void stopRinging() {
            VoIPPreNotificationService.stopRinging();
        }

        public void destroy() {
            if (destroyed) return;
            destroyed = true;
        }

        @Override
        public boolean isConference() {
            return true;
        }

        @Override
        public TLRPC.GroupCall getGroupCall() {
            return groupCall;
        }

        @Override
        public ArrayList<TLRPC.GroupCallParticipant> getGroupParticipants() {
            return participants;
        }
    }

    private static long currentCallId;
    private static int inviteAccount = -1;
    private static int inviteMessageId;
    public static State currentState;
    private static TL_phone.getGroupCall pendingRequest;
    private static Runnable missRunnable;

    public static void request(Context context, int account, long dialogId, String names, long call_id, int msg_id, boolean video, long ageMs) {
        if (Build.VERSION.SDK_INT < 26 || call_id == 0 || msg_id <= 0 || !UserConfig.isValidAccount(account)) return;
        long expiresAt = SystemClock.elapsedRealtime() + MessagesController.getInstance(account).callRingTimeout - Math.max(0, ageMs);
        UserConfig config = UserConfig.getInstance(account);
        long userId = config.getClientUserId();
        int loginTime = config.loginTime;
        AndroidUtilities.executeOnUIThread(() -> {
            if (config.getClientUserId() == userId && config.loginTime == loginTime && userId > 0) {
                requestOnMain(context, account, userId, loginTime, dialogId, names, call_id, msg_id, video, expiresAt);
            }
        });
    }

    private static void requestOnMain(Context context, int account, long userId, int loginTime, long dialogId,
                                      String names, long call_id, int msg_id, boolean video, long expiresAt) {
        if (expiresAt <= SystemClock.elapsedRealtime() || (inviteAccount == account && currentCallId == call_id && inviteMessageId == msg_id)) return;
        if (VoIPService.getSharedInstance() != null || VoIPPreNotificationService.getState() != null || VoIPService.callIShouldHavePutIntoIntent != null) return;
        if (MessagesController.getInstance(account).config.callRequestsDisabled.get()) return;
        hide(context);
        inviteAccount = account;
        inviteMessageId = msg_id;
        currentCallId = call_id;
        final TL_phone.getGroupCall req = pendingRequest = new TL_phone.getGroupCall();
        req.call = new TLRPC.TL_inputGroupCallInviteMessage();
        req.call.msg_id = msg_id;
        req.limit = 3;
        ConnectionsManager.getInstance(account).sendRequest(req, (res, err) -> AndroidUtilities.runOnUIThread(() -> {
            // The same IDs can be delivered again after dismissal or a new login.
            if (pendingRequest != req) return;
            pendingRequest = null;
            if (!(res instanceof TL_phone.groupCall) || VoIPService.getSharedInstance() != null ||
                    VoIPPreNotificationService.getState() != null || VoIPService.callIShouldHavePutIntoIntent != null) {
                hide(context);
                return;
            }
            TL_phone.groupCall r = (TL_phone.groupCall) res;
            State invite = new State(account, userId, loginTime, dialogId, call_id, msg_id, video, expiresAt, r.call, r.participants);
            if (!invite.isCurrentLogin() || !invite.matchesInvite(account, call_id, msg_id)) {
                hide(context);
                return;
            }
            MessagesController.getInstance(account).putUsers(r.users, false);
            MessagesController.getInstance(account).putChats(r.chats, false);
            currentState = invite;
            AndroidUtilities.runOnUIThread(missRunnable = invite::declineIncomingCall, Math.max(0, expiresAt - SystemClock.elapsedRealtime()));
            showNotification(context, invite, names);
        }));
    }

    private static void showNotification(Context context, State invite, String names) {
        if (Build.VERSION.SDK_INT < 26) return;
        int account = invite.currentAccount;
        long dialogId = invite.dialogId;
        final NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        final int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_CANCEL_CURRENT;
        final PendingIntent open = PendingIntent.getActivity(context, 1,
                ExpressiveEntryIntent.createMainIntent(context).setAction("voip"), flags);
        final Notification.Builder builder = new Notification.Builder(context)
            .setContentTitle(LocaleController.getString(R.string.VoipGroupInCallBranding))
            .setSmallIcon(R.drawable.call)
            .setContentIntent(open);
        SharedPreferences nprefs = MessagesController.getGlobalNotificationsSettings();
        int chanIndex = nprefs.getInt("calls_notification_channel", 0);
        NotificationChannel oldChannel = nm.getNotificationChannel("incoming_calls2" + chanIndex);
        if (oldChannel != null) {
            nm.deleteNotificationChannel(oldChannel.getId());
        }
        oldChannel = nm.getNotificationChannel("incoming_calls3" + chanIndex);
        if (oldChannel != null) {
            nm.deleteNotificationChannel(oldChannel.getId());
        }
        NotificationChannel existingChannel = nm.getNotificationChannel("incoming_calls4" + chanIndex);
        boolean needCreate = true;
        if (existingChannel != null) {
            if (existingChannel.getImportance() < NotificationManager.IMPORTANCE_HIGH || existingChannel.getSound() != null) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d("User messed up the notification channel; deleting it and creating a proper one");
                }
                nm.deleteNotificationChannel("incoming_calls4" + chanIndex);
                chanIndex++;
                nprefs.edit().putInt("calls_notification_channel", chanIndex).commit();
            } else {
                needCreate = false;
            }
        }
        if (needCreate) {
            AudioAttributes attrs = new AudioAttributes.Builder()
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .setLegacyStreamType(AudioManager.STREAM_RING)
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .build();
            NotificationChannel chan = new NotificationChannel("incoming_calls4" + chanIndex, LocaleController.getString(R.string.IncomingCallsSystemSetting), NotificationManager.IMPORTANCE_HIGH);
            try {
                chan.setSound(null, attrs);
            } catch (Exception e) {
                FileLog.e(e);
            }
            chan.setDescription(LocaleController.getString(R.string.IncomingCallsSystemSettingDescription));
            chan.enableVibration(false);
            chan.enableLights(false);
            chan.setBypassDnd(true);
            try {
                nm.createNotificationChannel(chan);
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
        builder.setChannelId("incoming_calls4" + chanIndex);

        final Intent endIntent = invite.bind(new Intent(context, VoIPActionsReceiver.class))
                .setAction(context.getPackageName() + ".DECLINE_CALL");
        CharSequence endTitle = LocaleController.getString(R.string.VoipDeclineCall);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            endTitle = new SpannableString(endTitle);
            ((SpannableString) endTitle).setSpan(new ForegroundColorSpan(0xFFF44336), 0, endTitle.length(), 0);
        }
        final PendingIntent endPendingIntent = PendingIntent.getBroadcast(context, 1, endIntent, flags);

        CharSequence answerTitle = LocaleController.getString(R.string.VoipAnswerCall);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            answerTitle = new SpannableString(answerTitle);
            ((SpannableString) answerTitle).setSpan(new ForegroundColorSpan(0xFF00AA00), 0, answerTitle.length(), 0);
        }
        final PendingIntent answerPendingIntent = PendingIntent.getActivity(context, 1, invite.answerIntent(context), flags);

        builder.setPriority(Notification.PRIORITY_MAX);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            builder.setShowWhen(false);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            builder.setColor(0xff2ca5e0);
            builder.setVibrate(new long[0]);
            builder.setCategory(Notification.CATEGORY_CALL);
            builder.setFullScreenIntent(open, true);
        }

        final Intent hideIntent = invite.bind(new Intent(context, VoIPActionsReceiver.class))
                .setAction(context.getPackageName() + ".HIDE_CALL");
        builder.setDeleteIntent(PendingIntent.getBroadcast(context, 1, hideIntent, flags));

        TLObject obj = MessagesController.getInstance(account).getUserOrChat(dialogId);
        Bitmap avatar = VoIPService.getRoundAvatarBitmap(context, account, obj);
        String personName = !TextUtils.isEmpty(names) ? names : ContactsController.formatName(obj);
        if (TextUtils.isEmpty(personName)) {
            //java.lang.IllegalArgumentException: person must have a non-empty a name
            personName = "___";
        }
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            Person person = new Person.Builder()
                .setName(personName)
                .setIcon(Icon.createWithAdaptiveBitmap(avatar)).build();
            Notification.CallStyle notificationStyle = Notification.CallStyle.forIncomingCall(person, endPendingIntent, answerPendingIntent);
            builder.setStyle(notificationStyle);
        } else {
            builder.addAction(R.drawable.ic_call_end_white_24dp, endTitle, endPendingIntent);
            builder.addAction(R.drawable.call, answerTitle, answerPendingIntent);
        }

        Notification notification = builder.build();

        nm.notify(VoIPService.ID_INCOMING_CALL_PRENOTIFICATION, notification);
        VoIPPreNotificationService.startRinging(context, account, dialogId);
    }

    public static State resolveJoin(Intent intent) {
        State invite = currentState;
        if (invite == null || !invite.matchesAction(intent) || intent.getIntExtra("account", -1) != invite.currentAccount ||
                !intent.getBooleanExtra("is_outgoing", false) || (intent.getBooleanExtra("video_call", false) && !invite.video) ||
                intent.hasExtra("joinConference") || intent.hasExtra("joinConferenceCall")) return null;
        return invite;
    }

    public static void hide(Context context) {
        pendingRequest = null;
        currentCallId = 0;
        inviteAccount = -1;
        inviteMessageId = 0;
        if (currentState == null) return;
        if (missRunnable != null) AndroidUtilities.cancelRunOnUIThread(missRunnable);
        missRunnable = null;
        ((NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE)).cancel(VoIPService.ID_INCOMING_CALL_PRENOTIFICATION);
        VoIPPreNotificationService.stopRinging();
        currentState.destroy();
        currentState = null;
    }

    public static void hide(Context context, int account, long callId, int messageId) {
        AndroidUtilities.executeOnUIThread(() -> {
            if (inviteAccount == account && currentCallId == callId && inviteMessageId == messageId) hide(context);
        });
    }

    public static void hideByCallId(Context context, int account, long callId) {
        AndroidUtilities.executeOnUIThread(() -> {
            if (inviteAccount == account && currentCallId == callId) hide(context);
        });
    }

    public static void onLogout(Context context, int account) {
        AndroidUtilities.executeOnUIThread(() -> {
            if (inviteAccount == account) hide(context);
        });
    }

}
