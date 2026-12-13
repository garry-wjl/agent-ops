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
import hashlib
import json
import os
import signal
import socket
import sqlite3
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
RUNNING_HASH_FILE = ".agentops-acp.running.sha"
SKILLS_STAMP_FILE = ".agentops-skills.sha"
OPENCODE_CONFIG_FILE = "opencode.json"
SESSION_FILE = ".agentops-acp-session"
SESSION_MCP_FILE = ".agentops-acp-session.mcp"
ENV_TURN_FILE = ".agentops-env.turn"
ENV_TURN_SH_FILE = ".agentops-env.turn.sh"
LOG_FILE = ".agentops-acp.log"
PROTOCOL_VERSION = 1
# 子 Agent 收尾：本轮出现过后台子会话/子 Agent 工具时，prompt 返回后继续转发父/子事件，
# 直到连续空闲或达到上限；避免父轮次先结束、调试台拿不到子 Agent 结果。
SUBAGENT_TAIL_IDLE_SECONDS = 30
SUBAGENT_TAIL_MAX_SECONDS = 600
# 触发后台收尾的子 Agent 工具名（title / rawInput.subagent_type 命中即可）
SUBAGENT_TOOL_NAMES = ("subagent", "task", "delegate", "spawn_agent")
# prompt 返回后短暂观察窗：子会话事件可能晚于 spawn 工具结果
SUBAGENT_TAIL_SETTLE_SECONDS = 3
# 引擎停止宽限：先 SIGTERM 让 SQLite 刷盘/回滚，超时才 SIGKILL（强杀可能把库写坏）
ENGINE_STOP_GRACE_SECONDS = 8
# 引擎 XDG 数据目录下的 SQLite 存储子目录；损坏时整体隔离，下次重试重建会话
ENGINE_STORE_SUBDIR = "opencode"
SQLITE_HEADER = b"SQLite format 3\x00"
CORRUPT_DB_MARKERS = ("malformed", "not a database", "disk image")
# 冷启动期间引擎可能先于 ACP 握手退出（慢盘/冷缓存，例如 opencode 的 serve 就绪超时），
# 有限重试并用独立进程组回收残留 serve，避免把"假就绪"交给上层。
STARTUP_MAX_ATTEMPTS = 3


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
        # 本轮是否出现过子会话事件（_meta.opencode/child-session）
        self.child_seen = False
        # 本轮是否调用过子 Agent 工具（子会话事件可能晚于 prompt 返回）
        self.subagent_tool_seen = False
        # 轮次序号 + 生命周期锁：旧轮次收尾不得重启已被新轮次接管的引擎
        self.turn_seq = 0
        self.lifecycle = threading.Lock()
        # 本轮已向客户端转发的 session/update 数量；用于判断失败后能否安全重试
        self.forwarded = 0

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
            # 独立进程组：重试/退出时可连同引擎拉起的 serve 子进程一起回收
            start_new_session=True,
        )
        self.process = process
        threading.Thread(target=self.reader, args=(generation, process), daemon=True).start()

    def alive(self):
        """引擎进程是否仍存活（启动握手的每个阶段都要以此为准，避免假就绪）。"""
        return self.process is not None and self.process.poll() is None

    def restart(self, form_enabled):
        """重启引擎进程并重建会话，用于回收异常结束的轮次。

        引擎侧若残留 active prompt，后续 session/prompt 会被直接拒绝，只能重启进程清掉。
        SQLite 存储损坏时隔离数据目录后重试一次，避免会话永久不可用。

        @return 引擎会话是否为新建
        """
        try:
            return self._restart_once(form_enabled)
        except Exception:
            self.stop()
            if quarantine_if_corrupt(self):
                log("引擎数据目录损坏，已隔离，重建会话后重试")
                clear_session()
                return self._restart_once(form_enabled)
            raise

    def _restart_once(self, form_enabled):
        self.stop()
        self.start()
        initialize(self, form_enabled)
        session_id, session_new = open_session(self)
        self.session_id = session_id
        self.prompt_pending = False
        self.pending_owner = None
        return session_new

    def stop(self, force=False):
        # 先作废当前代号：主动重启时旧读线程不得再把退出信号写给正在进行的 turn
        self.generation += 1
        process = self.process
        self.process = None
        if process is None or process.poll() is not None:
            return
        try:
            if process.stdin:
                process.stdin.close()
        except Exception:
            pass
        if not force:
            # 先 SIGTERM：给引擎回滚/刷盘机会，避免强杀导致持久化 SQLite 损坏
            try:
                os.killpg(os.getpgid(process.pid), signal.SIGTERM)
            except Exception:
                try:
                    process.terminate()
                except Exception:
                    pass
            try:
                process.wait(timeout=ENGINE_STOP_GRACE_SECONDS)
            except Exception:
                pass
        if process.poll() is None:
            # 超时未退再强杀；子进程自成一个进程组，连 serve 一起回收
            try:
                os.killpg(os.getpgid(process.pid), signal.SIGKILL)
            except Exception:
                try:
                    process.kill()
                except Exception:
                    pass
            try:
                process.wait(timeout=5)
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
                code = self.process.poll() if self.process is not None else "none"
                # 区分"引擎先死"与"单纯超时"：前者由启动重试逻辑回收重拉
                raise RuntimeError("引擎进程提前退出（code=%s）: %s" % (code, method))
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
        params = message.get("params") or {}
        update = params.get("update") or {}
        kind = update.get("sessionUpdate")
        content = update.get("content") or {}
        meta = update.get("_meta") or params.get("_meta") or {}
        child = isinstance(meta, dict) and bool(meta.get("opencode/child-session"))
        if child:
            self.child_seen = True
        if kind in ("agent_message_chunk", "agent_thought_chunk"):
            text = content.get("text") or "" if content.get("type") == "text" else ""
            prefix = "M" if kind == "agent_message_chunk" else "T"
            payload = {"text": text}
            # 子 Agent 事件带 _meta.opencode/child-session；原样透传，供上层归属
            if update.get("messageId"):
                payload["messageId"] = update.get("messageId")
            if update.get("_meta"):
                payload["_meta"] = update.get("_meta")
            self.write_client("FRAME\t%s\t%s" % (prefix, json.dumps(payload, ensure_ascii=False)))
        elif kind in ("tool_call", "tool_call_update"):
            if not child:
                title = str(update.get("title") or "").lower()
                raw_input = update.get("rawInput")
                spawn_hint = (isinstance(raw_input, dict)
                              and bool(raw_input.get("subagent_type")))
                if title in SUBAGENT_TOOL_NAMES or spawn_hint:
                    self.subagent_tool_seen = True
            self.write_client("FRAME\tC\t" + json.dumps(update, ensure_ascii=False))
        elif kind in ("plan", "plan_update", "plan_removed"):
            self.write_client("FRAME\tP\t" + json.dumps(update, ensure_ascii=False))
        elif kind == "usage_update":
            self.write_client("FRAME\tU\t" + json.dumps(update, ensure_ascii=False))
        else:
            return
        self.forwarded += 1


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


