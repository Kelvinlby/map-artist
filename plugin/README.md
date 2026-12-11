# MapArtist plugin (agent)

The ZenithProxy plugin. Based on the [ZenithProxyExamplePlugin](https://github.com/rfresh2/ZenithProxyExamplePlugin) template.

- Plugin id: `map-artist`
- Package: `plugin.kelvinlby.mapartist`
- MC version: see `mc` in `gradle.properties`

Run every command below from this `plugin/` folder.

## Usage

There are no ZenithProxy commands and no web page. The plugin is controlled by the MapArtist website through its agent API ([protocol/agent-api.md](../protocol/agent-api.md)).

Config lives in `plugins/map-artist/config.json` (next to the ZenithProxy launcher):

- `api.host`, `api.port`: where the agent API listens, default `127.0.0.1:8686`. Changing them needs a restart. Bind to another address only if the port is protected (firewall, VPN, SSH tunnel).
- `api.token`: generated on first launch. Give it to the website when adding this agent.
- `agentId`: generated on first launch; identifies this agent to the website.
- `settings`: controlled by the website.

## Build

`./gradlew build`: the jar is written to `build/libs/`.

## Test

`./gradlew run` starts ZenithProxy with the plugin loaded, in the `run/` directory.

## Install

Plugins need the `java` ZenithProxy release channel (`channel set java 26.3.0`).
Copy the jar into the `plugins/` folder next to the ZenithProxy launcher and restart.

## Docs

- Wiki: https://wiki.2b2t.vc/Plugins/
- JavaDocs: https://maven.2b2t.vc/javadoc/releases/com/zenith/ZenithProxy/26.3.0-SNAPSHOT
