package io.github.mymayankyadav.lemma;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.function.Consumer;

/**
 * N163 · receives the `push` function's data messages while the app is closed and applies them to the timer
 * notification with the same code the web layer's `timerUpdate` and `timerClear` use. The decision is `PushMessage`.
 */
public class LemmaMessagingService extends FirebaseMessagingService {
    private record LifeDelivery(Predicate<Map<String, String>> messages, Runnable tokenChanged) {}
    private static volatile LifeDelivery life = new LifeDelivery(data -> false, () -> {});

    /** The native Life host supplies its receiver at application startup. */
    public static void installLifeReceiver(Predicate<Map<String, String>> receiver, Runnable tokenChanged) {
        life = new LifeDelivery(Objects.requireNonNull(receiver), Objects.requireNonNull(tokenChanged));
    }

    @Override
    public void onMessageReceived(RemoteMessage message) {
        dispatch(message.getData(), PushToken.configured(), life.messages(), this::receiveTimerMessage);
    }

    /** Life registration must not turn on a distribution's disabled timer/reminder receiver. */
    static void dispatch(Map<String, String> data, boolean timersEnabled,
                         Predicate<Map<String, String>> lifeReceiver, Consumer<Map<String, String>> timerReceiver) {
        if (lifeReceiver.test(data)) return;
        if (timersEnabled) timerReceiver.accept(data);
    }

    private void receiveTimerMessage(Map<String, String> data) {
        SessionStore.Session session=SessionStore.load(this);
        // A queued token may outlive sign-out. Never display another owner's data, even while offline.
        if(session==null||!PushMessage.isForOwner(data,session.ownerId))return;
        PushMessage push = PushMessage.parse(data);
        synchronized(TimerController.class){
            if(push.kind==PushMessage.Kind.NOTICE){try{push.notice.put("ownerId",session.ownerId);}catch(org.json.JSONException invalid){return;}Reminders.post(this,push.notice);return;}
            android.content.SharedPreferences prefs=getSharedPreferences("lemma.push.order",MODE_PRIVATE);
            try{
                PushOrder order=new PushOrder(new org.json.JSONObject(prefs.getString("state","{}")));
                long revision=Long.parseLong(data.get("revision"));
                boolean apply=order.accept(push,revision,TimerController.load(this));
                prefs.edit().putString("state",order.toJson().toString()).apply();
                if(!apply)return;
                if(push.kind==PushMessage.Kind.SHOW){push.state.device=session.device;push.state.ownerId=session.ownerId;TimerController.show(this,push.state);}else TimerController.clear(this);
            }catch(org.json.JSONException|NumberFormatException malformed){return;}
        }
        LemmaNativePlugin.signal("timerChanged");
    }

    @Override
    public void onNewToken(String token) {
        dispatchToken(token, PushToken.configured(), value -> PushToken.save(this, value), life.tokenChanged());
    }

    static void dispatchToken(String token, boolean timersEnabled, Consumer<String> timerStore, Runnable lifeRefresh) {
        if (timersEnabled) timerStore.accept(token);
        lifeRefresh.run();
    }
}
