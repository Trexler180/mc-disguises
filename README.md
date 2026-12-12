# Disguises

A powerful, server-side Fabric disguise mod inspired by **LibsDisguises**.  
Disguise players or any entity as virtually any mob, animal, player, block display, item, vehicle, or projectile, with fine-grained per-entity customisation, equipment overrides, self-view support, and a fully configurable permission system.

---

## Features

### Disguise anything as anything
- **Players** can disguise as any mob, animal, player skin, or inanimate entity
- **Server-side mobs and entities** can also be disguised (e.g. disguise a zombie as a villager)
- **Observer-specific overrides**, make one player see a different disguise than everyone else
- Disguises persist across chunks and dimensions (configurable)

### Self-view support
Players can optionally see their own disguise from a third-person puppet perspective, mirroring their crouch, sprint, swim, and elytra state in real time.

### Player skins and saved presets
Players can disguise as named player skins, cache fetched skins, and save reusable disguise presets for quick re-application.

### Vanish-aware packet handling
Observer-specific disguises and vanish providers are supported, including a built-in scoreboard-tag fallback for vanished entities.

### Sound replacement
Ambient, hurt, death, and footstep sounds are automatically replaced with the disguise type's sounds.

### Disguise names in messages
Server owners can optionally show disguise names in signed chat decoration and
player-facing system messages such as deaths and advancements. Real account
identities remain intact for UUIDs, profiles, commands, permissions, logs, and
signed-chat reporting, with an optional real-name hover tooltip.

### Extensive entity customisation
Every disguise type supports entity-specific flags set inline with the disguise command:

| Category | Example flags |
|----------|--------------|
| Universal | `setFire`, `setInvisible`, `setGlowing`, `setCustomName`, `setCrouching` |
| Living entities | `setHealth`, `setBaby` |
| Sheep | `setColor RED`, `setSheared` |
| Creeper | `setPowered`, `setIgnited` |
| Wolf / Cat | `setTamed`, `setAngry`, `setCollarColor BLUE` |
| Villager | `setVillagerType plains`, `setProfession librarian`, `setVillagerLevel 3` |
| Horse | `setHorseColor chestnut`, `setHorseStyle white_field` |
| Panda | `setMainGene playful`, `setHiddenGene brown` |
| Shulker | `setAttachFace north`, `setPeek 50`, `setShulkerColor CYAN` |
| Armor Stand | `setSmall`, `setShowArms`, `setHeadPose 0 45 0` |
| Block Display / Falling Block / Minecart | `setBlock diamond_block` |
| Item entity | `setItem diamond` |
| All living disguises | `setHelmet iron_helmet`, `setMainHand diamond_sword` |

Full tab-completion for all flags and their values is supported.

---

## Supported Entity Types

**100+ entity types** across all categories:

- **Passive animals**: Cow, Sheep, Pig, Horse, Donkey, Mule, Cat, Wolf, Fox, Panda, Axolotl, Frog, Goat, Bee, Strider, Parrot, Rabbit, Llama, Turtle, Mooshroom, Villager, Iron Golem, Snow Golem, and more
- **Hostile / neutral mobs**: Zombie, Skeleton, Creeper, Enderman, Blaze, Warden, Breeze, Pillager, Piglin, Ravager, Shulker, Phantom, Slime, Magma Cube, Frostbite (26.4), and more  
- **Player**: Disguise as any player (with their skin)
- **Block / display entities**: Falling Block, Block Display, Item
- **Vehicles**: All boat variants (22 on 26.3+, including poplar), all 7 minecart types
- **Projectiles**: Arrow, Trident, Firework Rocket, Ender Pearl, Snowball, Ice Ball (26.4), and more

---

## Commands

> Permissions are configurable per-command in `disguises.json`.

