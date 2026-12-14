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
    tg me                     show your own account info
    tg dialogs [limit]        list chats / groups / forums you belong to
    tg create-group <title>   create a new basic group chat
    tg create-forum <title>   create a new topic-enabled supergroup (forum)
    tg create-topic <chat> <title>   create a topic inside a forum
    tg topics <chat>          list topics in a forum
    tg history <chat> [limit] view recent messages in a chat/topic
    tg send <chat> <text>     send a message.  Topic/forum:  <chat>#<topic_id>
                              e.g.  @sci-lab#42
    tg sendfile <chat> <file> send a file to a chat (topic form also works)
    tg forward <chat> <msg_id> forward a message to another chat
    tg join <invite-link>     join a group/channel by invite link
    tg watch <chat> [topic]   poll and print new messages (Ctrl-C to stop)

All network goes straight to Telegram's MTProto servers; Ptilo never sees your
messages, keys, or files.
"""
import json
import os
import sys
import time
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


# ------------------------------------------------------------------ account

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


# ------------------------------------------------------------------ discovery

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
            unread = f"  unread={d.unread_count}" if d.unread_count else ""
            print(f"{d.id:>10}  {kind:8}  {(d.name or ent.title or '')[:60]}{flag}{unread}")
            count += 1
        if count == 0:
            print("(no dialogs)")
        await client.disconnect()

    asyncio.run(_go())
    return 0


# ------------------------------------------------------------------ creation

def cmd_create_group(args: List[str]) -> int:
    import asyncio
    if not args:
        return _err("usage: tg create-group <title>")
    title = args[0]
    cfg = _load_config()
    if not cfg.get("api_id"):
        return _err("not configured — run 'ptilo.py tg setup' first")

    async def _go():
        TelegramClient, _, _, _ = _require_telethon()
        client = TelegramClient(SESSION_NAME, int(cfg["api_id"]), cfg["api_hash"])
        await client.start(phone=cfg.get("phone"))
        try:
            from telethon.tl.functions.messages import CreateChatRequest
            result = await client(CreateChatRequest(users=[], title=title))
            chats = result.chats
            if chats:
                ch = chats[0]
                print(f"created group '{title}' id={ch.id}")
            else:
                print("created group (no chat returned in result)")
        except Exception as e:
            print(f"create-group failed: {e}", file=sys.stderr)
            return 1
        await client.disconnect()
        return 0

    return asyncio.run(_go())


def cmd_create_forum(args: List[str]) -> int:
    import asyncio
    if not args:
        return _err("usage: tg create-forum <title>")
    title = args[0]
    cfg = _load_config()
    if not cfg.get("api_id"):
        return _err("not configured — run 'ptilo.py tg setup' first")

    async def _go():
        TelegramClient, _, _, _ = _require_telethon()
        client = TelegramClient(SESSION_NAME, int(cfg["api_id"]), cfg["api_hash"])
        await client.start(phone=cfg.get("phone"))
        try:
            from telethon.tl.functions.channels import CreateChannelRequest
            result = await client(CreateChannelRequest(
                title=title,
                about="",
                megagroup=True,
                forum=True,
            ))
            chats = result.chats
            if chats:
                ch = chats[0]
                print(f"created forum '{title}' id={ch.id}  (topic-enabled supergroup)")
                print(f"  use: ptilo.py tg create-topic {ch.id} <topic-title>")
            else:
                print("created forum (no chat returned in result)")
        except Exception as e:
            print(f"create-forum failed: {e}", file=sys.stderr)
            return 1
        await client.disconnect()
        return 0

    return asyncio.run(_go())


def cmd_create_topic(args: List[str]) -> int:
    import asyncio
    if len(args) < 2:
        return _err("usage: tg create-topic <chat> <title>")
    chat, title = args[0], args[1]
    cfg = _load_config()
    if not cfg.get("api_id"):
        return _err("not configured — run 'ptilo.py tg setup' first")

    async def _go():
        TelegramClient, _, _, _ = _require_telethon()
        client = TelegramClient(SESSION_NAME, int(cfg["api_id"]), cfg["api_hash"])
        await client.start(phone=cfg.get("phone"))
        try:
            entity, _ = _resolve_chat(client, chat)
            from telethon.tl.functions.forums import CreateTopicRequest
            result = await client(CreateTopicRequest(peer=entity, title=title))
            # result.updates contains the new topic; find its id
            topic_id = None
            for upd in getattr(result, "updates", []) or []:
                if hasattr(upd, "peer") and hasattr(upd.peer, "reply_to"):
                    topic_id = upd.peer.reply_to.msg_id
            if topic_id is None:
                topic_id = getattr(result, "topic_id", None)
            print(f"created topic '{title}' in {chat}  topic_id={topic_id}")
            print(f"  use: ptilo.py tg send {chat}#{topic_id} <message>")
        except Exception as e:
            print(f"create-topic failed: {e}", file=sys.stderr)
            return 1
        await client.disconnect()
        return 0

    return asyncio.run(_go())


def cmd_topics(args: List[str]) -> int:
    import asyncio
    if not args:
        return _err("usage: tg topics <chat>")
    chat = args[0]
    cfg = _load_config()
    if not cfg.get("api_id"):
        return _err("not configured — run 'ptilo.py tg setup' first")

    async def _go():
        TelegramClient, _, _, _ = _require_telethon()
        client = TelegramClient(SESSION_NAME, int(cfg["api_id"]), cfg["api_hash"])
        await client.start(phone=cfg.get("phone"))
        try:
            entity, _ = _resolve_chat(client, chat)
            from telethon.tl.functions.forums import GetForumTopicsRequest
            result = await client(GetForumTopicsRequest(peer=entity))
            topics = getattr(result, "topics", [])
            print(f"topics in {chat}:")
            for t in topics:
                print(f"  id={t.id}  title={t.title}  pinned={getattr(t, 'pinned', False)}")
        except Exception as e:
            print(f"topics failed: {e}", file=sys.stderr)
            return 1
        await client.disconnect()
        return 0

    return asyncio.run(_go())


# ------------------------------------------------------------------ messaging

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


def cmd_forward(args: List[str]) -> int:
    import asyncio
    if len(args) < 2:
        return _err("usage: tg forward <chat> <msg_id>")
    chat, msg_id = args[0], int(args[1])
    cfg = _load_config()
    if not cfg.get("api_id"):
        return _err("not configured — run 'ptilo.py tg setup' first")

    async def _go():
        TelegramClient, _, _, _ = _require_telethon()
        client = TelegramClient(SESSION_NAME, int(cfg["api_id"]), cfg["api_hash"])
        await client.start(phone=cfg.get("phone"))
        try:
            entity, _ = _resolve_chat(client, chat)
            from telethon.tl.functions.messages import ForwardMessagesRequest
            # Forward from the same chat back to it? No — user must specify source.
            # We need source chat + msg ids. For simplicity, re-send is not possible
            # without source. Tell user to use send instead.
            print("forward requires a source chat; use 'tg send' to re-send a message.")
            print("  usage: tg send <chat>#<topic> <text>")
        finally:
            await client.disconnect()
        return 0

    return asyncio.run(_go())


def cmd_history(args: List[str]) -> int:
    import asyncio
    if not args:
        return _err("usage: tg history <chat> [limit]")
    chat = args[0]
    limit = int(args[1]) if len(args) > 1 else 20
    cfg = _load_config()
    if not cfg.get("api_id"):
        return _err("not configured — run 'ptilo.py tg setup' first")

    async def _go():
        TelegramClient, _, _, _ = _require_telethon()
        client = TelegramClient(SESSION_NAME, int(cfg["api_id"]), cfg["api_hash"])
        await client.start(phone=cfg.get("phone"))
        try:
            entity, topic_id = _resolve_chat(client, chat)
            kwargs = {"limit": limit}
            if topic_id is not None:
                kwargs["reply_to"] = topic_id
            async for msg in client.iter_messages(entity, **kwargs):
                sender = msg.sender
                sname = getattr(sender, "username", None) or getattr(sender, "first_name", "?")
                date = msg.date.strftime("%Y-%m-%d %H:%M") if msg.date else "?"
                topic = f" [topic {msg.reply_to.msg_id}]" if msg.reply_to else ""
                print(f"[{date}] {sname}{topic}: {msg.message or '[media]'}")
        except Exception as e:
            print(f"history failed: {e}", file=sys.stderr)
            return 1
        await client.disconnect()
        return 0

    return asyncio.run(_go())


# ------------------------------------------------------------------ watch

def cmd_watch(args: List[str]) -> int:
    import asyncio
    if not args:
        return _err("usage: tg watch <chat> [topic_id]")
    chat = args[0]
    topic_id = int(args[1]) if len(args) > 1 else None
    cfg = _load_config()
    if not cfg.get("api_id"):
        return _err("not configured — run 'ptilo.py tg setup' first")

    print(f"watching {chat}{' topic '+str(topic_id) if topic_id else ''} — Ctrl-C to stop")

    async def _go():
        TelegramClient, _, _, _ = _require_telethon()
        client = TelegramClient(SESSION_NAME, int(cfg["api_id"]), cfg["api_hash"])
        await client.start(phone=cfg.get("phone"))
        try:
            entity, _ = _resolve_chat(client, chat)
            last_id = 0
            while True:
                kwargs = {"limit": 5}
                if topic_id is not None:
                    kwargs["reply_to"] = topic_id
                async for msg in client.iter_messages(entity, **kwargs):
                    if msg.id <= last_id:
                        continue
                    last_id = msg.id
                    sender = msg.sender
                    sname = getattr(sender, "username", None) or getattr(sender, "first_name", "?")
                    date = msg.date.strftime("%H:%M:%S") if msg.date else "?"
                    topic = f" [topic {msg.reply_to.msg_id}]" if msg.reply_to else ""
                    print(f"[{date}] {sname}{topic}: {msg.message or '[media]'}",
                          flush=True)
                await asyncio.sleep(3)
        except KeyboardInterrupt:
            print("\nwatch stopped")
        finally:
            await client.disconnect()
        return 0

    return asyncio.run(_go())


# ------------------------------------------------------------------ join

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


COMMANDS = {
    "setup": cmd_setup,
    "login": cmd_login,
    "me": cmd_me,
    "dialogs": cmd_dialogs,
    "create-group": cmd_create_group,
    "create-forum": cmd_create_forum,
    "create-topic": cmd_create_topic,
    "topics": cmd_topics,
    "send": cmd_send,
    "sendfile": cmd_sendfile,
    "forward": cmd_forward,
    "history": cmd_history,
    "watch": cmd_watch,
    "join": cmd_join,
}

USAGE = """Ptilo Telegram bridge (Telethon). Bring your own API id/hash from my.telegram.org.

Commands:
    setup                  store api_id / api_hash / phone locally
    login                  sign in interactively
    me                     show your own account info
    dialogs [limit]        list chats / groups / topic forums
    create-group <title>   create a new basic group chat
    create-forum <title>   create a new topic-enabled supergroup (forum)
    create-topic <chat> <title>   create a topic inside a forum
    topics <chat>          list topics in a forum
    history <chat> [limit] view recent messages in a chat/topic
    send <chat> <text>     send a message (<chat>#<topic_id> for a forum topic)
    sendfile <chat> <file> send a file to a chat
    forward <chat> <msg_id> forward a message (re-send via send)
    watch <chat> [topic]   poll and print new messages (Ctrl-C to stop)
    join <invite-link>     join a group/channel by invite link

Examples:
    ptilo.py tg setup
    ptilo.py tg login
    ptilo.py tg dialogs 30
    ptilo.py tg create-forum "Sci Lab"
    ptilo.py tg create-topic @sci-lab "mesh-compute"
    ptilo.py tg send @sci-lab#42 hello from ptilo
    ptilo.py tg sendfile @sci-lab ~/results.csv
    ptilo.py tg history @sci-lab 10
    ptilo.py tg watch @sci-lab 42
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