def write_session(session_id, session_mcp=None):
    with open(os.path.join(ROOT, SESSION_FILE), "w", encoding="utf-8") as handle:
        handle.write(session_id)
    if session_mcp is not None:
        with open(os.path.join(ROOT, SESSION_MCP_FILE), "w", encoding="utf-8") as output:
            output.write(session_mcp)


def read_session():
    try:
        with open(os.path.join(ROOT, SESSION_FILE), encoding="utf-8") as handle:
            return handle.read().strip() or None
    except OSError:
        return None


def read_session_mcp():
    """读取建立当前会话时的 MCP 指纹。

    resume/load 不会补注册 mcpServers，重启后必须据此判断续接的会话
    是否真的持有当前工具配置；缺失说明会话由旧版本建立，配置不可信。
    """
    try:
        with open(os.path.join(ROOT, SESSION_MCP_FILE), encoding="utf-8") as handle:
            return handle.read().strip() or None
    except OSError:
        return None


def clear_session():
    """删除会话指针与 MCP 指纹，强制下一次 open_session 走 session/new。"""
    for name in (SESSION_FILE, SESSION_MCP_FILE):
        try:
            os.remove(os.path.join(ROOT, name))
        except OSError:
            pass


def _engine_store_dir(engine):
    """引擎 XDG 数据目录下的 OpenCode 存储目录；未配置/不存在返回空串。"""
    data_home = (engine.env.get("XDG_DATA_HOME") or "").strip()
    if not data_home:
        return ""
    return os.path.join(data_home, ENGINE_STORE_SUBDIR)


