#!/usr/bin/env python3
"""
Ptilo — Telegram bridge (bring-your-own credentials).

A lite Telethon client for group / world chats and topic-wise forums.
Nothing is sent to Ptilo's servers (there are none). You supply your own
Telegram API id + hash from https://my.telegram.org and your phone number;
all sessions and code exchange happen locally between this script and Telegram.

Why Telethon on Android: Termux + python already runs ptilo.py. This bridge
is a separate Termux-side tool the Android app can launch via the existing
RUN_COMMAND / cloud-shell mechanism, or you can run it directly in Termux.

Commands:
    tg setup                  store api_id / api_hash / phone locally (~/.ptilo-tg.json)
    tg login                  request a login code and sign in (interactive)
    tg dialogs [limit]        list chats / groups / forums you belong to
    tg send <chat> <text>     send a message.  chat = username or id.
                              Topic/forum:  <chat>#<topic_id>   e.g.  @sci-lab#42
    tg sendfile <chat> <file> send a file to a chat (topic form also works)
    tg join <invite-link>     join a group/channel by invite link
    tg me                     show your own account info

All network goes straight to Telegram's MTProto servers; Ptilo never sees your
messages, keys, or files.
"""
import json
import os
import sys
from typing import List, Optional

CONFIG_PATH = os.path.expanduser("~/.ptilo-tg.json")
SESSION_NAME = "ptilo_telegram"


def _err(msg: str) -> int:
    print(f"error: {msg}", file=sys.stderr)
    return 1


def _ok(msg: str) -> int:
    print(msg)
    return 0


def _load_config() -> dict:
    if not os.path.exists(CONFIG_PATH):
        return {}
    try:
        with open(CONFIG_PATH, "r") as f:
            return json.load(f)
    except Exception:
        return {}


def _save_config(cfg: dict) -> None:
    with open(CONFIG_PATH, "w") as f:
        json.dump(cfg, f, indent=2)
    try:
        os.chmod(CONFIG_PATH, 0o600)
    except Exception:
        pass


def _require_telethon() -> object:
    try:
        from telethon import TelegramClient, events
        from telethon.tl.types import InputPeerChannel, InputPeerChat, InputPeerUser
        return TelegramClient, InputPeerChannel, InputPeerChat, InputPeerUser
    except Exception as e:
        print("telethon is not installed. Install it first:", file=sys.stderr)
        print("    pip install telethon", file=sys.stderr)
        print(f"    ({e})", file=sys.stderr)
        sys.exit(1)


async def _client(api_id: int, api_hash: str, phone: str):
    TelegramClient, _, _, _ = _require_telethon()
    client = TelegramClient(SESSION_NAME, api_id, api_hash)
    await client.start(phone=phone)
    return client


def cmd_setup(args: List[str]) -> int:
    """Interactively store api_id, api_hash, phone."""
    try:
        api_id = int(input("Telegram API id (from my.telegram.org): ").strip())
    except Exception:
        return _err("api_id must be a number")
    api_hash = input("Telegram API hash: ").strip()
    phone = input("Phone number (with country code, e.g. +1...): ").strip()
    if not api_hash or not phone:
        return _err("api_hash and phone are required")
    cfg = {"api_id": api_id, "api_hash": api_hash, "phone": phone}
    _save_config(cfg)
    print(f"saved to {CONFIG_PATH} (chmod 600)")
    return _ok("setup complete — run 'ptilo.py tg login' next")


def cmd_login(args: List[str]) -> int:
    import asyncio
    cfg = _load_config()
    if not cfg.get("api_id") or not cfg.get("api_hash"):
        return _err("not configured — run 'ptilo.py tg setup' first")
    phone = cfg.get("phone") or input("Phone number: ").strip()

    async def _go():
        TelegramClient, _, _, _ = _require_telethon()
        client = TelegramClient(SESSION_NAME, int(cfg["api_id"]), cfg["api_hash"])
        await client.start(phone=phone)
        me = await client.get_me()
        print(f"signed in as {me.first_name} ({me.phone})  id={me.id}")
        await client.disconnect()

    asyncio.run(_go())
    return 0


def _resolve_chat(client, chat: str):
    """Resolve a chat specifier to an entity. Supports 'username#topic_id'."""
    topic_id = None
    if "#" in chat:
        chat, topic_id = chat.split("#", 1)
        topic_id = int(topic_id)
    entity = client.get_entity(chat)
    return entity, topic_id


def cmd_dialogs(args: List[str]) -> int:
    import asyncio
    cfg = _load_config()
    if not cfg.get("api_id"):
        return _err("not configured — run 'ptilo.py tg setup' first")
    limit = int(args[0]) if args else 50

    async def _go():
        TelegramClient, _, _, _ = _require_telethon()
        client = TelegramClient(SESSION_NAME, int(cfg["api_id"]), cfg["api_hash"])
        await client.start(phone=cfg.get("phone"))
        count = 0
        async for d in client.iter_dialogs(limit=limit):
            ent = d.entity
            kind = "group" if getattr(ent, "megagroup", False) or getattr(ent, "gigagroup", False) else "chat"
            if getattr(ent, "forum", False):
                kind = "forum"
            if getattr(ent, "channel", False) and not kind == "forum":
                kind = "channel"
            flag = " [topic-enabled]" if getattr(ent, "forum", False) else ""
            print(f"{d.id:>10}  {kind:8}  {(d.name or ent.title or '')[:60]}{flag}")
            count += 1
        if count == 0:
            print("(no dialogs)")
        await client.disconnect()

    asyncio.run(_go())
    return 0


