#!/usr/bin/env python3
"""Local fixtures for the Orca Remote Android emulator."""
import argparse
import base64
import hmac
import json
import mimetypes
import struct
import time
import zlib
from threading import Lock
from uuid import uuid4
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, unquote, urlsplit

TOKEN = "mock-orca-token"
# Match the server's JavaScript trim() when counting message characters.
JS_WHITESPACE = "\t\n\v\f\r \xa0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200a\u2028\u2029\u202f\u205f\u3000\ufeff"
BOT = "メインBot"
HOME_ID = "00000000-0000-4000-8000-000000000001"
REVIEW_ID = "00000000-0000-4000-8000-000000000002"
START_MS = int(time.time() * 1000)
SUMMARY = {
    "runAt": START_MS - 12 * 60_000,
    "content": (
        "# 午前の状況まとめ\n\n"
        "・ショート担当：次の動画の下書きができました。\n"
        "・GBP投稿：週末のお知らせは公開準備まで完了しました。\n"
        "・メール秘書：急ぎのメールはありません。\n\n"
        "## 確認してほしいこと\n"
        "週末のお知らせを、今日の夕方と明日の朝のどちらに公開するか決めてください。"
    ),
    "bot": BOT,
    "chatId": HOME_ID,
}
QUOTA = {"display": "used", "providers": [
    {"id": "claude", "name": "Claude Code", "plan": "max_5x", "windows": [
        {"group": None, "minutes": 300, "usedPercent": 36, "resetsAt": START_MS + 130 * 60_000},
        {"group": None, "minutes": 10080, "usedPercent": 28, "resetsAt": START_MS + 5 * 86_400_000},
        {"group": "Fable", "minutes": 10080, "usedPercent": 5, "resetsAt": START_MS + 5 * 86_400_000}]},
    {"id": "codex", "name": "Codex", "plan": "prolite", "windows": [
        {"group": None, "minutes": 10080, "usedPercent": 25, "resetsAt": START_MS + 4 * 86_400_000}]},
    {"id": "antigravity", "name": "Antigravity", "plan": None, "windows": [
        {"group": "Gemini", "minutes": 10080, "usedPercent": 93, "resetsAt": START_MS + 2 * 86_400_000},
        {"group": "Gemini", "minutes": 300, "usedPercent": 11, "resetsAt": START_MS + 20 * 60_000},
        {"group": "Claude/GPT", "minutes": 10080, "usedPercent": 0, "resetsAt": None}]}]}
