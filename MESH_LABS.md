# Ptilo — Mesh Labs: Distributed Group Lab Rooms over the Network

This document is the design for the next phase: turning Ptilo from a single-device
foreground daemon into a **mesh of Android devices** that form "lab rooms" and share
sensors, compute, and inference workloads over the local network (and, optionally, the
internet). Nothing here requires root, a cloud account, or a central server — the mesh
is peer-to-peer by default.

---

## 1. Core concepts

### Lab room
A room is a named logical group of Ptilo instances. Devices join a room by room ID
(and optional passphrase). All members of a room can:
- see each other's available sensors/modules,
- route OHWL v2 commands to any member,
- share inference/training workloads (distributed compute),
- publish/subscribe to room-wide sensor streams.

A device can be in multiple rooms simultaneously.

### Mesh overlay
Peers connect directly (TCP) after discovery. There is no central broker. If two peers
cannot reach each other directly (NAT), they can fall back to a relay rendezvous point
that any room member can volunteer to host.

### OHWL v2 over the network
The existing OHWL v2 little-endian protocol (loopback TCP `127.0.0.1:47820`) is reused
verbatim for peer-to-peer links. A network frame is prefixed with a 4-byte source
device ID so the receiver knows which member sent it. The same `ohl.py` / `ptilo.py`
SDK works over the network by pointing it at a remote host:port instead of localhost.

---

## 2. Protocol extensions (OHWL v2 network mode)

All existing OHWL v2 commands keep working. New network-specific commands:

| Command | Meaning |
|---------|---------|
| `0x40 ROOM_JOIN <room> [pass]` | Join (or create) a lab room |
| `0x41 ROOM_LEAVE <room>` | Leave a room |
| `0x42 ROOM_LIST` | List known rooms + members |
| `0x43 PEER_INFO` | Return this device's capabilities (sensors, modules, ABI, SDK) |
| `0x44 COMPUTE_OFFLOAD <module> <args>` | Ask the mesh to run a module on the best peer |
| `0x45 SENSOR_STREAM <module> <rate>` | Subscribe to a peer's sensor stream |

Discovery is out-of-band (UDP broadcast / mDNS), not part of OHWL v2 frames.

---

## 3. Discovery (no central server)

### UDP broadcast (LAN)
Each Ptilo instance broadcasts a presence beacon every ~5 s on UDP port `47821`:
```json
{
  "deviceId": "<16-hex random id>",
  "name": "Ptilo on Pixel 7",
  "port": 47820,
  "abi": "arm64-v8a",
  "sdk": 36,
  "rooms": ["kitchen-lab", "field-test"],
  "modules": [1,2,3,0x0A,0x11],
  "version": "0.21.0"
}
```
Any instance on the same subnet hearing a beacon adds that peer to its mesh. This works
without mDNS and without configuring static IPs.

### Optional mDNS / DNS-SD
For networks that block broadcast, advertise `_ptilo._tcp.local.` on port 47820.
Implemented as an optional feature flag (off by default).

### Manual peer add
If discovery fails (different subnets, VPN), a user can add a peer by `host:port` in the
mesh settings. This is the fallback for "legacy devices" that can't broadcast.

---

## 4. Room model and access control

- Room membership is tracked locally per device; there is no global room registry.
- A room creator can set an optional passphrase (stored as a hash, never sent in plain).
- Access Control (existing `AccessControl.kt`) applies per-connection: a peer must be on
  the requester's allowlist before its OHWL commands are executed.
- Every peer's OHWL `HELLO` includes a self-declared client label (existing consent gate),
  so network access is as explicit as local access.

---

## 5. Distributed compute (the "mesh lab")

This is the headline feature: a device can ask the room to run a module on behalf of it.

Example flow:
1. Phone A has no NPU pack; Phone B (in the same room) has a Qualcomm HTP pack installed.
2. A sends `COMPUTE_OFFLOAD 0x11 npu add.tflite 2.0,3.0` to the room.
3. B (capable peer) receives it, runs the inference locally, returns the OHWL v2 result.
4. A gets the result as if it ran locally.

The scheduler picks the peer advertising the needed module + accelerator. Ties broken by
latency (ping) then by device self-declared tier (ElasticHardwareProbe RAM tier).

Sensor fusion across rooms: multiple devices stream accelerometer/GPS to one "hub" device
that logs a combined dataset — useful for distributed environmental sensing.

---

## 6. Limitations and possible solutions