def _sqlite_files(root):
    """按 SQLite 文件头识别存储目录下的数据库（不依赖扩展名），跳过 WAL/SHM。"""
    hits = []
    for base, _, files in os.walk(root):
        for name in files:
            if name.endswith(("-wal", "-shm")):
                continue
            path = os.path.join(base, name)
            try:
                if os.path.getsize(path) < len(SQLITE_HEADER):
                    continue
                with open(path, "rb") as handle:
                    if handle.read(len(SQLITE_HEADER)) != SQLITE_HEADER:
                        continue
            except OSError:
                continue
            hits.append(path)
    return hits


def _sqlite_corrupt(path):
    """只读 quick_check；仅把明确的库损坏判为损坏（locked 等瞬时错误不隔离）。"""
    try:
        connection = sqlite3.connect("file:%s?mode=ro" % path, uri=True)
        try:
            row = connection.execute("PRAGMA quick_check").fetchone()
        finally:
            connection.close()
        return not row or str(row[0]).lower() != "ok"
    except sqlite3.DatabaseError as exc:
        message = str(exc).lower()
        return any(marker in message for marker in CORRUPT_DB_MARKERS)
    except Exception:
        return False


def quarantine_if_corrupt(engine):
    """引擎数据目录损坏时整体隔离（保留现场），让调用方重建会话。

    @return 是否执行了隔离
    """
    store = _engine_store_dir(engine)
    if not store or not os.path.isdir(store):
        return False
    databases = _sqlite_files(store)
    if not any(_sqlite_corrupt(path) for path in databases):
        return False
    stamp = time.strftime("%Y%m%d-%H%M%S")
    target = store + ".corrupt-" + stamp
    try:
        os.rename(store, target)
        log("已隔离损坏的引擎数据目录: %s -> %s" % (store, target))
        return True
    except OSError as exc:
        log("隔离引擎数据目录失败，尝试移走损坏库: %s" % exc)
    moved = False
    for path in databases:
        if not _sqlite_corrupt(path):
            continue
        try:
            os.rename(path, "%s.corrupt-%s" % (path, stamp))
            moved = True
        except OSError as exc:
            log("移走损坏库失败 %s: %s" % (path, exc))
    if moved:
        log("已移走损坏的 SQLite 库（%s）" % stamp)
    return moved


def is_session_lost(error):
    """引擎明确表示会话不存在（典型：OSS 工作区带着上一沙箱的会话指针）。"""
    message = str((error or {}).get("message") or error).lower()
    return "session not found" in message or "unknown session" in message


def read_skills_stamp():
    """读取 Skill 文件树指纹；缺失返回空串（视作无技能挂载）。"""
    try:
        with open(os.path.join(ROOT, SKILLS_STAMP_FILE), encoding="utf-8") as handle:
            return handle.read().strip()
    except OSError:
        return ""


def write_running_hash():
    """记录当前脚本指纹；平台据此判断已运行的桥是否需要因升级重启。"""
    try:
        path = __file__ if os.path.isabs(__file__) else os.path.join(ROOT, __file__)
        with open(path, "rb") as handle:
            digest = hashlib.sha256(handle.read()).hexdigest()
        with open(os.path.join(ROOT, RUNNING_HASH_FILE), "w", encoding="utf-8") as output:
            output.write(digest)
    except Exception as exc:
        log("写入脚本指纹失败: %s" % exc)


def initialize(engine, form_enabled):
    caps = {"fs": {"readTextFile": False, "writeTextFile": False}}
    if form_enabled:
        caps["elicitation"] = {"form": {}}
    engine.request("initialize", {"protocolVersion": PROTOCOL_VERSION, "clientCapabilities": caps})


