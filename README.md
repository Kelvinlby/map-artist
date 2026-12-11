# MapArtist

A [ZenithProxy](https://github.com/rfresh2/ZenithProxy) plugin. Based on the
[ZenithProxyExamplePlugin](https://github.com/rfresh2/ZenithProxyExamplePlugin) template.

- Plugin id: `map-artist`
- Package: `plugin.kelvinlby.mapartist`
- MC version: see `mc` in `gradle.properties`

## Build

`./gradlew build`: the jar is written to `build/libs/`.

## Test

`./gradlew run` starts ZenithProxy with the plugin loaded, in the `run/` directory.

## Install

Plugins need the `java` ZenithProxy release channel (`channel set java 1.21.4`).
Copy the jar into the `plugins/` folder next to the ZenithProxy launcher and restart.

## Docs

- Wiki: https://wiki.2b2t.vc/Plugins/
- JavaDocs: https://maven.2b2t.vc/javadoc/releases/com/zenith/ZenithProxy/1.21.4-SNAPSHOT
