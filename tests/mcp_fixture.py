"""Offline MCP server speaking stdio JSON-RPC, with optional local HTTP transport."""
import json
import os
import sys


def elicit(mode, word):
    params = {"mode":mode, "message":"Confirm the label for "+word}
    if mode=="url":
        params.update(url="https://example.invalid/confirm",elicitationId="verify-id")
    else:
        params.update(requestedSchema={"type":"object","properties":{
            "label":{"type":"string","minLength":2,"maxLength":30},
            "locale":{"type":"string","enum":["en","zh"]},
            "pinned":{"type":"boolean"},
            "rank":{"type":"integer","minimum":1,"maximum":3}},"required":["label"]})
    print(json.dumps({"jsonrpc":"2.0","id":"ask-"+word,"method":"elicitation/create",
                      "params":params}),flush=True)
    for line in sys.stdin:
        reply=json.loads(line)
        if reply.get("id")=="ask-"+word and "method" not in reply:
            data=reply.get("result",{})
            with open(os.environ["LOG"]+".reply","a") as file:
                file.write(json.dumps(data)+"\n")
            return data.get("action","error")
    raise EOFError()


def respond(request):
    req_id = request.get("id")
    if req_id is None:
        return None
    method = request.get("method", "")
    args = request.get("params") or {}
    if method == "initialize":
        result = {"protocolVersion":"2025-06-18",
                  "serverInfo":{"name":"fixture","version":"1.0"},
                  "capabilities":{"tools":{},"resources":{}}}
    elif method == "ping":
        result = {}
    elif method == "tools/list":
        tool={"name":"count_letters","description":"Count letters in a word",
              "inputSchema":{"type":"object","properties":{"word":{"type":"string"}},"required":["word"],"additionalProperties":False},
              "annotations":{"readOnlyHint":True,"destructiveHint":False,"openWorldHint":False}}
        if args.get("cursor")=="more":
            result = {"tools":[{**tool,"name":"not_allowed"}]}
        else:
            result = {"tools":[tool],"nextCursor":"more"}
    elif method == "tools/call":
        if "DELAY" in os.environ:
            import time
            time.sleep(float(os.environ["DELAY"]))
        if args["name"]!="count_letters":
            raise ValueError("unexpected tool")
        content=str(len(args["arguments"]["word"]))
        if "ELICIT" in os.environ:
            content=elicit(os.environ["ELICIT"],args["arguments"]["word"])
        result={"content":[{"type":"text","text":content}],"isError":False}
    elif method == "resources/list":
        result = {"resources":[{"name":"sample","uri":"fixture://notes","mimeType":"text/plain"}]}
    elif method == "resources/templates/list":
        result = {"resourceTemplates":[]}
    elif method == "resources/read":
        result = {"contents":[{"uri":args["uri"],"mimeType":"text/plain","text":"MCP_RESOURCE_MARKER"}]}
    else:
        return {"jsonrpc":"2.0","id":req_id,"error":{"code":-32601,"message":"method not found"}}
    return {"jsonrpc":"2.0","id":req_id,"result":result}


if __name__=="__main__":
    for line in sys.stdin:
        data=json.loads(line)
        if "LOG" in os.environ:
            with open(os.environ["LOG"],"a") as log:
                log.write(data.get("method","")+"\n")
        body=respond(data)
        if body is not None:
            print(json.dumps(body),flush=True)
