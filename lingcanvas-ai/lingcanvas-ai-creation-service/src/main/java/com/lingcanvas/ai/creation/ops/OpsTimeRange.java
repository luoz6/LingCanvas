package com.lingcanvas.ai.creation.ops;

import com.lingcanvas.ai.creation.api.ApiException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

public record OpsTimeRange(Instant from, Instant to) {
    public static final ZoneOffset ZONE = ZoneOffset.ofHours(8);

    public static OpsTimeRange parse(Instant now, String from, String to) {
        try {
            LocalDate day = now.atOffset(ZONE).toLocalDate();
            Instant start = from == null ? day.atStartOfDay().toInstant(ZONE) : Instant.parse(from);
            Instant end = to == null ? day.plusDays(1).atStartOfDay().toInstant(ZONE) : Instant.parse(to);
            if (!start.isBefore(end) || Duration.between(start, end).compareTo(Duration.ofDays(31)) > 0
                    || LocalDateTime.ofInstant(start, ZoneOffset.UTC).getYear() < 1000
                    || LocalDateTime.ofInstant(end, ZoneOffset.UTC).getYear() > 9998
                    || start.getNano() % 1_000_000 != 0 || end.getNano() % 1_000_000 != 0) {
                throw new DateTimeException("Invalid operations window");
            }
            return new OpsTimeRange(start, end);
        } catch (DateTimeException invalid) {
            throw new ApiException(BAD_REQUEST, "INVALID_TIME_RANGE", "请选择不超过 31 天的有效时间段。", null);
        }
    }
}
