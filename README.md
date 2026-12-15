# MetalMC

A Minecraft Forge mod that replaces/bridges OpenGL rendering calls with native Apple Metal on macOS.

## Compatibility

- Intel Macs with Metal 2.4 support
- Minecraft 1.20.1
- Standard Forge 1.20.1 install

## Using the Mod

1. Download the JAR from the [Releases](https://github.com/ChrisDavidRaj/metalmc/releases) page.
2. Put it in your Minecraft `mods/` folder.
3. Launch Minecraft with the Forge 1.20.1 profile.

## Installation & Build

```bash
git clone https://github.com/ChrisDavidRaj/metalmc.git
cd metalmc
./gradlew build
```

The compiled mod JAR will be output to `build/libs/`.

## Quick Example (Run Client)

```bash
./gradlew runClient
```

## License

MIT — see [LICENSE](LICENSE).
