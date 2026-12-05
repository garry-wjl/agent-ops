#!/usr/bin/env python3
"""AgentOps ACP 单轮客户端：连接本地桥，转发帧到 stdout。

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


def main():
    port = int(open(os.path.join(ROOT, PORT_FILE), encoding="utf-8").read().strip())
    token = open(os.path.join(ROOT, TOKEN_FILE), encoding="utf-8").read().strip()
    prompt = open(os.path.join(ROOT, PROMPT_FILE), encoding="utf-8").read()
    env = {}
    if os.path.exists(os.path.join(ROOT, ENV_TURN_FILE)):
        env = json.loads(open(os.path.join(ROOT, ENV_TURN_FILE), encoding="utf-8").read() or "{}")

    conn = socket.create_connection(("127.0.0.1", port), timeout=30)
    request = {"token": token, "prompt": prompt, "env": env,
               "timeoutSeconds": int(os.environ.get("ACP_TURN_TIMEOUT_SECONDS", "900"))}
    conn.sendall((json.dumps(request, ensure_ascii=False) + "\n").encode("utf-8"))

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
            if text.startswith("END\t") or text.startswith("ERR\t"):
                conn.close()
                return 0 if text.startswith("END\t") else 3
    return 0


if __name__ == "__main__":
    sys.exit(main())
