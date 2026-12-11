# MapArtist

ZenithProxy plugin for map art automation. Package `plugin.kelvinlby.mapartist`, plugin id `map-artist`.
Repo: https://github.com/Kelvinlby/map-artist (private).

## Rules

1. **Commit and push whenever possible.** After each coherent, building change (`./gradlew build` passes), commit and push to `origin/main` without asking.
2. **Target ZenithProxy 26.3** (`mc=26.3.0` in `gradle.properties`). Use the 26.3.0 API only; check the JavaDocs at https://maven.2b2t.vc/javadoc/releases/com/zenith/ZenithProxy/26.3.0-SNAPSHOT or the ZenithProxy `26.3.0` branch, not older versions.
3. **No ZenithProxy commands.** Do not register `Command`s. All control goes through the plugin's own HTTP API, which binds to localhost by default.
4. **Config lives in one file, read and written atomically.** It is loaded at launch, saved at shutdown, and saved immediately on every web UI edit.
5. **The website is a separate program, not part of the plugin.** It lives in this repo under `website/` but is built, versioned and run on its own. The plugin never depends on website code and the website never depends on plugin classes; they share only the wire protocol (see "Website and agents").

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

## Website and agents

Goal: one website controls many ZenithProxy instances at once and spreads map-art work across them in parallel. Each ZenithProxy running this plugin is an **agent**. The website is the **coordinator**: it is the only place that knows about more than one agent.

```
website/  (coordinator + UI, own build)  <──protocol──>  agent A (ZenithProxy + plugin)
                                          <──protocol──>  agent B
                                          <──protocol──>  agent C ...
```

### Split of responsibility

- **Plugin (agent)**: knows only itself. Reports its state (connected server, position, dimension, health, inventory, current task and progress) and executes one task at a time it is given: walk, fetch materials, place a region, verify placed blocks against the target, report done or failed. It never plans work for other agents and keeps running its current task if the website goes away.
- **Website (coordinator)**: holds the agent list, the map-art projects and the task queue. It converts an image into a block plan (colors from `doc/map-colors.md`), cuts the plan into tasks, assigns tasks to agents, tracks progress, and serves the UI.
- **Protocol**: versioned JSON messages, defined in one place (`protocol/`, a spec document plus schemas) that both sides follow. Every message carries a protocol version; an agent and a website with different major versions refuse each other with a clear error. Changing the protocol means updating the spec, the plugin and the website in the same commit.

### Scheduling (coordinator)

- A project is cut into independent **tasks** that never overlap in space: one 128x128 map area per task by default, split further into strips for large or busy builds. Each task lists the blocks it needs.
- Assignment is greedy and re-evaluated whenever an agent becomes idle, joins, leaves or a task finishes. Score each (agent, task) pair by: travel distance from the agent's position, materials already in its inventory, and the task's dependencies (e.g. support layers first). Two agents are never given tasks within interaction range of each other, so they do not collide or fight over the same blocks.
- Tasks are **leases**: an agent holds a task while it keeps reporting progress. If an agent disconnects, dies or stops reporting past the lease timeout, the task goes back to the queue and resumes from the last verified progress (the agent re-checks placed blocks rather than trusting the old report).
- Material supply is its own kind of task (fetch from a storage location), scheduled like build tasks so builders do not idle waiting for blocks.
- Scheduling state (projects, tasks, assignments, progress) is persisted by the website so a website restart resumes work; agents keep their current task through the restart.

### Open decisions (settle before implementing)

- **Connection direction.** Preferred: each agent dials out to the website over a WebSocket with a per-agent token, so agents behind NAT or on other machines need no open port and the plugin keeps binding nothing public. Alternative: the website connects to each agent's HTTP API, which needs each agent reachable from the website.
- **Website stack** (language, framework, storage) and how it is run/deployed.
- **Fate of the in-jar UI** (`src/main/resources/web/`): today the plugin serves its own page. Either drop it once the website exists or keep it as a minimal single-agent status/debug page.

## Build / run

- `./gradlew build`: writes the jar to `build/libs/MapArtist-<version>.jar`.
- `./gradlew run`: runs ZenithProxy with the plugin in `run/`.
- JDK 25 is the toolchain and the minimum runtime. Users must be on the ZenithProxy `java` release channel.