| Limitation | Why | Possible solution |
|------------|-----|-------------------|
| No internet tunneling by default | P2P only; NAT can block direct TCP | Volunteer relay peer in the room; user can port-forward 47820 |
| Discovery limited to LAN | UDP broadcast doesn't cross routers | Manual `host:port` add; optional mDNS; later, a rendezvous server |
| Battery/data cost | Continuous beacons + streaming drain battery | Adjustable beacon interval; stream only on demand; "metered network" mode |
| No encryption on peer links | OHWL v2 is plaintext over TCP | Enable TLS (Android `SSLSocket`) behind a "secure mesh" toggle; self-signed certs pinned by deviceId |
| Peer availability fluctuates | Phones sleep / leave the room | Result callbacks include peer id; caller retries with another capable peer; results cached briefly |
| Arm32 peer can't run 64-bit NPU packs | QNN is 64-bit only | Compute offload routes NPU jobs to 64-bit peers; arm32 peers handle sensors/CPU |
| Trust model is local allowlist | No central identity authority | Room passphrase + deviceId fingerprint shown on join; user verifies before allowing |

---

## 7. Future-proofing / community path

- **Discovery pluggable:** the beacon format is JSON; a contributor can swap UDP broadcast
  for mDNS, LoRa, Bluetooth, or an internet rendezvous without touching OHWL v2.
- **Room definitions are data:** rooms are just strings; anyone can create a room and
  invite peers by sharing the room ID.
- **Compute offload is opt-in:** a device only runs offloaded jobs if the user enables
  "allow remote compute" in mesh settings. Never automatic.
- **SDK parity:** `ptilo.py` gains `--host`/`--port` to talk to a remote Ptilo, so a
  Termux shell on one phone can drive another phone's sensors over the mesh.

---

## 8. Immediate next steps (implementation)

1. `MeshLabManager` — presence beacon (UDP), peer table, room join/leave.
2. `MeshLabActivity` — UI: list rooms, list peers, join a room, view peer capabilities.
3. `PeerSocket` — TCP client that speaks OHWL v2 to a remote Ptilo instance.
4. `COMPUTE_OFFLOAD` command in `ModuleRegistry` / `LiteRtModule` — route a module call to
   a capable peer and return the result.
5. `ptilo.py --host HOST --port PORT` SDK support for remote targets.

*Attribution: Gorky Abrol (ImmortalBeggar) and friends · MIT software · Telegram
https://t.me/Fellow_cultivators_chat_group*

---

## 9. Mesh Emergency Network (local + online)

When phones are near each other, routing every packet over the public internet is
wasteful, slow, and fails when the internet is down. Ptilo's mesh supports two
modes that operate simultaneously:

### 9.1 Local mesh (LAN / ad-hoc)
- UDP beacon on port 47821 discovers peers on the same subnet.
- Peer-to-peer TCP on 47820 carries OHWL v2 frames.
- No internet required. Works over Wi-Fi LAN, Wi-Fi Direct, or a phone hotspot.
- This is the preferred path — latency is milliseconds, not seconds.

### 9.2 Online mesh (internet relay)
- When two peers can't reach each other directly (NAT, different subnets, mobile
  data), any room member can volunteer as a **relay rendezvous point**.
- The relay forwards OHWL v2 frames between peers that exchanged IDs via the
  local beacon or a manual `host:port` add.
- Relay is opt-in and auditable; the relay operator sees metadata only, not
  payload contents (payloads are application OHWL frames).

### 9.3 Routing philosophy (Batman-inspired)
Ptilo's routing borrows ideas from B.A.T.M.A.N. (Better Approach To Mobile
Adhoc Networking):
- **Originator messages:** each node periodically announces its presence and the
  nodes it has heard from, so every peer builds a routing table ("which neighbor
  reaches which device").
- **Transmission quality:** links are ranked by recent success/latency; the best
  path is chosen automatically.
- **No central controller:** routing decisions are distributed; if a peer drops
  out, neighbors re-advertise and the table heals.

In Ptilo, this is implemented at the application layer (OHWL v2 frames), not the
kernel layer, so it works on unrooted Android without tun0/tap interfaces.

### 9.4 Emergency use case
A group in the field (no internet, or congested cellular):
1. All devices join the same lab room via local beacon.
2. Device A offloads a sensor-fusion or NPU inference job to Device B (which has
   the Qualcomm QNN pack).
3. If B leaves the LAN, the job transparently fails over to C via the online
   relay — or is reported as unavailable, honestly.

The user always sees which path (local vs relay) carried a result, and can prefer
local-only in settings.

---

*Attribution: Gorky Abrol (ImmortalBeggar) and friends · MIT software · Telegram
https://t.me/Fellow_cultivators_chat_group*
