#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""归藏权限矩阵验证（第二轮，供给器修复后）：
1. 读取 GUICANG_JWT_SECRET（不落日志）
2. 手工签发 admin token（ROLE_ADMIN）
3. 创建 testuser1（member）→ 验证 /etc/passwd 落地 + sys_user + helper 日志
4. 双 token 对比：admin 可访问管理接口，member 越权应 403
5. 清理：删除 testuser1 → 验证系统账号删除
"""
import base64
import hashlib
import hmac
import json
import re
import subprocess
import sys
import time
import urllib.request

BASE = "http://127.0.0.1:8080/api/v1"


def get_secret():
    """从 systemd unit 或 deploy/.env 读取 JWT secret（不打印）。"""
    out = subprocess.run(
        ["systemctl", "show", "guicang-backend", "-p", "Environment"],
        capture_output=True, text=True).stdout
    m = re.search(r"GUICANG_JWT_SECRET=([^ \t]+)", out)
    if m:
        return m.group(1)
    env = subprocess.run(
        ["cat", "/home/codes/guicang/deploy/.env"],
        capture_output=True, text=True).stdout
    m = re.search(r"^GUICANG_JWT_SECRET=(.+)$", env, re.M)
    return m.group(1).strip() if m else None


def b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def make_jwt(secret: str, username: str, uid: int, roles):
    header = {"alg": "HS256", "typ": "JWT"}
    payload = {
        "sub": username,
        "uid": uid,
        "roles": roles,
        "iat": int(time.time()),
        "exp": int(time.time()) + 7200,
    }
    h = b64url(json.dumps(header, separators=(",", ":")).encode())
    p = b64url(json.dumps(payload, separators=(",", ":")).encode())
    sig = b64url(hmac.new(secret.encode(), f"{h}.{p}".encode(), hashlib.sha256).digest())
    return f"{h}.{p}.{sig}"


def api(method, path, token=None, body=None):
    req = urllib.request.Request(BASE + path, method=method)
    if token:
        req.add_header("Authorization", "Bearer " + token)
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, data=data, timeout=15) as resp:
            return resp.status, json.loads(resp.read().decode())
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode())
        except Exception:
            return e.code, None


def sys_call(cmd):
    return subprocess.run(cmd, capture_output=True, text=True)


PASS = "\u26aa \u2713 PASS"
FAIL = "\u274c FAIL"


def main():
    secret = get_secret()
    if not secret:
        print(FAIL, "无法读取 GUICANG_JWT_SECRET")
        return 1
    if len(secret.encode()) < 32:
        print(FAIL, f"JWT secret 长度不足 32 字节: {len(secret.encode())}")
        return 1

    admin_token = make_jwt(secret, "admin", 1002, ["ROLE_ADMIN"])
    print("== 1. admin 访问管理接口 ==")
    st, body = api("GET", "/users", admin_token)
    ok1 = st == 200
    print(f"   GET /users [{st}] {'OK' if ok1 else body}")
    if not ok1:
        return 1

    print("== 2. 创建 member 用户 testuser1 ==")
    st, body = api(
        "POST", "/users", admin_token,
        {"username": "testuser1", "displayName": "测试成员1",
         "password": "Test@12345", "roleId": 2, "quotaBytes": 1073741824})
    print(f"   POST /users [{st}] {json.dumps(body, ensure_ascii=False)[:200]}")
    if st != 200 or body.get("code") != 0:
        print(FAIL, "创建用户接口未成功")
        return 1

    # 等待 helper 落地（useradd 同步）
    time.sleep(1)
    r = sys_call(["getent", "passwd", "testuser1"])
    passwd_ok = r.returncode == 0 and "testuser1" in r.stdout
    uid = None
    if passwd_ok:
        uid = int(r.stdout.split(":")[2])
    print(f"   /etc/passwd 落地: {'OK uid=' + str(uid) if passwd_ok else '未找到!'}")
    if not passwd_ok:
        print(FAIL, "系统账号未创建（供给器未生效）")
        return 1

    r = sys_call(["sqlite3", "/home/codes/guicang/backend/data/guicang.db",
                  f"SELECT username,uid,enabled,role_id FROM sys_user WHERE username='testuser1';"])
    db_ok = "testuser1" in r.stdout
    print(f"   sys_user 记录: {'OK -> ' + r.stdout.strip() if db_ok else '未找到!'}")
    if not db_ok:
        print(FAIL, "sys_user 无记录")
        return 1

    r = sys_call(["sudo", "tail", "-5", "/var/log/guicang-helper.log"])
    has_add = any("user-add" in ln and "testuser1" in ln for ln in r.stdout.splitlines())
    print(f"   helper 日志 user-add: {'OK' if has_add else '未找到（检查日志）'}")
    print("   (helper 日志尾):")
    for ln in r.stdout.splitlines()[-3:]:
        print("     ", ln)

    print("== 3. member 权限（testuser1 token）==")
    member_token = make_jwt(secret, "testuser1", uid, ["ROLE_MEMBER"])
    st, body = api("GET", "/users", member_token)
    denied = st == 403
    print(f"   member GET /users [{st}] {'403 已拒绝' if denied else '未拒绝!'}")

    st, body = api("GET", "/auth/me", member_token)
    own_ok = st == 200
    print(f"   member GET /auth/me(自身) [{st}] {'OK' if own_ok else '异常'}")

    # 注：/users/{name} 是类级别 ADMIN 拦截（设计如此），member 查自己走 /auth/me
    st, body = api("GET", "/users/testuser1", member_token)
    detail_denied = st == 403
    print(f"   member GET /users/testuser1 [{'403 已拒绝' if detail_denied else str(st)}]（ADMIN 专属，设计如此）")

    st, body = api("POST", "/users", member_token,
                   {"username": "testuser2", "displayName": "x",
                    "password": "Test@12345", "roleId": 2})
    create_denied = st == 403
    print(f"   member POST /users [{st}] {'403 已拒绝' if create_denied else '未拒绝!'}")

    print("== 4. admin 删除 testuser1（保留 home）==")
    st, body = api("DELETE", "/users/testuser1?removeHome=false", admin_token)
    del_ok = st == 200 and body.get("code") == 0
    print(f"   DELETE /users/testuser1 [{st}] {'OK' if del_ok else body}")
    time.sleep(1)
    r = sys_call(["getent", "passwd", "testuser1"])
    del_sys = r.returncode != 0
    print(f"   系统账号已删除: {'OK' if del_sys else '仍存在!'}")

    # 汇总
    checks = [ok1, passwd_ok, db_ok, has_add, denied, own_ok, detail_denied, create_denied, del_ok, del_sys]
    passed = sum(1 for c in checks if c)
    print(f"\n===== 汇总: {passed}/{len(checks)} 通过 =====")
    if passed == len(checks):
        print("权限矩阵验证全部通过。")
        return 0
    return 1


if __name__ == "__main__":
    sys.exit(main())
