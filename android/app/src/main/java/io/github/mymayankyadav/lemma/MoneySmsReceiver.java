package io.github.mymayankyadav.lemma;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.provider.Telephony;
import android.telephony.SmsMessage;

public final class MoneySmsReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context,Intent intent) {
        if(!Telephony.Sms.Intents.SMS_RECEIVED_ACTION.equals(intent.getAction())) return;
        MoneyIntake.Consent consent=MoneyIntake.capture(context,"sms");
        if(consent==null) return;
        try {
            SmsMessage[] parts=Telephony.Sms.Intents.getMessagesFromIntent(intent);
            if(parts==null || parts.length==0 || parts.length>20) return;
            String sender=parts[0].getOriginatingAddress();
            if(!MoneyMessageParser.allowedSender(sender)) return;
            StringBuilder body=new StringBuilder();
            for(SmsMessage part:parts) { if(!sender.equals(part.getOriginatingAddress())) return; body.append(part.getMessageBody()); if(body.length()>4096) return; }
            MoneyIntake.receive(context,consent,sender,body.toString(),parts[0].getTimestampMillis());
        } catch(Exception ignored) { /* Unrecognized messages are left entirely alone. */ }
    }
}
