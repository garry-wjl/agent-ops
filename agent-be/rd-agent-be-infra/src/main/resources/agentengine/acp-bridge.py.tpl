#!/usr/bin/env python3
"""AgentOps ACP 桥：唯一持有引擎 stdio 的进程。

职责：
  1. 按 .agentops-engine.json 启动引擎的 ACP 进程；
  2. 完成 initialize 与会话建立/续接；
  3. 监听本地端口，按行协议接收 turn / cancel / reply 指令；
  4. 把引擎通知转成 FRAME 行，把权限/表单请求转成 Q 行并等待回推。

设计约束：
  - 仅使用标准库；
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
MCP_FILE = ".agentops-mcp.json"
PORT_FILE = ".agentops-acp.port"
PID_FILE = ".agentops-acp.pid"
TOKEN_FILE = ".agentops-acp.token"
SESSION_FILE = ".agentops-acp-session"
ENV_TURN_FILE = ".agentops-env.turn"
LOG_FILE = ".agentops-acp.log"
PROTOCOL_VERSION = 1


def log(message):
    try:
        with open(os.path.join(ROOT, LOG_FILE), "a", encoding="utf-8") as handle:
            handle.write("[%s] %s\n" % (time.strftime("%H:%M:%S"), message))
            handle.flush()
    except OSError:
        pass


class Engine:
    """引擎 ACP 子进程的读写封装。"""

    def __init__(self, command, args, env):
        self.command = command
        self.args = list(args)
        self.env = dict(env)
        self.process = None
        self.pending = {}
        self.lock = threading.Lock()
        self.write_lock = threading.Lock()
        self.next_id = 0
        self.session_id = None
        self.forwarding = False
        self.client = None
        self.hitl = {}
        self.last_activity = time.time()
        # 启动期请求超时（initialize / session 建立）；由 engine 配置可覆盖
        self.startup_timeout = 60
        # 表单等待时长；每轮 TURN 请求会覆盖
        self.hitl_timeout = 1800
        # 轮次心跳间隔；每轮 TURN 请求会覆盖
        self.turn_heartbeat = 10
        # 引擎进程代号：重启后代号 +1，旧读线程据此静默退出，不向当前 turn 误报 ENGINE_EXIT
        self.generation = 0
        # 是否有一个 session/prompt 还没收到响应（异常结束会留下"active prompt"，使后续轮次永久失败）
        self.prompt_pending = False
        # 挂起 prompt 的归属（prompt_id），避免旧轮次的收尾逻辑误杀新轮次
        self.pending_owner = None
        # 轮次序号 + 生命周期锁：旧轮次收尾不得重启已被新轮次接管的引擎
        self.turn_seq = 0
        self.lifecycle = threading.Lock()

    # ---------- 进程 ----------

    def start(self):
        self.generation += 1
        generation = self.generation
        process = subprocess.Popen(
            [self.command] + self.args,
            cwd=ROOT,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=open(os.path.join(ROOT, LOG_FILE), "a", encoding="utf-8"),
            env=self.env,
            bufsize=1,
            universal_newlines=True,
        )
        self.process = process
        threading.Thread(target=self.reader, args=(generation, process), daemon=True).start()

    def restart(self, form_enabled):
        """重启引擎进程并重建会话，用于回收异常结束的轮次。

        引擎侧若残留 active prompt，后续 session/prompt 会被直接拒绝，只能重启进程清掉。

        @return 引擎会话是否为新建
        """
        self.stop()
        self.start()
        initialize(self, form_enabled)
        session_id, session_new = open_session(self)
        self.session_id = session_id
        self.prompt_pending = False
        self.pending_owner = None
        return session_new

    def stop(self):
        # 先作废当前代号：主动重启时旧读线程不得再把退出信号写给正在进行的 turn
        self.generation += 1
        try:
            if self.process is not None and self.process.poll() is None:
                self.process.kill()
                self.process.wait(timeout=5)
        except Exception:
            pass

    # ---------- 协议 ----------

    def send(self, method, params):
        with self.lock:
            self.next_id += 1
            request_id = self.next_id
            payload = {"jsonrpc": "2.0", "id": request_id, "method": method, "params": params}
            self.process.stdin.write(json.dumps(payload, ensure_ascii=False) + "\n")
            self.process.stdin.flush()
        return request_id

    def request(self, method, params, timeout=None):
        timeout = self.startup_timeout if timeout is None else timeout
        request_id = self.send(method, params)
        deadline = time.time() + timeout
        while time.time() < deadline:
            with self.lock:
                if request_id in self.pending:
                    return self.pending.pop(request_id)
            if self.process is None or self.process.poll() is not None:
                break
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
            with self.write_lock:
                client.sendall((line + "\n").encode("utf-8"))
        except OSError:
            self.client = None

    # ---------- 读线程 ----------

    def reader(self, generation, process):
        for raw in process.stdout:
            if generation != self.generation:
                return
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
                threading.Thread(target=self.handle_request, args=(message,), daemon=True).start()
                continue
            self.handle_notification(message)
        if generation != self.generation:
            # 主动重启/退出导致的旧进程结束，不算本轮失败
            log("旧引擎进程退出 code=%s（已重启，忽略）" % process.poll())
            return
        log("引擎进程退出 code=%s" % process.poll())
        self.write_client("ERR\t" + json.dumps(
            {"code": "ENGINE_EXIT", "message": "engine exited"}, ensure_ascii=False))

    def handle_request(self, message):
        method = message.get("method", "")
        request_id = message.get("id")
        if method in ("session/request_permission", "session/request_elicitation"):
            params = message.get("params") or {}
            corr_id = "c" + uuid.uuid4().hex[:12]
            event = threading.Event()
            self.hitl[corr_id] = {"event": event, "answer": None}
            form = build_form(method, params)
            self.last_activity = time.time()
            self.write_client("FRAME\tQ\t" + json.dumps(
                {"kind": "form", "corrId": corr_id, "form": form}, ensure_ascii=False))
            deadline = time.time() + int(self.hitl_timeout)
            while time.time() < deadline and not event.wait(0.5):
                # 客户端已断开或引擎已退出：不再空等，避免线程悬挂
                if self.client is None or self.process is None or self.process.poll() is not None:
                    break
            self.last_activity = time.time()
            entry = self.hitl.pop(corr_id, None)
            answer = (entry or {}).get("answer")
            if answer is None or answer.get("action") == "cancel":
                self.respond(request_id, {"outcome": {"outcome": "cancelled"}})
            else:
                self.respond(request_id, to_acp_answer(method, params, answer))
            return
        if method.startswith("fs/") or method.startswith("terminal/"):
            self.respond(request_id, {"error": {"code": -32601, "message": "unsupported"}})
            return
        self.respond(request_id, {})

    def handle_notification(self, message):
        if message.get("method") != "session/update":
            return
        if not self.forwarding:
            return
        self.last_activity = time.time()
        update = (message.get("params") or {}).get("update") or {}
        kind = update.get("sessionUpdate")
        content = update.get("content") or {}
        if kind in ("agent_message_chunk", "agent_thought_chunk"):
            text = content.get("text") or "" if content.get("type") == "text" else ""
            prefix = "M" if kind == "agent_message_chunk" else "T"
            self.write_client("FRAME\t%s\t%s" % (prefix, json.dumps({"text": text}, ensure_ascii=False)))
        elif kind in ("tool_call", "tool_call_update"):
            self.write_client("FRAME\tC\t" + json.dumps(update, ensure_ascii=False))
        elif kind in ("plan", "plan_update", "plan_removed"):
            self.write_client("FRAME\tP\t" + json.dumps(update, ensure_ascii=False))
        elif kind == "usage_update":
            self.write_client("FRAME\tU\t" + json.dumps(update, ensure_ascii=False))


def build_form(method, params):
    """把 ACP 的权限/引导请求转成平台表单结构。"""
    if method.endswith("request_permission"):
        options = (params.get("options") or [])
        fields = [{
            "name": "outcome",
            "label": params.get("title") or "是否允许该操作",
            "type": "select",
            "required": True,
            "options": [{"label": o.get("name") or o.get("optionId"), "value": o.get("optionId")}
                        for o in options],
        }]
        return {"title": params.get("title") or "需要确认", "fields": fields}
    form = params.get("form") or {}
    if isinstance(form, dict) and form.get("fields"):
        return form
    schema = params.get("schema") or {}
    fields = []
    for name, prop in (schema.get("properties") or {}).items():
        fields.append({
            "name": name,
            "label": prop.get("title") or name,
            "type": "text",
            "required": name in (schema.get("required") or []),
        })
    return {"title": params.get("message") or "需要补充信息", "fields": fields}


def to_acp_answer(method, params, answer):
    values = answer.get("values") or {}
    if method.endswith("request_permission"):
        chosen = values.get("outcome")
        options = (params.get("options") or [])
        option_id = chosen if chosen else (options[0].get("optionId") if options else None)
        return {"outcome": {"outcome": "selected", "optionId": option_id}}
    return {"content": values}


def read_json(path, default):
    try:
        with open(os.path.join(ROOT, path), encoding="utf-8") as handle:
            return json.load(handle)
    except Exception:
        return default


def write_session(session_id):
    with open(os.path.join(ROOT, SESSION_FILE), "w", encoding="utf-8") as handle:
        handle.write(session_id)


def read_session():
    try:
        with open(os.path.join(ROOT, SESSION_FILE), encoding="utf-8") as handle:
            return handle.read().strip() or None
    except OSError:
        return None


def initialize(engine, form_enabled):
    caps = {"fs": {"readTextFile": False, "writeTextFile": False}}
    if form_enabled:
        caps["elicitation"] = {"form": {}}
    engine.request("initialize", {"protocolVersion": PROTOCOL_VERSION, "clientCapabilities": caps})


def open_session(engine):
    """建立或续接会话；返回 (session_id, session_is_new)。"""
    mcp = read_json(MCP_FILE, [])
    existing = read_session()
    if existing:
        for method in ("session/resume", "session/load"):
            try:
                engine.request(method, {"sessionId": existing, "cwd": ROOT})
                return existing, False
            except Exception:
                log("%s 失败，尝试下一种" % method)
    response = engine.request("session/new", {"cwd": ROOT, "mcpServers": mcp})
    session_id = ((response or {}).get("result") or {}).get("sessionId")
    if not session_id:
        raise RuntimeError("session/new 未返回 sessionId")
    write_session(session_id)
    return session_id, True


def env_fingerprint(env):
    return "|".join("%s=%s" % (k, env[k]) for k in sorted(env))


def handle_client(conn, engine, token, state):
    conn.settimeout(None)
    data = b""
    while b"\n" not in data:
        chunk = conn.recv(65536)
        if not chunk:
            conn.close()
            return
        data += chunk
    line, _, _ = data.partition(b"\n")
    try:
        request = json.loads(line.decode("utf-8"))
    except ValueError:
        conn.close()
        return
    if request.get("token") != token:
        conn.close()
        return
    engine.last_activity = time.time()
    kind = request.get("type") or "turn"

    if kind == "state":
        conn.sendall(("INFO\t" + json.dumps(
            {"sessionNew": bool(state.get("session_new")), "sessionId": engine.session_id},
            ensure_ascii=False) + "\n").encode("utf-8"))
        conn.close()
        return

    if kind == "cancel":
        try:
            engine.send("session/cancel", {"sessionId": engine.session_id})
            conn.sendall(b"OK\n")
        except Exception as exc:
            conn.sendall(("ERR\t" + json.dumps({"code": "CANCEL_FAILED", "message": str(exc)},
                                                 ensure_ascii=False) + "\n").encode("utf-8"))
        conn.close()
        return

    if kind == "reply":
        entry = engine.hitl.get(request.get("corrId"))
        if entry:
            entry["answer"] = {"action": request.get("action") or "submit",
                               "values": request.get("values") or {}}
            entry["event"].set()
            conn.sendall(b"OK\n")
        else:
            conn.sendall(b"ERR\t" + json.dumps({"code": "NO_PENDING"}, ensure_ascii=False).encode("utf-8") + b"\n")
        conn.close()
        return

    # turn
    engine.client = conn
    heartbeat = max(5, int(request.get("heartbeatIntervalSeconds") or engine.turn_heartbeat))
    ping_stop = threading.Event()

    def ping_loop():
        # 独立线程保活：引擎重启/session 载入期间主线程没机会发心跳
        while not ping_stop.wait(heartbeat):
            engine.write_client("PING\t{}")

    threading.Thread(target=ping_loop, daemon=True).start()
    my_turn = None
    prompt_id = None
    try:
        # 每轮 env 只落文件供工具桥读取，不改引擎进程环境
        # （否则每轮 env 都不同，桥会重启引擎并丢掉会话）
        env = request.get("env") or {}
        if env:
            with open(os.path.join(ROOT, ENV_TURN_FILE), "w", encoding="utf-8") as handle:
                json.dump(env, handle, ensure_ascii=False)
        # 只有引擎启动描述里的环境变量变了才重启引擎
        static_env = {k: str(v) for k, v in (read_json(ENGINE_FILE, {}).get("env") or {}).items()}
        fingerprint = env_fingerprint(static_env)
        if fingerprint != state.get("env_fingerprint"):
            changed = sorted(set(static_env) ^ set(state.get("env_keys") or []))
            if engine.process is not None and engine.process.poll() is None:
                log("引擎启动环境变化，重启引擎 changed=%s" % ",".join(changed))
                engine.stop()
            merged = dict(os.environ)
            merged.update(static_env)
            engine.env = merged
            engine.start()
            initialize(engine, state.get("form_enabled", False))
            engine.session_id, state["session_new"] = open_session(engine)
            state["env_fingerprint"] = fingerprint
            state["env_keys"] = sorted(static_env)
            if state["session_new"]:
                engine.write_client("INFO\t" + json.dumps({"sessionNew": True}, ensure_ascii=False))

        content = [{"type": "text", "text": request.get("prompt") or ""}]
        for image in request.get("images") or []:
            content.append({"type": "image", "mimeType": image.get("mimeType"),
                            "data": image.get("data")})

        # 本轮时间语义：空闲判死可选（0=关闭），最大时长兜底；心跳只用于保活，不算任务活动
        idle_timeout = max(0, int(request.get("timeoutSeconds") or 0))
        max_duration = max(60, int(request.get("maxDurationSeconds") or 86400))
        engine.hitl_timeout = max(60, int(request.get("hitlTimeoutSeconds") or engine.hitl_timeout))

        # 串行化轮次切换：上一轮异常结束（客户端被杀/断流）时，引擎侧可能还挂着
        # active prompt，直接发新一轮会被拒绝，先重启引擎把残留轮次回收掉。
        with engine.lifecycle:
            if engine.prompt_pending:
                log("上一轮 prompt 仍挂起，重启引擎回收")
                state["session_new"] = engine.restart(state.get("form_enabled", False))
                state["env_fingerprint"] = fingerprint
                state["env_keys"] = sorted(static_env)
                if state["session_new"]:
                    engine.write_client("INFO\t" + json.dumps({"sessionNew": True}, ensure_ascii=False))
            engine.turn_seq += 1
            my_turn = engine.turn_seq
            engine.forwarding = True
            engine.prompt_pending = True
            engine.pending_owner = None
            my_generation = engine.generation
            prompt_id = engine.send("session/prompt",
                                    {"sessionId": engine.session_id, "prompt": content})
            engine.pending_owner = prompt_id
        started = time.time()
        response = None
        failure = None
        while True:
            if engine.generation != my_generation:
                # 引擎已被别的轮次重启，本轮的 prompt 已作废
                break
            with engine.lock:
                if prompt_id in engine.pending:
                    response = engine.pending.pop(prompt_id)
                    break
            if engine.process.poll() is not None:
                break
            if engine.client is None:
                log("turn 客户端已断开，放弃本轮")
                break
            now = time.time()
            if max_duration > 0 and now - started > max_duration:
                failure = {"code": "PROMPT_MAX_DURATION", "message": "超过轮次最大时长"}
                break
            if idle_timeout > 0 and not engine.hitl and now - engine.last_activity > idle_timeout:
                failure = {"code": "PROMPT_IDLE_TIMEOUT", "message": "引擎长时间无输出"}
                break
            time.sleep(0.05)
        if failure is not None:
            engine.forwarding = False
            engine.write_client("ERR\t" + json.dumps(failure, ensure_ascii=False))
            return
        if response is not None and engine.pending_owner == prompt_id:
            engine.prompt_pending = False
            engine.pending_owner = None
        if response is not None and response.get("error"):
            err = response.get("error") or {}
            log("session/prompt 失败: %s" % json.dumps(err, ensure_ascii=False)[:500])
            engine.forwarding = False
            engine.write_client("ERR\t" + json.dumps(
                {"code": "PROMPT_FAILED", "message": str(err.get("message") or err)},
                ensure_ascii=False))
            return
        if response is None:
            log("session/prompt 超时或引擎退出")
            engine.forwarding = False
            engine.write_client("ERR\t" + json.dumps(
                {"code": "PROMPT_TIMEOUT", "message": "引擎未在限定时间内返回"},
                ensure_ascii=False))
            return
        result = (response or {}).get("result") or {}
        engine.forwarding = False
        engine.write_client("END\t" + json.dumps(
            {"stopReason": result.get("stopReason", "end_turn"), "usage": result.get("usage") or {}},
            ensure_ascii=False))
    except Exception as exc:
        log("turn 失败: %s" % exc)
        try:
            conn.sendall(("ERR\t" + json.dumps({"code": "TURN_FAILED", "message": str(exc)},
                                                 ensure_ascii=False) + "\n").encode("utf-8"))
        except OSError:
            pass
    finally:
        ping_stop.set()
        engine.client = None
        engine.forwarding = False
        engine.last_activity = time.time()
        with engine.lifecycle:
            if (engine.turn_seq == my_turn and engine.prompt_pending
                    and engine.pending_owner == prompt_id):
                # 本轮异常结束（客户端死亡 / 超时 / 写回失败）：不清理会在引擎里留下
                # "Session already has an active ACP prompt"，后续每一轮都会被拒。
                log("轮次异常结束，引擎 prompt 仍挂起：重启引擎回收")
                try:
                    state["session_new"] = engine.restart(state.get("form_enabled", False))
                except Exception as restart_exc:
                    log("重启引擎失败: %s" % restart_exc)
        try:
            conn.close()
        except OSError:
            pass


def cleanup():
    for name in (PORT_FILE, PID_FILE):
        try:
            os.remove(os.path.join(ROOT, name))
        except OSError:
            pass


def main():
    config = read_json(ENGINE_FILE, {})
    env = dict(os.environ)
    env.update({k: str(v) for k, v in (config.get("env") or {}).items()})
    token = uuid.uuid4().hex
    with open(os.path.join(ROOT, TOKEN_FILE), "w", encoding="utf-8") as handle:
        handle.write(token)
    with open(os.path.join(ROOT, PID_FILE), "w", encoding="utf-8") as handle:
        handle.write(str(os.getpid()))

    idle_timeout = int(config.get("idleTimeoutSeconds") or 0)
    form_enabled = bool(config.get("userFormInput"))
    static_env = {k: str(v) for k, v in (config.get("env") or {}).items()}
    state = {"env_fingerprint": env_fingerprint(static_env),
             "env_keys": sorted(static_env),
             "form_enabled": form_enabled,
             "session_new": False}

    engine = Engine(config.get("command"), config.get("args") or [], env)
    engine.startup_timeout = max(15, int(config.get("startupTimeoutSeconds") or 60))
    engine.turn_heartbeat = max(5, int(config.get("heartbeatIntervalSeconds") or 10))
    engine.start()
    initialize(engine, form_enabled)
    engine.session_id, state["session_new"] = open_session(engine)

    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(("127.0.0.1", 0))
    server.listen(4)
    server.settimeout(5)
    port = server.getsockname()[1]
    with open(os.path.join(ROOT, PORT_FILE), "w", encoding="utf-8") as handle:
        handle.write(str(port))
    log("BRIDGE_READY port=%s session=%s sessionNew=%s" % (port, engine.session_id, state["session_new"]))

    while True:
        try:
            conn, _ = server.accept()
        except socket.timeout:
            if idle_timeout > 0 and not engine.hitl and not engine.forwarding \
                    and time.time() - engine.last_activity > idle_timeout:
                log("空闲 %ss，桥退出" % idle_timeout)
                cleanup()
                engine.stop()
                return
            continue
        threading.Thread(target=handle_client, args=(conn, engine, token, state), daemon=True).start()


if __name__ == "__main__":
    main()
