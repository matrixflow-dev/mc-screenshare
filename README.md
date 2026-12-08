# mc-screenshare

Share your desktop with other players on a Minecraft server.
The sharer presses a key, picks a monitor or a single window from a live preview, and anyone who wants to watch sees it inside the game.

It has two parts:

| Part | Where it runs | Folder |
|---|---|---|
| Client mod (Fabric) | Every player who shares or watches | `fabric/` |
| Server plugin (Paper) | The server | `paper/` |

Target: Minecraft Java Edition 26.3, Fabric Loader 0.20.1, Fabric API 0.166.2+26.3, Paper 26.3.

![Self-test: the client shares a test pattern and watches it back through a local Paper server](docs/selftest.png)

## Background

We run a company Minecraft server as a virtual office (Paper 26.3 on AWS, with Simple Voice Chat for voice).
Voice worked, but people also wanted to show each other their screens without leaving the game.

In November 2026 we looked at the existing mods:

| Mod | Why we could not use it |
|---|---|
| StreamCraft Live | Supports 26.3, but must also run on the server as a Fabric mod. Our server runs Paper, and moving it to Fabric would mean rebuilding it, including Bedrock (Geyser) access. |
| SVC Screen Share (Simple Voice Chat addon) | Only released for 26.2. Its license is "All Rights Reserved" and no source is published, so we could not port it to 26.3 ourselves. |

Asking the SVC Screen Share author for a 26.3 build was possible, but there was no sign of an update after September 2026.
So we wrote our own, from scratch.
No code from either mod was used; this project only talks to vanilla Minecraft, Fabric API and the Paper API.

The design aims at "good enough for showing a slide or a terminal", not video:
about one frame per second, JPEG, no audio.

## How it works

1. The sharer's client lists the monitors and windows and captures them. Minecraft runs with `java.awt.headless=true`, so `java.awt.Robot` is unavailable. By default the desktop capturer built into libwebrtc (bundled for the direct connection) reads frames straight from the OS: IOSurface/CGDisplayStream on macOS, DXGI on Windows, XShm on Linux X11 and PipeWire on Wayland (the system's sharing dialog appears). It is fast enough for `direct_fps`.
   If it cannot start, or with `capture=command`, the client falls back to the OS's screenshot tools, one process per frame (the original method, kept for now in case the built-in capturer misbehaves):
   - macOS: `screencapture` (`-D` for a monitor, `-l` for a window); the list comes from `osascript` (JavaScript for Automation)
   - Windows: one long-running PowerShell process using `System.Drawing` for monitors and `PrintWindow` for windows
   - Linux X11: ImageMagick `import`; monitors from `xrandr`, windows from `wmctrl` (optional)
   - Linux Wayland: `grim`, whole desktop only (Wayland does not let other programs capture single windows)
2. The image is scaled to at most 1280 px wide and encoded as JPEG.
3. The JPEG is cut into 30,000-byte chunks, because client-to-server custom payloads are capped at 32,767 bytes.
4. The Paper plugin checks each chunk's header and forwards the bytes, unchanged, to every player who asked to watch. It never decodes images.
5. The watcher's client reassembles the newest frame, decodes it on a background thread and draws it on the HUD.

### Direct connection (WebRTC)

When both clients can reach each other, the screen also goes straight from the sharer to the watcher as video, at up to 10 fps, without passing through the server:

1. A watcher who starts seeing someone's screen through the relay sends that sharer a `HELLO` over `screenshare:signal`.
2. The sharer answers with a WebRTC offer, the watcher with an answer. The plugin forwards these messages between the two players without reading them. Each message is one SDP, about 5 KB, carrying every ICE candidate (local addresses, and the public address found with STUN).
3. Once video arrives, the watcher sends `DIRECT_ON` and the plugin stops relaying that sharer's JPEGs to it. The HUD label then reads "(direct)".
4. If the connection drops or never comes up, the watcher sends `DIRECT_OFF` (or never sent `DIRECT_ON`) and keeps getting JPEGs through the server. Nothing has to be configured for the fallback.

