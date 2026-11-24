import json
import time
from http.server import BaseHTTPRequestHandler, HTTPServer

GOOD_TOKEN = "good-token"
PORT = 8099

HOSTS = [
    {"hostid": "1001", "name": "srv-alpha", "status": "0",
     "interfaces": [{"interfaceid": "1", "ip": "192.168.1.11", "dns": "", "main": "1",
                     "type": "1", "available": "1", "error": ""}]},
    {"hostid": "1002", "name": "srv-beta", "status": "0",
     "interfaces": [{"interfaceid": "2", "ip": "192.168.1.12", "dns": "", "main": "1",
                     "type": "1", "available": "1", "error": ""}]},
]

ITEMS = {
    "1001": [
        ("3001", "CPU idle time", "system.cpu.util[,idle]", "72.5", "%", 0),
        ("3002", "Memory utilization", "vm.memory.utilization", "41.0", "%", 0),
        ("3003", "FS [/] used", "vfs.fs.size[/,pused]", "55.0", "%", 0),
        ("3004", "Interface eth0 in", "net.if.in[eth0]", "1000000", "bps", 3),
        ("3005", "Interface eth0 out", "net.if.out[eth0]", "524288", "bps", 3),
    ],
    "1002": [
        ("3011", "CPU utilization", "system.cpu.util", "63.0", "%", 0),
        ("3012", "Memory available", "vm.memory.size[pavailable]", "22.0", "%", 0),
        ("3013", "FS [/var] used", "vfs.fs.size[/var,pused]", "91.0", "%", 0),
        ("3014", "Interface eth0 in", "net.if.in[eth0]", "20000000", "bps", 3),
        ("3015", "Interface eth0 out", "net.if.out[eth0]", "12000000", "bps", 3),
    ],
}


def item_rows(host_ids):
    rows = []
    ids = host_ids or list(ITEMS.keys())
    for host_id in ids:
        for item_id, name, key, last, units, vtype in ITEMS.get(host_id, []):
            rows.append({"itemid": item_id, "hostid": host_id, "name": name,
                         "key_": key, "lastvalue": last, "units": units,
                         "value_type": vtype})
    return rows


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        req = json.loads(self.rfile.read(length))
        method = req.get("method")
        params = req.get("params") or {}
        auth = self.headers.get("Authorization", "")
        token_ok = auth in ("Bearer " + GOOD_TOKEN, "Bearer no-items-token")

        if method == "apiinfo.version":
            return self.ok({"result": "7.0.4", "id": req.get("id")})

        if method == "item.get" and auth == "Bearer no-items-token":
            return self.ok({"jsonrpc": "2.0", "id": req.get("id"),
                            "error": {"code": -32602, "message": "Application error.",
                                      "data": "No permissions to call \"item.get\"."}})

        if not token_ok:
            return self.ok({"jsonrpc": "2.0", "id": req.get("id"),
                            "error": {"code": -32602, "message": "Application error.",
                                      "data": "Incorrect API token. Check token and permissions."}})

        if method == "host.get":
            host_ids = params.get("hostids")
            hosts = HOSTS if not host_ids else [h for h in HOSTS if h["hostid"] in host_ids]
            return self.ok({"result": hosts, "id": req.get("id")})

        if method == "item.get":
            return self.ok({"result": item_rows(params.get("hostids")), "id": req.get("id")})

        if method == "problem.get":
            now = int(time.time())
            return self.ok({"result": [
                {"eventid": "9001", "name": "High CPU utilization", "clock": str(now - 1200),
                 "severity": "4", "acknowledged": "0", "objectid": "2001"},
                {"eventid": "9002", "name": "Disk space is low", "clock": str(now - 5400),
                 "severity": "2", "acknowledged": "1", "objectid": "2002"},
            ], "id": req.get("id")})

        if method == "trigger.get":
            triggers = [
                {"triggerid": "2001", "name": "High CPU utilization", "priority": "4",
                 "lastchange": str(int(time.time()) - 1200),
                 "hosts": [{"hostid": "1002", "name": "srv-beta"}]},
                {"triggerid": "2002", "name": "Disk space is low", "priority": "2",
                 "lastchange": str(int(time.time()) - 5400),
                 "hosts": [{"hostid": "1001", "name": "srv-alpha"}]},
            ]
            trigger_ids = params.get("triggerids")
            if trigger_ids:
                triggers = [t for t in triggers if t["triggerid"] in trigger_ids]
            return self.ok({"result": triggers, "id": req.get("id")})

        if method in ("history.get", "trend.get"):
            now = int(time.time())
            rows = [{"clock": now - i * 60, "value": str(40 + i % 7), "value_avg": str(40 + i % 7)}
                    for i in range(10)]
            return self.ok({"result": rows, "id": req.get("id")})

        return self.ok({"jsonrpc": "2.0", "id": req.get("id"),
                        "error": {"code": -32601, "message": "Method not found.",
                                  "data": method}})

    def ok(self, payload):
        body = json.dumps(payload).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json-rpc")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


if __name__ == "__main__":
    HTTPServer(("0.0.0.0", PORT), Handler).serve_forever()