BOT_FIXTURES = {
    BOT: ("全体の進行と相談", "A1"),
    "文字起こし担当": ("音声を文章に", "T1"),
    "GBP投稿": ("Google マップのお知らせ", "O1"),
    "整体院発信": ("整体院のお知らせ", "L2"),
    "メール秘書": ("メールの整理", "P3"),
    "ショート担当": ("短い動画の企画", "N1"),
}
BOTS = [
    {
        "id": f"mock-bot-{index}",
        "name": name,
        "specialty": specialty,
        "avatar": f"mascot:{mascot}",
        "paused": False,
        "needsYou": int(name == BOT),
    }
    for index, (name, (specialty, mascot)) in enumerate(BOT_FIXTURES.items(), 1)
]
CHATS = {BOT: [
    {
        "id": REVIEW_ID,
        "title": "週末のお知らせ",
        "home": False,
        "lastActivityAt": START_MS - 60_000,
        "lastAsked": "公開する時間を相談したいです。",
        "lastSaid": "今日の夕方と明日の朝のどちらに公開しますか？",
    },
    {
        "id": HOME_ID,
        "title": "メインBotとの会話",
        "home": True,
        "lastActivityAt": START_MS - 5 * 60_000,
        "lastAsked": "今日の進み具合を教えて",
        "lastSaid": "午前中の作業がまとまりました。確認が必要なのは週末のお知らせの公開時間だけです。",
    },
]}
ITEM = {
    "bot": BOT,
    "number": 7,
    "title": "週末のお知らせの公開時間",
    "status": "needs_you",
    "chatId": REVIEW_ID,
}
ITEM2 = {"bot": BOT, "number": 8, "title": "投稿の仕上げ", "status": "needs_you", "chatId": HOME_ID}
MESSAGES = {
    HOME_ID: (
        "working",
        [
            {"kind": "message", "role": "user", "text": "今日の進み具合を教えて。先に確認しておくとよいことがあれば、理由も知りたいです。"},
            {"kind": "tool", "name": "状況の確認", "state": "done"},
            {
                "kind": "message",
                "role": "assistant",
                "text": (
                    "午前の作業がまとまりました。\n\n"
                    "ショート担当は次の動画の下書きを作成し、GBP投稿では週末のお知らせの準備が整いました。"
                    "メール秘書からは、今日中に返事が必要なメールはないと報告がありました。\n\n"
                    "確認が必要なのは週末のお知らせの公開時間です。今日の夕方なら早めに周知でき、"
                    "明日の朝なら開店前に見てもらいやすくなります。"
                ),
            },
            {"kind": "message", "role": "user", "text": (
                "──── From: ORCA_SESSION_ID:8AA7C62A (orca_session_id:8aa7c62a) (handoff) ────\n"
                "Subject: 週末のお知らせの下書きを確認してください\n"
                "下書きができました。公開時間は夕方か朝のどちらかです。\n"
                "[Reply: orca orchestration reply --id msg_1 --body \"...\"]\n"
                "────────────────────────────────────────\n\n"
                "[Orca: if this needs an answer, give it on the item with `orca bot item comment <n> --text '...'`.]")},
            {"kind": "message", "role": "assistant", "text": "NO_REPLY"},
            {"kind": "message", "role": "user", "text": "夕方で進めて。[Orca: ってメモが見えるのは直したい]"},
            {"kind": "message", "role": "assistant", "text": "夕方で進めます。"},
        ],
    ),
    REVIEW_ID: (
        "done",
        [
            {"kind": "message", "role": "user", "text": "週末のお知らせを公開する時間を相談したいです。"},
            {"kind": "message", "role": "assistant", "text": "今日の夕方と明日の朝のどちらに公開しますか？"},
        ],
    ),
}

for number, (name, hours, preview) in enumerate((
    ("文字起こし担当", 6, "前編と後編をまとめた要約を作りました。確認をお願いします。"),
    ("GBP投稿", 19, "週末のお知らせを用意しました。公開時間の確認をお願いします。"),
    ("整体院発信", 22, "前の担当から引き継ぎ、来週のお知らせを下書きにしました。"),
    ("メール秘書", 23, "宣伝メールを整理しました。急ぎの返信が必要なメールはありません。"),
    ("ショート担当", 7, "「会話が長くなると噛み合わなくなる理由」の構成案を作りました。"),
), 3):
    chat_id = f"00000000-0000-4000-8000-{number:012d}"
    CHATS[name] = [{
        "id": chat_id, "title": None, "home": True,
        "lastActivityAt": START_MS - hours * 3_600_000, "lastSaid": preview,
    }]
    MESSAGES[chat_id] = ("done", [{"kind": "message", "role": "assistant", "text": preview}])

TRANSCRIPT_ID = "00000000-0000-4000-8000-000000000008"
TRANSCRIPT_REPLY = "前編と後編をまとめた要約を作りました。確認をお願いします。"
CHATS["文字起こし担当"].append({
    "id": TRANSCRIPT_ID, "title": "YouTube 立ち上げ秘話の文字起こし", "home": False,
    "lastActivityAt": CHATS["文字起こし担当"][0]["lastActivityAt"], "lastSaid": TRANSCRIPT_REPLY,
})
MESSAGES[TRANSCRIPT_ID] = ("done", [{"kind": "message", "role": "assistant", "text": TRANSCRIPT_REPLY}])



def png(width, height, top, bottom):
    """A vertical gradient with a grid, enough to see the aspect ratio and pinch zoom."""
    rows = []
    for y in range(height):
        color = bytes(round(a + (b - a) * y / max(1, height - 1)) for a, b in zip(top, bottom))
        line = bytearray(color * width)
        if y % 100 < 4:
            line[:] = b"\xff" * (3 * width)
        else:
            for x in range(0, width, 100):
                line[3 * x:3 * x + 12] = b"\xff" * 12
        rows.append(b"\0" + bytes(line))
    chunk = lambda kind, data: struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)) +
            chunk(b"IDAT", zlib.compress(b"".join(rows), 1)) + chunk(b"IEND", b""))


