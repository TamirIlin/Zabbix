package com.example.Zabbix.service;

import com.example.Zabbix.entity.ZabbixSettings;
import com.example.Zabbix.model.DashboardData;
import com.example.Zabbix.model.MetricType;
import com.example.Zabbix.model.MetricView;
import com.example.Zabbix.model.ServerRow;
import com.example.Zabbix.model.ZabbixHost;
import com.example.Zabbix.model.ZabbixItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Service
public class DashboardService {

    private static final Logger log = LoggerFactory.getLogger(DashboardService.class);
    private static final long CACHE_TTL_MILLIS = 30_000;
    private static final int HOST_BATCH_SIZE = 50;
    private static final ExecutorService IO_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final SettingsService settingsService;
    private final ZabbixClient zabbixClient;
    private final MetricResolver metricResolver;
    private final DemoDataService demoDataService;

    private volatile CacheEntry cache;

    public DashboardService(SettingsService settingsService, ZabbixClient zabbixClient,
                            MetricResolver metricResolver, DemoDataService demoDataService) {
        this.settingsService = settingsService;
        this.zabbixClient = zabbixClient;
        this.metricResolver = metricResolver;
        this.demoDataService = demoDataService;
    }

    public DashboardData getDashboard() {
        Optional<ZabbixSettings> settingsOptional = settingsService.getSettings();
        if (settingsOptional.isEmpty()) {
            return new DashboardData(demoDataService.getServers(), true, Instant.now());
        }

        ZabbixSettings settings = settingsOptional.get();
        long settingsVersion = settings.getUpdatedAt() == null ? 0 : settings.getUpdatedAt().toEpochMilli();
        CacheEntry current = cache;
        long now = System.currentTimeMillis();
        if (current != null
                && current.settingsVersion == settingsVersion
                && now - current.fetchedAt < CACHE_TTL_MILLIS) {
            return current.data;
        }

        synchronized (this) {
            current = cache;
            now = System.currentTimeMillis();
            if (current != null
                    && current.settingsVersion == settingsVersion
                    && now - current.fetchedAt < CACHE_TTL_MILLIS) {
                return current.data;
            }
            DashboardData data = loadDashboard(settings);
            cache = new CacheEntry(settingsVersion, System.currentTimeMillis(), data);
            return data;
        }
    }

    public void invalidateCache() {
        cache = null;
    }

    private DashboardData loadDashboard(ZabbixSettings settings) {
        String url = settings.getZabbixUrl();
        String token = settings.getApiToken();

        CompletableFuture<List<ZabbixHost>> hostsFuture =
                CompletableFuture.supplyAsync(() -> zabbixClient.getHosts(url, token), IO_EXECUTOR);
        CompletableFuture<Loaded<Map<String, Integer>>> problemsFuture =
                CompletableFuture.supplyAsync(() -> loadProblems(url, token), IO_EXECUTOR);

        List<ZabbixHost> hosts = await(hostsFuture);
        Loaded<Map<String, Integer>> problems = await(problemsFuture);
        Loaded<Map<String, List<ZabbixItem>>> items = loadItems(url, token, hosts);

        List<ServerRow> rows = new ArrayList<>();
        for (ZabbixHost host : hosts) {
            List<ZabbixItem> hostItems = items.value().getOrDefault(host.hostId(), List.of());
            rows.add(new ServerRow(
                    host.hostId(),
                    host.name(),
                    host.ip(),
                    host.up(),
                    MetricView.of(currentMetric(MetricType.CPU, hostItems)),
                    MetricView.of(currentMetric(MetricType.MEMORY, hostItems)),
                    MetricView.of(currentMetric(MetricType.DISK, hostItems)),
                    MetricView.traffic(currentMetric(MetricType.NETWORK, hostItems)),
                    problems.value().getOrDefault(host.hostId(), 0)
            ));
        }

        rows.sort(Comparator.comparing(row -> row.name().toLowerCase(Locale.ROOT)));

        StringBuilder warning = new StringBuilder();
        if (problems.warning() != null) {
            warning.append(problems.warning());
        }
        if (items.warning() != null) {
            if (warning.length() > 0) {
                warning.append("; ");
            }
            warning.append(items.warning());
        }
        return new DashboardData(List.copyOf(rows), false, Instant.now(),
                warning.length() == 0 ? null : warning.toString());
    }

    private Loaded<Map<String, Integer>> loadProblems(String url, String token) {
        try {
            return new Loaded<>(zabbixClient.getProblemCounts(url, token), null);
        } catch (ZabbixApiException ex) {
            log.warn("Не удалось получить активные проблемы Zabbix: {}", ex.getUserMessage());
            return new Loaded<>(Map.of(), "Активные проблемы: " + ex.getUserMessage());
        }
    }

    private Loaded<Map<String, List<ZabbixItem>>> loadItems(String url, String token,
                                                             List<ZabbixHost> hosts) {
        try {
            List<String> hostIds = hosts.stream()
                    .map(ZabbixHost::hostId)
                    .filter(hostId -> hostId != null && !hostId.isBlank())
                    .toList();
            List<CompletableFuture<List<ZabbixItem>>> futures = partition(hostIds, HOST_BATCH_SIZE)
                    .stream()
                    .map(batch -> CompletableFuture.supplyAsync(
                            () -> zabbixClient.getItems(url, token, batch), IO_EXECUTOR))
                    .toList();

            Map<String, List<ZabbixItem>> byHost = new HashMap<>();
            for (CompletableFuture<List<ZabbixItem>> future : futures) {
                for (ZabbixItem item : await(future)) {
                    byHost.computeIfAbsent(item.hostId(), ignored -> new ArrayList<>()).add(item);
                }
            }
            return new Loaded<>(byHost, null);
        } catch (ZabbixApiException ex) {
            log.warn("Не удалось получить метрики Zabbix: {}", ex.getUserMessage());
            return new Loaded<>(Map.of(), "Метрики CPU/ОЗУ/диска/сети: " + ex.getUserMessage());
        }
    }

    private List<List<String>> partition(List<String> values, int batchSize) {
        List<List<String>> batches = new ArrayList<>();
        for (int from = 0; from < values.size(); from += batchSize) {
            int to = Math.min(from + batchSize, values.size());
            batches.add(List.copyOf(values.subList(from, to)));
        }
        return batches;
    }

    private Double currentMetric(MetricType type, List<ZabbixItem> items) {
        return metricResolver.resolve(type, items)
                .map(metricResolver::currentValue)
                .orElse(null);
    }

    private <T> T await(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CompletionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof ZabbixApiException zabbixApiException) {
                throw zabbixApiException;
            }
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new ZabbixApiException("Не удалось получить данные из Zabbix.", cause);
        }
    }

    private record Loaded<T>(T value, String warning) {
    }

    private record CacheEntry(long settingsVersion, long fetchedAt, DashboardData data) {
    }
}
