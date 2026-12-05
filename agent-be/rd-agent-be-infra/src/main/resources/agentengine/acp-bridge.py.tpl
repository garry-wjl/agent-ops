#!/usr/bin/env python3
"""AgentOps ACP 桥：唯一持有引擎 stdio 的进程。

职责：
  1. 按 .agentops-engine.json 启动引擎的 ACP 进程；
  2. 完成 initialize 与会话建立/续接；
  3. 监听本地端口，为每轮 turn 客户端转发帧；
  4. 把引擎的权限/表单请求转成 Q 帧（HITL 在平台侧编排）。

设计约束：
  - 仅使用标准库，镜像内即可运行；
  - 单会话单连接，不做多路复用；
  - session/new 与 session/load 阶段的通知一律丢弃（load 会重放历史）。
"""
import json
import os
import socket
import subprocess
import sys
import threading
import time
import uuid

ROOT = os.getcwd()
ENGINE_FILE = ".agentops-engine.json"
PORT_FILE = ".agentops-acp.port"
PID_FILE = ".agentops-acp.pid"
TOKEN_FILE = ".agentops-acp.token"
SESSION_FILE = ".agentops-acp-session"
LOG_FILE = ".agentops-acp.log"
PROTOCOL_VERSION = 1


def log(message):
    with open(os.path.join(ROOT, LOG_FILE), "a", encoding="utf-8") as handle:
        handle.write("[%s] %s\n" % (time.strftime("%H:%M:%S"), message))
        handle.flush()


class Engine:
    """引擎 ACP 子进程的读写封装。"""

    def __init__(self, command, args, env):
        self.process = subprocess.Popen(
            [command] + list(args),
            cwd=ROOT,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=open(os.path.join(ROOT, LOG_FILE), "a", encoding="utf-8"),
            env=env,
            bufsize=1,
            universal_newlines=True,
        )
        self.pending = {}
        self.lock = threading.Lock()
        self.next_id = 0
        self.session_id = None
        self.forwarding = False
        self.client = None

    def send(self, method, params):
        with self.lock:
            self.next_id += 1
            request_id = self.next_id
            payload = {"jsonrpc": "2.0", "id": request_id, "method": method, "params": params}
            self.process.stdin.write(json.dumps(payload, ensure_ascii=False) + "\n")
            self.process.stdin.flush()
        return request_id

    def request(self, method, params, timeout=60):
        request_id = self.send(method, params)
        deadline = time.time() + timeout
        while time.time() < deadline:
            with self.lock:
                if request_id in self.pending:
                    return self.pending.pop(request_id)
            time.sleep(0.02)
        raise RuntimeError("ACP 请求超时: " + method)

    def respond(self, request_id, result):
        with self.lock:
            payload = {"jsonrpc": "2.0", "id": request_id, "result": result}
            self.process.stdin.write(json.dumps(payload, ensure_ascii=False) + "\n")
            self.process.stdin.flush()

    def write_client(self, line):
        client = self.client
        if client is None:
            return
        try:
            client.sendall((line + "\n").encode("utf-8"))
        except OSError:
            self.client = None

    def reader(self):
        """单线程读引擎 stdout：通知转帧，请求就地应答。"""
        for raw in self.process.stdout:
            raw = raw.strip()
            if not raw:
                continue
            try:
                message = json.loads(raw)
            except ValueError:
                log("无法解析引擎输出: " + raw[:200])
                continue
            if "id" in message and ("result" in message or "error" in message):
                with self.lock:
                    self.pending[message["id"]] = message
                continue
            if "id" in message and "method" in message:
                self.handle_request(message)
                continue
            self.handle_notification(message)
        log("引擎进程退出 code=%s" % self.process.poll())
        self.write_client("ERR\t{\"code\":\"ENGINE_EXIT\",\"message\":\"engine exited\"}")

    def handle_request(self, message):
        method = message.get("method", "")
        request_id = message.get("id")
        if method in ("session/request_permission", "session/request_elicitation"):
            # HITL 由平台侧编排；P3 阶段先拒绝，避免引擎长时间阻塞
            self.write_client("FRAME\tQ\t" + json.dumps(message.get("params") or {}, ensure_ascii=False))
            self.respond(request_id, {"outcome": {"outcome": "cancelled"}})
            return
        if method.startswith("fs/") or method.startswith("terminal/"):
            # 文件与终端都在容器内，由引擎自行处理，不应回调客户端
            self.respond(request_id, {"error": {"code": -32601, "message": "unsupported"}})
            return
        self.respond(request_id, {})

    def handle_notification(self, message):
        if message.get("method") != "session/update":
            return
        if not self.forwarding:
            # session/new 与 session/load 阶段的通知一律丢弃，避免历史被重放
            return
        update = (message.get("params") or {}).get("update") or {}
        kind = update.get("sessionUpdate")
        text = ""
        content = update.get("content") or {}
        if kind in ("agent_message_chunk", "agent_thought_chunk"):
            if content.get("type") == "text":
                text = content.get("text") or ""
            prefix = "M" if kind == "agent_message_chunk" else "T"
            self.write_client("FRAME\t%s\t%s" % (
                prefix, json.dumps({"text": text}, ensure_ascii=False)))
        elif kind in ("tool_call", "tool_call_update"):
            self.write_client("FRAME\tC\t" + json.dumps(update, ensure_ascii=False))
        elif kind in ("plan", "plan_update"):
            self.write_client("FRAME\tP\t" + json.dumps(update, ensure_ascii=False))
        elif kind == "usage_update":
            self.write_client("FRAME\tU\t" + json.dumps(update, ensure_ascii=False))


