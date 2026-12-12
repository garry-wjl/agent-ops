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
ATTACHMENTS_FILE = ".agentops-attachments.json"


def read(path):
    with open(os.path.join(ROOT, path), encoding="utf-8") as handle:
        return handle.read()


def env_int(name, default):
    try:
        return int(os.environ.get(name, str(default)))
    except (TypeError, ValueError):
        return default


def turn_read_timeout():
    """读超时只用于发现桥失联，不是整轮时长上限。
    桥在轮次进行中每 N 秒发 PING，正常长任务不会触发。"""
    return max(15, env_int("ACP_TURN_READ_TIMEOUT_SECONDS", 90))


def turn_idle_timeout():
    """空闲判死的秒数；0 表示不按空闲判死，仅保留最大时长兜底。"""
    return max(0, env_int("ACP_TURN_IDLE_TIMEOUT_SECONDS", 0))


def turn_max_duration():
    return max(60, env_int("ACP_TURN_MAX_DURATION_SECONDS", 86400))


def hitl_timeout_seconds():
    return max(60, env_int("ACP_HITL_TIMEOUT_SECONDS", 1800))


def heartbeat_interval():
    return max(5, env_int("ACP_TURN_HEARTBEAT_INTERVAL_SECONDS", 10))


def connect():
    port = int(read(PORT_FILE).strip())
    token = read(TOKEN_FILE).strip()
    conn = socket.create_connection(("127.0.0.1", port), timeout=30)
    # 连上后按心跳周期等待：长思考/长工具/表单等待期间桥会持续发 PING
    conn.settimeout(turn_read_timeout())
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
    attachments = []
    attachments_file = os.path.join(ROOT, ATTACHMENTS_FILE)
    if os.path.exists(attachments_file):
        try:
            with open(attachments_file, encoding="utf-8") as handle:
                attachments = json.load(handle) or []
        except Exception:
            attachments = []

    conn = send({"type": "turn", "prompt": prompt, "env": env, "images": images,
                 "attachments": attachments,
                 "timeoutSeconds": turn_idle_timeout(),
                 "maxDurationSeconds": turn_max_duration(),
                 "hitlTimeoutSeconds": hitl_timeout_seconds(),
                 "heartbeatIntervalSeconds": heartbeat_interval()})
    buffer = b""
    try:
        while True:
            try:
                chunk = conn.recv(65536)
            except socket.timeout:
                # 桥在 N 秒内连心跳都没有：按失联处理，显式报错让平台失败而不是静默消失
                sys.stdout.write("ERR\t" + json.dumps(
                    {"code": "TURN_READ_TIMEOUT", "message": "bridge silent"},
                    ensure_ascii=False) + "\n")
                sys.stdout.flush()
                conn.close()
                return 4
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
    finally:
        try:
            conn.close()
        except OSError:
            pass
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
