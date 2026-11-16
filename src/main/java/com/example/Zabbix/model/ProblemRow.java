package com.example.Zabbix.model;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

public record ProblemRow(String hostId, String hostName, String name,
                         int severity, long clock, boolean acknowledged) {

    private static final DateTimeFormatter STARTED_AT_FORMAT =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm", Locale.forLanguageTag("ru-RU"))
                    .withZone(ZoneId.systemDefault());

    public String severityLabel() {
        return switch (severity) {
            case 0 -> "Не классифицировано";
            case 1 -> "Информация";
            case 2 -> "Предупреждение";
            case 3 -> "Средняя";
            case 4 -> "Высокая";
            case 5 -> "Чрезвычайная";
            default -> "Неизвестно";
        };
    }

    public String severityClass() {
        return "sev-" + Math.max(0, Math.min(severity, 5));
    }

    public String startedAt() {
        return STARTED_AT_FORMAT.format(Instant.ofEpochSecond(clock));
    }

    public String acknowledgedLabel() {
        return acknowledged ? "Да" : "Нет";
    }
}
