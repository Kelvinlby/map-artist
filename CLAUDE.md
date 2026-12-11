# MapArtist

ZenithProxy plugin for map art automation. Package `plugin.kelvinlby.mapartist`, plugin id `map-artist`.
Repo: https://github.com/Kelvinlby/map-artist (private).

## Rules

1. **Commit and push whenever possible.** After each coherent, building change (`./gradlew build` passes), commit and push to `origin/main` without asking.
2. **Target ZenithProxy 26.3** (`mc=26.3.0` in `gradle.properties`). Use the 26.3.0 API only; check the JavaDocs at https://maven.2b2t.vc/javadoc/releases/com/zenith/ZenithProxy/26.3.0-SNAPSHOT or the ZenithProxy `26.3.0` branch, not older versions.
3. **No ZenithProxy commands.** Do not register `Command`s. All control goes through the plugin's own HTTP web server, which binds to localhost by default.
4. **Config lives in one file, read and written atomically.** It is loaded at launch, saved at shutdown, and saved immediately on every web UI edit.

## Architecture

```
src/main/java/plugin/kelvinlby/mapartist/
  MapArtistPlugin.java     entrypoint: loads config, registers module, starts web server, adds shutdown hook
  config/MapArtistConfig   config POJO (public mutable fields; nested static classes = nested JSON)
  config/ConfigStore       owns the config file: load / save / update / replace, all atomic
  module/MapArtistModule   ZenithProxy Module; enabled state comes from config.enabled
  web/WebServer            HTTP server (JDK com.sun.net.httpserver, no shaded deps)
  mixin/                   mixins into ZenithProxy classes (matched by @Plugin mixins pattern)
src/main/resources/web/    static web UI, served from the jar
```

### Config

- File: `plugins/map-artist/config.json`, relative to ZenithProxy's working directory (`MapArtistPlugin.CONFIG_FILE`). We do not use `PluginAPI.registerConfig`.
- Writes go to a temp file in the same directory, get fsynced, then `ATOMIC_MOVE` over the real file. Reads read the whole file at once.
- Read the config through `MapArtistPlugin.CONFIG.get()`. Change it through `CONFIG.update(c -> ...)` or `CONFIG.replace(json)`. Both save immediately.
- If loading fails (corrupt file), defaults are used and the shutdown save is skipped, so the user's file is not clobbered.
- Shutdown: ZenithProxy's `Proxy.stop()` ends in `System.exit`, so the JVM shutdown hook handles both proxy stop and SIGTERM. It stops the web server and saves the config.
- When adding a config field, give it a default in `MapArtistConfig`. Old files pick it up on the next load, which rewrites the file.

### Web server

- Default bind: `127.0.0.1:8686` (`config.web`). Changing host or port needs a ZenithProxy restart.
- Requests run on virtual threads.
- Routes:
  - `GET /`: serves the UI from `resources/web/`.
  - `GET /api/config`: returns the config.
  - `PUT /api/config`: replaces the whole config, saves it, and syncs the module's enabled state.
  - `GET /api/status`: returns runtime state.
- New controls are added as `/api/...` routes in `WebServer` plus UI in `resources/web/`. After a change that affects a module, call `module.syncEnabledFromConfig()` or the module's own apply logic.
- Gson comes from ZenithProxy's classpath. Do not shade it.

## Build / run

- `./gradlew build`: writes the jar to `build/libs/MapArtist-<version>.jar`.
- `./gradlew run`: runs ZenithProxy with the plugin in `run/`.
- JDK 25 is the toolchain and the minimum runtime. Users must be on the ZenithProxy `java` release channel.
