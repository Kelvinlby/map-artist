# MapArtist

Map art automation for Minecraft with [ZenithProxy](https://github.com/rfresh2/ZenithProxy): one website drives any number of ZenithProxy bots and splits map-art builds across them in parallel.

## Repository layout

This repo holds two separate programs, in two languages, that only talk over HTTP:

| folder | what | language / build |
|---|---|---|
| [`plugin/`](plugin/) | The **agent**: a ZenithProxy plugin. One per bot. Reports its state and runs the tasks it is given. | Java 25, Gradle |
| [`website/`](website/) | The **coordinator**: one web app that connects to all agents, plans the builds and shares out the work. | TypeScript, Node 24, npm |
| [`protocol/`](protocol/) | The contract between them: the agent HTTP API. | spec only |
| [`doc/`](doc/) | Research notes on the Minecraft mechanics MapArtist relies on. | |

The plugin and the website never share code. Each folder builds on its own; open and build them separately.

```
          website (1)
         /    |    \        HTTP + bearer token, agent API (protocol/agent-api.md)
   agent A  agent B  agent C ...   each = ZenithProxy + plugin
```

## Quick start

1. Build the plugin and install it in each ZenithProxy (see [plugin/README.md](plugin/README.md)). On first launch it writes `plugins/map-artist/config.json` with the agent's API address and token.
2. Run the website (see [website/README.md](website/README.md)) and add each agent with its URL and token.

## License

[GPL-3.0](LICENSE)
