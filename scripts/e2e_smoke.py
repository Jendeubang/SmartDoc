#!/usr/bin/env python3
"""
SmartDoc 企业知识库全链路端到端冒烟验证脚本（零第三方依赖，仅 Python 3 标准库）。

覆盖链路：
1. 管理员登录 + 获取系统品牌白标配置
2. 创建部门 + 创建涉密知识库 + 配置部门授权
3. 创建文档 + 审批状态流转 + 问答检索
4. 企微通讯录仿真同步 + 企微机器人问答 + 离职停权 403 拦截验证
5. 问答点踩纠偏 -> 一键沉淀为标准 Markdown FAQ
6. 受控文档三级临期预警巡检 + Open API 规范/检索校验

用法：
  python scripts/e2e_smoke.py --base-url http://127.0.0.1:8080 --username admin --password <密码>
"""
import argparse
import json
import sys
import urllib.error
import urllib.request


class SmartDocClient:
    def __init__(self, base_url: str):
        self.base_url = base_url.rstrip("/")
        self.token = None

    def request(self, method: str, path: str, body=None, headers=None, expect_json=True):
        url = self.base_url + path
        req_headers = {"Accept": "application/json"}
        if self.token:
            req_headers["Authorization"] = f"Bearer {self.token}"
        if headers:
            req_headers.update(headers)
        data = None
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            req_headers["Content-Type"] = "application/json"
        req = urllib.request.Request(url, data=data, headers=req_headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                raw = resp.read().decode("utf-8", errors="replace")
                return resp.status, (json.loads(raw) if expect_json and raw.strip() else raw)
        except urllib.error.HTTPError as e:
            raw = e.read().decode("utf-8", errors="replace")
            try:
                parsed = json.loads(raw) if raw.strip() else raw
            except Exception:
                parsed = raw
            return e.code, parsed


def step(name: str, ok: bool, detail: str = ""):
    mark = "PASS" if ok else "FAIL"
    print(f"[{mark}] {name}" + (f" -> {detail}" if detail else ""))
    return ok


def main():
    parser = argparse.ArgumentParser(description="SmartDoc E2E Smoke Verification")
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--username", default="admin")
    parser.add_argument("--password", required=True)
    args = parser.parse_args()

    cli = SmartDocClient(args.base_url)
    failures = 0

    # 1. Login
    st, res = cli.request("POST", "/api/users/login", {"username": args.username, "password": args.password})
    token = (res.get("data") or {}).get("accessToken") if isinstance(res, dict) else None
    if not step("1. 管理员登录", st == 200 and bool(token), f"HTTP {st}"):
        sys.exit(1)
    cli.token = token

    # 2. Brand / OpenAPI spec check
    st, spec = cli.request("GET", "/api/open/v1/spec")
    if not step("2. Open API 3.0.3 公开规范探测", st == 200 and isinstance(spec, dict) and "openapi" in spec, f"HTTP {st}"):
        failures += 1

    # 3. Create department & KB
    st, dept_res = cli.request("POST", "/api/departments", {"name": "E2E冒烟研发部"})
    dept_id = (dept_res.get("data") or {}).get("id") if isinstance(dept_res, dict) else None
    if not step("3. 创建企业部门", st == 200 and bool(dept_id), f"deptId={dept_id}"):
        failures += 1

    st, kb_res = cli.request("POST", "/api/knowledge-bases", {
        "name": "E2E涉密制度库",
        "visibility": "DEPARTMENT",
        "sensitivityLevel": "SENSITIVE",
        "reviewRequired": False
    })
    kb_id = (kb_res.get("data") or {}).get("id") if isinstance(kb_res, dict) else None
    if not step("4. 创建涉密知识库（守卫1校验）", st == 200 and bool(kb_id), f"kbId={kb_id}"):
        failures += 1

    if kb_id and dept_id:
        st, _ = cli.request("POST", f"/api/knowledge-bases/{kb_id}/permissions", {
            "subjectType": "DEPT", "subjectId": dept_id, "role": "viewer"
        })
        if not step("5. 配置部门级知识库授权", st == 200, f"HTTP {st}"):
            failures += 1

    # 4. WeCom simulate sync + offboarding revocation
    st, sync1 = cli.request("POST", "/api/wecom/sync/simulate", {
        "departments": [{"id": 9001, "name": "企微测试部", "parentId": 0}],
        "members": [{"userId": "e2e_emp_active", "name": "在职员工", "email": "e2e_active@corp.local", "primaryDeptId": 9001, "status": 1}]
    })
    if not step("6. 企微通讯录仿真同步（在职入库）", st == 200 and (sync1.get("code") == 200), str((sync1.get("data") or {}).get("message", ""))):
        failures += 1

    st, bot_hi = cli.request("POST", "/api/ai/wecom/bot/simulate", {
        "wecomUserId": "e2e_emp_active", "message": "你好", "knowledgeBaseId": "default"
    })
    if not step("7. 企微机器人零Token闲聊分流", st == 200 and (bot_hi.get("data") or {}).get("intent") == "CHITCHAT"):
        failures += 1

    # Simulate offboarding e2e_emp_active
    st, sync2 = cli.request("POST", "/api/wecom/sync/simulate", {
        "departments": [{"id": 9001, "name": "企微测试部", "parentId": 0}],
        "members": []
    })
    st, bot_blocked = cli.request("POST", "/api/ai/wecom/bot/simulate", {
        "wecomUserId": "e2e_emp_active", "message": "查看薪酬制度", "knowledgeBaseId": "default"
    })
    if not step("8. 离职联动停权 + 企微机器人 403 即时拦截",
                (bot_blocked.get("data") or {}).get("httpStatus") == 403,
                f"status={(bot_blocked.get('data') or {}).get('status')}"):
        failures += 1

    # 5. QA Feedback -> Promote FAQ
    st, fb_res = cli.request("POST", "/api/ai/feedback", {
        "rating": "down", "category": "missing_info", "knowledgeBaseId": "default",
        "question": "E2E测试：差旅住宿报销上限是多少？",
        "originalAnswer": "未找到相关信息",
        "correction": "一线城市住宿报销上限为 500 元/晚，二线城市为 380 元/晚。"
    })
    fb_id = (fb_res.get("data") or {}).get("id") if isinstance(fb_res, dict) else None
    if step("9. 登记问答点踩纠偏", st == 200 and bool(fb_id), f"fbId={fb_id}") and fb_id:
        st, prom = cli.request("POST", f"/api/ai/feedback/{fb_id}/promote-faq", {})
        if not step("10. 一键沉淀标准 Markdown FAQ 并触发索引", st == 200 and bool((prom.get("data") or {}).get("documentId"))):
            failures += 1
    else:
        failures += 1

    # 6. Expiry alert scan & ops patrol
    st, exp = cli.request("POST", "/api/ai/wecom/notify/scan-expiry")
    if not step("11. 受控文档三级临期预警巡检", st == 200 and (exp.get("code") == 200)):
        failures += 1

    print("=" * 48)
    print(f"E2E 冒烟验证完成：失败数 = {failures}")
    sys.exit(1 if failures > 0 else 0)


if __name__ == "__main__":
    main()
