package com.example.Zabbix.service;

import com.example.Zabbix.model.MetricType;
import com.example.Zabbix.model.ZabbixItem;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class MetricResolver {

    public enum PlanMode {
        SINGLE,
        NETWORK_SUM,
        MEMORY_USED_TOTAL,
        MEMORY_AVAILABLE_TOTAL
    }

    public record PlanItem(ZabbixItem item, double multiplier, double offset) {
    }

    public record MetricPlan(MetricType type, PlanMode mode, List<PlanItem> items) {
    }

    private static final Pattern IFACE_PATTERN = Pattern.compile(
            "([a-z]{1,6}[0-9]+(?:/[0-9]+)?(?:\\.[0-9]+)?)\\s*(?:in|out|rx|tx|вх|исх)");

    private static final int MEM_UTIL = 1;
    private static final int MEM_AVAILABLE_PERCENT = 2;
    private static final int MEM_USED = 3;
    private static final int MEM_TOTAL = 4;
    private static final int MEM_AVAILABLE_ABS = 5;

    public Optional<MetricPlan> resolve(MetricType type, List<ZabbixItem> items) {
        return switch (type) {
            case CPU -> resolveCpu(items);
            case MEMORY -> resolveMemory(items);
            case DISK -> resolveDisk(items);
            case NETWORK -> resolveNetwork(items);
        };
    }

    public Double currentValue(MetricPlan plan) {
        List<PlanItem> items = plan.items();
        if (items.isEmpty()) {
            return null;
        }
        switch (plan.mode()) {
            case SINGLE -> {
                return percentValue(items.get(0).item().lastValue(),
                        items.get(0).multiplier(), items.get(0).offset());
            }
            case NETWORK_SUM -> {
                double total = 0;
                for (PlanItem item : items) {
                    if (item.item().lastValue() < 0) {
                        continue;
                    }
                    total += item.item().lastValue() * item.multiplier();
                }
                return Math.max(0, total);
            }
            case MEMORY_USED_TOTAL -> {
                if (items.size() < 2) {
                    return null;
                }
                double used = items.get(0).item().lastValue();
                double total = items.get(1).item().lastValue();
                if (used < 0 || total <= 0) {
                    return null;
                }
                return percentValue(used / total * 100, 1, 0);
            }
            case MEMORY_AVAILABLE_TOTAL -> {
                if (items.size() < 2) {
                    return null;
                }
                double available = items.get(0).item().lastValue();
                double total = items.get(1).item().lastValue();
                if (available < 0 || total <= 0) {
                    return null;
                }
                return percentValue((total - available) / total * 100, 1, 0);
            }
        }
        return null;
    }

    private Optional<MetricPlan> resolveCpu(List<ZabbixItem> items) {
        ZabbixItem item = items.stream()
                .filter(this::isCpuItem)
                .max(Comparator.comparingInt(this::cpuScore)
                        .thenComparing(ZabbixItem::itemId))
                .orElse(null);
        if (item == null) {
            return Optional.empty();
        }
        boolean idle = text(item).contains("idle") || text(item).contains("простой");
        PlanItem planItem = idle
                ? new PlanItem(item, -1, 100)
                : new PlanItem(item, 1, 0);
        return Optional.of(new MetricPlan(MetricType.CPU, PlanMode.SINGLE, List.of(planItem)));
    }

    private boolean isCpuItem(ZabbixItem item) {
        String key = lowerKey(item);
        if (key.startsWith("system.cpu.util")
                || key.startsWith("hrprocessorload")
                || key.startsWith("1.3.6.1.2.1.25.3.3.1.2")
                || (key.startsWith("perf_counter") && key.contains("processor"))) {
            return true;
        }
        String text = text(item);
        if (!text.contains("cpu") && !text.contains("процессор")) {
            return false;
        }
        if (text.contains("temp") || text.contains("температ") || text.contains("fan")
                || text.contains("voltage") || text.contains("напряж")) {
            return false;
        }
        return text.contains("util") || text.contains("usage") || text.contains("load")
                || text.contains("busy") || text.contains("загруз") || text.contains("использован")
                || text.contains("%");
    }

    private int cpuScore(ZabbixItem item) {
        String key = lowerKey(item);
        String text = text(item);
        if (key.equals("system.cpu.util")) {
            return 100;
        }
        if (key.startsWith("system.cpu.util")) {
            return 90;
        }
        if (key.startsWith("1.3.6.1.2.1.25.3.3.1.2")) {
            return 85;
        }
        if (key.startsWith("hrprocessorload")) {
            return 80;
        }
        if (key.startsWith("perf_counter") && key.contains("processor")) {
            return 70;
        }
        if (text.contains("_total") || text.contains("общий")) {
            return 65;
        }
        return 50;
    }

    private Optional<MetricPlan> resolveMemory(List<ZabbixItem> items) {
        Optional<ZabbixItem> utilization = findByKey(items, "vm.memory.utilization");
        if (utilization.isPresent()) {
            return single(MetricType.MEMORY, utilization.get(), 1, 0);
        }
        Optional<ZabbixItem> pushed = findByKey(items, "vm.memory.size[pused]");
        if (pushed.isPresent()) {
            return single(MetricType.MEMORY, pushed.get(), 1, 0);
        }
        Optional<ZabbixItem> pavailable = findByKey(items, "vm.memory.size[pavailable]");
        if (pavailable.isPresent()) {
            return single(MetricType.MEMORY, pavailable.get(), -1, 100);
        }

        Optional<MetricPlan> snmp = resolveSnmpStorage(items, true);
        if (snmp.isPresent()) {
            return snmp;
        }

        List<ZabbixItem> candidates = items.stream().filter(this::isMemoryItem).toList();
        ZabbixItem util = bestByKind(candidates, MEM_UTIL);
        if (util != null) {
            return single(MetricType.MEMORY, util, 1, 0);
        }
        ZabbixItem availablePercent = bestByKind(candidates, MEM_AVAILABLE_PERCENT);
        if (availablePercent != null) {
            return single(MetricType.MEMORY, availablePercent, -1, 100);
        }
        ZabbixItem used = bestByKind(candidates, MEM_USED);
        ZabbixItem total = bestByKind(candidates, MEM_TOTAL);
        if (used != null && total != null) {
            return Optional.of(new MetricPlan(MetricType.MEMORY, PlanMode.MEMORY_USED_TOTAL,
                    List.of(new PlanItem(used, 1, 0), new PlanItem(total, 1, 0))));
        }
        ZabbixItem available = bestByKind(candidates, MEM_AVAILABLE_ABS);
        if (available != null && total != null) {
            return Optional.of(new MetricPlan(MetricType.MEMORY, PlanMode.MEMORY_AVAILABLE_TOTAL,
                    List.of(new PlanItem(available, 1, 0), new PlanItem(total, 1, 0))));
        }
        return Optional.empty();
    }

    private boolean isMemoryItem(ZabbixItem item) {
        String key = lowerKey(item);
        String text = text(item);
        if (key.startsWith("vm.memory")) {
            return true;
        }
        if (key.startsWith("1.3.6.1.2.1.25.2.3.1")) {
            return true;
        }
        return (text.contains("memory") || text.contains("памят")) && memoryKind(item) > 0;
    }

    private int memoryKind(ZabbixItem item) {
        String key = lowerKey(item);
        String text = text(item);
        if (key.equals("vm.memory.utilization") || key.equals("vm.memory.size[pused]")) {
            return MEM_UTIL;
        }
        if (key.equals("vm.memory.size[pavailable]")) {
            return MEM_AVAILABLE_PERCENT;
        }
        if (key.equals("vm.memory.size[used]")) {
            return MEM_USED;
        }
        if (key.equals("vm.memory.size[total]")) {
            return MEM_TOTAL;
        }
        if (key.equals("vm.memory.size[available]")) {
            return MEM_AVAILABLE_ABS;
        }
        boolean percent = text.contains("%") || text.contains("percent") || text.contains("процент")
                || key.contains("pused") || key.contains("pavailable") || key.contains("utilization");
        boolean available = text.contains("available") || text.contains("free")
                || text.contains("доступно") || text.contains("свободно");
        if (available) {
            return percent ? MEM_AVAILABLE_PERCENT : MEM_AVAILABLE_ABS;
        }
        if (percent) {
            return MEM_UTIL;
        }
        if (text.contains("used") || text.contains("использовано") || text.contains("занято")) {
            return MEM_USED;
        }
        if (text.contains("total") || text.contains("всего")) {
            return MEM_TOTAL;
        }
        return 0;
    }

    private int memoryScore(ZabbixItem item) {
        String key = lowerKey(item);
        String text = text(item);
        if (key.startsWith("vm.memory")) {
            return 100;
        }
        if (key.startsWith("1.3.6.1.2.1.25.2.3.1")) {
            return 80;
        }
        if (text.contains("total") || text.contains("всего")) {
            return 60;
        }
        return 50;
    }

    private ZabbixItem bestByKind(List<ZabbixItem> items, int kind) {
        return items.stream()
                .filter(item -> memoryKind(item) == kind)
                .max(Comparator.comparingInt(this::memoryScore)
                        .thenComparingDouble(ZabbixItem::lastValue))
                .orElse(null);
    }

    private Optional<MetricPlan> resolveSnmpStorage(List<ZabbixItem> items, boolean memoryOnly) {
        Map<String, ZabbixItem> sizes = new LinkedHashMap<>();
        Map<String, ZabbixItem> used = new LinkedHashMap<>();
        Map<String, String> descriptions = new LinkedHashMap<>();
        for (ZabbixItem item : items) {
            String suffix = oidSuffix(lowerKey(item), "1.3.6.1.2.1.25.2.3.1.5");
            if (suffix != null) {
                sizes.put(suffix, item);
            }
            suffix = oidSuffix(lowerKey(item), "1.3.6.1.2.1.25.2.3.1.6");
            if (suffix != null) {
                used.put(suffix, item);
            }
            suffix = oidSuffix(lowerKey(item), "1.3.6.1.2.1.25.2.3.1.3");
            if (suffix != null) {
                descriptions.put(suffix, item.name().toLowerCase(Locale.ROOT));
            }
        }

        String bestSuffix = null;
        double bestSize = -1;
        for (Map.Entry<String, ZabbixItem> entry : sizes.entrySet()) {
            ZabbixItem usedItem = used.get(entry.getKey());
            if (usedItem == null) {
                continue;
            }
            String description = descriptions.getOrDefault(entry.getKey(), "");
            boolean looksLikeMemory = description.contains("memory") || description.contains("памят")
                    || description.contains("ram");
            if (memoryOnly != looksLikeMemory) {
                continue;
            }
            if (entry.getValue().lastValue() > bestSize) {
                bestSize = entry.getValue().lastValue();
                bestSuffix = entry.getKey();
            }
        }
        if (bestSuffix == null) {
            return Optional.empty();
        }
        return Optional.of(new MetricPlan(MetricType.MEMORY, PlanMode.MEMORY_USED_TOTAL,
                List.of(new PlanItem(used.get(bestSuffix), 1, 0),
                        new PlanItem(sizes.get(bestSuffix), 1, 0))));
    }

    private Optional<MetricPlan> resolveDisk(List<ZabbixItem> items) {
        Optional<MetricPlan> snmp = resolveSnmpStorage(items, false);
        if (snmp.isPresent()) {
            MetricPlan plan = snmp.get();
            return Optional.of(new MetricPlan(MetricType.DISK, plan.mode(), plan.items()));
        }

        ZabbixItem item = items.stream()
                .filter(this::isDiskItem)
                .max(Comparator.comparingInt(this::diskScore)
                        .thenComparingDouble(ZabbixItem::lastValue))
                .orElse(null);
        if (item == null) {
            return Optional.empty();
        }
        boolean freePercent = diskFreePercent(item);
        return single(MetricType.DISK, item, freePercent ? -1 : 1, freePercent ? 100 : 0);
    }

    private boolean isDiskItem(ZabbixItem item) {
        String key = lowerKey(item);
        String text = text(item);
        if (key.startsWith("vfs.fs.")) {
            return true;
        }
        if (key.startsWith("1.3.6.1.2.1.25.2.3.1")) {
            return false; // обработано через resolveSnmpStorage
        }
        boolean storage = text.contains("disk") || text.contains("диск") || text.contains("filesystem")
                || text.contains("файлов") || text.contains("storage") || text.contains("хран");
        if (!storage) {
            return false;
        }
        if (text.contains("read") || text.contains("write") || text.contains("чтени")
                || text.contains("запис") || text.contains("iops")) {
            return false;
        }
        return text.contains("used") || text.contains("pused") || text.contains("использован")
                || text.contains("занято") || text.contains("free") || text.contains("свободно")
                || text.contains("%");
    }

    private int diskScore(ZabbixItem item) {
        String key = lowerKey(item);
        String text = text(item);
        if (key.startsWith("vfs.fs.size[") && key.contains("pused")) {
            return 100;
        }
        if (key.equals("vfs.fs.pused")) {
            return 95;
        }
        if (text.contains("/") || text.contains(":")) {
            return 70;
        }
        return 50;
    }

    private boolean diskFreePercent(ZabbixItem item) {
        String text = text(item);
        return (text.contains("free") || text.contains("свободно")) && text.contains("%");
    }

    private Optional<MetricPlan> resolveNetwork(List<ZabbixItem> items) {
        Map<String, List<ZabbixItem>> byInterface = new LinkedHashMap<>();
        for (ZabbixItem item : items) {
            if (!isNetworkCounter(item) || item.lastValue() < 0) {
                continue;
            }
            String iface = interfaceName(item);
            if (iface == null || iface.isBlank()) {
                iface = "default";
            }
            if ("lo".equals(iface) || iface.contains("loopback") || iface.contains("петл")) {
                continue;
            }
            byInterface.computeIfAbsent(iface, ignored -> new ArrayList<>()).add(item);
        }
        if (byInterface.isEmpty()) {
            return Optional.empty();
        }

        String bestInterface = null;
        double bestTotal = -1;
        for (Map.Entry<String, List<ZabbixItem>> entry : byInterface.entrySet()) {
            double total = 0;
            for (ZabbixItem item : entry.getValue()) {
                total += item.lastValue() * networkMultiplier(item);
            }
            if (total > bestTotal) {
                bestTotal = total;
                bestInterface = entry.getKey();
            }
        }
        if (bestInterface == null) {
            return Optional.empty();
        }

        List<PlanItem> planItems = new ArrayList<>();
        for (ZabbixItem item : byInterface.get(bestInterface)) {
            planItems.add(new PlanItem(item, networkMultiplier(item), 0));
        }
        return Optional.of(new MetricPlan(MetricType.NETWORK, PlanMode.NETWORK_SUM, planItems));
    }

    private boolean isNetworkCounter(ZabbixItem item) {
        String key = lowerKey(item);
        if (key.startsWith("net.if.in[") || key.startsWith("net.if.out[")
                || key.startsWith("ifhcin") || key.startsWith("ifhcout")
                || key.startsWith("ifinoctets") || key.startsWith("ifoutoctets")
                || key.startsWith("1.3.6.1.2.1.31.1.1.1.6")
                || key.startsWith("1.3.6.1.2.1.31.1.1.1.7")
                || key.startsWith("1.3.6.1.2.1.2.2.1.10")
                || key.startsWith("1.3.6.1.2.1.2.2.1.16")) {
            return true;
        }
        String text = text(item);
        boolean octets = text.contains("octet") || text.contains("октет") || text.contains("bytes")
                || text.contains("байт") || text.contains("bits") || text.contains("бит")
                || text.contains("traffic") || text.contains("трафик");
        boolean direction = text.contains(" in") || text.contains(" out") || text.contains("rx")
                || text.contains("tx") || text.contains("входящ") || text.contains("исходящ");
        return octets && direction;
    }

    private String interfaceName(ZabbixItem item) {
        String key = item.key() == null ? "" : item.key().toLowerCase(Locale.ROOT);
        if (key.startsWith("1.3.6.1.2.1.")) {
            String[] parts = key.split("\\.");
            String last = parts.length == 0 ? "" : parts[parts.length - 1].replaceAll("[^0-9]", "");
            return last.isBlank() ? null : last;
        }

        int start = key.indexOf('[');
        if (start >= 0) {
            int end = key.indexOf(',', start + 1);
            if (end < 0) {
                end = key.indexOf(']', start + 1);
            }
            if (end > start + 1) {
                return key.substring(start + 1, end).trim();
            }
        }

        String name = item.name() == null ? "" : item.name().toLowerCase(Locale.ROOT);
        Matcher matcher = IFACE_PATTERN.matcher(name);
        if (matcher.find()) {
            return matcher.group(1);
        }
        int in = name.indexOf(" in");
        int out = name.indexOf(" out");
        int split = Math.max(in, out);
        return split > 0 ? name.substring(0, split).trim() : null;
    }

    private double networkMultiplier(ZabbixItem item) {
        double multiplier = networkMultiplier(item.units());
        String key = lowerKey(item);
        boolean rawOctets = key.startsWith("1.3.6.") || key.contains("octet") || key.contains("октет");
        if ((item.units() == null || item.units().isBlank()) && rawOctets) {
            return 0.008; // октеты/с → кбит/с
        }
        return multiplier;
    }

    private Optional<MetricPlan> single(MetricType type, ZabbixItem item, double multiplier, double offset) {
        if (item.lastValue() < 0) {
            return Optional.empty();
        }
        return Optional.of(new MetricPlan(type, PlanMode.SINGLE,
                List.of(new PlanItem(item, multiplier, offset))));
    }

    private Optional<ZabbixItem> findByKey(List<ZabbixItem> items, String key) {
        return items.stream().filter(item -> item.key().equalsIgnoreCase(key)).findFirst();
    }

    private String oidSuffix(String key, String prefix) {
        String normalized = key;
        int bracket = normalized.indexOf('[');
        if (bracket >= 0) {
            normalized = normalized.substring(0, bracket);
        }
        String marker = prefix + ".";
        if (!normalized.startsWith(marker)) {
            return null;
        }
        String suffix = normalized.substring(marker.length()).trim();
        return suffix.isBlank() ? null : suffix;
    }

    private String lowerKey(ZabbixItem item) {
        return item.key() == null ? "" : item.key().toLowerCase(Locale.ROOT);
    }

    private String text(ZabbixItem item) {
        String key = lowerKey(item);
        String name = item.name() == null ? "" : item.name().toLowerCase(Locale.ROOT);
        String units = item.units() == null ? "" : item.units().toLowerCase(Locale.ROOT);
        return key + " " + name + " " + units;
    }

    public double networkMultiplier(String units) {
        if (units == null || units.isBlank()) {
            return 0.001;
        }
        String original = units.trim();
        String normalized = original.toLowerCase(Locale.ROOT).replace(" ", "");
        boolean bytes = original.equals("Bps") || original.equals("B/s")
                || normalized.contains("byte") || normalized.equals("bytes/s");

        if (normalized.equals("bps") || normalized.equals("bit/s")) {
            return bytes ? 0.008 : 0.001;
        }
        if (normalized.equals("kbps") || normalized.equals("kbit/s") || normalized.equals("kbit")) {
            return 1;
        }
        if (normalized.equals("mbps") || normalized.equals("mbit/s") || normalized.equals("mbit")) {
            return 1000;
        }
        if (normalized.equals("gbps") || normalized.equals("gbit/s") || normalized.equals("gbit")) {
            return 1_000_000;
        }
        if (normalized.equals("b/s") || normalized.equals("bytes/s") || normalized.equals("byte/s")) {
            return 0.008;
        }
        if (normalized.equals("kb/s")) {
            return 8;
        }
        if (normalized.equals("mb/s")) {
            return 8000;
        }
        return bytes ? 0.008 : 0.001;
    }

    private Double percentValue(double raw, double multiplier, double offset) {
        if (raw < 0) {
            return null;
        }
        double value = raw * multiplier + offset;
        if (value < 0) {
            value = 0;
        }
        if (value > 100) {
            value = 100;
        }
        return value;
    }
}
