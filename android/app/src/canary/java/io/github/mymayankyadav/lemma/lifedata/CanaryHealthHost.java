package io.github.mymayankyadav.lemma.lifedata;

import io.github.mymayankyadav.lemma.health.HealthHost;
import java.io.IOException;
import java.time.Clock;
import java.time.LocalDate;
import org.json.JSONException;
import org.json.JSONObject;

/** Sends the authenticated owner's completed Health Connect day to Core. */
public final class CanaryHealthHost implements HealthHost {
    private static final int MAX_STEPS = 1_000_000;
    private static final int MAX_MINUTES = 1_500;
    private final LifeDataSessionClient sessions;
    private final Clock utcClock;

    public CanaryHealthHost(LifeDataSessionClient sessions) {
        this(sessions, Clock.systemUTC());
    }

    CanaryHealthHost(LifeDataSessionClient sessions, Clock utcClock) {
        this.sessions = sessions;
        this.utcClock = utcClock;
    }

    @Override
    public String healthOwnerId() {
        return sessions.ownerId();
    }

    @Override
    public void upsertHealthDay(String ownerId, Day row) throws IOException {
        LocalDate today = LocalDate.now(utcClock);
        if (row == null || row.day() == null || row.day().isBefore(HealthHost.firstUploadDay(today))
                || row.day().isAfter(today.plusDays(1)) || !valid(row.steps(), MAX_STEPS)
                || !valid(row.sleepMinutes(), MAX_MINUTES) || !valid(row.exerciseMinutes(), MAX_MINUTES)) {
            throw new IOException("Invalid Health daily aggregate");
        }
        JSONObject parameters;
        try {
            parameters = new JSONObject().put("p_day", row.day().toString())
                .put("p_steps", metric(row.steps())).put("p_sleep_minutes", metric(row.sleepMinutes()))
                .put("p_exercise_minutes", metric(row.exerciseMinutes()));
        } catch (JSONException malformed) {
            throw new IOException("Invalid Health daily aggregate", malformed);
        }
        JSONObject receipt = sessions.write(ownerId, "life_upsert_health_day", parameters);
        if (!row.day().toString().equals(receipt.opt("day"))) {
            throw new IOException("Health day was not acknowledged");
        }
    }

    private static boolean valid(Number value, int max) {
        return value == null || (value.longValue() >= 0 && value.longValue() <= max);
    }

    private static Object metric(Number value) {
        return value == null ? JSONObject.NULL : value;
    }
}
