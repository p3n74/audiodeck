# AudioDeck

A Xiaomi Pad 5 mixer for one Windows PC. The tablet scans the local network, links once, and from then on sets each app's volume, the playback device, and the microphone. The PC process stays in the background: no window, no tray icon.

The link is private to your LAN. The first tablet that connects while the PC is unpaired is trusted. After that, only that tablet is accepted. It reconnects by the PC's id, so a new DHCP address does not matter.

## PC

Requires the .NET 9 runtime.

```powershell
dotnet build companion\AudioDeck.Companion.csproj -c Release
companion\bin\Release\net9.0-windows\AudioDeck.exe
```

The first launch registers it under `HKCU\Software\Microsoft\Windows\CurrentVersion\Run`, so it starts when you log on. It has to run in your session. A Windows service cannot see per-app volume.

Allow the firewall prompt for private networks. The companion listens on UDP `47610` and TCP `47611`.

Log file: `%AppData%\AudioDeck\companion.log`.

To unpair when the tablet has lost its token, quit `AudioDeck.exe`, delete `%AppData%\AudioDeck\pair.json`, and start the exe again. Forget on the tablet does this itself when the link is up.

## Pad

The project targets Android 11 and up, which covers the Pad 5. `local.properties` points at the Android SDK and is not committed. Create it if you build on another machine:

```
sdk.dir=C:\\Users\\you\\AppData\\Local\\Android\\Sdk
```

```powershell
cd android
.\gradlew.bat assembleDebug
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" install -r app\build\outputs\apk\debug\app-debug.apk
```

On MIUI, automatic restart is not something the app can grant. In Settings, Apps, AudioDeck:

- Autostart: on
- Battery: no restrictions

The app asks Android to ignore battery optimization, keeps the screen on, and dims its own window so the panel is not at full brightness all day. Pin the app from the recents screen if you want it stuck in front.

The first screen lists PCs that answered the scan. The pad listens for the PC's beacon before it sweeps the subnet, so a PC that is already announcing itself shows up without a full probe. Tap yours.

The mixer is two columns.

The right column is playback. Tap the output name to choose a device and to pin the ones you switch between. With two or more pins, a two-finger swipe slides to the next output, makes it the Windows default, and brings back the levels last set on that page. Each slider and mute applies to that app on the output you are looking at. Every Discord process is one row.

The left column is the microphone: its level, mute, and which input is the default. Tap the name to choose and pin inputs. A two-finger swipe on that strip switches pinned inputs and restores that input's level and mute. Apps that are recording are listed under the mic.

Forget clears the pair. If that same tablet connects again with an empty token, the PC accepts it and sends the existing token back.

## Protocol

Message shapes, ports, and the pairing rules are in [PROTOCOL.md](PROTOCOL.md).