def load_engine_config():
    with open(os.path.join(ROOT, ENGINE_FILE), encoding="utf-8") as handle:
        return json.load(handle)


def init_session(engine):
    engine.request("initialize", {
        "protocolVersion": PROTOCOL_VERSION,
        "clientCapabilities": {"fs": {"readTextFile": False, "writeTextFile": False}},
    })
    session_id = read_session_id()
    cwd = ROOT
    if session_id:
        try:
            engine.request("session/resume", {"sessionId": session_id, "cwd": cwd}, timeout=30)
            return session_id
        except Exception:
            log("resume 失败，尝试 load")
        try:
            engine.request("session/load", {"sessionId": session_id, "cwd": cwd}, timeout=60)
            return session_id
        except Exception:
            log("load 失败，重建会话")
    response = engine.request("session/new", {"cwd": cwd, "mcpServers": []})
    session_id = (response.get("result") or {}).get("sessionId")
    if not session_id:
        raise RuntimeError("session/new 未返回 sessionId")
    write_session_id(session_id)
    return session_id


def read_session_id():
    path = os.path.join(ROOT, SESSION_FILE)
    if not os.path.exists(path):
        return None
    value = open(path, encoding="utf-8").read().strip()
    return value or None


def write_session_id(session_id):
    with open(os.path.join(ROOT, SESSION_FILE), "w", encoding="utf-8") as handle:
        handle.write(session_id)


def handle_client(conn, engine, token, port):
    """一轮 turn：接收请求、驱动 prompt、转发帧。"""
    conn.settimeout(None)
    buffer = ""
    while "\n" not in buffer:
        chunk = conn.recv(65536).decode("utf-8")
        if not chunk:
            conn.close()
            return
        buffer += chunk
    line, _ = buffer.split("\n", 1)
    try:
        request = json.loads(line)
    except ValueError:
        conn.close()
        return
    if request.get("token") != token:
        conn.close()
        return
    prompt = request.get("prompt") or ""
    engine.client = conn
    engine.forwarding = True
    try:
        prompt_id = engine.send("session/prompt", {
            "sessionId": engine.session_id,
            "prompt": [{"type": "text", "text": prompt}],
        })
        # 等待本轮响应；通知由 reader 线程实时转发
        deadline = time.time() + request.get("timeoutSeconds", 900)
        response = None
        while time.time() < deadline:
            with engine.lock:
                if prompt_id in engine.pending:
                    response = engine.pending.pop(prompt_id)
                    break
            if engine.process.poll() is not None:
                break
            time.sleep(0.05)
        result = (response or {}).get("result") or {}
        stop_reason = result.get("stopReason", "end_turn")
        usage = result.get("usage") or {}
        engine.forwarding = False
        conn.sendall(("END\t" + json.dumps({"stopReason": stop_reason, "usage": usage},
                                          ensure_ascii=False) + "\n").encode("utf-8"))
    except Exception as exc:  # 单轮失败不影响桥存活
        log("turn 失败: %s" % exc)
        try:
            conn.sendall(("ERR\t" + json.dumps({"code": "TURN_FAILED", "message": str(exc)},
                                              ensure_ascii=False) + "\n").encode("utf-8"))
        except OSError:
            pass
    finally:
        engine.client = None
        engine.forwarding = False
        try:
            conn.close()
        except OSError:
            pass


def main():
    config = load_engine_config()
    env = dict(os.environ)
    env.update(config.get("env") or {})
    token = uuid.uuid4().hex
    with open(os.path.join(ROOT, TOKEN_FILE), "w", encoding="utf-8") as handle:
        handle.write(token)
    with open(os.path.join(ROOT, PID_FILE), "w", encoding="utf-8") as handle:
        handle.write(str(os.getpid()))

    engine = Engine(config.get("command"), config.get("args") or [], env)
    threading.Thread(target=engine.reader, daemon=True).start()
    engine.session_id = init_session(engine)

    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(("127.0.0.1", 0))
    server.listen(4)
    port = server.getsockname()[1]
    with open(os.path.join(ROOT, PORT_FILE), "w", encoding="utf-8") as handle:
        handle.write(str(port))
    log("BRIDGE_READY port=%s session=%s" % (port, engine.session_id))

    while True:
        conn, _ = server.accept()
        threading.Thread(target=handle_client, args=(conn, engine, token, port), daemon=True).start()


if __name__ == "__main__":
    main()