def open_session(engine, force_new=False):
    """建立或续接会话；返回 (session_id, session_is_new)。

    force_new=True 跳过续接强制 session/new：ACP 的 resume/load 不会补注册
    mcpServers，MCP 配置变化后只能重建会话才能让新工具可见。
    """
    mcp = read_json(MCP_FILE, [])
    existing = None if force_new else read_session()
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
    write_session(session_id, mcp_fingerprint(mcp))
    return session_id, True


def env_fingerprint(env):
    return "|".join("%s=%s" % (k, env[k]) for k in sorted(env))


def read_mcp_optional():
    """读取期望的 MCP 配置；缺失/损坏返回 None，调用方保持现有会话。"""
    try:
        with open(os.path.join(ROOT, MCP_FILE), encoding="utf-8") as handle:
            return json.load(handle)
    except Exception:
        return None


def mcp_fingerprint(servers):
    """MCP 配置结构指纹。

    headers 会随入站请求轮换，不参与比较；其余字段决定工具是否可见。
    """
    normalized = []
    for server in servers or []:
        if not isinstance(server, dict):
            normalized.append(str(server))
            continue
        normalized.append({k: v for k, v in server.items() if k != "headers"})
    normalized.sort(key=lambda item: json.dumps(item, sort_keys=True, ensure_ascii=False))
    return json.dumps(normalized, sort_keys=True, ensure_ascii=False)


def load_static_env():
    return {k: str(v) for k, v in (read_json(ENGINE_FILE, {}).get("env") or {}).items()}


def read_opencode_config_stamp():
    """opencode.json 内容指纹。OpenCode 的 MCP 以该文件为准，变化必须重启引擎。"""
    path = os.path.join(ROOT, OPENCODE_CONFIG_FILE)
    try:
        with open(path, "rb") as handle:
            return hashlib.sha256(handle.read()).hexdigest()
    except Exception:
        return ""


def restart_engine(engine, state, static_env, fingerprint, mcp_fp, force_new_extra=False):
    """按最新启动环境与 MCP 配置重启引擎，返回本次是否新建会话。

    force_new_extra=True 时无条件重建会话：Skill 目录只在引擎进程启动时扫描，
    旧会话属于已退出进程，续接它既看不到新技能也没有意义。
    引擎数据目录损坏时隔离后重试一次。
    """
    try:
        return _restart_engine_once(engine, state, static_env, fingerprint, mcp_fp, force_new_extra)
    except Exception:
        engine.stop()
        if quarantine_if_corrupt(engine):
            log("引擎数据目录损坏，已隔离，重建会话后重试")
            clear_session()
            return _restart_engine_once(engine, state, static_env, fingerprint, mcp_fp, force_new_extra)
        raise


def _restart_engine_once(engine, state, static_env, fingerprint, mcp_fp, force_new_extra=False):
    if engine.process is not None and engine.process.poll() is None:
        engine.stop()
    merged = dict(os.environ)
    merged.update(static_env)
    engine.env = merged
    engine.start()
    state["skills_stamp"] = read_skills_stamp()
    initialize(engine, state.get("form_enabled", False))
    force_new = force_new_extra or (mcp_fp is not None and mcp_fp != state.get("mcp_fingerprint"))
    engine.session_id, session_new = open_session(engine, force_new=force_new)
    # 旧进程已回收，残留 prompt 与归属一并清掉
    engine.prompt_pending = False
    engine.pending_owner = None
    state["env_fingerprint"] = fingerprint
    state["env_keys"] = sorted(static_env)
    state["mcp_fingerprint"] = read_session_mcp() or mcp_fp or "[]"
    state["opencode_config_stamp"] = read_opencode_config_stamp()
    return session_new