IMAGES_ID = "00000000-0000-4000-8000-000000000009"
IMAGES = {"a" * 32: png(1600, 900, (234, 120, 60), (60, 40, 120)),
          "b" * 32: png(1080, 2400, (40, 110, 160), (230, 230, 210))}
CHATS[BOT].append({
    "id": IMAGES_ID, "title": "サムネイルの確認", "home": False,
    "lastActivityAt": START_MS - 30 * 60_000, "lastSaid": "サムネイルを2案作りました。",
})
MESSAGES[IMAGES_ID] = ("done", [
    {"kind": "message", "role": "user", "text": "[image]\nこのスクショの雰囲気でサムネイルを作って",
     "images": [{"id": "c" * 32, "name": "スクリーンショット 2026-11-29.png", "alt": None}]},
    {"kind": "message", "role": "assistant", "text": "サムネイルを2案作りました。\n[image]\n[image]\n横長が YouTube 用、縦長がショート用です。",
     "images": [{"id": "a" * 32, "name": "thumb-wide.png", "alt": "横長のサムネイル"},
                {"id": "b" * 32, "name": "thumb-tall.png", "alt": None}]},
    {"kind": "message", "role": "assistant", "text": "[image]",
     "images": [{"id": "a" * 32, "name": "thumb-wide.png", "alt": None}]},
])
# A working chat that gains a tool row or an image message every few seconds after it is first opened.
GROWING_ID = "00000000-0000-4000-8000-000000000010"
GROWING_STARTED = []
CHATS[BOT].append({
    "id": GROWING_ID, "title": "スライドの確認（作業中）", "home": False,
    "lastActivityAt": START_MS - 40 * 60_000, "lastSaid": "スライドを1枚ずつ確認しています。",
})
MESSAGES[GROWING_ID] = ("working", [
    {"kind": "message", "role": "assistant", "text": "1枚目です。\n[image]",
     "images": [{"id": "b" * 32, "name": "slide-01.png", "alt": None}]},
])


def growing_entries():
    if not GROWING_STARTED:
        GROWING_STARTED.append(time.monotonic())
    added = min(60, int((time.monotonic() - GROWING_STARTED[0]) / 4))
    extra = [{"kind": "tool", "name": "スライドを書き出し", "state": "done"} if n % 2 == 0 else
             {"kind": "message", "role": "assistant", "text": f"{n // 2 + 2}枚目です。\n[image]",
              "images": [{"id": "a" * 32 if n % 4 == 1 else "b" * 32, "name": f"slide-{n // 2 + 2:02}.png", "alt": None}]}
             for n in range(added)]
    return MESSAGES[GROWING_ID][1] + extra

LOCK = Lock()
WORKING_UNTIL = {}


MIB = 1024 * 1024
COMMANDS = [
    {"name": "clear", "kind": "conversation", "description": "会話をリセット"},
    {"name": "compact", "kind": "conversation", "description": "会話を圧縮", "argumentHint": "[指示]"},
    {"name": "model", "kind": "option", "description": "モデルを変更"},
    {"name": "effort", "kind": "option", "description": "推論強度を変更"},
    {"name": "help", "kind": "text", "description": "ヘルプを表示"},
]
SKILLS = [{"name": "review", "description": "変更をレビュー", "path": "/skills/review/SKILL.md"},
          {"name": "notes", "description": "ノートを書く", "path": None}]
CHOICES = {"model": [("standard", "Standard"), ("fast", "Fast")],
           "effort": [("low", "低"), ("high", "高")]}
OPTIONS = {}
UPLOADS = {}


def chat_state(chat_id):
    if chat_id in WORKING_UNTIL:
        return "working" if time.monotonic() < WORKING_UNTIL[chat_id] else "done"
    return MESSAGES[chat_id][0]


def bot_list():
    result = []
    for bot in BOTS:
        chats = CHATS.get(bot["name"], [])
        latest = max(chats, key=lambda chat: chat["lastActivityAt"], default={})
        working = any(chat_state(chat["id"]) == "working" for chat in chats)
        result.append(dict(bot, working=working, activeWork="状況を確認中" if working else None,
                           lastActivityAt=latest.get("lastActivityAt"), lastSaid=latest.get("lastSaid")))
    return result


