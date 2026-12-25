#!/usr/bin/env python3
"""
SmartDoc Open API 零依赖外部系统对接范例（适用于 ERP / OA / CRM / 自研 Agent）。
用法：
  python examples/openapi_demo/smartdoc_openapi_demo.py --base-url http://127.0.0.1:8080 --api-key sk-sd-xxx --acting-user zhangsan
"""
import argparse
import json
import urllib.error
import urllib.request


def call_api(base_url: str, path: str, method: str = "GET", api_key: str = "", acting_user: str = "", body=None):
    headers = {"Accept": "application/json"}
    if api_key:
        headers["X-API-Key"] = api_key
    if acting_user:
        headers["X-Acting-User-ID"] = acting_user
    data = None
    if body is not None:
        headers["Content-Type"] = "application/json"
        data = json.dumps(body).encode("utf-8")
    req = urllib.request.Request(base_url.rstrip("/") + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", errors="replace")


def main():
    p = argparse.ArgumentParser(description="SmartDoc Open API External Integration Demo")
    p.add_argument("--base-url", default="http://127.0.0.1:8080")
    p.add_argument("--api-key", required=True)
    p.add_argument("--acting-user", default="")
    p.add_argument("--kb-id", default="default")
    args = p.parse_args()

    print("1) 获取 OpenAPI 3.0.3 规范:")
    st, spec = call_api(args.base_url, "/api/open/v1/spec")
    print("  HTTP", st, "paths =", list((spec.get("paths") or {}).keys()) if isinstance(spec, dict) else spec)

    print("2) 基于 external_id 幂等写入 ERP 制度文档:")
    st, upsert = call_api(args.base_url, "/api/open/v1/documents/upsert", "POST", args.api_key, args.acting_user, {
        "externalId": "erp-policy-travel-2026",
        "knowledgeBaseId": args.kb_id,
        "title": "2026差旅报销规范（ERP同步）",
        "content": "一线城市出差住宿标准 500 元/晚，餐饮补助 120 元/天，需在返程 7 个工作日内提交发票。"
    })
    print("  HTTP", st, upsert)

    print("3) 员工身份透传检索片段:")
    st, ret = call_api(args.base_url, "/api/open/v1/retrieve", "POST", args.api_key, args.acting_user, {
        "knowledgeBaseId": args.kb_id,
        "query": "一线城市出差住宿标准是多少？",
        "topK": 3
    })
    print("  HTTP", st, ret)

    print("4) 员工身份透传混合路由问答:")
    st, chat = call_api(args.base_url, "/api/open/v1/chat", "POST", args.api_key, args.acting_user, {
        "knowledgeBaseId": args.kb_id,
        "question": "一线城市出差住宿报销标准和提交时限是什么？"
    })
    print("  HTTP", st, chat)


if __name__ == "__main__":
    main()
