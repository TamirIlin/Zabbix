package com.example.Zabbix.model;

import java.util.Locale;

public record MetricView(Double value, int width, String cssClass, String text) {

    public static MetricView of(Double rawValue) {
        if (rawValue == null || rawValue.isNaN() || rawValue.isInfinite()) {
            return new MetricView(null, 0, "unknown", "—");
        }
        double value = Math.max(0, Math.min(100, rawValue));
        String cssClass;
        if (value <= 50) {
            cssClass = "ok";
        } else if (value <= 80) {
            cssClass = "warn";
        } else {
            cssClass = "bad";
        }
        String text = String.format(Locale.ROOT, "%.1f%%", value);
        return new MetricView(value, (int) Math.round(value), cssClass, text);
    }

    public static MetricView traffic(Double rawKbps) {
        if (rawKbps == null || rawKbps.isNaN() || rawKbps.isInfinite()) {
            return new MetricView(null, 0, "unknown", "—");
        }
        double kbps = Math.max(0, rawKbps);
        String text;
        if (kbps >= 1_000_000) {
            text = String.format(Locale.ROOT, "%.2f Гбит/с", kbps / 1_000_000);
        } else if (kbps >= 1000) {
            text = String.format(Locale.ROOT, "%.1f Мбит/с", kbps / 1000);
        } else {
            text = String.format(Locale.ROOT, "%.0f Кбит/с", kbps);
        }
        return new MetricView(kbps, 0, "traffic", text);
    }

    public boolean isCritical() {
        return value != null && value > 80;
    }
}