def reconcile_session(engine, state):
    """状态查询/新一轮开始前对齐引擎配置，返回是否新建了会话。

    预热会先用空 MCP 建会话；首轮工具落盘后必须在这里重建，否则
    resume/load 不会补注册 mcpServers，FunctionCall 本地 MCP 永远不可见。
    Skill 文件树变化同样必须重启引擎进程：引擎只在进程启动时扫描技能目录，
    仅重建会话（甚至 /new）都不会重扫，技能及其附件会一直不可见。
    """
    static_env = load_static_env()
    fingerprint = env_fingerprint(static_env)
    mcp = read_mcp_optional()
    mcp_fp = mcp_fingerprint(mcp) if mcp is not None else None
    skills_stamp = read_skills_stamp()
    config_stamp = read_opencode_config_stamp()
    env_changed = fingerprint != state.get("env_fingerprint")
    mcp_changed = mcp_fp is not None and mcp_fp != state.get("mcp_fingerprint")
    skills_changed = skills_stamp != state.get("skills_stamp", "")
    config_changed = config_stamp != state.get("opencode_config_stamp", "")
    if not env_changed and not mcp_changed and not skills_changed and not config_changed:
        return False
    log("引擎配置变化，重启对齐 env=%s mcp=%s skills=%s config=%s"
        % (env_changed, mcp_changed, skills_changed, config_changed))
    with engine.lifecycle:
        return restart_engine(engine, state, static_env, fingerprint, mcp_fp,
                              force_new_extra=skills_changed or config_changed)


