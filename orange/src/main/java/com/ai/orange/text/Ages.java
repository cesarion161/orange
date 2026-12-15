package com.ai.orange.text;

import java.time.Duration;
import java.time.OffsetDateTime;

/** How long ago something was, in words a prompt can carry ("12 min ago"). */
public final class Ages {

    private Ages() {}

    public static String of(OffsetDateTime then, OffsetDateTime now) {
        Duration d = Duration.between(then, now);
        long minutes = d.toMinutes();
        if (minutes < 1) return "just now";
        if (minutes < 60) return minutes + " min ago";
        long hours = d.toHours();
        if (hours < 48) return hours + " h ago";
        return d.toDays() + " d ago";
    }
}
