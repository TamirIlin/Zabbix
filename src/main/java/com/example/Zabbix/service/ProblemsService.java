package com.example.Zabbix.service;

import com.example.Zabbix.entity.ZabbixSettings;
import com.example.Zabbix.model.ProblemRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

@Service
public class ProblemsService {

    private static final Logger log = LoggerFactory.getLogger(ProblemsService.class);

    private final SettingsService settingsService;
    private final ZabbixClient zabbixClient;
    private final DemoDataService demoDataService;

    public ProblemsService(SettingsService settingsService, ZabbixClient zabbixClient,
                           DemoDataService demoDataService) {
        this.settingsService = settingsService;
        this.zabbixClient = zabbixClient;
        this.demoDataService = demoDataService;
    }

    public ProblemsData getProblems(String hostId) {
        Optional<ZabbixSettings> settings = settingsService.getSettings();
        if (settings.isEmpty()) {
            return new ProblemsData(filterByHost(demoDataService.getProblems(), hostId), true, null);
        }

        try {
            List<ProblemRow> problems = zabbixClient.getProblems(
                    settings.get().getZabbixUrl(), settings.get().getApiToken());
            return new ProblemsData(filterByHost(problems, hostId), false, null);
        } catch (ZabbixApiException ex) {
            log.warn("Не удалось получить активные проблемы Zabbix: {}", ex.getUserMessage());
            return new ProblemsData(List.of(), false, ex.getUserMessage());
        }
    }

    private List<ProblemRow> filterByHost(List<ProblemRow> problems, String hostId) {
        if (hostId == null || hostId.isBlank()) {
            return problems;
        }
        return problems.stream()
                .filter(problem -> hostId.equals(problem.hostId()))
                .toList();
    }

    public record ProblemsData(List<ProblemRow> problems, boolean demo, String errorMessage) {
    }
}
