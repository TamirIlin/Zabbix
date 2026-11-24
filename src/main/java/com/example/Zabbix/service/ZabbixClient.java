package com.example.Zabbix.service;

import com.example.Zabbix.model.HistoryPoint;
import com.example.Zabbix.model.ProblemRow;
import com.example.Zabbix.model.ZabbixHost;
import com.example.Zabbix.model.ZabbixItem;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class ZabbixClient {

    private static final Logger log = LoggerFactory.getLogger(ZabbixClient.class);

    private static final String[] ITEM_SEARCH_KEYS = {
            "system.cpu.util", "perf_counter", "hrProcessorLoad",
            "vm.memory", "vfs.fs.",
            "net.if.", "ifHCInOctets", "ifHCOutOctets", "ifInOctets", "ifOutOctets"
    };

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final AtomicLong requestId = new AtomicLong(1);

    public ZabbixClient(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    public String getVersion(String baseUrl, String token) {
        JsonNode result = call(baseUrl, token, "apiinfo.version", objectMapper.createObjectNode(), false);
        return result == null || result.isNull() ? "неизвестно" : result.asString();
    }

    public String testConnection(String baseUrl, String token) {
        String version = getVersion(baseUrl, token);
        if (token != null && !token.isBlank()) {
            ObjectNode params = objectMapper.createObjectNode();
            params.put("limit", 1);
            params.putArray("output").add("hostid");
            call(baseUrl, token, "host.get", params, true);
        }
        return version;
    }

    public List<ZabbixHost> getHosts(String baseUrl, String token) {
        ObjectNode params = objectMapper.createObjectNode();
        ArrayNode output = params.putArray("output");
        output.add("hostid");
        output.add("name");
        output.add("status");
        params.putArray("selectInterfaces")
                .add("interfaceid")
                .add("ip")
                .add("dns")
                .add("main")
                .add("type")
                .add("available")
                .add("error");

        JsonNode result = call(baseUrl, token, "host.get", params, true);
        List<ZabbixHost> hosts = new ArrayList<>();
        if (result != null && result.isArray()) {
            for (JsonNode node : result) {
                hosts.add(toHost(node));
            }
        }
        return hosts;
    }

    public ZabbixHost getHost(String baseUrl, String token, String hostId) {
        ObjectNode params = objectMapper.createObjectNode();
        params.putArray("hostids").add(hostId);
        ArrayNode output = params.putArray("output");
        output.add("hostid");
        output.add("name");
        output.add("status");
        params.putArray("selectInterfaces")
                .add("interfaceid")
                .add("ip")
                .add("dns")
                .add("main")
                .add("type")
                .add("available")
                .add("error");

        JsonNode result = call(baseUrl, token, "host.get", params, true);
        if (result == null || !result.isArray() || result.isEmpty()) {
            throw new ResourceNotFoundException("Сервер с идентификатором " + hostId + " не найден в Zabbix.");
        }
        return toHost(result.get(0));
    }

    public Map<String, Integer> getProblemCounts(String baseUrl, String token) {
        ObjectNode params = objectMapper.createObjectNode();
        ArrayNode output = params.putArray("output");
        output.add("triggerid");
        output.add("priority");
        params.putArray("selectHosts").add("hostid");
        params.put("only_true", true);
        params.put("monitored", true);
        params.put("limit", 50000);

        JsonNode result = call(baseUrl, token, "trigger.get", params, true);
        if (result == null || !result.isArray() || result.isEmpty()) {
            return Map.of();
        }

        Map<String, Integer> counts = new HashMap<>();
        for (JsonNode trigger : result) {
            JsonNode hosts = trigger.path("hosts");
            if (!hosts.isArray()) {
                continue;
            }
            for (JsonNode host : hosts) {
                String hostId = host.path("hostid").asString("");
                if (!hostId.isBlank()) {
                    counts.merge(hostId, 1, Integer::sum);
                }
            }
        }
        return counts;
    }

    public List<ProblemRow> getProblems(String baseUrl, String token) {
        ObjectNode params = objectMapper.createObjectNode();
        ArrayNode output = params.putArray("output");
        output.add("eventid");
        output.add("name");
        output.add("clock");
        output.add("severity");
        output.add("acknowledged");
        output.add("objectid");
        params.put("recent", false);
        params.putArray("sortfield").add("eventid");
        params.put("sortorder", "DESC");
        params.put("limit", 1000);

        JsonNode result = call(baseUrl, token, "problem.get", params, true);
        if (result == null || !result.isArray() || result.isEmpty()) {
            return List.of();
        }

        Set<String> triggerIds = new LinkedHashSet<>();
        for (JsonNode node : result) {
            String triggerId = node.path("objectid").asString("");
            if (!triggerId.isBlank()) {
                triggerIds.add(triggerId);
            }
        }
        Map<String, JsonNode> triggers = loadTriggers(baseUrl, token, triggerIds);

        List<ProblemRow> problems = new ArrayList<>();
        for (JsonNode node : result) {
            String triggerId = node.path("objectid").asString("");
            JsonNode trigger = triggers.get(triggerId);
            String hostId = "";
            String hostName = "";
            JsonNode hosts = node.path("hosts");
            if (!hosts.isArray() || hosts.isEmpty()) {
                hosts = trigger == null ? null : trigger.path("hosts");
            }
            if (hosts != null && hosts.isArray() && !hosts.isEmpty()) {
                hostId = hosts.get(0).path("hostid").asString("");
                hostName = hosts.get(0).path("name").asString("");
            }
            String name = node.path("name").asString("");
            if (name.isBlank() && trigger != null) {
                name = trigger.path("name").asString("");
            }
            int severity = node.path("severity").asInt(-1);
            if (severity < 0 && trigger != null) {
                severity = trigger.path("priority").asInt(0);
            }
            long clock = node.path("clock").asLong(0);
            if (clock <= 0 && trigger != null) {
                clock = trigger.path("lastchange").asLong(0);
            }
            problems.add(new ProblemRow(
                    hostId,
                    hostName,
                    name.isBlank() ? "Проблема" : name,
                    severity,
                    clock,
                    node.path("acknowledged").asInt(0) == 1));
        }
        return problems;
    }

    private Map<String, JsonNode> loadTriggers(String baseUrl, String token, Set<String> triggerIds) {
        if (triggerIds.isEmpty()) {
            return Map.of();
        }
        ObjectNode params = objectMapper.createObjectNode();
        ArrayNode triggerIdNodes = params.putArray("triggerids");
        triggerIds.forEach(triggerIdNodes::add);
        ArrayNode output = params.putArray("output");
        output.add("triggerid");
        output.add("name");
        output.add("priority");
        output.add("lastchange");
        params.putArray("selectHosts").add("hostid").add("name");
        params.put("limit", 1000);

        JsonNode result = call(baseUrl, token, "trigger.get", params, true);
        Map<String, JsonNode> triggers = new HashMap<>();
        if (result != null && result.isArray()) {
            for (JsonNode trigger : result) {
                String triggerId = trigger.path("triggerid").asString("");
                if (!triggerId.isBlank()) {
                    triggers.put(triggerId, trigger);
                }
            }
        }
        return triggers;
    }

    public List<ZabbixItem> getItems(String baseUrl, String token, String hostId) {
        return getItems(baseUrl, token,
                hostId == null || hostId.isBlank() ? List.of() : List.of(hostId));
    }

    public List<ZabbixItem> getItems(String baseUrl, String token, List<String> hostIds) {
        ObjectNode params = objectMapper.createObjectNode();
        if (hostIds != null && !hostIds.isEmpty()) {
            ArrayNode ids = params.putArray("hostids");
            for (String hostId : hostIds) {
                if (hostId != null && !hostId.isBlank()) {
                    ids.add(hostId);
                }
            }
        }
        ArrayNode output = params.putArray("output");
        output.add("itemid");
        output.add("hostid");
        output.add("name");
        output.add("key_");
        output.add("lastvalue");
        output.add("units");
        output.add("value_type");

        ObjectNode search = params.putObject("search");
        ArrayNode searchKeys = search.putArray("key_");
        for (String key : ITEM_SEARCH_KEYS) {
            searchKeys.add(key);
        }
        params.put("searchByAny", true);
        params.putObject("filter").put("status", 0);
        params.put("monitored", true);
        params.put("limit", 100000);

        JsonNode result = call(baseUrl, token, "item.get", params, true);
        List<ZabbixItem> items = new ArrayList<>();
        if (result != null && result.isArray()) {
            for (JsonNode node : result) {
                int valueType = node.path("value_type").asInt(-1);
                if (valueType != 0 && valueType != 3) {
                    continue;
                }
                String rawValue = node.path("lastvalue").asString("");
                if (rawValue.isBlank()) {
                    continue;
                }
                double value;
                try {
                    value = Double.parseDouble(rawValue);
                } catch (NumberFormatException ex) {
                    continue;
                }
                items.add(new ZabbixItem(
                        node.path("itemid").asString(""),
                        node.path("hostid").asString(""),
                        node.path("name").asString(""),
                        node.path("key_").asString(""),
                        value,
                        node.path("units").asString(""),
                        valueType
                ));
            }
        }
        return items;
    }

    public List<HistoryPoint> getHistory(String baseUrl, String token, ZabbixItem item,
                                         long from, long to) {
        boolean useTrends = to - from > 3L * 24 * 3600;
        List<HistoryPoint> history = useTrends
                ? fetchTrends(baseUrl, token, item, from, to)
                : fetchHistory(baseUrl, token, item, from, to);
        if (history.isEmpty() && !useTrends) {
            history = fetchTrends(baseUrl, token, item, from, to);
        }
        return history;
    }

    private List<HistoryPoint> fetchHistory(String baseUrl, String token, ZabbixItem item,
                                            long from, long to) {
        ObjectNode params = objectMapper.createObjectNode();
        params.putArray("itemids").add(item.itemId());
        params.put("history", item.valueType());
        params.put("time_from", from);
        params.put("time_till", to);
        ArrayNode output = params.putArray("output");
        output.add("clock");
        output.add("value");
        params.put("sortfield", "clock");
        params.put("sortorder", "ASC");
        params.put("limit", 50000);
        return parseHistory(call(baseUrl, token, "history.get", params, true), "value");
    }

    private List<HistoryPoint> fetchTrends(String baseUrl, String token, ZabbixItem item,
                                           long from, long to) {
        ObjectNode params = objectMapper.createObjectNode();
        params.putArray("itemids").add(item.itemId());
        params.put("time_from", from);
        params.put("time_till", to);
        ArrayNode output = params.putArray("output");
        output.add("clock");
        output.add("value_avg");
        params.put("sortfield", "clock");
        params.put("sortorder", "ASC");
        params.put("limit", 50000);
        return parseHistory(call(baseUrl, token, "trend.get", params, true), "value_avg");
    }

    private List<HistoryPoint> parseHistory(JsonNode result, String valueField) {
        List<HistoryPoint> points = new ArrayList<>();
        if (result == null || !result.isArray()) {
            return points;
        }
        for (JsonNode node : result) {
            long clock = node.path("clock").asLong(0);
            String rawValue = node.path(valueField).asString("");
            if (clock <= 0 || rawValue.isBlank()) {
                continue;
            }
            try {
                points.add(new HistoryPoint(clock, Double.parseDouble(rawValue)));
            } catch (NumberFormatException ignored) {
                // Пропускаем некорректные значения, не прерывая построение отчёта.
            }
        }
        return points;
    }

    private ZabbixHost toHost(JsonNode node) {
        String hostId = node.path("hostid").asString("");
        String name = node.path("name").asString("");
        boolean enabled = "0".equals(node.path("status").asString("0"));
        JsonNode interfaces = node.path("interfaces");
        JsonNode primary = choosePrimaryInterface(interfaces);
        String ip = primary == null ? "" : interfaceAddress(primary);
        boolean up = enabled && isInterfaceUp(interfaces);
        return new ZabbixHost(hostId, name, ip, up);
    }

    private JsonNode choosePrimaryInterface(JsonNode interfaces) {
        if (interfaces == null || !interfaces.isArray() || interfaces.isEmpty()) {
            return null;
        }
        JsonNode best = null;
        int bestScore = Integer.MIN_VALUE;
        for (JsonNode candidate : interfaces) {
            int score = 0;
            if ("1".equals(candidate.path("main").asString())) {
                score += 8;
            }
            int type = candidate.path("type").asInt(-1);
            if (type == 1) {
                score += 4;
            } else if (type == 2) {
                score += 2;
            }
            String ip = candidate.path("ip").asString("");
            if (!ip.isBlank() && !"127.0.0.1".equals(ip)) {
                score += 3;
            }
            if ("1".equals(candidate.path("available").asString())) {
                score += 1;
            }
            if (candidate.path("error").asString("").isBlank()) {
                score += 1;
            }
            if (score > bestScore) {
                bestScore = score;
                best = candidate;
            }
        }
        return best;
    }

    private String interfaceAddress(JsonNode candidate) {
        String ip = candidate.path("ip").asString("");
        if (!ip.isBlank() && !"127.0.0.1".equals(ip)) {
            return ip;
        }
        String dns = candidate.path("dns").asString("");
        if (!dns.isBlank()) {
            return dns;
        }
        return ip.isBlank() ? "—" : ip;
    }

    private boolean isInterfaceUp(JsonNode interfaces) {
        if (interfaces == null || !interfaces.isArray() || interfaces.isEmpty()) {
            return true;
        }
        boolean sawUnavailable = false;
        for (JsonNode candidate : interfaces) {
            int type = candidate.path("type").asInt(-1);
            if (type < 1 || type > 4) {
                continue;
            }
            String available = candidate.path("available").asString("0");
            String error = candidate.path("error").asString("");
            if ("1".equals(available)) {
                return true;
            }
            if ("2".equals(available) || !error.isBlank()) {
                sawUnavailable = true;
            }
        }
        return !sawUnavailable;
    }

    private JsonNode call(String baseUrl, String token, String method, ObjectNode params, boolean authenticated) {
        URI uri = buildEndpoint(baseUrl);
        ObjectNode request = objectMapper.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("method", method);
        request.set("params", params == null ? objectMapper.createObjectNode() : params);
        request.put("id", requestId.getAndIncrement());
        boolean tokenPresent = token != null && !token.isBlank();

        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(25))
                .header("Content-Type", "application/json-rpc")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(writeJson(request), StandardCharsets.UTF_8));
        if (authenticated && tokenPresent) {
            builder.header("Authorization", "Bearer " + token.trim());
        }

        HttpResponse<String> response;
        try {
            response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException ex) {
            throw new ZabbixApiException("Zabbix не ответил вовремя. Проверьте доступность сервера и повторите попытку.", ex);
        } catch (ConnectException ex) {
            throw new ZabbixApiException("Не удалось подключиться к Zabbix. Проверьте адрес сервера и доступность сети.", ex);
        } catch (IOException ex) {
            throw new ZabbixApiException("Не удалось подключиться к Zabbix. Проверьте адрес сервера и доступность сети.", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ZabbixApiException("Запрос к Zabbix был прерван. Повторите попытку.", ex);
        }

        JsonNode root = null;
        String body = response.body();
        if (body != null && !body.isBlank()) {
            try {
                root = objectMapper.readTree(body);
            } catch (RuntimeException ignored) {
                // Тело ответа не является JSON — ниже обработаем по HTTP-коду.
            }
        }

        JsonNode error = root == null ? null : root.path("error");
        if (error != null && !error.isMissingNode() && !error.isNull()) {
            throw new ZabbixApiException(formatZabbixError(error));
        }

        if (response.statusCode() == 401 || response.statusCode() == 403) {
            throw new ZabbixApiException("Zabbix отклонил API-токен (HTTP " + response.statusCode()
                    + "). Проверьте токен и права доступа.");
        }
        if (response.statusCode() == 404) {
            throw new ZabbixApiException("Zabbix API не найден по указанному адресу (HTTP 404). "
                    + "Проверьте URL сервера Zabbix.");
        }
        if (response.statusCode() >= 500) {
            throw new ZabbixApiException("Сервер Zabbix временно недоступен (HTTP " + response.statusCode()
                    + "). Попробуйте повторить запрос позже.");
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new ZabbixApiException("Zabbix вернул неожиданный ответ (код " + response.statusCode() + ").");
        }
        if (root == null) {
            throw new ZabbixApiException("По указанному адресу отвечает не Zabbix. Проверьте URL сервера Zabbix.");
        }
        return root.path("result");
    }

    private String writeJson(ObjectNode node) {
        try {
            return objectMapper.writeValueAsString(node);
        } catch (RuntimeException ex) {
            throw new ZabbixApiException("Не удалось подготовить запрос к Zabbix.", ex);
        }
    }

    private URI buildEndpoint(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new ZabbixApiException("Адрес Zabbix не указан. Заполните настройки подключения.");
        }
        String url = baseUrl.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        if (url.endsWith("/api_jsonrpc.php")) {
            url = url.substring(0, url.length() - "/api_jsonrpc.php".length());
        }
        try {
            URI uri = URI.create(url + "/api_jsonrpc.php");
            String scheme = uri.getScheme();
            if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
                throw new IllegalArgumentException();
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                throw new IllegalArgumentException();
            }
            return uri;
        } catch (IllegalArgumentException ex) {
            throw new ZabbixApiException("Некорректный адрес Zabbix. Укажите адрес в формате https://zabbix.example.com.");
        }
    }

    private String formatZabbixError(JsonNode error) {
        String message = error.path("message").asString("").trim();
        String data = error.path("data").asString("").trim();
        String code = error.path("code").asString("").trim();

        String headline = "application error.".equalsIgnoreCase(message) ? "" : message;
        StringBuilder text = new StringBuilder();
        if (!headline.isBlank()) {
            text.append(headline);
        }
        if (!data.isBlank()) {
            if (text.length() > 0) {
                text.append(": ");
            }
            text.append(data);
        }
        if (text.length() > 0) {
            return text.toString();
        }
        if (!code.isBlank()) {
            return "Zabbix вернул ошибку " + code + " без описания.";
        }
        return "Zabbix вернул неизвестную ошибку.";
    }
}

