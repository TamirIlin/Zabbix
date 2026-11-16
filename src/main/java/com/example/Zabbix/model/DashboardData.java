package com.example.Zabbix.model;

import java.time.Instant;
import java.util.List;

public record DashboardData(List<ServerRow> servers, boolean demo, Instant updatedAt, String warning) {

    public DashboardData(List<ServerRow> servers, boolean demo, Instant updatedAt) {
        this(servers, demo, updatedAt, null);
    }

    public int totalServers() {
        return servers.size();
    }

    public long criticalServers() {
        return servers.stream().filter(ServerRow::critical).count();
    }

    public int totalProblems() {
        return servers.stream().mapToInt(ServerRow::problems).sum();
    }

    public boolean hasWarning() {
        return warning != null && !warning.isBlank();
    }
}
