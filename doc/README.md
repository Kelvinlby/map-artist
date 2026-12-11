# Docs

Research notes on vanilla Minecraft Java 26.3 behavior that MapArtist depends on. All of it comes from the decompiled 26.3 jar (unobfuscated Mojang names); class and method names are cited throughout.

| file | contents |
|---|---|
| [map-colors.md](map-colors.md) | Terrain to pixel color: surface search, fluids, scale aggregation, water depth and height shading, `MapColor` packing and RGB decoding, state-dependent block colors |
| [map-color-table.md](map-color-table.md) | All 62 map colors with every shade and packed byte, and every block that produces each one (from a runtime dump of all block states) |
| [map-updates.md](map-updates.md) | How a map binds to a region, who updates it and when, the inner and outer update radii and the dither ring, edge shading, chunk loading, network sync |
| [tools/MapColorDump.java](tools/MapColorDump.java) | The program that dumped the block-state → map color data |