def board_snapshot():
    sessions = []
    bots = bot_list()
    for bot in bots:
        base = {"bot": bot["name"], "avatar": bot["avatar"]}
        for chat in CHATS.get(bot["name"], []):
            if chat_state(chat["id"]) == "working":
                sessions.append(dict(base, kind="worker", title="進捗確認", tool="read", chatId=None))
                sessions.append(dict(base, kind="chat", title=chat.get("title") or "チャット", chatId=chat["id"]))
    tasks = [dict(ITEM, avatar="mascot:A1", lastActivityAt=START_MS - 60_000),
             dict(bot=BOT, avatar="mascot:A1", number=8, title="下書きを作成", status="in_progress", chatId=HOME_ID),
             dict(bot=BOT, avatar="mascot:A1", number=9, title="来週の予定を確認", status="planned", chatId=None)]
    now = int(time.time() * 1000)
    # Never before local midnight: right after it the done rows would leave "today" and the strip would change.
    midnight = int(time.mktime(time.localtime()[:3] + (0, 0, 0, 0, 0, -1)) * 1000)
    row = lambda n, t, r=None, ago=0: {"bot": BOT, "avatar": "mascot:A1", "number": n, "title": t, "result": r,
                                       "closedAt": max(now - ago, midnight + n)}
    activity = {"waiting": {"count": 2, "rows": [row(7, "週末のお知らせの公開時間"), row(8, "投稿の仕上げ")]},
                "working": {"count": 1, "rows": [row(9, "来週の予定を確認")]},
                "done": {"count": 2, "rows": [row(3, "下書きを作成", "2案を用意しました", 3_600_000),
                                              row(2, "メールの整理", "急ぎはありません", 7_200_000)]}}
    return {"updatedAt": int(time.time() * 1000), "bots": bots, "sessions": sessions, "tasks": tasks, "activity": activity}


def chat_options(chat_id):
    selected = OPTIONS.get(chat_id, {})
    return {key: {"current": selected.get(key, choices[0][0]),
                  "choices": [{"value": v, "label": label} for v, label in choices]}
            for key, choices in CHOICES.items()}


def attachment_names(body, operation, chat_id, json_bytes):
    if operation == "start":
        files = body.get("inlineAttachments", [])
        if not isinstance(files, list) or len(files) > 5:
            raise ValueError()
        total = 0
        names = []
        for file in files:
            if not isinstance(file, dict) or not isinstance(file.get("name"), str) or not file["name"]:
                raise ValueError()
            encoded = file.get("contentBase64")
            if not isinstance(encoded, str):
                raise ValueError()
            size = len(base64.b64decode(encoded, validate=True))
            total += size
            if not 0 < size <= 15 * MIB or total > 20 * MIB:
                raise ValueError()
            json_bytes -= len(encoded)
            names.append(file["name"])
        if json_bytes > 64 * 1024:
            raise ValueError()
        return names
    files = body.get("attachments", [])
    skills = body.get("skills", [])
    if not isinstance(files, list) or len(files) > 10 or not isinstance(skills, list) or len(skills) > 16:
        raise ValueError()
    for skill in skills:
        if not isinstance(skill, dict) or not any(
            ref["path"] and ref["path"] == skill.get("path") and ref["name"] == skill.get("name") for ref in SKILLS
        ):
            raise ValueError()
    names = []
    for file in files:
        if not isinstance(file, dict) or not isinstance(file.get("path"), str):
            raise ValueError()
        ref = UPLOADS.get((chat_id, file["path"]))
        if not ref or file.get("kind") != ref["kind"]:
            raise ValueError()
        names.append(ref["name"])
    return names