The video is VP8 from libwebrtc ([webrtc-java](https://github.com/devopvoid/webrtc-java) 1.0.0, bundled with native libraries for Windows x64, macOS x64/arm64 and Linux x64, which makes the mod jar about 37 MB).
It is tuned for screens: resolution is kept and the frame rate drops when bandwidth is short.
A 1280x720 slide measured about 0.3–0.4 Mbit/s at 15 fps; a screen where everything moves, about 2.3 Mbit/s.
The sharer sends JPEGs to the server at `fps` only while someone watches through it. The plugin tells the sharer when nobody does (no watchers, or every watcher connected directly); the sharer then stops uploading and sends a small keepalive every 3 seconds so the share does not time out. When someone starts watching or a direct connection drops, the plugin says so and JPEGs resume at once.
This works between a 0.2.0 sharer and a 0.2.0 plugin; older plugins never send the notice, and older clients never receive it, so they keep sending JPEGs as before.

Direct connections expose each player's IP addresses to the other, which is fine inside one company but worth knowing. Set `direct=false` to turn them off.

Plugin channels: `screenshare:frame_up`, `screenshare:frame_down`, `screenshare:control`, `screenshare:state`, `screenshare:signal`.
The byte layout is documented in `fabric/src/main/java/io/github/tdual/screenshare/net/` and `paper/src/main/java/io/github/tdual/screenshare/paper/Wire.java`.

## Install

### Server

Put `screenshare-paper-<version>.jar` in `plugins/` and restart.
A `plugins/ScreenShare/config.yml` is created:

| Key | Default | Meaning |
|---|---|---|
| `max-sharers` | 3 | How many people may share at the same time |
| `max-kilobytes-per-second` | 600 | Upload limit per sharer; chunks above it are dropped |
| `idle-timeout-seconds` | 10 | A share ends when no frame arrives for this long |

| `rooms.voice-group-type` | `isolated` | Voice group type for rooms (see [Rooms](#rooms-voice-chat)): `isolated`, `normal` or `open` |
| `rooms.max-blocks` | 20000 | Largest enclosed room `/room create <name>` accepts |
| `rooms.max-distance` | 48 | How far a room may reach sideways from where you stand (also the largest radius) |
| `rooms.max-height` | 24 | How far a room may reach up or down |

Permissions: `screenshare.share` and `screenshare.watch` (everyone by default), `screenshare.admin` and `screenshare.room.manage` (ops).

[Simple Voice Chat](https://modrinth.com/plugin/simple-voice-chat) is optional. With it installed (2.6.27 or later), rooms also split voice chat.

### Client

Put these in the `mods` folder of a Fabric 26.3 profile:

- Fabric API
- `screenshare-fabric-<version>.jar`

On macOS, the first share triggers a Screen Recording permission request for the launcher (for example Prism Launcher).
Allow it in System Settings → Privacy & Security → Screen Recording, then restart the game.
Without it, macOS returns only the wallpaper.

## Usage

| Action | How |
|---|---|
| Choose a monitor or window and start sharing / stop sharing | `J` |
| Show shared screen: off → small (top right) → large (center) → off | `K` |
| Watch a specific person | `/ss watch <name>` |
| Stop watching | `/ss off` |
| Show how you are sharing and watching (capture method, direct or relay, connection route) | `/ss status` |
| Reload client settings | `/ss reload` |
| List who is sharing (server command) | `/screenshare` |
| Stop someone's share (ops) | `/screenshare stop <name>` |

Keys can be changed under Options → Controls → Key Binds → Screen Share.

`J` opens a picker: monitors (yellow) and windows are listed on the left, and the selected one is previewed live on the right.
Press **Share** (or double-click an entry) to start; nothing is sent until then.

When you share a monitor, everything on it is shared, including notifications and other windows. Share a single window instead if that matters.
A shared window is captured on its own even when other windows cover it, except on Linux X11, where overlapping windows show through. Minimized windows cannot be shared.

Client settings live in `config/screenshare.properties`:

| Key | Default | Range |
|---|---|---|
| `fps` | 1.0 | 0.2 – 5 |
| `max_width` | 1280 | 320 – 1920 |
| `jpeg_quality` | 0.6 | 0.1 – 1.0 |
| `display` | 1 | monitor selected first in the picker; updated when you share a monitor |
| `direct` | true | send/receive directly over WebRTC when possible |
| `direct_fps` | 10 | 1 – 30, frame rate for direct watchers (capture speed is usually the real limit) |
| `stun` | `stun:stun.l.google.com:19302` | STUN server for finding a route through NAT; empty to try local addresses only |
| `capture` | `auto` | `auto` (built-in capturer, screenshot tools if it fails), `native`, or `command` (screenshot tools only) |

## Rooms (voice chat)

A room is a part of the world whose occupants talk only to each other in Simple Voice Chat, like a meeting room.

| Action | Command |
|---|---|
| Make the space enclosed by walls, floor, ceiling and doors around you a room (ops) | `/room create <name>` |
| Make everything within a radius of where you stand a room (ops) | `/room create <name> <radius>` |
| Delete a room (ops) | `/room delete <name>` |
| List rooms / show which room you are in | `/room list`, `/room here` |

- `/room create <name>` spreads from where you stand through every block without collision. Doors, trapdoors and fence gates count as walls whether open or shut, so a room ends at its doors. If the space reaches open sky, or gets farther than `max-distance`/`max-height`, it is not closed and nothing is created (fill the gap, or use a radius).
- Every half second, each player's position is checked. Entering a room shows its name above the hotbar and moves the player into the room's voice group; leaving moves them back to normal proximity chat. When rooms overlap, the smaller one wins.
- Each room is a hidden Simple Voice Chat group with a random password: it is joined only by walking in. A player inside a room stays in its group (leaving it from the voice menu puts them back), and entering a room takes them out of their own group. Groups that are not rooms are left alone outside.
- Within a room everyone hears everyone at the same volume, wherever they stand. Outside it, `isolated` (default) keeps the room and the rest of the world from hearing each other.
- Rooms are saved in `plugins/ScreenShare/rooms.yml`. Without Simple Voice Chat, rooms still work but only show where you are.

## Bandwidth and cost

Each frame is sent once by the sharer and once to every watcher.
A 1280 px desktop at quality 0.6 is roughly 80–150 KB, so at 1 fps each watcher costs about 0.3–0.5 GB per hour of server egress.
On AWS (about $0.114/GB out of Tokyo) that is around $0.05 per watcher-hour. Raise `fps` with care.

## Status

| Item | State |
|---|---|
| Send → relay → receive → draw | Tested on macOS with a local Paper 26.3 server and a generated test pattern (screenshot above) |
| Paper plugin logic | 21 unit tests (`paper/src/test`), including signal forwarding rules, pausing the relay, and finding enclosed rooms |
| Rooms with Simple Voice Chat | The plugin starts with Simple Voice Chat 2.6.27 on the dev server and registers its rooms; joining and leaving groups in game not yet tested |
| Direct connection, sharer and watcher code | Tested outside Minecraft on Linux: request to first frame 0.4 s, every frame delivered, falls back to the relay when sharing stops |
| Direct connection inside Minecraft, and between two PCs on different networks | Not yet tested; same LAN worked with the standalone test in `poc/webrtc` (on the `poc/webrtc` branch) |
| Real desktop capture on macOS | Not yet tested (the development terminal lacked Screen Recording permission) |
| Windows and Linux capture | Not yet tested |
| Built-in (libwebrtc) capturer | Builds; falls back to screenshot tools when it cannot start (checked on Linux without a display). Real capture speed not yet measured on any OS |
| Monitor/window picker on a real desktop (macOS, Windows, Linux) | Not yet tested; builds, and the self-test path is unchanged |
| Two different players on the real server | Not yet tested |

## Development

Requires Java 25. Gradle uses an installed JDK 25 if it finds one and otherwise downloads it (`gradle/gradle-daemon-jvm.properties`), so `./gradlew` works even when the default `java` is older.

```bash
cd fabric && ./gradlew build   # fabric/build/libs/screenshare-fabric-<version>.jar
cd paper  && ./gradlew build   # paper/build/libs/screenshare-paper-<version>.jar (runs the unit tests)
```

GitHub Actions builds both on every pull request and push to `main`.
Publishing a GitHub release tagged `v<version>` attaches both jars to it; the tag must match `version` in `fabric/gradle.properties` and `paper/build.gradle`.

Development server: `cd paper && ./gradlew runServer` downloads Paper 26.3 and Simple Voice Chat, builds the plugin and starts the server in `paper/run/` (git-ignored) on `127.0.0.1:25566` in offline mode, with a flat peaceful world.
The first run stops at the Minecraft EULA; read it, set `eula=true` in `paper/run/eula.txt` and run again. `server.properties` is written only when missing, so later edits are kept. Type `stop` in the console to shut it down; after changing the plugin, stop and run `runServer` again.

Self-test: with that server running, run `cd fabric && ./gradlew runClient`.
The dev run joins that server, shares a generated test pattern (`-Dscreenshare.testpattern=true`), watches itself (`-Dscreenshare.selftest=true`), saves a screenshot under `fabric/run/screenshots/` after five frames and quits.

## License

MIT
