package com.example.Zabbix.service;

import com.example.Zabbix.model.MetricType;
import com.example.Zabbix.model.ZabbixItem;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MetricResolverTest {

    private final MetricResolver resolver = new MetricResolver();

    @Test
    void resolvesStandardAgentItems() {
        List<ZabbixItem> items = List.of(
                item("cpu", "CPU utilization", "system.cpu.util", 35, "%"),
                item("mem", "Memory utilization", "vm.memory.size[pused]", 60, "%"),
                item("disk", "Disk usage", "vfs.fs.size[/,pused]", 75, "%"),
                item("in", "eth0 In octets", "net.if.in[eth0]", 1_000, "bps"),
                item("out", "eth0 Out octets", "net.if.out[eth0]", 500, "bps"));

        assertEquals(35, value(MetricType.CPU, items));
        assertEquals(60, value(MetricType.MEMORY, items));
        assertEquals(75, value(MetricType.DISK, items));
        assertTrue(value(MetricType.NETWORK, items) > 0);
    }

    @Test
    void resolvesSnmpOids() {
        List<ZabbixItem> items = List.of(
                item("cpu-oid", "CPU load", "1.3.6.1.2.1.25.3.3.1.2.1", 40, ""),
                item("mem-desc", "Physical memory", "1.3.6.1.2.1.25.2.3.1.3.1", 0, ""),
                item("mem-size", "Memory size", "1.3.6.1.2.1.25.2.3.1.5.1", 1_000, ""),
                item("mem-used", "Memory used", "1.3.6.1.2.1.25.2.3.1.6.1", 400, ""),
                item("disk-desc", "/", "1.3.6.1.2.1.25.2.3.1.3.2", 0, ""),
                item("disk-size", "Storage size", "1.3.6.1.2.1.25.2.3.1.5.2", 2_000, ""),
                item("disk-used", "Storage used", "1.3.6.1.2.1.25.2.3.1.6.2", 1_500, ""),
                item("net-in", "GigabitEthernet0/1 in octets", "1.3.6.1.2.1.31.1.1.1.6.2", 1_000, ""),
                item("net-out", "GigabitEthernet0/1 out octets", "1.3.6.1.2.1.31.1.1.1.7.2", 500, ""));

        assertEquals(40, value(MetricType.CPU, items));
        assertEquals(40, value(MetricType.MEMORY, items));
        assertEquals(75, value(MetricType.DISK, items));
        assertTrue(value(MetricType.NETWORK, items) > 0);
    }

    @Test
    void resolvesRussianItemNames() {
        List<ZabbixItem> items = List.of(
                item("cpu", "Загрузка процессора", "custom.cpu", 55, "%"),
                item("mem", "Использовано памяти", "custom.mem", 70, "%"),
                item("disk", "Свободно на диске", "custom.disk", 25, "%"),
                item("net", "eth0 входящий трафик", "custom.in", 2_000, "bps"));

        assertEquals(55, value(MetricType.CPU, items));
        assertEquals(70, value(MetricType.MEMORY, items));
        assertEquals(75, value(MetricType.DISK, items));
        assertTrue(value(MetricType.NETWORK, items) > 0);
    }

    private double value(MetricType type, List<ZabbixItem> items) {
        var plan = resolver.resolve(type, items)
                .orElseThrow(() -> new AssertionError("Метрика " + type + " должна определиться"));
        Double value = resolver.currentValue(plan);
        assertNotNull(value, "Значение метрики " + type + " должно быть непустым");
        return value;
    }

    private ZabbixItem item(String id, String name, String key, double value, String units) {
        return new ZabbixItem(id, "1001", name, key, value, units, 0);
    }
}