def session_mcp_mismatch():
    """启动时判断待续接会话的 MCP 配置是否与当前期望一致。

    resume/load 不会补注册 mcpServers：旧版本建的会话没有指纹，按空 MCP
    对待；只要当前期望注册了工具，就必须重建会话，否则热修重启后仍不可见。
    """
    if not read_session():
        return False
    current_mcp = read_mcp_optional()
    current_fp = mcp_fingerprint(current_mcp) if current_mcp is not None else None
    if current_fp is None:
        return False
    session_fp = read_session_mcp()
    if session_fp is None:
        # 旧版本不记录指纹：按空 MCP 对待，避免空配置时无谓重建
        session_fp = mcp_fingerprint([])
    return session_fp != current_fp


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
        # 平台在每轮开始前查询状态：此时文件已落盘，可据 MCP 变化重建会话，
        # 让 sessionNew 出现在历史回灌判断之前，避免新会话丢上下文。
        try:
            if not engine.forwarding and reconcile_session(engine, state):
                state["session_new"] = True
        except Exception as exc:
            log("状态校准失败: %s" % exc)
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
            env_turn_path = os.path.join(ROOT, ENV_TURN_FILE)
            with open(env_turn_path, "w", encoding="utf-8") as handle:
                json.dump(env, handle, ensure_ascii=False)
            try:
                os.chmod(env_turn_path, 0o600)
            except OSError:
                pass
        # 启动环境或 MCP 配置变化时重启引擎；MCP 变化必须重建会话，
        # 否则 resume/load 不会补注册 mcpServers，FunctionCall 工具永远不可见。
        if reconcile_session(engine, state):
            state["session_new"] = True
            engine.write_client("INFO\t" + json.dumps({"sessionNew": True}, ensure_ascii=False))

        content = [{"type": "text", "text": request.get("prompt") or ""}]
        for image in request.get("images") or []:
            content.append({"type": "image", "mimeType": image.get("mimeType"),
                            "data": image.get("data")})
        # file:// resource_link：引擎自行读取沙箱本地文件并按图片/附件附加
        for attachment in request.get("attachments") or []:
            uri = attachment.get("uri")
            if not uri:
                continue
            content.append({"type": "resource_link",
                            "name": attachment.get("name") or "attachment",
                            "uri": uri,
                            "mimeType": attachment.get("mimeType")})

        # 本轮重读收尾阈值：BE 调整环境变量后不必等桥重启
        apply_subagent_tail_config(read_json(ENGINE_FILE, {}))
        # 本轮时间语义：空闲判死可选（0=关闭），最大时长兜底；心跳只用于保活，不算任务活动
        idle_timeout = max(0, int(request.get("timeoutSeconds") or 0))
        max_duration = max(60, int(request.get("maxDurationSeconds") or 86400))
        engine.hitl_timeout = max(60, int(request.get("hitlTimeoutSeconds") or engine.hitl_timeout))

        # 串行化轮次切换：上一轮异常结束（客户端被杀/断流）时，引擎侧可能还挂着
        # active prompt，直接发新一轮会被拒绝，先重启引擎把残留轮次回收掉。
        attempt = 0
        while True:
            attempt += 1
            with engine.lifecycle:
                if engine.prompt_pending:
                    log("上一轮 prompt 仍挂起，重启引擎回收")
                    state["session_new"] = engine.restart(state.get("form_enabled", False))
                    if state["session_new"]:
                        engine.write_client("INFO\t" + json.dumps({"sessionNew": True}, ensure_ascii=False))
                engine.turn_seq += 1
                my_turn = engine.turn_seq
                engine.forwarding = True
                engine.prompt_pending = True
                engine.pending_owner = None
                engine.forwarded = 0
                engine.child_seen = False
                engine.subagent_tool_seen = False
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
                # 快速沙箱的引擎本地会话随沙箱销毁，但会话指针在工作区（OSS）里：
                # 新沙箱续接会得到 session not found。未输出任何内容时重建会话重试一次。
                if attempt == 1 and engine.forwarded == 0 and is_session_lost(err):
                    log("会话在引擎侧不存在，重建会话后重试本轮: %s"
                        % json.dumps(err, ensure_ascii=False)[:300])
                    engine.forwarding = False
                    clear_session()
                    try:
                        with engine.lifecycle:
                            state["session_new"] = engine.restart(state.get("form_enabled", False))
                        engine.write_client("INFO\t" + json.dumps({"sessionNew": True}, ensure_ascii=False))
                        continue
                    except Exception as retry_exc:
                        log("重建会话失败: %s" % retry_exc)
                        engine.write_client("ERR\t" + json.dumps(
                            {"code": "PROMPT_FAILED",
                             "message": "会话已失效且重建失败: " + str(retry_exc)},
                            ensure_ascii=False))
                        return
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
            if not engine.child_seen and engine.subagent_tool_seen:
                # 子会话事件可能略晚于 spawn 工具返回：先观察几秒
                settle_deadline = time.time() + SUBAGENT_TAIL_SETTLE_SECONDS
                while time.time() < settle_deadline and not engine.child_seen:
                    time.sleep(0.2)
            if engine.child_seen or engine.subagent_tool_seen:
                # 后台子 Agent 仍在跑：prompt 已返回不代表本轮结束，继续转发父/子事件，
                # 直到连续空闲或达到收尾上限。
                log("子会话收尾开始 child_seen=%s tool_seen=%s idle=%ss max=%ss"
                    % (engine.child_seen, engine.subagent_tool_seen,
                       SUBAGENT_TAIL_IDLE_SECONDS, SUBAGENT_TAIL_MAX_SECONDS))
                tail_started = time.time()
                while True:
                    time.sleep(0.2)
                    if engine.client is None or engine.process.poll() is not None:
                        break
                    now = time.time()
                    if now - tail_started >= SUBAGENT_TAIL_MAX_SECONDS:
                        log("子会话收尾达到上限，强制结束")
                        break
                    if now - engine.last_activity >= SUBAGENT_TAIL_IDLE_SECONDS:
                        break
                log("子会话收尾结束 cost=%.1fs" % (time.time() - tail_started))
                engine.write_client("INFO\t" + json.dumps({
                    "subagentTail": {
                        "costSeconds": round(time.time() - tail_started, 1),
                        "idleSeconds": SUBAGENT_TAIL_IDLE_SECONDS,
                        "childSeen": engine.child_seen,
                        "toolSeen": engine.subagent_tool_seen,
                    }
                }, ensure_ascii=False))
            engine.forwarding = False
            engine.write_client("END\t" + json.dumps(
                {"stopReason": result.get("stopReason", "end_turn"), "usage": result.get("usage") or {}},
                ensure_ascii=False))
            break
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
        # 本轮 env 含密钥 / 请求头映射：轮次结束即清理，避免残留在工作区
        for name in (ENV_TURN_FILE, ENV_TURN_SH_FILE):
            try:
                os.remove(os.path.join(ROOT, name))
            except OSError:
                pass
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


