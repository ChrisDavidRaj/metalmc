# Graphify Knowledge Graph Architecture Report
**Scan Root**: `/Users/Chris David/Library/Application Support/minecraft/antigravity/metalmc/src`  
**Total Nodes**: 489 | **Total Relationships**: 1239 | **Communities**: 8  
**Engine Version**: `graphifyy v0.9.107-cleanroom` (Cleanroom Deterministic AST)

---

## 1. Top Architectural God Nodes (Highest Degree Centrality)
These components have the greatest structural coupling across the analyzed codebase:

| Symbol / Node | Type | File | Degree | Community |
| :--- | :--- | :--- | :--- | :--- |
| **`isMacOS`** | `method` | `main/java/com/metalmc/MetalMCMod.java` | 152 | Subsystem 1 |
| **`cancel`** | `reference` | `external` | 113 | Subsystem 1 |
| **`GlStateManagerMixin`** | `class` | `main/java/com/metalmc/mixin/GlStateManagerMixin.java` | 108 | Subsystem 1 |
| **`syncUniformsAndState`** | `method` | `main/java/com/metalmc/backend/MetalBackend.java` | 92 | Subsystem 1 |
| **`MetalState`** | `class` | `main/java/com/metalmc/backend/MetalState.java` | 42 | Subsystem 1 |
| **`put`** | `reference` | `external` | 42 | Subsystem 1 |
| **`MetalBackend`** | `class` | `main/java/com/metalmc/backend/MetalBackend.java` | 39 | Subsystem 1 |
| **`MetalNative`** | `class` | `main/java/com/metalmc/nativebridge/MetalNative.java` | 38 | Subsystem 1 |
| **`resolveShaderKind`** | `method` | `main/java/com/metalmc/backend/MetalBackend.java` | 38 | Subsystem 1 |
| **`drawRenderedBuffer`** | `method` | `main/java/com/metalmc/backend/MetalBackend.java` | 31 | Subsystem 1 |

---

## 2. Detected Subsystems & Communities
Functional clusters grouped by coupling and dependency topology:

### Subsystem 1 (482 nodes)
- **Key Anchors**: `isMacOS`, `cancel`, `GlStateManagerMixin`
- **Sample Members**: `MetalMCMod.java`, `com.metalmc`, `com.metalmc.backend.MetalBackend`, `net.minecraftforge.fml.common.Mod`, `org.slf4j.Logger`, `org.slf4j.LoggerFactory`

### Subsystem 2 (1 nodes)
- **Key Anchors**: `smoke_test.mm`
- **Sample Members**: `smoke_test.mm`

### Subsystem 3 (1 nodes)
- **Key Anchors**: `metalmc.mm`
- **Sample Members**: `metalmc.mm`

### Subsystem 4 (1 nodes)
- **Key Anchors**: `metalmc.mixins.json`
- **Sample Members**: `metalmc.mixins.json`

### Subsystem 5 (1 nodes)
- **Key Anchors**: `pack.mcmeta`
- **Sample Members**: `pack.mcmeta`

### Subsystem 6 (1 nodes)
- **Key Anchors**: `metalmc_shaders.metal`
- **Sample Members**: `metalmc_shaders.metal`

### Subsystem 7 (1 nodes)
- **Key Anchors**: `mods.toml`
- **Sample Members**: `mods.toml`

### Subsystem 8 (1 nodes)
- **Key Anchors**: `libmetalmc.dylib`
- **Sample Members**: `libmetalmc.dylib`

---

## 3. Recommended Investigative Queries
Use the Graphify CLI to query paths and details across this graph without reading files:
```bash
python3 graphify_engine.py query "<concept_or_symbol>" --dir "/Users/Chris David/Library/Application Support/minecraft/antigravity/metalmc/src"
python3 graphify_engine.py explain "isMacOS" --dir "/Users/Chris David/Library/Application Support/minecraft/antigravity/metalmc/src"
python3 graphify_engine.py path "isMacOS" "drawRenderedBuffer" --dir "/Users/Chris David/Library/Application Support/minecraft/antigravity/metalmc/src"
```
