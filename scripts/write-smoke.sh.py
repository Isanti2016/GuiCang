"""归藏写入链路冒烟测试：mkdir + 上传 + 下载 + 删除（自我清理，不残留）"""
import json, urllib.request, urllib.error, uuid

BASE = "http://127.0.0.1:8080/api/v1"
# 用 nginx 8090 再验一次真实用户路径
BASE2 = "http://127.0.0.1:8090/api/v1"

def login(base):
    req = urllib.request.Request(base + "/auth/login", method="POST")
    req.add_header("Content-Type", "application/json")
    data = json.dumps({"username": "admin", "password": "Gc@20265b61Uy"}).encode()
    return json.loads(urllib.request.urlopen(req, data=data, timeout=15).read())["data"]["token"]

def call(base, token, method, path, body=None, raw=False, timeout=30):
    r = urllib.request.Request(base + path, method=method)
    r.add_header("Authorization", "Bearer " + token)
    if body is not None:
        if isinstance(body, (dict, list)):
            r.add_header("Content-Type", "application/json")
            body = json.dumps(body).encode()
    try:
        with urllib.request.urlopen(r, data=body, timeout=timeout) as resp:
            return resp.status, resp.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()

tok = login(BASE)
name = f"buddy-smoke-{uuid.uuid4().hex[:8]}"
print(f"=== 写入冒烟测试（临时目录 {name}，测完自删）===")

# 1. 经直连 8080
st, body = call(BASE, tok, "POST", "/files/mkdir", {"path": f"shared/{name}"})
print(f"[8080] mkdir shared/{name}: {st} {body.decode()[:120]}")
if st != 200:
    print("!! mkdir 失败，写入链路可能不通"); raise SystemExit(1)

# 2. 上传小文件到该目录（multipart）
import uuid as _u
boundary = "----WebKitFormBoundary" + _u.uuid4().hex
content = "buddy smoke test content\n".encode()
mp = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"smoke.txt\"\r\n"
      f"Content-Type: text/plain\r\n\r\n").encode() + content + f"\r\n--{boundary}--\r\n".encode()
r = urllib.request.Request(f"{BASE}/files/upload?path=shared/{name}&file=smoke.txt", method="POST")
r.add_header("Authorization", "Bearer " + tok)
r.add_header("Content-Type", f"multipart/form-data; boundary={boundary}")
try:
    with urllib.request.urlopen(r, data=mp, timeout=60) as resp:
        print(f"[8080] upload smoke.txt: {resp.status} {resp.read().decode()[:120]}")
except urllib.error.HTTPError as e:
    print(f"[8080] upload smoke.txt: {e.code} {e.read().decode()[:200]}")

# 3. list 确认文件出现
st, body = call(BASE, tok, "GET", f"/files/list?path=shared/{name}")
print(f"[8080] list: {st} {body.decode()[:200]}")

# 4. 下载确认内容
st, body = call(BASE, tok, "GET", f"/files/download?path=shared/{name}/smoke.txt")
print(f"[8080] download: {st} content={body[:40]}")

# 5. 经 nginx 8090 走一遍（真实用户路径）
tok2 = login(BASE2)
st, body = call(BASE2, tok2, "GET", f"/files/list?path=shared/{name}")
print(f"[8090] list(经nginx): {st} {body.decode()[:120]}")

# 6. 清理：删除测试目录
st, body = call(BASE, tok, "DELETE", f"/files?path=shared/{name}&recursive=true")
print(f"[8080] 清理 delete shared/{name}: {st} {body.decode()[:120]}")

# 7. 确认无残留
st, body = call(BASE, tok, "GET", f"/files/list?path=shared")
items = json.loads(body.decode()).get("data", []) if st == 200 else []
residue = [i["name"] for i in items if "buddy-smoke" in i["name"]]
print(f"残留检查: {'无残留 ✓' if not residue else '有残留! ' + str(residue)}")