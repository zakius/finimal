# GraalVM native image of the desktop app (Linux, experimental)

A test build, not a release target: it runs side by side with the regular install and shares its settings.

## Build

```sh
tools/native-image/build-native.sh    # about a minute and 7 GB of RAM; prints the app folder
```

The app folder is `desktop/build/native/finimal-native`: the binary, the JDK libraries it loads, Skia, jnidispatch and
`finimal.sh`, which starts it. `finimal.sh --check-player` is a headless smoke test.

## Refresh the config after a code or dependency change

native-image needs every reflection, JNI, proxy and resource use listed ahead of time. `config/` is what
native-image-agent saw while the JVM app ran through the main paths. A path the agent never saw can fail at run time
with a missing class or method. Re-trace after changes:

1. Put `tools/native-image/agent-java.sh` in place of the first line (the java path) of
   `desktop/build/verify-run-command.txt`, after `finimal-verify build`.
2. `FAKE_BUS=portal finimal-verify launch`, then `tools/native-image/journey.sh`, then `finimal-verify stop`. Repeat with
   `FAKE_BUS=screensaver` and a playback, and with `launch --logged-out` and a login. Each run merges into `config/`.
3. Run `finimal-verify build` again, so verification uses the JVM command line.

`startup-bench.sh` compares start, first click, navigation latency, CPU and memory with the rpm build.

`fake-bus.py` stands in for the desktop portal and org.freedesktop.ScreenSaver, so the D-Bus inhibit is traced too.

## What doesn't come from the trace

- Skia never gets an OpenGL context on Xvfb, so the agent sees only software rendering. `extra/` lists every class that
  Skia's native code looks up (from the strings in `libskiko-linux-x64.so`), so the GL path on a real display works too.
- AWT reads `java.home/lib`. `finimal.sh` sets `java.home` to the app folder, and the build puts the JDK's `libjawt.so`
  in `lib/`. With no `lib` folder, the font setup skips fontconfig and fails with "Fontconfig head is null".
- AWT names the X11 window class after the bottom frame of the startup stack. In the native image that is a generated
  lambda class (`java-lang-invoke-LambdaForm$DMH/s…`), fixed per binary, so the desktop entry's `StartupWMClass` must
  match the build.
