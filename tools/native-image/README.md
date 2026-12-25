# GraalVM native image of the desktop app (Linux)

The only Linux build: the .deb, .rpm and Flatpak all install it. Windows still runs on the JVM.

## Build

```sh
tools/native-image/build-native.sh    # a few minutes and 7 GB of RAM; prints the app folder
```

The app folder is `desktop/build/native/finimal`: the binary, the JDK libraries it loads, Skia, jnidispatch and
`finimal.sh`, which starts it. `tools/linux-packages.sh` and `tools/flatpak.sh` package it. CI installs the .deb and .rpm
in clean containers and runs `smoke.sh` there: the player check, then the window must show and keep running.

## Check a change in the native build

`finimal-verify` runs the app on the JVM, which hides what the image lacks. To drive the native build, put its launcher
in place of the java command line, then run the journeys:

```sh
echo "$PWD/desktop/build/native/finimal/finimal.sh" > desktop/build/verify-run-command.txt
finimal-verify launch && tools/native-image/journey.sh && finimal-verify stop
```

Then look for `NoSuchMethodError`, `ClassNotFoundException` and `Missing...Error` in the run's `evidence/app.log`: AWT
logs them and carries on. `doctor` fails its jar check on this build. `finimal-verify build` goes back to the JVM.

## Refresh the config after a code or dependency change

native-image needs every reflection, JNI, proxy and resource use listed ahead of time. `config/` is what
native-image-agent saw while the JVM app ran through the main paths. A path the agent never saw can fail at run time
with a missing class or method. `NativeImageConfigTest` fails when the app calls the Jellyfin SDK
with a request or reply type the config lacks. Re-trace after changes:

1. Put `tools/native-image/agent-java.sh` in place of the first line (the java path) of
   `desktop/build/verify-run-command.txt`, after `finimal-verify build`.
2. `FAKE_BUS=portal finimal-verify launch`, then `tools/native-image/journey.sh`, then `finimal-verify stop`. Repeat with
   `FAKE_BUS=screensaver` and a playback, and with `launch --logged-out` and a login. Each run merges into `config/`.
3. Read `git diff config/` and keep only the entries the change needs. The agent also lists every lambda, string
   concatenation and pattern switch by a generated name, which native-image finds by itself, and security providers and
   resources the app left out on purpose. They keep unused code in the binary.
4. Run `finimal-verify build` again, so verification uses the JVM command line.

`startup-bench.sh` compares start, first click, navigation latency, CPU and memory with 0.10.24, the last rpm that ran
on Java.

`fake-bus.py` stands in for the desktop portal and org.freedesktop.ScreenSaver, for checking that a playback keeps the
screen on. Give its bus a config without service folders: with the stock session config the bus starts the real portals,
and the document portal then takes over the desktop session's mount.

## What doesn't come from the trace

- Traces run on Xvfb, which gives Skia no OpenGL context and never reports an X error. The code for both looks up classes
  through JNI that no trace shows. `JniConfig.java` reads those names from the native libraries on every build.
- AWT reads `java.home/lib`. `finimal.sh` sets `java.home` to the app folder, and the build puts the JDK's `libjawt.so`
  in `lib/`. With no `lib` folder, the font setup skips fontconfig and fails with "Fontconfig head is null".
- AWT names the X11 window class after the bottom frame of the startup stack, which in a native image is a generated
  method handle class. `nameNativeImageWindowClass` in `Main.kt` sets the JVM's name, through the `--add-opens` in
  `build-native.sh`.
