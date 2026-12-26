import json
import os
import sys

assert not os.getenv("CORDIACT_API_KEY")
for line in sys.stdin:
    request = json.loads(line)
    method = request["method"]
    if method == "initialize":
        result = {"protocolVersion": request["params"]["protocolVersion"], "capabilities": {"tools": {}},
                  "serverInfo": {"name": "fixture", "version": "1.0"}}
    elif method == "notifications/initialized":
        continue
    elif method == "tools/list":
        result = {"tools": [{"name": "count", "description": "count characters",
                             "inputSchema": {"type": "object", "properties": {"value": {"type": "string"}}}}]}
    elif method == "tools/call":
        assert request["params"]["name"] == "count"
        n = len(request["params"]["arguments"]["value"])
        result = {"content": [{"type": "text", "text": str(n)}]}
    else:
        raise AssertionError(method)
    print(json.dumps({"jsonrpc": "2.0", "id": request["id"], "result": result}), flush=True)
