package org.telegram.messenger.voip;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Created by grishka on 28.07.17.
 */

public class VoIPActionsReceiver extends BroadcastReceiver {
	@Override
	public void onReceive(Context context, Intent intent) {
		String action = intent.getAction();
		String pkg = context.getPackageName();
		int account = intent.getIntExtra("currentAccount", -1);
		long callId = intent.getLongExtra("call_id", 0);
		if (intent.hasExtra("group_call_invite_msg_id")) {
			int messageId = intent.getIntExtra("group_call_invite_msg_id", 0);
			VoIPGroupNotification.State group = VoIPGroupNotification.currentState;
			if (group == null || !group.matchesInvite(account, callId, messageId)) return;
			if ((pkg + ".DECLINE_CALL").equals(action)) group.declineIncomingCall();
			else if ((pkg + ".ANSWER_CALL").equals(action)) group.acceptIncomingCall();
			else if ((pkg + ".HIDE_CALL").equals(action)) VoIPGroupNotification.hide(context, account, messageId);
			return;
		}
		VoIPService service = VoIPService.getSharedInstance();
		if (service != null) {
			if ((pkg + ".END_CALL").equals(action) || service.matchesIncomingCall(account, callId)) {
				service.handleNotificationAction(intent);
			}
			return;
		}
		VoIPPreNotificationService.State pending = VoIPPreNotificationService.getState();
		if (pending == null || !pending.matchesIncomingCall(account, callId)) return;
		if ((pkg + ".DECLINE_CALL").equals(action)) VoIPPreNotificationService.decline(context, VoIPService.DISCARD_REASON_LINE_BUSY);
		else if ((pkg + ".ANSWER_CALL").equals(action)) pending.acceptIncomingCall();
		else if ((pkg + ".HIDE_CALL").equals(action)) VoIPPreNotificationService.dismiss(context, false);
	}
}