| Command | Description |
|---------|-------------|
| `/disguise <type> [flags...]` | Disguise yourself |
| `/disguise player <name> [flags...]` or `/disguise as <name> [flags...]` | Disguise yourself as a named player skin |
| `/disguise <type> <target> [flags...]` | Disguise another player |
| `/disguise <type> <target> player <name> [flags...]` | Disguise another player as a named player skin |
| `/disguise entity <target> <type> [flags...]` | Disguise a targeted entity |
| `/disguise entity <target> player <name> [flags...]` | Disguise a targeted entity as a named player skin |
| `/disguise radius <r> <type> [flags...]` | Disguise all entities within radius |
| `/disguise radius <r> player <name> [flags...]` | Disguise all entities within radius as a named player skin |
| `/disguise modify <flags...>` | Modify your active disguise |
| `/disguise viewself [on\|off]` | Toggle whether you see your own disguise |
| `/undisguise [target]` | Remove a disguise |
| `/undisguise radius <r>` | Remove disguises from all entities within radius |
| `/disguises reload` | Reload the config |
| `/disguises info [player]` | Show active disguise info |
| `/disguises list` | List all currently disguised entities |
| `/disguises clearcache` | Clear the player-skin cache |
| `/disguises names` | Show chat/system disguise-name settings |
| `/disguises names <chat\|system\|hover> <on\|off>` | Change and persist a disguise-name setting (`death` remains an alias for `system`) |
| `/disguises observer <target> <viewer> <type> [flags]` | Set a per-observer disguise override |
| `/disguises removeobserver <target> <viewer>` | Remove one per-observer disguise override |
| `/disguises clearobservers <target>` | Remove all per-observer overrides for an entity |
| `/savedisguise save <name> <type> [flags...]` | Save a personal disguise preset |
| `/savedisguise apply <name>` | Apply a saved disguise preset |
| `/savedisguise list` | List your saved disguise presets |
| `/savedisguise delete <name>` | Delete a saved disguise preset |
| `/disguisehelp [type]` | List disguise types or flags for one type |

---

## Configuration

`disguises.json` (in your config folder):

| Option | Default | Description |
|--------|---------|-------------|
| `showDisguiseActionBar` | `true` | Show the disguise type in the action bar |
| `actionBarIntervalTicks` | `100` | How often the action bar reminder appears (0 = only on change) |
| `disguiseSounds` | `true` | Replace sounds with the disguise type's sounds |
| `selfDisguiseDefault` | `false` | Players see their own disguise by default |
| `selfViewScalePercent` | `100` | Size of your own disguise in self-view (10-100%); lower it if a large disguise blocks your first-person view |
| `showDisguiseInTab` | `false` | Keep fake player disguises visible in the tab list while skins load |
| `tabRemoveDelayTicks` | `20` | Ticks before removing a fake player tab entry after spawn |
| `disguiseNamesInChat` | `false` | Show disguise names as signed-chat display names (also configurable with `/disguises names chat`) |
| `disguiseNamesInDeathMessages` | `false` | Show global disguise names in system messages such as deaths and advancements (config key retained for compatibility; use `/disguises names system`) |
| `revealRealNameOnHover` | `true` | Reveal the real account name when hovering a substituted name (also configurable with `/disguises names hover`) |
| `vanishedEntitiesHidden` | `true` | Hide vanished disguised entities from unauthorized observers |
| `undisguiseOnDeath` | `false` | Remove disguise when the player dies |
| `undisguiseOnWorldChange` | `false` | Remove disguise on dimension change |
| `persistDisguises` | `false` | Save and restore disguises across server restarts |
| `showEquipmentThroughDisguise` | `false` | Show the real entity's equipment through the disguise |
| `enforceTypePermissions` | `false` | Require `disguises.type.<type>` permission per entity type |
| `maxSavedPresetsPerPlayer` | `50` | Maximum saved presets per player (`0` = unlimited) |
| `permLevelSelf/Others/Entity/Radius` | `2` | Op levels for each command category |
| `permLevelAdmin` | `3` | Op level for `/disguises` admin commands |
| `permLevelType` | `4` | Fallback op level for per-type permissions without a permissions mod |
| `disabledEntityTypes` | `[]` | Block specific entity types from being used |

---

## Requirements

- **Fabric Loader**
- **Fabric API**
- Main build: Minecraft 26.4
- Alternate builds: Minecraft 26.3, 26.2, 26.1.2 and 1.21.11

## Alternate Builds

The main build targets the current Minecraft version from `gradle.properties` (26.4).

To build the Minecraft 26.3 jar:

```bash
./gradlew buildMc263
```

That produces a separate `mc26.3` classified jar in `versions/26.3/build/libs`.

To build the legacy Minecraft 26.2 jar:

```bash
./gradlew buildMc262
```

That produces a separate `mc26.2` classified jar in `versions/26.2/build/libs`.

To build the legacy Minecraft 26.1.2 jar:

```bash
./gradlew buildMc2612
```

That produces a separate `mc26.1.2` classified jar in `versions/26.1.2/build/libs`.

To build the legacy Minecraft 1.21.11 jar:

```bash
./gradlew buildMc12111
```

That produces a separate `mc1.21.11` classified jar in `versions/1.21.11/build/libs`.

The alternate builds leave the main target unchanged. They compile the same
`src/main/java`; see `gradle/legacy-sources.gradle` for how API differences are handled.

---

## Inspired by
[LibsDisguises](https://www.spigotmc.org/resources/libs-disguises.81/), the gold standard for Bukkit/Spigot disguise plugins, reimagined for Fabric.