def start_engine_with_retry(engine, state, form_enabled):
    """冷启动：拉起引擎并完成 initialize + session/new，失败时回收重试。

    慢盘（如挂载 NAS 的 XDG 数据目录）或冷缓存下，引擎可能先于 ACP 握手退出；
    只有握手完成且进程仍存活才算就绪，避免把“假就绪”交给上层导致整轮失败。
    """
    last_error = None
    for attempt in range(1, STARTUP_MAX_ATTEMPTS + 1):
        engine.stop()
        if attempt > 1:
            # 重试前给慢盘/冷缓存留出恢复时间
            time.sleep(min(2 ** (attempt - 2), 4))
        engine.start()
        # 记录本次引擎进程启动时看到的技能指纹；之后只有变化才重启（技能扫描是进程级缓存）
        state["skills_stamp"] = read_skills_stamp()
        state["opencode_config_stamp"] = read_opencode_config_stamp()
        try:
            initialize(engine, form_enabled)
            if not engine.alive():
                raise RuntimeError("引擎在 initialize 后退出（code=%s）" % engine.process.poll())
            # 续接会话不会补注册 mcpServers：若会话建立时的 MCP 指纹缺失或与当前
            # 配置不符，必须重建会话，否则重启后 FunctionCall 工具仍然不可见。
            force_new = session_mcp_mismatch()
            if force_new:
                log("会话 MCP 指纹不匹配，启动即重建会话")
            session_id, session_new = open_session(engine, force_new=force_new)
            if not engine.alive():
                raise RuntimeError("引擎在 session/new 后退出（code=%s）" % engine.process.poll())
            engine.session_id = session_id
            state["session_new"] = session_new
            state["mcp_fingerprint"] = read_session_mcp() or "[]"
            if attempt > 1:
                log("引擎重试启动成功（第 %d 次）" % attempt)
            return
        except Exception as exc:
            last_error = exc
            log("引擎启动失败（第 %d/%d 次）: %s" % (attempt, STARTUP_MAX_ATTEMPTS, exc))
            engine.stop()
            if quarantine_if_corrupt(engine):
                log("检测到引擎数据目录损坏，已隔离；下一次重试将重建会话")
                clear_session()
    raise RuntimeError("引擎启动失败，已重试 %d 次: %s" % (STARTUP_MAX_ATTEMPTS, last_error))


def apply_subagent_tail_config(config):
    """引擎配置 → 子 Agent 收尾阈值；每轮重读，BE 改配置后桥无需重启即可生效。"""
    global SUBAGENT_TAIL_IDLE_SECONDS, SUBAGENT_TAIL_MAX_SECONDS, SUBAGENT_TAIL_SETTLE_SECONDS
    if config.get("subagentTailIdleSeconds") is not None:
        SUBAGENT_TAIL_IDLE_SECONDS = max(5, int(config.get("subagentTailIdleSeconds")))
    if config.get("subagentTailMaxSeconds") is not None:
        SUBAGENT_TAIL_MAX_SECONDS = max(30, int(config.get("subagentTailMaxSeconds")))
    if config.get("subagentTailSettleSeconds") is not None:
        SUBAGENT_TAIL_SETTLE_SECONDS = max(0, int(config.get("subagentTailSettleSeconds")))


def main():
    config = read_json(ENGINE_FILE, {})
    env = dict(os.environ)
    env.update({k: str(v) for k, v in (config.get("env") or {}).items()})
    token = uuid.uuid4().hex
    with open(os.path.join(ROOT, TOKEN_FILE), "w", encoding="utf-8") as handle:
        handle.write(token)
    # 先写脚本指纹再写 pid：平台据二者判断桥是否过期，顺序反过来存在
    # "pid 已存在但指纹尚未写出" 的窗口，会误杀刚启动的新桥。
    write_running_hash()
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
    apply_subagent_tail_config(config)
    log("子会话收尾配置 idle=%ss max=%ss settle=%ss" % (
        SUBAGENT_TAIL_IDLE_SECONDS, SUBAGENT_TAIL_MAX_SECONDS, SUBAGENT_TAIL_SETTLE_SECONDS))
    start_engine_with_retry(engine, state, form_enabled)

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
