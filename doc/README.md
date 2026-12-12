# Docs

Research notes and designs based on vanilla Minecraft Java 26.3 behavior that MapArtist depends on. All of it comes from the decompiled 26.3 jar (unobfuscated Mojang names); class and method names are cited throughout.

| file | contents |
|---|---|
| [map-colors.md](map-colors.md) | Terrain to pixel color: surface search, fluids, scale aggregation, water depth and height shading, `MapColor` packing and RGB decoding, state-dependent block colors |
| [map-color-table.md](map-color-table.md) | All 62 map colors with every shade and packed byte, and every block that produces each one (from a runtime dump of all block states) |
| [map-updates.md](map-updates.md) | How a map binds to a region, who updates it and when, the inner and outer update radii and the dither ring, edge shading, chunk loading, network sync |
| [build-paradigm.md](build-paradigm.md) | **Design:** how to build any blueprint in 3 block layers by finalizing pixels on the trailing edge of the update disc, using the odd/even ring to break height chains; trips, inventory (33 block slots), costs |
| [build-state-machine.md](build-state-machine.md) | **Design for the plugin:** the agent's task state machine for one map: inputs, inventory layout and invariants, build loop (edit, audit, hold, verify), every interrupt (hunger, food, tools, totem, death, disconnect, player takeover), persistence and resume, time optimizations |
| [platform.md](platform.md) | **Design:** the physical site of one build: cell, north strip, lane, station yard (chests, cartography table, lever-operated xp bath circuit, spawn) and the scheduler rules it implies; built by `plugin/maplab/` |
| [tools/mapart_sim.py](tools/mapart_sim.py) | Faithful simulator of `MapItem.update` plus the reference planners for the build paradigm |
| [tools/statemachine_sim.py](tools/statemachine_sim.py) | Executable simulation of the build state machine: single sequential bot with physical preconditions, the real map-update model, server autosave/rollback, ~50 injected faults; suite, regressions and time experiments |
| [tools/MapColorDump.java](tools/MapColorDump.java) | The program that dumped the block-state → map color data |
