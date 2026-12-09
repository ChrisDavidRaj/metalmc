# Graphify Knowledge Graph Architecture Report
**Scan Root**: `/Users/Chris David/Library/Application Support/minecraft/antigravity/metalmc/src/main/java`  
**Total Nodes**: 417 | **Total Relationships**: 1086 | **Communities**: 1  
**Engine Version**: `graphifyy v0.9.107-cleanroom` (Cleanroom Deterministic AST)

---

## 1. Top Architectural God Nodes (Highest Degree Centrality)
These components have the greatest structural coupling across the analyzed codebase:

| Symbol / Node | Type | File | Degree | Community |
| :--- | :--- | :--- | :--- | :--- |
| **`isMacOS`** | `method` | `com/metalmc/MetalMCMod.java` | 149 | Subsystem 1 |
| **`cancel`** | `reference` | `external` | 111 | Subsystem 1 |
| **`GlStateManagerMixin`** | `class` | `com/metalmc/mixin/GlStateManagerMixin.java` | 108 | Subsystem 1 |
| **`syncUniformsAndState`** | `method` | `com/metalmc/backend/MetalBackend.java` | 79 | Subsystem 1 |
| **`put`** | `reference` | `external` | 41 | Subsystem 1 |
| **`resolveShaderKind`** | `method` | `com/metalmc/backend/MetalBackend.java` | 38 | Subsystem 1 |
| **`MetalState`** | `class` | `com/metalmc/backend/MetalState.java` | 35 | Subsystem 1 |
| **`MetalBackend`** | `class` | `com/metalmc/backend/MetalBackend.java` | 34 | Subsystem 1 |
| **`MetalNative`** | `class` | `com/metalmc/nativebridge/MetalNative.java` | 32 | Subsystem 1 |
| **`drawRenderedBuffer`** | `method` | `com/metalmc/backend/MetalBackend.java` | 27 | Subsystem 1 |

---

## 2. Detected Subsystems & Communities
Functional clusters grouped by coupling and dependency topology:

### Subsystem 1 (417 nodes)
- **Key Anchors**: `isMacOS`, `cancel`, `GlStateManagerMixin`
- **Sample Members**: `MetalMCMod.java`, `com.metalmc`, `com.metalmc.backend.MetalBackend`, `net.minecraftforge.fml.common.Mod`, `org.slf4j.Logger`, `org.slf4j.LoggerFactory`

---

## 3. Recommended Investigative Queries
Use the Graphify CLI to query paths and details across this graph without reading files:
```bash
python3 graphify_engine.py query "<concept_or_symbol>" --dir "/Users/Chris David/Library/Application Support/minecraft/antigravity/metalmc/src/main/java"
python3 graphify_engine.py explain "isMacOS" --dir "/Users/Chris David/Library/Application Support/minecraft/antigravity/metalmc/src/main/java"
python3 graphify_engine.py path "isMacOS" "drawRenderedBuffer" --dir "/Users/Chris David/Library/Application Support/minecraft/antigravity/metalmc/src/main/java"
```