class MockHandler(BaseHTTPRequestHandler):
    def reply(self, status, data, allow=None):
        body = json.dumps(data, ensure_ascii=False).encode("utf-8", "backslashreplace")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        if allow:
            self.send_header("Allow", allow)
        self.end_headers()
        self.wfile.write(body)

    def authorized(self):
        authorization = self.headers.get("Authorization", "").encode("utf-8")
        if hmac.compare_digest(authorization, f"Bearer {TOKEN}".encode("utf-8")):
            return True
        self.reply(401, {"error": "unauthorized"})
        return False

    def method_not_allowed(self, allowed):
        self.reply(405, {"error": "bad_request"}, allow=allowed)

    def events(self):
        def state():
            with LOCK:
                return (ITEM["status"], SUMMARY["runAt"], tuple(
                    (chat["id"], chat.get("lastActivityAt"), chat.get("lastSaid"))
                    for chats in CHATS.values() for chat in chats), tuple(
                        (chat["id"], chat_state(chat["id"])) for chats in CHATS.values() for chat in chats))

        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        previous = state()
        line = f'event: ready\ndata: {json.dumps({"at": int(time.time() * 1000)})}\n\n'
        try:
            while True:
                self.wfile.write(line.encode())
                self.wfile.flush()
                time.sleep(1)
                current = state()
                changes = {k: a != b for k, a, b in zip(("items", "summary", "bots", "board"), previous, current)}
                changes["board"] |= changes["items"] or changes["bots"]
                previous = current
                line = (f'event: change\ndata: {json.dumps(dict(changes, at=int(time.time() * 1000)))}\n\n'
                        if any(changes.values()) else ": ping\n\n")
        except (BrokenPipeError, ConnectionResetError):
            return

    def do_GET(self):
        if not self.authorized():
            return
        url = urlsplit(self.path)
        path = [unquote(part) for part in url.path.split("/")[1:]]
        if path == ["api", "events"]:
            self.events()
            return
        if path[:4] == ["api", "bots", BOT, "chats"] and path[5:6] == ["images"] and len(path) == 7:
            body = IMAGES.get(path[6]) if path[4] in (IMAGES_ID, GROWING_ID) else None
            if body is None:
                self.reply(404, {"error": "not_found"})
                return
            time.sleep(0.5)
            self.send_response(200)
            self.send_header("Content-Type", "image/png")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        with LOCK:
            match path:
                case ["api", "health"]:
                    data = {"ok": True}
                case ["api", "bots"]:
                    data = {"bots": bot_list()}
                case ["api", "board"]:
                    data = board_snapshot()
                case ["api", "bots", name, "chats"] if name in BOT_FIXTURES:
                    data = {"chats": sorted(
                        (dict(chat, working=chat_state(chat["id"]) == "working") for chat in CHATS.get(name, [])),
                        key=lambda chat: chat.get("lastActivityAt", 0), reverse=True
                    )}
                case ["api", "bots", name, "chats", chat_id, "messages"] if any(
                    chat["id"] == chat_id for chat in CHATS.get(name, [])
                ):
                    state = chat_state(chat_id)
                    entries = growing_entries() if chat_id == GROWING_ID else MESSAGES[chat_id][1]
                    limit = parse_qs(url.query).get("limit", ["100"])[0]
                    try:
                        limit = max(1, min(100, int(limit)))
                    except ValueError:
                        limit = 100
                    workers = [{"title": "進捗確認", "tool": "read"}] if state == "working" else []
                    data = {"state": state, "entries": entries[-limit:], "activeWorkers": workers}
                case ["api", "bots", name, "chats", chat_id, "commands"] if any(
                    chat["id"] == chat_id for chat in CHATS.get(name, [])
                ):
                    if self.server.write_failure == "503":
                        self.reply(503, {"error": "write_unavailable"})
                        return
                    data = {"commands": COMMANDS, "skills": SKILLS, "options": chat_options(chat_id)}
                case ["api", "bots", _, "chats", _, "command" | "attachments"]:
                    self.method_not_allowed("POST")
                    return
                case ["api", "items"]:
                    data = {"items": (
                        [{**ITEM, "lastActivityAt": START_MS - 60_000}, {**ITEM2, "lastActivityAt": START_MS - 120_000}]
                        if ITEM["status"] == "needs_you" else []
                    )}
                case ["api", "items", name, "7"] if name == BOT:
                    data = {
                        **ITEM,
                        "question": {
                            "text": "週末のお知らせは下書きができています。いつ公開しますか？",
                            "options": ["今日の18:00に公開する", "明日の9:00に公開する"],
                            "reason": "夕方は来院前の方に見てもらいやすく、朝は通勤時間に読まれやすい傾向があります。",
                            "questions": [{"prompt": "いつ公開しますか？", "recommended": 0, "options": [
                                {"label": "今日の18:00に公開する", "detail": "仕事帰りの時間帯に届きます"},
                                {"label": "明日の9:00に公開する", "detail": "開店前の時間帯に届きます"}]}],
                        } if ITEM["status"] == "needs_you" else None,
                    }
                case ["api", "items", name, "8"] if name == BOT:
                    data = {**ITEM2, "question": {
                        "text": "投稿の仕上げ", "options": [], "reason": "公開前に2点だけ決めてください。",
                        "questions": [
                            {"prompt": "いつ公開しますか？", "recommended": 0, "options": [
                                {"label": "今日の18:00", "detail": "仕事帰りに届く"}, {"label": "明日の9:00", "detail": "開店前に届く"}]},
                            {"prompt": "写真は付けますか？", "options": [{"label": "付ける"}, {"label": "付けない"}]}]}}
                case ["api", "summary"]:
                    data = {"summary": SUMMARY}
                case ["api", "quota"]:
                    data = QUOTA
                case ["api", "items", _, _, "answer"]:
                    self.method_not_allowed("POST")
                    return
                case _:
                    self.reply(404, {"error": "not_found", "message": "対象が見つかりません。"})
                    return
            self.reply(200, data)

    def upload_size(self, length):
        if self.headers.get("Transfer-Encoding", "").lower() != "chunked":
            if not 0 < length <= 20 * MIB or len(self.rfile.read(length)) != length:
                raise ValueError()
            return length
        size = 0
        while True:
            count = int(self.rfile.readline(128).split(b";", 1)[0].strip(), 16)
            if count < 0 or count > 20 * MIB - size:
                raise ValueError()
            if len(self.rfile.read(count)) != count or self.rfile.read(2) != b"\r\n":
                raise ValueError()
            if not count:
                if not size:
                    raise ValueError()
                return size
            size += count

    def do_POST(self):
        if not self.authorized():
            return
        path = [unquote(part) for part in urlsplit(self.path).path.split("/")[1:]]
        match path:
            case ["api", "bots", name, "chats"]:
                operation = "start"
            case ["api", "bots", name, "chats", chat_id, "messages" | "command" | "attachments" as operation]:
                pass
            case ["api", "bots", _, "chats", _, "commands"]:
                self.method_not_allowed("GET")
                return
            case ["api", "items", name, "7", "answer"] if name == BOT:
                operation = "answer"
                chat_id = REVIEW_ID
            case ["api", "bots" | "items" | "summary" | "board" | "quota"] | ["api", "items", _, _]:
                self.method_not_allowed("GET")
                return
            case _:
                self.reply(404, {"error": "not_found", "message": "対象が見つかりません。"})
                return
        if name not in BOT_FIXTURES:
            self.reply(404, {"error": "not_found", "message": "対象が見つかりません。"})
            return

        try:
            length = int(self.headers.get("Content-Length", "0"))
            content_type = self.headers.get("Content-Type", "").split(";", 1)[0].strip().lower()
            if operation == "attachments":
                file_name = unquote(self.headers.get("X-File-Name", ""), errors="strict")
                if not file_name.strip() or len(file_name.encode("utf-16-le")) > 512 or content_type.startswith("multipart/"):
                    raise ValueError()
                length = self.upload_size(length)
            else:
                limit = 28 * MIB if operation == "start" else 64 * 1024
                if content_type != "application/json" or not 0 < length <= limit:
                    raise ValueError()
                body = json.loads(self.rfile.read(length).decode("utf-8-sig"))
                if not isinstance(body, dict):
                    raise ValueError()
                if operation == "command":
                    command = body.get("name")
                    arg = body.get("argument", "")
                    if (not isinstance(arg, str) or
                        not (command == "clear" and not arg or command == "compact" and len(arg) <= 10000 or
                             isinstance(command, str) and arg in dict(CHOICES.get(command, [])))):
                        raise ValueError()
                else:
                    names = []
                    if operation in ("start", "messages"):
                        with LOCK:
                            names = attachment_names(body, operation, chat_id if operation == "messages" else None, length)
                    message = body.get("text", "")
                    if not isinstance(message, str):
                        raise ValueError()
                    trimmed = message.strip(JS_WHITESPACE)
                    if (not trimmed and not names) or len(trimmed) > 10000:
                        raise ValueError()
                    if operation == "answer" and len(message.encode("utf-16-le", "surrogatepass")) // 2 > 8000:
                        raise ValueError()
                    if names:
                        message = (message + "\n" + " ".join("@" + n for n in names)).strip()
                        trimmed = message.strip(JS_WHITESPACE)
        except ValueError:
            self.reply(400, {"error": "bad_request", "message": "入力内容を確認してください。"})
            return

        time.sleep(self.server.write_delay)
        failure = self.server.write_failure
        with LOCK:
            if failure == "503":
                self.reply(503, {"error": "write_unavailable"})
                return
            if failure == "409":
                if operation == "answer":
                    finish_item()
                self.reply(409, {"error": "conflict", "message": "状態が変わりました。"})
                return
            if failure == "502":
                self.reply(502, {"error": "orca_failed", "message": "Orca に送れませんでした。"})
                return
            if operation == "start":
                chat_id = str(uuid4())
                CHATS.setdefault(name, []).insert(0, {
                    "id": chat_id,
                    "title": trimmed.splitlines()[0][:60],
                    "home": False,
                })
                MESSAGES[chat_id] = ("done", [])
            chat = next((chat for chat in CHATS.get(name, []) if chat["id"] == chat_id), None)
            if not chat:
                self.reply(404, {"error": "not_found", "message": "対象が見つかりません。"})
                return
            if operation == "answer" and ITEM["status"] != "needs_you":
                self.reply(409, {"error": "conflict", "message": "状態が変わりました。"})
                return

            if operation == "attachments":
                path = f"/mock-store/{chat_id}/{uuid4()}/{file_name}"
                mime = mimetypes.guess_type(file_name)[0] or ""
                kind = "image" if content_type.startswith("image/") or mime.startswith("image/") else "file"
                ref = {"path": path, "name": file_name, "kind": kind, "byteLength": length}
                UPLOADS[chat_id, path] = ref
                if failure != "unknown_result":
                    self.reply(201, ref)
                    return
            elif operation == "command":
                if command == "clear":
                    MESSAGES[chat_id][1].clear()
                elif command == "compact":
                    MESSAGES[chat_id][1].append({"kind": "tool", "name": "会話を圧縮", "state": "done"})
                else:
                    OPTIONS.setdefault(chat_id, {})[command] = arg
            else:
                chat["lastAsked"] = message
                MESSAGES[chat_id][1].append({"kind": "message", "role": "user", "text": message})
                WORKING_UNTIL[chat_id] = time.monotonic() + 8

            chat["lastActivityAt"] = int(time.time() * 1000)
            if operation == "answer":
                finish_item()

        if failure == "unknown_result":
            self.reply(502, {
                "error": "unknown_result",
                "message": "送れたか確認できませんでした。会話を更新して確かめてください。",
            })
        elif operation == "start":
            self.reply(201, {"chatId": chat_id})
        else:
            self.reply(200 if operation in ("command", "answer") else 202, {"ok": True})


def finish_item():
    ITEM["status"] = "done"
    next(bot for bot in BOTS if bot["name"] == BOT)["needsYou"] = 0


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=8787)
    parser.add_argument("--write-failure", choices=("409", "502", "503", "unknown_result"),
                        help="Inject this failure for POST requests (503 also applies to the commands list)")
    parser.add_argument("--write-delay", type=float, default=0, metavar="SECONDS",
                        help="Delay POST replies, including injected failures")
    options = parser.parse_args()
    if options.write_delay < 0:
        parser.error("--write-delay must be non-negative")
    with ThreadingHTTPServer(("127.0.0.1", options.port), MockHandler) as server:
        server.write_failure = options.write_failure
        server.write_delay = options.write_delay
        print(f"Mock API listening on 127.0.0.1:{server.server_port}", flush=True)
        server.serve_forever()
