package io.github.mymayankyadav.lemma.usage;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.function.Function;

/** Closed daily snapshots from one consent epoch. Each day contributes at most one selected app. */
public record AppTotals(long seconds, String version) {
    public static AppTotals read(String epoch, String app, LocalDate start, LocalDate end,
            Function<LocalDate, String> snapshot) {
        long days = ChronoUnit.DAYS.between(start, end);
        if (epoch == null || days < 1 || days > 31 || app == null) return null;
        long seconds = 0;
        StringBuilder revision = new StringBuilder(epoch).append('|').append(app).append('|').append(start);
        for (LocalDate day = start; day.isBefore(end); day = day.plusDays(1)) {
            String encoded = snapshot.apply(day);
            if (encoded == null) return null;
            Integer minutes = null;
            for (String row : encoded.split("\n")) {
                String[] columns = row.split("\t", -1);
                if (columns.length != 3) return null;
                if (!"APP".equals(columns[0]) || !app.equals(columns[1])) continue;
                if (!columns[2].matches("[0-9]{1,4}")) return null;
                int value = Integer.parseInt(columns[2]);
                if (value > UsageHost.MAX_MINUTES_PER_ROW || (minutes != null && minutes != value)) return null;
                minutes = value;
            }
            if (minutes == null) return null;
            seconds += minutes * 60L;
            revision.append('|').append(minutes);
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(revision.toString().getBytes(StandardCharsets.UTF_8));
            return new AppTotals(seconds, Base64.getUrlEncoder().withoutPadding().encodeToString(digest));
        } catch (NoSuchAlgorithmException unavailable) {
            return null;
        }
    }
}
