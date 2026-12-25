#!/usr/bin/env python3
"""MCP 客户端实测脚本（Python 标准库，无第三方依赖）。

流程：登录 → 创建 API Key → MCP initialize → notifications/initialized → tools/list
→ tools/call search_documents → tools/call get_department_directory
→ 越权 get_document_chunk（财务薪酬分块以 IT 员工 Key 调用，应被拒绝）
→ 参数校验错误 → 未知方法 → 审计日志核对。

用法：python3 scripts/mcp_client.py [base_url]   # 默认 http://localhost:8082
"""
import json
import sys
import urllib.request

BASE = sys.argv[1] if len(sys.argv) > 1 else "http://localhost:8082"


def http(method, path, body=None, headers=None):
    req = urllib.request.Request(BASE + path, method=method)
    req.add_header("Content-Type", "application/json")
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    data = json.dumps(body).encode("utf-8") if body is not None else None
    try:
        with urllib.request.urlopen(req, data=data, timeout=30) as resp:
            raw = resp.read().decode("utf-8")
            return resp.status, json.loads(raw) if raw else None
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8")
        return e.code, json.loads(raw) if raw else None


def login(username, password):
    status, body = http("POST", "/api/auth/login", {"username": username, "password": password})
    assert status == 200 and body["code"] == 0, f"登录失败 {username}: {body}"
    return body["data"]["token"]


def rpc(api_key, method, params=None, req_id=1):
    payload = {"jsonrpc": "2.0", "id": req_id, "method": method}
    if params is not None:
        payload["params"] = params
    return http("POST", "/mcp", payload, {"X-Api-Key": api_key})


def main():
    print(f"== MCP 实测 @ {BASE} ==")

    # 1. 以财务员工 lisi 登录并创建 API Key（可访问财务知识库）
    fin_token = login("lisi", "user123")
    status, body = http("POST", "/api/mcp/keys", {"name": "mcp_client 实测"},
                        {"Authorization": f"Bearer {fin_token}"})
    assert body["code"] == 0, body
    fin_key = body["data"]["apiKey"]
    print(f"[1] 创建 API Key 成功（脱敏 {body['data']['maskedKey']}，明文仅返回一次）")

    # 2. initialize
    status, body = rpc(fin_key, "initialize", {
        "protocolVersion": "2025-03-26",
        "capabilities": {},
        "clientInfo": {"name": "mcp_client.py", "version": "1.0.0"},
    })
    result = body["result"]
    print(f"[2] initialize -> protocolVersion={result['protocolVersion']} "
          f"server={result['serverInfo']} capabilities={result['capabilities']}")
    assert result["protocolVersion"] == "2025-03-26"

    # 3. notifications/initialized（202 无响应体）
    status, body = rpc(fin_key, "notifications/initialized", req_id=None)
    print(f"[3] notifications/initialized -> HTTP {status}")
    assert status == 202

    # 4. tools/list
    status, body = rpc(fin_key, "tools/list", req_id=2)
    tools = body["result"]["tools"]
    print(f"[4] tools/list -> {[t['name'] for t in tools]}")
    for t in tools:
        print(f"    - {t['name']}: {t['description']} schema={json.dumps(t['inputSchema'], ensure_ascii=False)[:120]}")

    # 5. tools/call search_documents（财务员工检索报销制度）
    status, body = rpc(fin_key, "tools/call", {
        "name": "search_documents",
        "arguments": {"query": "出差住宿标准", "topK": 3},
    }, req_id=3)
    hits = body["result"]["structuredContent"]
    print(f"[5] tools/call search_documents -> {len(hits)} 条命中")
    for h in hits:
        print(f"    - 《{h['docTitle']}》「{h['section']}」score={h['score']} chunkId={h['chunkId']}")
    assert hits and hits[0]["docTitle"] == "报销制度"

    # 6. tools/call get_department_directory
    status, body = rpc(fin_key, "tools/call", {"name": "get_department_directory", "arguments": {}}, req_id=4)
    depts = body["result"]["structuredContent"]
    print(f"[6] tools/call get_department_directory -> {[(d['name'], d['memberCount'], d['docCount']) for d in depts]}")

    # 7. 取一个财务薪酬分块 id，再以 IT 员工 wangwu 的 Key 越权调用 get_document_chunk
    status, body = rpc(fin_key, "tools/call", {
        "name": "search_documents", "arguments": {"query": "薪酬结构 年终奖", "topK": 1},
    }, req_id=5)
    salary_chunk = body["result"]["structuredContent"][0]
    print(f"[7] 财务员工检索薪酬文档 -> 《{salary_chunk['docTitle']}》chunkId={salary_chunk['chunkId']}")

    it_token = login("wangwu", "user123")
    status, body = http("POST", "/api/mcp/keys", {"name": "mcp_client 越权实测"},
                        {"Authorization": f"Bearer {it_token}"})
    it_key = body["data"]["apiKey"]
    status, body = rpc(it_key, "tools/call", {
        "name": "get_document_chunk", "arguments": {"chunkId": salary_chunk["chunkId"]},
    }, req_id=6)
    print(f"[8] IT 员工越权 get_document_chunk -> {body.get('error')}")
    assert "error" in body, "越权调用应被拒绝"

    # IT 员工检索薪酬应无财务文档命中
    status, body = rpc(it_key, "tools/call", {
        "name": "search_documents", "arguments": {"query": "薪酬结构 年终奖", "topK": 5},
    }, req_id=7)
    titles = [h["docTitle"] for h in body["result"]["structuredContent"]]
    print(f"[9] IT 员工检索薪酬 -> 命中文档 {titles}（不应含薪酬保密制度）")
    assert "薪酬保密制度" not in titles

    # 10. 参数校验错误 -> -32602
    status, body = rpc(fin_key, "tools/call", {"name": "search_documents", "arguments": {}}, req_id=8)
    print(f"[10] 缺少 query 参数 -> {body.get('error')}")
    assert body["error"]["code"] == -32602

    # 11. 未知方法 -> -32601
    status, body = rpc(fin_key, "resources/list", req_id=9)
    print(f"[11] 未知方法 resources/list -> {body.get('error')}")
    assert body["error"]["code"] == -32601

    # 12. 无鉴权 -> 401
    status, body = http("POST", "/mcp", {"jsonrpc": "2.0", "id": 10, "method": "tools/list"})
    print(f"[12] 无鉴权调用 -> HTTP {status} {body.get('error')}")
    assert status == 401

    # 13. 审计日志核对（管理员查看）
    admin_token = login("admin", "admin123")
    status, body = http("GET", "/api/mcp/audit?limit=10", headers={"Authorization": f"Bearer {admin_token}"})
    print("[13] 最近审计记录：")
    for a in body["data"][:6]:
        print(f"    - {a['toolName']} user={a['username']} dept={a['departmentName']} "
              f"status={a['status']} latency={a['latencyMs']}ms detail={str(a['detail'])[:60]}")
    statuses = {a["status"] for a in body["data"]}
    assert "DENIED" in statuses and "SUCCESS" in statuses

    print("== MCP 实测全部通过 ==")


if __name__ == "__main__":
    main()
