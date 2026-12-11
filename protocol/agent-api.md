# Agent API, protocol version 1

The contract between the MapArtist **website** (`website/`) and each **agent** (a ZenithProxy running the plugin in `plugin/`). This file is the source of truth. The implementations are:

- Agent (server side): `plugin/src/main/java/plugin/kelvinlby/mapartist/api/AgentApiServer.java`
- Website (client side): `website/src/shared/agent-protocol.ts` (types) and `website/src/server/agents/agent-client.ts`
- Mock agent for development: `website/scripts/mock-agent.ts`

Change the spec and all of them in the same commit.

## Transport

- The website connects to the agent: plain HTTP/1.1, JSON bodies (`application/json`, UTF-8).
- The agent listens on `api.host:api.port` from its `plugins/map-artist/config.json`, default `127.0.0.1:8686`. To reach an agent on another machine, bind it to a reachable address and protect the port (firewall, VPN such as Tailscale, or an SSH tunnel). Traffic is not encrypted by the agent itself.
- Every request carries `Authorization: Bearer <api.token>`. The agent generates the token on first launch and stores it in its config. A missing or wrong token gets `401`.
- Errors are `{"error": "<message>"}` with a 4xx/5xx status: `400` bad body, `401` bad token, `404` unknown route, `405` wrong method.

## Versioning

- `protocol` in `GET /v1/info` is the major version. Any change that an older peer would misread (removed or renamed field, changed meaning, new required request field) bumps it, and the URL prefix moves with it (`/v2/...`).
- Adding a response field or a new route is compatible and does not bump the version. Clients ignore fields they do not know.
- The website checks `protocol` before anything else and refuses an agent with a different version (shown as `incompatible`).

## Routes

### `GET /v1/info`

Identity; cheap, call it first.

```json
{"protocol": 1, "agentId": "5b69a48a-...", "pluginVersion": "1.0.0", "mcVersion": "26.3.0"}
```

`agentId` is a UUID generated on the agent's first launch and kept in its config. It stays the same when the agent's address changes.

### `GET /v1/status`

Snapshot of runtime state.

```json
{
  "agentId": "5b69a48a-...",
  "moduleEnabled": true,
  "connection": {"online": true, "server": "2b2t.org:25565", "inQueue": false, "queuePosition": 0},
  "player": {"username": "Steve", "dimension": "minecraft:overworld", "x": 0.5, "y": 64.0, "z": 0.5, "health": 20.0, "food": 20},
  "task": null
}
```

- `player` is `null` while the agent is not connected to a server. Inside it, `username`, `dimension`, `health` and `food` may be `null` while still loading.
- `task` is always `null` in this version (see "Planned").

### `GET /v1/settings`, `PUT /v1/settings`

Settings the website controls. `PUT` replaces all of them, saves them to the agent's config file at once, applies them, and returns the saved settings.

```json
{"enabled": true}
```

`enabled` turns the map art module on or off. Local-only settings (`api.*`, `agentId`) are never readable or writable here.

### `GET /v1/events`

A [Server-Sent Events](https://html.spec.whatwg.org/multipage/server-sent-events.html) stream that stays open.

- `event: settings`: sent first, then whenever settings change. `data` is the settings object.
- `event: status`: sent every second. `data` is the status object.

Each `data` is one line of JSON. If no event arrives for 10 seconds the website treats the link as dead and reconnects.

## Planned (not in protocol 1 yet)

Task execution, added as compatible routes when the plugin can run tasks:

- `PUT /v1/task`: give the agent a task (a region of block placements plus where to fetch materials). The agent runs one task at a time.
- `DELETE /v1/task`: cancel the current task.
- `status.task`: the current task's id, phase and progress (blocks verified placed), and `event: task` for task results (done, failed with reason).
- Inventory contents in `status`, so the scheduler can match materials to tasks.