def _send(client, chat: str, text: Optional[str] = None, file: Optional[str] = None):
    entity, topic_id = _resolve_chat(client, chat)
    kwargs = {}
    if topic_id is not None:
        kwargs["reply_to"] = topic_id
    if file:
        return client.send_file(entity, file, caption=text or "", **kwargs)
    return client.send_message(entity, text or "", **kwargs)


def cmd_send(args: List[str]) -> int:
    import asyncio
    if len(args) < 2:
        return _err("usage: tg send <chat> <text>")
    chat, text = args[0], args[1]
    cfg = _load_config()
    if not cfg.get("api_id"):
        return _err("not configured — run 'ptilo.py tg setup' first")

    async def _go():
        TelegramClient, _, _, _ = _require_telethon()
        client = TelegramClient(SESSION_NAME, int(cfg["api_id"]), cfg["api_hash"])
        await client.start(phone=cfg.get("phone"))
        try:
            msg = _send(client, chat, text=text)
            print(f"sent to {chat} (msg id {msg.id})")
        finally:
            await client.disconnect()

    asyncio.run(_go())
    return 0


def cmd_sendfile(args: List[str]) -> int:
    import asyncio
    if len(args) < 2:
        return _err("usage: tg sendfile <chat> <file>")
    chat, path = args[0], args[1]
    if not os.path.isfile(path):
        return _err(f"file not found: {path}")
    cfg = _load_config()
    if not cfg.get("api_id"):
        return _err("not configured — run 'ptilo.py tg setup' first")

    async def _go():
        TelegramClient, _, _, _ = _require_telethon()
        client = TelegramClient(SESSION_NAME, int(cfg["api_id"]), cfg["api_hash"])
        await client.start(phone=cfg.get("phone"))
        try:
            msg = _send(client, chat, text=None, file=path)
            print(f"sent {path} to {chat} (msg id {msg.id})")
        finally:
            await client.disconnect()

    asyncio.run(_go())
    return 0


def cmd_join(args: List[str]) -> int:
    import asyncio
    if not args:
        return _err("usage: tg join <invite-link>")
    link = args[0]
    cfg = _load_config()
    if not cfg.get("api_id"):
        return _err("not configured — run 'ptilo.py tg setup' first")

    async def _go():
        TelegramClient, _, _, _ = _require_telethon()
        client = TelegramClient(SESSION_NAME, int(cfg["api_id"]), cfg["api_hash"])
        await client.start(phone=cfg.get("phone"))
        try:
            from telethon.tl.functions.channels import JoinChannelRequest
            await client(JoinChannelRequest(link))
            print(f"joined {link}")
        except Exception as e:
            print(f"join failed: {e}", file=sys.stderr)
            return 1
        await client.disconnect()
        return 0

    return asyncio.run(_go())


def cmd_me(args: List[str]) -> int:
    import asyncio
    cfg = _load_config()
    if not cfg.get("api_id"):
        return _err("not configured — run 'ptilo.py tg setup' first")

    async def _go():
        TelegramClient, _, _, _ = _require_telethon()
        client = TelegramClient(SESSION_NAME, int(cfg["api_id"]), cfg["api_hash"])
        await client.start(phone=cfg.get("phone"))
        me = await client.get_me()
        print(json.dumps({
            "id": me.id,
            "phone": me.phone,
            "first_name": me.first_name,
            "last_name": me.last_name,
            "username": me.username,
        }, indent=2))
        await client.disconnect()

    asyncio.run(_go())
    return 0


COMMANDS = {
    "setup": cmd_setup,
    "login": cmd_login,
    "dialogs": cmd_dialogs,
    "send": cmd_send,
    "sendfile": cmd_sendfile,
    "join": cmd_join,
    "me": cmd_me,
}

USAGE = """Ptilo Telegram bridge (Telethon). Bring your own API id/hash from my.telegram.org.

Commands:
    setup                  store api_id / api_hash / phone locally
    login                  sign in interactively
    dialogs [limit]        list chats / groups / topic forums
    send <chat> <text>     send a message (<chat>#<topic_id> for a forum topic)
    sendfile <chat> <file> send a file to a chat
    join <invite-link>     join a group/channel by invite link
    me                     show your own account info

Examples:
    ptilo.py tg setup
    ptilo.py tg login
    ptilo.py tg dialogs 30
    ptilo.py tg send @sci-lab hello from ptilo
    ptilo.py tg send @sci-lab#42 "topic forum message"
    ptilo.py tg sendfile @sci-lab ~/results.csv
"""


def main(argv: List[str]) -> int:
    if not argv or argv[0] in ("-h", "--help", "help"):
        print(USAGE)
        return 0
    cmd = argv[0].lower()
    args = argv[1:]
    if cmd not in COMMANDS:
        print(USAGE)
        return _err(f"unknown command: {cmd}")
    return COMMANDS[cmd](args)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
