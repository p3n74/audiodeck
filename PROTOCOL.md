# AudioDeck link protocol

Version 1. IPv4 only. The Pad discovers the companion on the LAN, opens one WebSocket, and after a one-time trust exchange uses that socket for audio control.

## Ports

| Port | Transport | Purpose |
| --- | --- | --- |
| 47610 | UDP | Discovery probes and beacons |
| 47611 | TCP | WebSocket at path `/link` |

The companion binds both ports on every IPv4 interface. It does not open them to a public address on purpose; the Windows firewall prompt should be allowed for private networks only.

## Encoding

Every message is a single JSON object, UTF-8, with a `v` of `1` and a `type` string. Unknown fields are ignored. Unknown `type` values are ignored.

UDP datagrams are one JSON object and are not fragmented by this protocol. WebSocket messages are text frames.

## Discovery

The Pad sends a probe to the global broadcast, the subnet broadcast, and each other host in its subnet (capped at a `/24`):

```json
{"v":1,"type":"probe"}
```

The companion answers the probe's source address, and also beacons every 2 seconds to each interface's subnet broadcast. The beacon is the same shape either way:

```json
{"v":1,"type":"beacon","id":"<hostId>","name":"<computer name>","ip":"<interface ipv4>","port":47611}
```

`id` is a stable UUID chosen by the companion the first time it runs. `ip` is the address of the interface that emitted the beacon, so the Pad dials an address it can actually route to.

## Pairing

There is no code and no PC user interface. The companion stores at most one trusted Pad.

1. The Pad generates its own `deviceId` (UUID) and keeps it.
2. First WebSocket `hello` received while the companion has no pair is trusted. The companion generates a 32-byte token, hex-encoded, stores `deviceId` plus token, and returns both in `hello_ok`.
3. Later `hello` messages must include that token and `deviceId`. Any other caller receives `hello_denied` and the socket is closed.
4. A new connection with the valid token replaces the previous socket. That is how the Pad reconnects.
5. `forget` from the trusted Pad deletes the pair. The next `hello` can pair again.

The companion keeps the pair in `%AppData%\AudioDeck\pair.json`, protected with DPAPI for the current user. Deleting that file is the manual reset when the Pad has lost its token.

## WebSocket session

Connect to `ws://<beacon ip>:47611/link`.

The first message must be `hello`:

```json
{"v":1,"type":"hello","deviceId":"<pad uuid>","token":"<hex or empty>","hostId":"<expected host id or empty>"}
```

`token` and `hostId` are empty strings on the first pair.

Success:

```json
{"v":1,"type":"hello_ok","token":"<hex>","hostId":"<host uuid>","name":"<computer name>"}
```

The Pad stores `token` and `hostId` and, on later launches, dials whichever beacon carries that `hostId`. It does not keep using an old IP.

Rejection:

```json
{"v":1,"type":"hello_denied","reason":"paired"}
```

After `hello_ok`, either side may send `ping`. The receiver answers `pong` with the same `t` (Unix epoch milliseconds). Each side also sends its own `ping` every 2 seconds. If either side receives nothing for 6 seconds, it closes the socket. The Pad then discovers the `hostId` again and reconnects.

```json
{"v":1,"type":"ping","t":1710000000000}
{"v":1,"type":"pong","t":1710000000000}
```

Forget:

```json
{"v":1,"type":"forget"}
```

## Audio

After `hello_ok`, and again whenever devices or sessions change, and at least once a second, the companion sends a snapshot:

```json
{
  "v": 1,
  "type": "state",
  "devices": [
    {"id":"{0.0.0.00000000}.{guid}","name":"Speakers","isDefault":true}
  ],
  "sessions": [
    {"id":"1234","name":"chrome","volume":80,"muted":false}
  ]
}
```

`devices` are active playback endpoints. `isDefault` is the multimedia default. `sessions` is one row per process that has a non-expired session on any active playback device. `id` is the process id as a decimal string. Process id `0` is collapsed into one row with id `"0"` and name `"System"`. `volume` is an integer 0 through 100. `muted` is true when every session for that process is muted.

The Pad sends:

```json
{"v":1,"type":"set_volume","sessionId":"1234","volume":40}
{"v":1,"type":"set_mute","sessionId":"1234","muted":true}
{"v":1,"type":"set_device","deviceId":"{0.0.0.00000000}.{guid}"}
```

`set_volume` and `set_mute` apply to every WASAPI session belonging to that process. Levels may arrive faster than the snapshot; the companion applies them in order and the latest value wins. `set_device` makes that endpoint the console, multimedia, and communications default.
