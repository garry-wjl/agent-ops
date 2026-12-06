#!/usr/bin/env python3
"""AgentOps ACP 单轮客户端：连接本地桥，转发帧到 stdout。

用法：
  .agentops-acp-turn.py                 跑一轮
  .agentops-acp-turn.py --cancel        取消当前轮
  .agentops-acp-turn.py --reply <json>  回推表单答案

一轮 = 一次 exec；不持有状态、不解析语义、不做重试。
退出码：0 正常，非 0 表示桥或引擎异常。
"""
import json
import os
import socket
import sys

ROOT = os.getcwd()
PORT_FILE = ".agentops-acp.port"
TOKEN_FILE = ".agentops-acp.token"
PROMPT_FILE = ".agentops-prompt.txt"
ENV_TURN_FILE = ".agentops-env.turn"
IMAGE_FILE = ".agentops-images.json"


def read(path):
    with open(os.path.join(ROOT, path), encoding="utf-8") as handle:
        return handle.read()


def turn_timeout_seconds():
    """本轮最长等待（含模型长思考/长工具）；不能用一个很短的空闲超时，
    否则引擎安静超过该时长就会把 turn 客户端踢死，本轮以「桥未返回 END」失败。"""
    try:
        value = int(os.environ.get("ACP_TURN_TIMEOUT_SECONDS", "900"))
    except ValueError:
        value = 900
    return max(60, value)


def connect():
    port = int(read(PORT_FILE).strip())
    token = read(TOKEN_FILE).strip()
    conn = socket.create_connection(("127.0.0.1", port), timeout=30)
    # 连上后按整轮超时等待：引擎可能长时间无 session/update（长思考、长工具、表单等待）
    conn.settimeout(turn_timeout_seconds())
    return conn, token


def send(payload):
    conn, token = connect()
    payload["token"] = token
    conn.sendall((json.dumps(payload, ensure_ascii=False) + "\n").encode("utf-8"))
    return conn


def main(argv):
    mode = "turn"
    reply_payload = None
    if "--cancel" in argv:
        mode = "cancel"
    elif "--reply" in argv:
        mode = "reply"
        index = argv.index("--reply")
        reply_payload = json.loads(argv[index + 1])

    if "--state" in argv:
        conn = send({"type": "state"})
        print(conn.recv(65536).decode("utf-8", "ignore").strip())
        conn.close()
        return 0

    if mode == "cancel":
        conn = send({"type": "cancel"})
        print(conn.recv(65536).decode("utf-8", "ignore").strip())
        conn.close()
        return 0
    if mode == "reply":
        conn = send({"type": "reply", "corrId": reply_payload.get("corrId"),
                     "action": reply_payload.get("action"), "values": reply_payload.get("values")})
        print(conn.recv(65536).decode("utf-8", "ignore").strip())
        conn.close()
        return 0

    prompt = read(PROMPT_FILE)
    env = {}
    try:
        env = json.loads(read(ENV_TURN_FILE) or "{}")
    except Exception:
        env = {}
    images = []
    images_file = os.path.join(ROOT, IMAGE_FILE)
    if os.path.exists(images_file):
        try:
            with open(images_file, encoding="utf-8") as handle:
                images = json.load(handle) or []
        except Exception:
            images = []

    conn = send({"type": "turn", "prompt": prompt, "env": env, "images": images,
                 "timeoutSeconds": turn_timeout_seconds()})
    buffer = b""
    while True:
        chunk = conn.recv(65536)
        if not chunk:
            break
        buffer += chunk
        while b"\n" in buffer:
            line, buffer = buffer.split(b"\n", 1)
            text = line.decode("utf-8", "ignore")
            if not text:
                continue
            sys.stdout.write(text + "\n")
            sys.stdout.flush()
            if text.startswith("END\t") or text.startswith("ERR\t") or text.startswith("INFO\t"):
                if text.startswith("END\t") or text.startswith("ERR\t"):
                    conn.close()
                    return 0 if text.startswith("END\t") else 3
    return 0


def guess_mime(name):
    lower = name.lower()
    if lower.endswith(".png"):
        return "image/png"
    if lower.endswith(".jpg") or lower.endswith(".jpeg"):
        return "image/jpeg"
    if lower.endswith(".webp"):
        return "image/webp"
    if lower.endswith(".gif"):
        return "image/gif"
    return "application/octet-stream"


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
