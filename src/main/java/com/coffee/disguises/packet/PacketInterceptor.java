package com.coffee.disguises.packet;

import com.coffee.disguises.DisguisesMod;
import com.coffee.disguises.compat.PacketCompat;
import com.coffee.disguises.compat.VanishCompat;
import com.coffee.disguises.core.DisguiseManager;
import com.coffee.disguises.disguise.Disguise;
import com.coffee.disguises.disguise.DisguiseType;
import com.coffee.disguises.disguise.PlayerDisguise;
import com.coffee.disguises.event.DisguiseEvents;
import com.coffee.disguises.util.PlayerNames;
import com.mojang.authlib.GameProfile;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Builds and sends the disguised spawn packet sequence to individual observers.
 *
 * ─── MOB DISGUISES ────────────────────────────────────────────────────────────
 * Sequence: AddEntity → SetEntityData → SetEquipment → [delayed SetEquipment]
 *
 * ─── INANIMATE DISGUISES ──────────────────────────────────────────────────────
 * Boats, minecarts, falling blocks, etc. are not LivingEntities.
 * Only AddEntity is sent.  ARMOR_STAND is the exception (it IS a LivingEntity).
 *
 * ─── PLAYER DISGUISES ─────────────────────────────────────────────────────────
 * 1. ClientboundPlayerInfoUpdatePacket  (ADD_PLAYER + UPDATE_LISTED)
 * 2. ClientboundAddEntityPacket          (EntityTypes.PLAYER)
 * 3. ClientboundSetEntityDataPacket      (metadata / skin flags)
 * 4. ClientboundSetEquipmentPacket
 * 5. [delayed] ClientboundPlayerInfoRemovePacket
 *
 * ─── SELF-VIEW ────────────────────────────────────────────────────────────────
 * When Disguise.isSelfDisguise() is true the disguised player also receives the
 * disguise packets for their own entity ID.  This updates the client-side entity
 * registry so that interaction / nametag / particle lookups reflect the disguise
 * type.  Full third-person visual self-rendering requires a companion client mod
 * (the LocalPlayer is rendered directly, not via the entity registry), but the
 * self-view packets still provide partial feedback and future-proof the system.
 *
 * applySelfView()  — call after storing the disguise in DisguiseManager
 * removeSelfView() — call before removing from DisguiseManager (or pass null disguise
 *                    to refreshForNearbyPlayers which now includes the player themselves)
 */
public class PacketInterceptor {

    // ── Deferred queues ───────────────────────────────────────────────────────

    /**
     * Set to true while PacketInterceptor is sending a disguise metadata packet.
     * EntityDataUpdateMixin checks this flag: when true, the packet originated from
     * MetadataBuilder (correct types for the disguise) and must NOT be filtered.
     *
     * Without this, EntityDataUpdateMixin strips type-specific indices (≥15) from
     * our own packets — sheep color (index 17), baby (index 16), etc. would never
     * reach the client even though they are correct for the disguise entity type.
     *
     * ThreadLocal because the server thread sets/clears it synchronously around
     * send(), and the mixin's @Inject(HEAD) runs synchronously inside that same call.
     */
    public static final ThreadLocal<Boolean> SENDING_DISGUISE_METADATA =
            ThreadLocal.withInitial(() -> false);

    /**
     * Set to true while PacketInterceptor is intentionally sending a
     * ClientboundRemoveEntitiesPacket for a disguised entity.
     * EntityDataUpdateMixin checks this and allows our own controlled removes through,
     * while suppressing removes that originate from vanish mods.
     */
    public static final ThreadLocal<Boolean> SENDING_DISGUISE_REMOVE =
            ThreadLocal.withInitial(() -> false);

    /**
     * Set to true while the EntityDataUpdateMixin is re-sending a rotation packet with
     * the Ender Dragon 180° yRot offset applied.  Prevents the mixin from intercepting
     * its own re-sent packet and recursing infinitely (→ StackOverflowError).
     */
    public static final ThreadLocal<Boolean> SENDING_DRAGON_ROTATION =
            ThreadLocal.withInitial(() -> false);

    private record PendingEquipment(long tick, ServerPlayer observer, Entity entity) {}
    private record PendingTabRemove(long tick, ServerPlayer observer, UUID fakeUUID) {}
    private record PendingEntityDataResend(long tick, ServerPlayer observer, Entity entity) {}
    private record PendingSelfViewRespawn(long tick, UUID playerUUID) {}

    /**
     * Tracks an active self-view puppet entity.
     *
     * @param puppetId     fake entity ID sent to the player's own client (1_000_000_000 + player.getId())
     * @param tabUUID      UUID used for the fake tab-list entry (null for non-player disguises)
     * @param selfTeamName scoreboard team name used to hide the puppet's nametag (null if not set)
     */
    private record SelfViewPuppet(int puppetId, UUID tabUUID, String selfTeamName) {}

    private static final ConcurrentLinkedQueue<PendingEquipment>       pendingEquipment  = new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<PendingTabRemove>       pendingTabRemove  = new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<PendingEntityDataResend> pendingDataResend = new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<PendingSelfViewRespawn>  pendingSelfViewRespawn = new ConcurrentLinkedQueue<>();

    /** Ticks to wait after a respawn / dimension change before re-spawning the self-view puppet. */
    private static final int SELF_VIEW_RESPAWN_DELAY_TICKS = 10;

    /** Active self-view puppets: player UUID → puppet state. */
    private static final ConcurrentHashMap<UUID, SelfViewPuppet> selfViewPuppets = new ConcurrentHashMap<>();

    /**
     * Tracks the fake tab-list profile UUIDs we have injected for player-disguise
     * spawns: {observerUUID → {disguisedEntityUUID → fakeProfileUUID}}.
     *
     * Each time {@link #sendPlayerDisguiseSpawn} runs (initial disguise, async skin
     * fetch callback, observer retracking) it inserts a fresh random profile into
     * the observer's tab list.  Without this map, those entries accumulate and
     * outlive the disguise itself — producing the "disguise shown twice" duplicate
     * in the tab list, and the "fake player still visible after /undisguise"
     * leftover entry.  We use it to remove the previous entry before injecting a
     * new one, and to remove the final entry when the disguise is taken off.
     */
    private static final ConcurrentHashMap<UUID, ConcurrentHashMap<UUID, UUID>> injectedTabEntries =
            new ConcurrentHashMap<>();

    /**
     * Last-sent packed state for each puppet: bits 0–7 = entity flags byte, bits 8–15 = Pose ordinal.
     * Used to suppress redundant metadata updates in syncSelfViewPuppets.
     */
    private static final ConcurrentHashMap<UUID, long[]> lastPuppetState = new ConcurrentHashMap<>();

    /** Cached reflection field for ClientboundAnimatePacket.action (int). */
    private static volatile java.lang.reflect.Field ANIMATE_ACTION_FIELD;

    /**
     * Returns the action value from a {@link ClientboundAnimatePacket} without needing
     * a public getter.  Uses reflection with name-based fallback.
     *
     * Known action constants (MC 1.21.x):
     *   0 = SWING_MAIN_HAND
     *   2 = WAKE_UP_PLAYER  ← casts to AbstractClientPlayer, crashes non-player disguises
     *   3 = SWING_OFF_HAND
     *   4 = CRITICAL_HIT
     *   5 = MAGIC_CRITICAL_HIT
     *
     * @return the action int, or -1 on failure
     */
    public static int getAnimateAction(ClientboundAnimatePacket pkt) {
        java.lang.reflect.Field f = ANIMATE_ACTION_FIELD;
        if (f == null) {
            for (String name : new String[]{"action", "b", "f_135563_"}) {
                try {
                    java.lang.reflect.Field candidate =
                            ClientboundAnimatePacket.class.getDeclaredField(name);
                    if (candidate.getType() == int.class) {
                        candidate.setAccessible(true);
                        ANIMATE_ACTION_FIELD = f = candidate;
                        break;
                    }
                } catch (NoSuchFieldException ignored) {}
            }
            if (f == null) {
                // Scan: skip first int field (entity id), take the second (action)
                java.lang.reflect.Field first = null;
                for (java.lang.reflect.Field candidate :
                        ClientboundAnimatePacket.class.getDeclaredFields()) {
                    if (candidate.getType() == int.class) {
                        if (first == null) { first = candidate; continue; }
                        candidate.setAccessible(true);
                        ANIMATE_ACTION_FIELD = f = candidate;
                        break;
                    }
                }
            }
        }
        if (f == null) return -1;
        try { return f.getInt(pkt); }
        catch (Exception e) { return -1; }
    }

    /** Last fixed-point position sent per disguised entity per observer, for movement sync. */
    private static final ConcurrentHashMap<UUID, ConcurrentHashMap<UUID, long[]>> lastSyncPos =
            new ConcurrentHashMap<>();

    /** Called every tick from DisguisesMod.END_SERVER_TICK. */
    public static void flushPendingEquipment(MinecraftServer server) {
        long tick = server.getTickCount();

        pendingEquipment.removeIf(pe -> {
            if (pe.tick() > tick) return false;
            if (!pe.observer().isAlive() || pe.observer().isRemoved()) return true;
            if (!pe.entity().isAlive()) return true;
            sendEquipmentPacket(pe.observer(), pe.entity());
            return true;
        });

        pendingTabRemove.removeIf(tr -> {
            if (tr.tick() > tick) return false;
            if (!tr.observer().isAlive() || tr.observer().isRemoved()) return true;
            tr.observer().connection.send(new ClientboundPlayerInfoRemovePacket(List.of(tr.fakeUUID())));
            return true;
        });

        pendingSelfViewRespawn.removeIf(pr -> {
            if (pr.tick() > tick) return false;
            ServerPlayer player = server.getPlayerList().getPlayer(pr.playerUUID());
            if (player == null) return true;  // logged off — drop silently
            Disguise disguise = DisguiseManager.INSTANCE.getDisguise(player);
            if (disguise != null && disguise.isSelfDisguise() && !player.isSpectator()) {
                applySelfView(player, disguise);
            }
            return true;
        });

        pendingDataResend.removeIf(dr -> {
            if (dr.tick() > tick) return false;
            if (!dr.observer().isAlive() || dr.observer().isRemoved()) return true;
            if (!dr.entity().isAlive()) return true;

            // Re-resolve what this observer should see *now*.  The resend was queued
            // for a player disguise 3 ticks ago; if the entity has since been
            // undisguised or switched to another type, the client entity is no longer
            // a player, and pushing player-layout data at it (with the filter bypass
            // set) is a type mismatch that disconnects the observer.  The respawn that
            // replaced the player disguise already sent the correct metadata.
            Disguise disguise = DisguiseManager.INSTANCE.getDisguiseForObserver(
                    dr.entity(), dr.observer().getUUID());
            if (disguise == null) disguise = DisguiseManager.INSTANCE.getDisguise(dr.entity());
            if (!(disguise instanceof PlayerDisguise)) return true;

            List<net.minecraft.network.syncher.SynchedEntityData.DataValue<?>> values;
            if (dr.entity() instanceof ServerPlayer) {
                // Real player as player: its own tracker already has Player layout.
                values = dr.entity().getEntityData().getNonDefaultValues();
            } else {
                // Mob as player: the mob's own data past the LivingEntity range has the
                // wrong layout, so resend the disguise's synthesized metadata instead
                // (it carries the skin-layer byte that this resend exists to deliver).
                values = MetadataBuilder.build(disguise.getWatcher(), disguise.getType(), dr.entity());
            }

            if (values != null && !values.isEmpty()) {
                // Use the SENDING_DISGUISE_METADATA bypass flag so EntityDataUpdateMixin
                // does not strip the high-index player-layout fields we are intentionally
                // forwarding here (skin parts, main hand, etc.).  Without it, the mixin
                // would see entity=mob / disguise=PLAYER and cap at MAX_LIVING_ENTITY_ID=14,
                // stripping everything we just built and leaving the disguise skinless.
                SENDING_DISGUISE_METADATA.set(true);
                try {
                    dr.observer().connection.send(
                            new ClientboundSetEntityDataPacket(dr.entity().getId(), values));
                } finally {
                    SENDING_DISGUISE_METADATA.set(false);
                }
            }
            return true;
        });
    }

    // =========================================================================
    // Self-view — public API (puppet entity approach)
    // =========================================================================

    /**
     * Spawns a puppet entity on the player's own client to show their disguise appearance.
     *
     * Instead of replacing the player's own entity ID (which corrupts the LocalPlayer
     * object and causes freezing), we spawn a completely separate fake entity at a
     * collision-free ID ({@code 1_000_000_000 + player.getId()}).  The puppet is kept
     * in sync every tick by {@link #syncSelfViewPuppets}.  The player's own entity and
     * LocalPlayer remain completely untouched.
     *
     * Must be called AFTER DisguiseManager has stored the disguise.
     */
    public static void applySelfView(ServerPlayer player, Disguise disguise) {
        // Remove any stale puppet first (e.g. rapid re-disguise)
        removeSelfViewPuppetIfPresent(player);

        int puppetId = 1_000_000_000 + player.getId();
        Vec3 vel = player.getDeltaMovement();
        UUID tabUUID = null;
        String selfTeamName = null;
        // The string that represents this puppet in the scoreboard/team system.
        // For player puppets this is the fake profile name; for others it is a
        // unique synthetic name that we set as a hidden custom-name on the entity
        // so that the client can resolve team membership via getScoreboardName().
        String puppetMemberName = null;

        if (disguise instanceof PlayerDisguise pd) {
            // ── Player disguise: inject skin into tab list using a random fake UUID ──
            GameProfile skinSource = pd.hasSkin()
                    ? pd.getSkinProfile()
                    : buildDefaultProfile(pd.getDisguiseName());
            tabUUID = UUID.randomUUID();
            // Honour setCustomName for self-view too (see buildSkinProfile docs).
            GameProfile fakeProfile = buildSkinProfile(tabUUID, skinSource,
                    pd.getWatcher().getCustomName());

            player.connection.send(buildRawPlayerInfoPacket(fakeProfile, false));
            player.connection.send(new ClientboundAddEntityPacket(
                    puppetId, tabUUID,
                    player.getX(), player.getY(), player.getZ(),
                    player.getXRot(), player.getYRot(),
                    net.minecraft.world.entity.EntityTypes.PLAYER,
                    0, vel, player.getYHeadRot()
            ));
            sendMetadataPacketToId(player, puppetId, disguise);
            sendEquipmentPacketToId(player, puppetId, player);

            puppetMemberName = fakeProfile.name();

            // DO NOT schedule pendingTabRemove for self-view puppet tab entries.
            //
            // The PLAYER entity type requires the AddEntity UUID (tabUUID) to
            // match a live tab-list entry so the client can resolve the skin.
            // When the tab entry is removed via ClientboundPlayerInfoRemovePacket,
            // the client's handlePlayerInfoRemove() automatically despawns the
            // RemotePlayer entity whose UUID matches — killing the puppet.
            //
            // We manage the tab-entry lifetime explicitly: it stays alive for as
            // long as the puppet exists, and is removed together with the puppet
            // in removeSelfViewPuppetIfPresent() / syncSelfViewPuppets().

        } else if (disguise.getType().isInanimate()) {
            // Derive a unique UUID — the client entity registry rejects (or corrupts) a second
            // entity whose UUID matches an existing entry, so we must NOT reuse player.getUUID().
            UUID puppetEntityUUID = new UUID(
                    player.getUUID().getMostSignificantBits()  ^ 0xDEADBEEFCAFEBABEL,
                    player.getUUID().getLeastSignificantBits() ^ 0x0123456789ABCDEL);
            int data = getAddEntityData(disguise, player);
            player.connection.send(new ClientboundAddEntityPacket(
                    puppetId, puppetEntityUUID,
                    player.getX(), player.getY(), player.getZ(),
                    player.getXRot(), player.getYRot(),
                    disguise.getType().getEntityType(),
                    data, vel, player.getYHeadRot()
            ));
            sendMetadataPacketToId(player, puppetId, disguise);
            // Armor stand is inanimate-classified but is a LivingEntity — send equipment
            if (disguise.getType() == DisguiseType.ARMOR_STAND) {
                sendEquipmentPacketToId(player, puppetId, player);
            }
            // Entity.getScoreboardName() returns stringUUID (the UUID string), so use that
            // as the team member name so team collision rules apply to this puppet.
            puppetMemberName = puppetEntityUUID.toString();

        } else {
            // ── Mob disguise ──────────────────────────────────────────────────
            // Derive a unique UUID for the same reason as above.
            UUID puppetEntityUUID = new UUID(
                    player.getUUID().getMostSignificantBits()  ^ 0xDEADBEEFCAFEBABEL,
                    player.getUUID().getLeastSignificantBits() ^ 0x0123456789ABCDEL);
            player.connection.send(new ClientboundAddEntityPacket(
                    puppetId, puppetEntityUUID,
                    player.getX(), player.getY(), player.getZ(),
                    player.getXRot(), player.getYRot(),
                    disguise.getType().getEntityType(),
                    0, vel, player.getYHeadRot()
            ));
            sendMetadataPacketToId(player, puppetId, disguise);
            sendEquipmentPacketToId(player, puppetId, player);
            // Entity.getScoreboardName() returns stringUUID (the UUID string), so use that
            // as the team member name so team collision rules apply to this puppet.
            puppetMemberName = puppetEntityUUID.toString();
        }

        // Scale only applies to living-entity puppets.  Inanimate entity types (boat, minecart,
        // falling block, etc.) are not LivingEntities on the client and the attribute handler
        // will crash with "Server tried to update attributes of a non-living entity".
        // ARMOR_STAND is classified as inanimate here but IS a LivingEntity — include it.
        if (!disguise.getType().isInanimate() || disguise.getType() == DisguiseType.ARMOR_STAND) {
            sendScaleAttributeToId(player, puppetId, DisguisesMod.CONFIG.selfViewScale());
        }

        // Send the player's current pose and movement flags immediately so the puppet starts
        // in the right state (e.g. already crouching).  syncSelfViewPuppets will keep it in
        // sync on subsequent ticks, but the first-tick "changed from -1" fallback is redundant
        // when the player is in the default standing state — sending it here is explicit.
        sendInitialPoseToPuppet(player, puppetId, disguise);

        // ── Collision suppression team ────────────────────────────────────────────
        // A client-side scoreboard team with collisionRule=NEVER prevents the puppet
        // from pushing the player (and vice versa). For player-type disguises the team
        // also hides the floating nametag above the puppet's head.
        //
        // Non-player puppets need a scoreboard name to join the team. We assign one by
        // sending a hidden custom-name metadata packet (DATA_CUSTOM_NAME_VISIBLE=false).
        // The client's Entity.getScoreboardName() then returns that string, allowing the
        // team system to recognise the entity as a member.
        //
        // Both the puppet AND the player are added to the same team so that the NEVER
        // rule is applied when the game checks whether they should push each other.
        selfTeamName = "dsg" + puppetId;
        try {
            net.minecraft.world.scores.Scoreboard tempSb = new net.minecraft.world.scores.Scoreboard();
            net.minecraft.world.scores.PlayerTeam team =
                    new net.minecraft.world.scores.PlayerTeam(tempSb, selfTeamName);
            team.setCollisionRule(net.minecraft.world.scores.Team.CollisionRule.NEVER);
            if (disguise instanceof PlayerDisguise && !disguise.isShowName()) {
                // Also suppress the floating nametag above the player-type puppet,
                // unless the disguise explicitly requested the name be shown.
                team.setNameTagVisibility(net.minecraft.world.scores.Team.Visibility.NEVER);
            }
            if (puppetMemberName != null) {
                team.getPlayers().add(puppetMemberName);          // puppet entity
            }
            team.getPlayers().add(player.getScoreboardName());    // player themselves
            player.connection.send(
                    net.minecraft.network.protocol.game.ClientboundSetPlayerTeamPacket
                            .createAddOrModifyPacket(team, true));
        } catch (Exception e) {
            DisguisesMod.LOGGER.debug("[Disguises] Could not create puppet team: {}", e.getMessage());
            selfTeamName = null;
        }

        selfViewPuppets.put(player.getUUID(), new SelfViewPuppet(puppetId, tabUUID, selfTeamName));
    }

    /**
     * Removes the self-view puppet entity from the player's client.
     * The player's own entity is completely unaffected (it was never touched).
     */
    public static void removeSelfView(ServerPlayer player) {
        removeSelfViewPuppetIfPresent(player);
    }

    /**
     * Transfers the self-view puppet from {@code oldPlayer} to {@code newPlayer}
     * after a death-respawn or dimension-transfer when the disguise is kept.
     *
     * The old player's connection is gone after respawn; sending a remove packet
     * would silently fail or go nowhere.  Instead we just discard the stale state
     * and spawn a fresh puppet on the new connection.
     *
     * @param oldPlayer  the pre-respawn ServerPlayer instance (connection may be closed)
     * @param newPlayer  the post-respawn ServerPlayer instance (active connection)
     * @param disguise   the current disguise (must have isSelfDisguise()==true)
     */
    public static void transferSelfView(ServerPlayer oldPlayer, ServerPlayer newPlayer,
                                        Disguise disguise) {
        // Discard the stale puppet entry.  The puppet ENTITY is already gone client-side
        // (the respawn packet resets the client level), but the tab list survives a
        // respawn on the same connection — remove the old fake tab entry explicitly or
        // it leaks a ghost entry on every death.
        SelfViewPuppet stale = selfViewPuppets.remove(oldPlayer.getUUID());
        lastPuppetState.remove(oldPlayer.getUUID());
        if (stale != null && stale.tabUUID() != null) {
            pendingTabRemove.removeIf(tr -> tr.fakeUUID().equals(stale.tabUUID()));
            newPlayer.connection.send(new ClientboundPlayerInfoRemovePacket(List.of(stale.tabUUID())));
        }

        // Defer the fresh puppet spawn: at AFTER_RESPAWN time the client is still
        // re-initializing its level, and entity/team packets sent immediately can be
        // discarded — leaving the player without self-view until the next re-disguise.
        if (newPlayer.level() instanceof ServerLevel level && level.getServer() != null) {
            pendingSelfViewRespawn.add(new PendingSelfViewRespawn(
                    level.getServer().getTickCount() + SELF_VIEW_RESPAWN_DELAY_TICKS,
                    newPlayer.getUUID()));
        } else {
            applySelfView(newPlayer, disguise);
        }
    }

    /** Internal: despawn the puppet for this player, if one exists, and clear the map entry. */
    private static void removeSelfViewPuppetIfPresent(ServerPlayer player) {
        SelfViewPuppet puppet = selfViewPuppets.remove(player.getUUID());
        if (puppet == null) return;

        // 1. Explicitly remove the puppet entity first.
        //    This must come BEFORE removing the tab entry (step 2): when the client
        //    receives ClientboundPlayerInfoRemovePacket for a UUID that belongs to a
        //    live RemotePlayer entity, it automatically despawns that entity in
        //    handlePlayerInfoRemove().  Sending the explicit RemoveEntities first
        //    gives us controlled teardown order and avoids a double-remove race.
        SENDING_DISGUISE_REMOVE.set(true);
        try { player.connection.send(new ClientboundRemoveEntitiesPacket(puppet.puppetId())); }
        finally { SENDING_DISGUISE_REMOVE.set(false); }

        // 2. Clean up the fake tab-list entry that was keeping the puppet's skin alive.
        //    Cancel any deferred removal first (pendingTabRemove should be empty for
        //    self-view puppets since we stopped scheduling it, but guard anyway).
        if (puppet.tabUUID() != null) {
            UUID tu = puppet.tabUUID();
            pendingTabRemove.removeIf(tr -> tr.fakeUUID().equals(tu));
            player.connection.send(new ClientboundPlayerInfoRemovePacket(List.of(tu)));
        }

        // 3. Remove the nametag-hide team so it does not persist on the client.
        if (puppet.selfTeamName() != null) {
            try {
                net.minecraft.world.scores.Scoreboard tempSb = new net.minecraft.world.scores.Scoreboard();
                net.minecraft.world.scores.PlayerTeam team =
                        new net.minecraft.world.scores.PlayerTeam(tempSb, puppet.selfTeamName());
                player.connection.send(
                        net.minecraft.network.protocol.game.ClientboundSetPlayerTeamPacket
                                .createRemovePacket(team));
            } catch (Exception e) {
                DisguisesMod.LOGGER.debug("[Disguises] Could not remove puppet nametag team: {}", e.getMessage());
            }
        }

        lastPuppetState.remove(player.getUUID());
    }

    // =========================================================================
    // Self-view puppet tick sync
    // =========================================================================

    /**
     * Called every tick from DisguisesMod.END_SERVER_TICK.
     *
     * Keeps each active self-view puppet in sync with its owner's position and
     * head rotation.  Also cleans up stale entries (player offline, disguise removed).
     */
    public static void syncSelfViewPuppets(MinecraftServer server) {
        selfViewPuppets.entrySet().removeIf(e -> {
            UUID playerUUID = e.getKey();
            SelfViewPuppet puppet = e.getValue();

            ServerPlayer player = server.getPlayerList().getPlayer(playerUUID);
            if (player == null || !player.isAlive()) {
                // Player offline — no need to send remove (client is gone)
                lastPuppetState.remove(playerUUID);
                return true;
            }

            Disguise disguise = com.coffee.disguises.core.DisguiseManager.INSTANCE.getDisguise(player);
            if (disguise == null || !disguise.isSelfDisguise()) {
                // Disguise removed or self-view turned off — despawn puppet.
                // Remove the entity first, then the tab entry (same ordering rationale
                // as removeSelfViewPuppetIfPresent).
                SENDING_DISGUISE_REMOVE.set(true);
                try { player.connection.send(new ClientboundRemoveEntitiesPacket(puppet.puppetId())); }
                finally { SENDING_DISGUISE_REMOVE.set(false); }
                if (puppet.tabUUID() != null) {
                    pendingTabRemove.removeIf(tr -> tr.fakeUUID().equals(puppet.tabUUID()));
                    player.connection.send(new ClientboundPlayerInfoRemovePacket(
                            List.of(puppet.tabUUID())));
                }
                if (puppet.selfTeamName() != null) {
                    try {
                        net.minecraft.world.scores.Scoreboard tempSb = new net.minecraft.world.scores.Scoreboard();
                        net.minecraft.world.scores.PlayerTeam team =
                                new net.minecraft.world.scores.PlayerTeam(tempSb, puppet.selfTeamName());
                        player.connection.send(
                                net.minecraft.network.protocol.game.ClientboundSetPlayerTeamPacket
                                        .createRemovePacket(team));
                    } catch (Exception ignored) {}
                }
                lastPuppetState.remove(playerUUID);
                return true;
            }

            // Sync puppet position + head rotation to follow the player
            player.connection.send(PacketCompat.positionSync(puppet.puppetId(), player));

            byte headYRot = (byte) ((int) (player.getYHeadRot() * 256.0F / 360.0F));
            ClientboundRotateHeadPacket rotPkt = buildRotateHeadPacket(puppet.puppetId(), headYRot);
            if (rotPkt != null) player.connection.send(rotPkt);

            // ── Sync entity flags + pose ──────────────────────────────────────
            // Combines the disguise's static flags (on-fire, invisible, glowing) with the
            // player's real-time movement state (crouching, sprinting, swimming, elytra).
            byte staticFlags = (byte) (disguise.getWatcher().buildSharedFlags()
                    & (byte) (0x01 | 0x20 | 0x40)); // onFire | invisible | glowing
            byte dynamicFlags = 0;
            net.minecraft.world.entity.Pose pose = player.getPose();
            if (player.isShiftKeyDown())  dynamicFlags |= 0x02;  // sneak/crouch flag
            if (player.isSprinting())     dynamicFlags |= 0x08;
            if (player.isSwimming())      dynamicFlags |= 0x10;
            if (player.isFallFlying())    dynamicFlags |= (byte) 0x80;
            byte entityFlags = (byte) (staticFlags | dynamicFlags);

            long packed = ((long) (entityFlags & 0xFF)) | ((long) pose.ordinal() << 8);
            long[] lastState = lastPuppetState.computeIfAbsent(playerUUID, k -> new long[]{-1L});
            if (lastState[0] != packed) {
                lastState[0] = packed;
                java.util.List<net.minecraft.network.syncher.SynchedEntityData.DataValue<?>> stateUpdate =
                        MetadataBuilder.buildEntityStateUpdate(entityFlags, pose);
                if (!stateUpdate.isEmpty()) {
                    SENDING_DISGUISE_METADATA.set(true);
                    try {
                        player.connection.send(new net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket(
                                puppet.puppetId(), stateUpdate));
                    } finally {
                        SENDING_DISGUISE_METADATA.set(false);
                    }
                }
            }

            return false;
        });
    }

    // =========================================================================
    // Main entry point
    // =========================================================================

    public static void sendDisguisedSpawn(ServerPlayer observer, Entity entity, Disguise disguise) {
        if (VanishCompat.isVanishedFrom(entity, observer)) return;

        // Observer-specific disguise takes priority over the default disguise
        Disguise observerOverride = DisguiseManager.INSTANCE.getDisguiseForObserver(entity, observer.getUUID());
        if (observerOverride != null) disguise = observerOverride;

        if (!DisguiseEvents.BEFORE_SEND_SPAWN.invoker().onBeforeSendSpawn(observer, entity, disguise)) return;

        if (disguise instanceof PlayerDisguise pd) {
            sendPlayerDisguiseSpawn(observer, entity, pd);
        } else if (disguise.getType().isInanimate()) {
            sendInanimateDisguiseSpawn(observer, entity, disguise);
        } else {
            sendMobDisguiseSpawn(observer, entity, disguise);
        }
    }

    /**
     * Re-sends remove + spawn packets to a single observer, using whatever disguise
     * (default or observer-specific) applies to that observer.
     *
     * Useful after calling {@link DisguiseManager#setObserverDisguise} or
     * {@link DisguiseManager#removeObserverDisguise} to push the change immediately.
     *
     * @param observer  the player whose view should be refreshed
     * @param entity    the disguised entity
     */
    public static void refreshForObserver(ServerPlayer observer, Entity entity) {
        if (observer == entity) return;  // can't refresh self via entity packets
        SENDING_DISGUISE_REMOVE.set(true);
        try { observer.connection.send(new ClientboundRemoveEntitiesPacket(entity.getId())); }
        finally { SENDING_DISGUISE_REMOVE.set(false); }

        // Tear down any prior player-disguise nametag-hide team; sendPlayerDisguiseSpawn
        // re-adds it if the new disguise is a hidden-name player disguise.
        removeNametagHideTeam(observer, entity.getUUID());

        // Determine which disguise this observer should see
        Disguise disguise = DisguiseManager.INSTANCE.getDisguiseForObserver(entity, observer.getUUID());
        if (disguise == null) disguise = DisguiseManager.INSTANCE.getDisguise(entity);

        if (disguise != null) {
            sendDisguisedSpawn(observer, entity, disguise);
        } else {
            sendVanillaRespawn(observer, entity);
        }
    }

    // =========================================================================
    // Spawn helpers
    // =========================================================================

    private static void sendMobDisguiseSpawn(ServerPlayer observer, Entity entity,
                                             Disguise disguise) {
        Vec3 vel = entity.getDeltaMovement();
        // Ender Dragon model forward direction is 180° off from standard convention.
        // Offset yRot and yHeadRot by 180° so the client sees the dragon facing correctly.
        boolean isEnderDragon = disguise.getType() == DisguiseType.ENDER_DRAGON;
        observer.connection.send(new ClientboundAddEntityPacket(
                entity.getId(), entity.getUUID(),
                entity.getX(), entity.getY(), entity.getZ(),
                entity.getXRot(),
                isEnderDragon ? entity.getYRot() + 180.0f : entity.getYRot(),
                disguise.getType().getEntityType(),
                0, vel,
                isEnderDragon ? entity.getYHeadRot() + 180.0f : entity.getYHeadRot()
        ));
        sendMetadataPacket(observer, entity, disguise);
        sendEquipmentPacket(observer, entity);
        enqueueEquipmentResend(observer, entity);
    }

    private static void sendInanimateDisguiseSpawn(ServerPlayer observer, Entity entity,
                                                   Disguise disguise) {
        Vec3 vel = entity.getDeltaMovement();
        int data = getAddEntityData(disguise, entity);

        observer.connection.send(new ClientboundAddEntityPacket(
                entity.getId(), entity.getUUID(),
                entity.getX(), entity.getY(), entity.getZ(),
                entity.getXRot(), entity.getYRot(),
                disguise.getType().getEntityType(),
                data, vel, entity.getYHeadRot()
        ));

        // Armor stand is inanimate by classification but IS a LivingEntity —
        // send metadata and equipment so held/worn items appear correctly.
        if (disguise.getType() == DisguiseType.ARMOR_STAND) {
            sendMetadataPacket(observer, entity, disguise);
            sendEquipmentPacket(observer, entity);
            enqueueEquipmentResend(observer, entity);
            return;
        }

        // Minecarts: send metadata so the custom display block DataTracker fields
        // (DISPLAY_BLOCK_STATE_ID, DISPLAY_OFFSET_ID, CUSTOM_DISPLAY_ID) reach the client.
        if (disguise.getWatcher() instanceof com.coffee.disguises.watcher.MinecartWatcher) {
            sendMetadataPacket(observer, entity, disguise);
            return;
        }

        // BlockDisplay: send metadata so the block state and scale fields reach the client.
        // Without metadata the display entity has a zero scale and is invisible.
        if (disguise.getType() == DisguiseType.BLOCK_DISPLAY) {
            sendMetadataPacket(observer, entity, disguise);
        }
    }

    private static void sendPlayerDisguiseSpawn(ServerPlayer observer, Entity entity,
                                                PlayerDisguise pd) {
        GameProfile skinSource = pd.hasSkin()
                ? pd.getSkinProfile()
                : buildDefaultProfile(pd.getDisguiseName());

        // Always use a randomly-generated UUID for the fake tab entry to avoid
        // collisions when the observer IS the impersonated player.
        UUID fakeUUID = UUID.randomUUID();
        // A custom name (setCustomName) overrides the displayed name: for a PLAYER
        // disguise the nametag comes from the profile name, not the metadata field.
        GameProfile fakeProfile = buildSkinProfile(fakeUUID, skinSource,
                pd.getWatcher().getCustomName());

        Vec3 vel = entity.getDeltaMovement();

        // Remove any tab entry we injected for this same disguised entity on a
        // previous spawn (e.g. the async skin-fetch second pass).  Without this,
        // the old fake "Notch" entry stays in the tab list alongside the new one
        // and the disguise appears twice.
        clearInjectedTabEntry(observer, entity.getUUID());

        // Inject fake profile into client player-info storage so the skin texture is known.
        // Keep the entry alive for the disguise lifetime; modern clients consult this
        // profile while rendering the player entity, so removing it after a short delay
        // can leave Java-online and Bedrock disguises stuck on the default skin.
        observer.connection.send(buildRawPlayerInfoPacket(
                fakeProfile, DisguisesMod.CONFIG.showDisguiseInTab));
        recordInjectedTabEntry(observer, entity.getUUID(), fakeUUID);

        observer.connection.send(new ClientboundAddEntityPacket(
                entity.getId(), fakeUUID,
                entity.getX(), entity.getY(), entity.getZ(),
                entity.getXRot(), entity.getYRot(),
                net.minecraft.world.entity.EntityTypes.PLAYER,
                0, vel, entity.getYHeadRot()
        ));

        sendMetadataPacket(observer, entity, pd);
        sendEquipmentPacket(observer, entity);
        enqueueEquipmentResend(observer, entity);

        // ── Floating nametag visibility ───────────────────────────────────────
        // For a PLAYER-type disguise the nametag above the head is rendered from the
        // fake GameProfile name, NOT from the DATA_CUSTOM_NAME_VISIBLE flag — so the
        // setCustomNameVisible / hidename flags cannot hide it on their own.  We hide
        // it the same way vanilla scoreboards do: by putting the entity's client-side
        // scoreboard name (the fake profile name) into a team with NameTagVisibility=NEVER.
        // Unless the disguise explicitly asked to show the name, hide it.
        if (pd.isShowName()) {
            removeNametagHideTeam(observer, entity.getUUID());
        } else {
            sendNametagHideTeam(observer, entity.getUUID(), fakeProfile.name());
        }

        // Resend full entity data after 3 ticks to deliver skin-customisation byte
        if (entity.level() instanceof ServerLevel level && level.getServer() != null) {
            pendingDataResend.add(new PendingEntityDataResend(
                    level.getServer().getTickCount() + 3, observer, entity));
        }

        // The fake player-info entry is removed by clearInjectedTabEntry() when the
        // disguise refreshes, leaves view, or is removed.
    }

    // =========================================================================
    // data field for AddEntityPacket
    // =========================================================================

    /**
     * Returns the AddEntityPacket {@code data} integer for entity types that
     * require a non-zero value in that field.
     *
     * ── FallingBlock ──────────────────────────────────────────────────────────
     * Encodes a block-state ID.  We default to sand.  If the state ID changes
     * in a future MC version the visual falls back to air (invisible) — harmless.
     *
     * ── Painting ──────────────────────────────────────────────────────────────
     * The client's AddEntity handler for paintings does:
     *   Validate.isTrue(variantId != 0)
     * where variantId is the {@code data} field of the packet.  Vanilla encodes
     * the painting variant as {@code rawRegistryId + 1} so that 0 can represent
     * "null / missing", which would crash the client.  We look up the first
     * available variant from the server's dynamic registry and encode it the
     * same way.  The painting will render with that variant's artwork.
     *
     * ── All others ────────────────────────────────────────────────────────────
     * 0 is the vanilla default / unused.
     *
     * @param disguise the active disguise
     * @param entity   the disguised entity (used for registry/level access)
     */
    private static int getAddEntityData(Disguise disguise, Entity entity) {
        if (disguise.getType() == DisguiseType.FALLING_BLOCK) {
            // If the watcher specifies a block, use it; otherwise fall back to SAND.
            if (disguise.getWatcher() instanceof com.coffee.disguises.watcher.FallingBlockWatcher fbw) {
                return fbw.getBlockId();
            }
            try {
                return net.minecraft.world.level.block.Block.getId(
                        net.minecraft.world.level.block.Blocks.SAND.defaultBlockState());
            } catch (Exception e) {
                return 0;
            }
        }
        if (disguise.getType() == DisguiseType.EXPERIENCE_ORB) {
            // data = experience value, determines which orb texture size the client renders.
            // 1 = tiny orb (1 xp), 7 = small orb (≥7 xp), 37 = medium, 149 = large, etc.
            return 7;
        }
        // NOTE: PAINTING is intentionally absent from DisguiseType (excluded).
        // Painting AddEntityPacket requires a valid block-face to hang on;
        // the client crashes with Validate.isTrue if none exists in open air.
        return 0;
    }

    // =========================================================================
    // Puppet / self-view helpers
    // =========================================================================

    /**
     * Sends the player's current movement state (crouching, sprinting, etc.) to a
     * newly spawned puppet so it is correct from the very first frame.
     */
    private static void sendInitialPoseToPuppet(ServerPlayer player, int puppetId, Disguise disguise) {
        byte staticFlags = (byte) (disguise.getWatcher().buildSharedFlags() & (byte) (0x01 | 0x20 | 0x40));
        byte dynamicFlags = 0;
        if (player.isShiftKeyDown()) dynamicFlags |= 0x02;
        if (player.isSprinting())    dynamicFlags |= 0x08;
        if (player.isSwimming())     dynamicFlags |= 0x10;
        if (player.isFallFlying())   dynamicFlags |= (byte) 0x80;
        byte entityFlags = (byte) (staticFlags | dynamicFlags);

        java.util.List<net.minecraft.network.syncher.SynchedEntityData.DataValue<?>> update =
                MetadataBuilder.buildEntityStateUpdate(entityFlags, player.getPose());
        if (update.isEmpty()) return;
        SENDING_DISGUISE_METADATA.set(true);
        try {
            player.connection.send(new ClientboundSetEntityDataPacket(puppetId, update));
        } finally {
            SENDING_DISGUISE_METADATA.set(false);
        }
    }

    /**
     * Forwards Entity base-field data updates (indices 0–7) from the player's own entity
     * to the self-view puppet.  Called by EntityDataUpdateMixin when the player receives
     * their own {@code ClientboundSetEntityDataPacket} (via vanilla's broadcastAndSend).
     *
     * This is the primary mechanism for syncing crouching, sprinting, swimming, elytra,
     * and other pose/flag changes to the puppet in real-time — no polling required.
     * Only indices 0–7 are forwarded: these are the universal Entity base fields
     * (shared flags, air, custom name, pose, etc.) that are valid for any entity type.
     */
    public static void forwardEntityDataToPuppet(ServerPlayer player,
                                                 ClientboundSetEntityDataPacket original) {
        SelfViewPuppet puppet = selfViewPuppets.get(player.getUUID());
        if (puppet == null) return;

        List<net.minecraft.network.syncher.SynchedEntityData.DataValue<?>> toForward =
                original.packedItems().stream()
                        .filter(v -> v.id() <= 7)
                        .toList();
        if (toForward.isEmpty()) return;

        SENDING_DISGUISE_METADATA.set(true);
        try {
            player.connection.send(new ClientboundSetEntityDataPacket(puppet.puppetId(), toForward));
        } finally {
            SENDING_DISGUISE_METADATA.set(false);
        }
    }

    /**
     * Forwards an arm-swing animation to the self-view puppet for the given player.
     * Called from the pre-26.3 LivingEntitySwingMixin when a player begins a new
     * swing, so the puppet mirrors the arm animation in third-person view.
     *
     * @param player the swinging player
     * @param action one of {@code ClientboundAnimatePacket.SWING_MAIN_HAND} (0) or
     *               {@code ClientboundAnimatePacket.SWING_OFF_HAND} (3)
     */
    public static void forwardAnimationToPuppet(ServerPlayer player, int action) {
        forwardToPuppet(player, puppetId -> {
            // ClientboundAnimatePacket's public constructor requires an Entity, so we
            // build the packet by writing raw bytes and decoding via STREAM_CODEC.
            net.minecraft.network.FriendlyByteBuf buf = new net.minecraft.network.FriendlyByteBuf(
                    io.netty.buffer.Unpooled.buffer(10));
            try {
                buf.writeVarInt(puppetId);
                buf.writeVarInt(action);
                return ClientboundAnimatePacket.STREAM_CODEC.decode(buf);
            } finally {
                buf.release();
            }
        });
    }

    /**
     * Sends the packet built by {@code packetForPuppet} (given the puppet's entity id)
     * to the player's own client, if they have a self-view puppet that can animate.
     */
    public static void forwardToPuppet(ServerPlayer player,
                                       java.util.function.IntFunction<net.minecraft.network.protocol.Packet<?>> packetForPuppet) {
        SelfViewPuppet puppet = selfViewPuppets.get(player.getUUID());
        if (puppet == null) return;
        // Before 26.3 the client's ClientboundAnimatePacket handler unconditionally casts
        // to LivingEntity; sending it to an inanimate puppet (TNT, Boat, etc.) crashes.
        Disguise animDisguise = DisguiseManager.INSTANCE.getDisguise(player);
        if (animDisguise != null && animDisguise.getType().isInanimate()) return;
        try {
            player.connection.send(packetForPuppet.apply(puppet.puppetId()));
        } catch (Exception e) {
            DisguisesMod.LOGGER.debug("[Disguises] forwardToPuppet failed: {}", e.getMessage());
        }
    }

    /**
     * Sends a metadata packet for a puppet entity (arbitrary int ID, not in server registry).
     * Uses {@link #SENDING_DISGUISE_METADATA} bypass so the mixin does not strip it.
     */
    private static void sendMetadataPacketToId(ServerPlayer observer, int entityId, Disguise disguise) {
        try {
            // Pass the observer so MetadataBuilder can resolve registry-backed values
            // (cat/frog/mooshroom variants) via the observer's level RegistryAccess.
            List<net.minecraft.network.syncher.SynchedEntityData.DataValue<?>> values =
                    MetadataBuilder.build(disguise.getWatcher(), disguise.getType(), observer);
            if (!values.isEmpty()) {
                SENDING_DISGUISE_METADATA.set(true);
                try {
                    observer.connection.send(new ClientboundSetEntityDataPacket(entityId, values));
                } finally {
                    SENDING_DISGUISE_METADATA.set(false);
                }
            }
        } catch (Exception e) {
            DisguisesMod.LOGGER.warn("[Disguises] Failed to send puppet metadata (id={}): {}",
                    entityId, e.getMessage());
        }
    }

    /**
     * Sends equipment for a puppet entity (arbitrary int ID).
     * Reads slot contents from {@code source}, applying any custom equipment from
     * the source entity's active disguise.
     */
    private static void sendEquipmentPacketToId(ServerPlayer observer, int entityId,
                                                LivingEntity source) {
        Disguise disguise = DisguiseManager.INSTANCE.getDisguise(source);
        java.util.Map<EquipmentSlot, ItemStack> custom =
                (disguise != null) ? disguise.getWatcher().getCustomEquipment() : null;
        List<com.mojang.datafixers.util.Pair<EquipmentSlot, ItemStack>> equipment = new ArrayList<>();
        for (EquipmentSlot slot : EquipmentSlot.values()) {
            ItemStack item = (custom != null && custom.containsKey(slot))
                    ? custom.get(slot).copy()
                    : DisguisesMod.CONFIG.showEquipmentThroughDisguise
                            ? source.getItemBySlot(slot).copy()
                            : ItemStack.EMPTY;
            equipment.add(com.mojang.datafixers.util.Pair.of(slot, item));
        }
        observer.connection.send(new ClientboundSetEquipmentPacket(entityId, equipment));
    }

    /**
     * Sends a scale attribute update addressed to an arbitrary entity ID (no real server entity needed).
     * Uses the private {@code (int, List<AttributeSnapshot>)} constructor via reflection so we can
     * specify any entity ID without needing an {@link net.minecraft.world.entity.ai.attributes.AttributeInstance}.
     */
    private static void sendScaleAttributeToId(ServerPlayer observer, int entityId, double scale) {
        try {
            var snapshot = new ClientboundUpdateAttributesPacket.AttributeSnapshot(
                    net.minecraft.world.entity.ai.attributes.Attributes.SCALE,
                    scale,
                    java.util.Collections.emptyList());
            java.lang.reflect.Constructor<ClientboundUpdateAttributesPacket> ctor =
                    ClientboundUpdateAttributesPacket.class.getDeclaredConstructor(int.class, List.class);
            ctor.setAccessible(true);
            observer.connection.send(ctor.newInstance(entityId, List.of(snapshot)));
        } catch (Exception e) {
            DisguisesMod.LOGGER.warn("[Disguises] Failed to send scale attribute (id={}): {}",
                    entityId, e.getMessage());
        }
    }

    /**
     * Builds a {@link ClientboundRotateHeadPacket} addressed to an arbitrary entity ID.
     *
     * The public constructor only accepts an {@link Entity} argument (from which it reads
     * the entity ID).  We decode the packet from a raw buffer instead, which lets us
     * specify any int ID without needing a real server-side entity.
     */
    public static ClientboundRotateHeadPacket buildRotateHeadPacket(int entityId, byte yHeadRot) {
        try {
            net.minecraft.network.FriendlyByteBuf buf = new net.minecraft.network.FriendlyByteBuf(
                    io.netty.buffer.Unpooled.buffer(5));
            buf.writeVarInt(entityId);
            buf.writeByte(yHeadRot & 0xFF);
            ClientboundRotateHeadPacket pkt = ClientboundRotateHeadPacket.STREAM_CODEC.decode(buf);
            buf.release();
            return pkt;
        } catch (Exception e) {
            DisguisesMod.LOGGER.debug("[Disguises] buildRotateHeadPacket({}) failed: {}",
                    entityId, e.getMessage());
            return null;
        }
    }

    /**
     * Builds a GameProfile with a custom UUID but the skin properties (textures) taken
     * from {@code skinSource}.
     *
     * GameProfile is a record in authlib 7.x with a public 3-arg canonical constructor.
     * PropertyMap has no no-arg constructor and PropertyMap.EMPTY is immutable, so we
     * must construct a fresh mutable PropertyMap and pass it to the 3-arg constructor.
     */
    /**
     * Removes any previously-injected fake tab profile for this (observer, entity)
     * pair, both from the deferred queue and from the live client tab list.
     * Safe to call when no entry exists.
     */
    private static void clearInjectedTabEntry(ServerPlayer observer, UUID entityUUID) {
        var observerMap = injectedTabEntries.get(observer.getUUID());
        if (observerMap == null) return;
        UUID old = observerMap.remove(entityUUID);
        if (observerMap.isEmpty()) injectedTabEntries.remove(observer.getUUID());
        if (old == null) return;
        pendingTabRemove.removeIf(tr -> tr.fakeUUID().equals(old));
        try {
            observer.connection.send(new ClientboundPlayerInfoRemovePacket(List.of(old)));
        } catch (Exception ignored) {}
    }

    /** Records that {@code fakeUUID} is the current injected tab profile for this observer/entity pair. */
    private static void recordInjectedTabEntry(ServerPlayer observer, UUID entityUUID, UUID fakeUUID) {
        injectedTabEntries
                .computeIfAbsent(observer.getUUID(), k -> new ConcurrentHashMap<>())
                .put(entityUUID, fakeUUID);
    }

    /** Clears the tracked tab entry for every observer for the given disguised entity. */
    private static void clearAllInjectedTabEntries(MinecraftServer server, Entity entity) {
        cleanupForRemovedEntity(server, entity.getUUID());
    }

    /**
     * Server-side cleanup of all per-observer state for a disguised entity that is
     * leaving view (disconnect, dimension change, despawn, undisguise).  Removes
     * lingering injected fake tab profiles from every online observer, and removes
     * the entity from clients the vanish position sync had put it on.  Safe to call
     * regardless of whether the entity is still attached to a level.
     */
    public static void cleanupForRemovedEntity(MinecraftServer server, UUID entityUUID) {
        if (server != null) {
            for (ServerPlayer observer : server.getPlayerList().getPlayers()) {
                clearInjectedTabEntry(observer, entityUUID);
                // Also remove the player-disguise nametag-hide team across all observers,
                // including out-of-range / cross-dimension ones that refreshForNearbyPlayers skips.
                removeNametagHideTeam(observer, entityUUID);
            }
        }
        // Remove any stale entries for observers that may have disconnected.
        injectedTabEntries.values().forEach(m -> m.remove(entityUUID));
        injectedTabEntries.entrySet().removeIf(e -> e.getValue().isEmpty());
        // Observers the vanish sync was maintaining by hand are outside vanilla's
        // seenBy, so vanilla's own remove (despawn, disconnect) never reaches them.
        removeFromManuallySyncedObservers(server, entityUUID);
        // pendingTabRemove entries need no cleanup here: clearInjectedTabEntry above
        // already sent the live PlayerInfoRemove for every online observer.
    }

    /**
     * Whether a serverbound attack on {@code target} should be silently swallowed
     * instead of reaching vanilla's handler.
     *
     * Vanilla kicks the attacker ("multiplayer.disconnect.invalid_entity_attacked")
     * when the target is an item entity, experience orb, or non-attackable arrow —
     * under the assumption that a legitimate client never aims at those.  A disguise
     * breaks that assumption: an item disguised as a zombie looks perfectly
     * attackable, so the observer's client happily swings at it and gets kicked.
     *
     * All of vanilla's kick-triggering types report {@code isAttackable() == false},
     * so that single check covers them without referencing version-specific classes
     * (AbstractArrow moved packages between the supported MC versions).
     */
    public static boolean shouldSwallowAttack(Entity target) {
        if (target == null) return false;
        if (DisguiseManager.INSTANCE.getDisguise(target) == null) return false;
        return !target.isAttackable();
    }

    /** Removes all server-side state tied to a specific observer (called on observer disconnect). */
    public static void cleanupForRemovedObserver(UUID observerUUID) {
        injectedTabEntries.remove(observerUUID);
        pendingEquipment.removeIf(pe -> pe.observer().getUUID().equals(observerUUID));
        pendingTabRemove.removeIf(tr -> tr.observer().getUUID().equals(observerUUID));
        pendingDataResend.removeIf(pe -> pe.observer().getUUID().equals(observerUUID));
        pendingSelfViewRespawn.removeIf(pr -> pr.playerUUID().equals(observerUUID));
        // Drop the now-empty per-entity maps too, the way cleanupForRemovedEntity
        // does for injectedTabEntries — otherwise one empty inner map is left behind
        // per disguised entity every time an observer disconnects.
        lastSyncPos.values().forEach(m -> m.remove(observerUUID));
        lastSyncPos.entrySet().removeIf(e -> e.getValue().isEmpty());
    }

    private static GameProfile buildSkinProfile(UUID fakeUUID, GameProfile skinSource) {
        return buildSkinProfile(fakeUUID, skinSource, null);
    }

    /**
     * Builds the fake GameProfile used to spawn a player-disguise entity, copying the
     * skin/cape Properties from {@code skinSource} but optionally overriding the name.
     *
     * The name override is how {@code setCustomName} takes effect on a PLAYER-type
     * disguise: the floating nametag above a RemotePlayer is rendered by the client
     * from the GameProfile name (decorated by scoreboard team), NOT from the
     * DATA_CUSTOM_NAME metadata index — so setting that metadata field has no visible
     * effect.  Routing the custom name through the profile name here is the only way
     * to change the displayed name.  The skin is unaffected: it loads from the copied
     * "textures" property, independent of the name.
     *
     * @param nameOverride the custom name to display, or null to keep the skin source's name
     */
    private static GameProfile buildSkinProfile(UUID fakeUUID, GameProfile skinSource,
                                                String nameOverride) {
        com.mojang.authlib.properties.PropertyMap props = new com.mojang.authlib.properties.PropertyMap(
                com.google.common.collect.LinkedHashMultimap.create(skinSource.properties()));
        return new GameProfile(fakeUUID, resolveProfileName(nameOverride, skinSource.name()), props);
    }

    /**
     * Resolves the name to put on a player-disguise GameProfile.
     *
     * Returns {@code fallback} when no custom name is set, otherwise the custom name.
     * Either way the result goes through {@link PlayerNames#forProfile}: the client
     * decodes player profile names with a 16-character limit and disconnects on
     * anything longer, so an over-length name — custom, typed as the skin name, or
     * returned by a Bedrock lookup — would kick every observer.
     */
    private static String resolveProfileName(String customName, String fallback) {
        String name = (customName == null || customName.isEmpty()) ? fallback : customName;
        return PlayerNames.forProfile(name);
    }

    // =========================================================================
    // PlayerInfoUpdatePacket construction
    // =========================================================================

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ClientboundPlayerInfoUpdatePacket buildRawPlayerInfoPacket(GameProfile fakeProfile,
                                                                              boolean listed) {
        var actions = java.util.EnumSet.of(
                ClientboundPlayerInfoUpdatePacket.Action.ADD_PLAYER,
                ClientboundPlayerInfoUpdatePacket.Action.UPDATE_LISTED
        );
        ClientboundPlayerInfoUpdatePacket.Entry entry = buildInfoEntry(fakeProfile, listed);

        // Strategy 1: internal (EnumSet, List<Entry>) constructor
        for (java.lang.reflect.Constructor<?> ctor :
                ClientboundPlayerInfoUpdatePacket.class.getDeclaredConstructors()) {
            Class<?>[] p = ctor.getParameterTypes();
            if (p.length == 2 && p[0] == java.util.EnumSet.class
                    && (p[1] == List.class || p[1] == java.util.Collection.class)) {
                try {
                    ctor.setAccessible(true);
                    return (ClientboundPlayerInfoUpdatePacket) ctor.newInstance(actions, List.of(entry));
                } catch (Exception e) {
                    DisguisesMod.LOGGER.debug("[Disguises] Packet ctor strategy 1 failed: {}", e.getMessage());
                }
            }
        }

        // Strategy 2: public ctor + field inject
        try {
            var packet = new ClientboundPlayerInfoUpdatePacket(actions,
                    java.util.Collections.<ServerPlayer>emptyList());
            for (java.lang.reflect.Field f : ClientboundPlayerInfoUpdatePacket.class.getDeclaredFields()) {
                if (List.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    f.set(packet, List.of(entry));
                    return packet;
                }
            }
        } catch (Exception e) {
            DisguisesMod.LOGGER.error("[Disguises] Strategy 2 failed: {}", e.getMessage(), e);
        }

        throw new RuntimeException("[Disguises] Could not build ClientboundPlayerInfoUpdatePacket.");
    }

    private static ClientboundPlayerInfoUpdatePacket.Entry buildInfoEntry(GameProfile fakeProfile,
                                                                         boolean listed) {
        // Entry is a record in MC 1.21.11 with this exact public constructor:
        //   Entry(UUID profileId, GameProfile profile, boolean listed, int latency,
        //         GameType gameMode, Component displayName, boolean showHat,
        //         int listOrder, RemoteChatSession.Data chatSession)
        try {
            return new ClientboundPlayerInfoUpdatePacket.Entry(
                    fakeProfile.id(),           // profileId
                    fakeProfile,                // profile (carries textures property)
                    listed,                     // listed in tab
                    0,                          // latency
                    net.minecraft.world.level.GameType.SURVIVAL, // gameMode
                    null,                       // displayName
                    false,                      // showHat
                    0,                          // listOrder
                    null                        // chatSession
            );
        } catch (Exception e) {
            throw new RuntimeException("[Disguises] Could not construct ClientboundPlayerInfoUpdatePacket.Entry: "
                    + e.getMessage(), e);
        }
    }

    private static GameProfile buildDefaultProfile(String name) {
        String safeName = PlayerNames.forProfile(name);
        UUID uuid = UUID.nameUUIDFromBytes(("DisguisesFake:" + safeName).getBytes());
        return new GameProfile(uuid, safeName);
    }

    // =========================================================================
    // Player-disguise nametag hiding (observer-side)
    // =========================================================================

    /**
     * Returns the client-side scoreboard team name used to hide the floating nametag
     * above a player-disguised entity for an observer.
     *
     * The name is derived from the disguised entity's UUID so it is:
     *   • unique per disguised entity (no cross-entity interference), and
     *   • removable from cleanup paths that only have the UUID (not the entity id).
     *
     * Team names delivered over the wire are not subject to the 16-character limit
     * the {@code /team} command enforces — the client stores them in a plain map —
     * so the dash-stripped UUID (32 hex chars) is safe.
     */
    private static String nametagHideTeamName(UUID entityUUID) {
        return "dsgn" + entityUUID.toString().replace("-", "");
    }

    /**
     * Sends a client-side team (NameTagVisibility=NEVER) containing {@code memberName}
     * so the floating nametag above the player-disguised entity is hidden for this observer.
     *
     * {@code memberName} must equal the entity's client-side {@code getScoreboardName()} —
     * for a RemotePlayer that is the GameProfile name (the fake profile name we spawned with).
     */
    private static void sendNametagHideTeam(ServerPlayer observer, UUID entityUUID, String memberName) {
        if (memberName == null) return;
        try {
            net.minecraft.world.scores.Scoreboard tempSb = new net.minecraft.world.scores.Scoreboard();
            net.minecraft.world.scores.PlayerTeam team =
                    new net.minecraft.world.scores.PlayerTeam(tempSb, nametagHideTeamName(entityUUID));
            team.setNameTagVisibility(net.minecraft.world.scores.Team.Visibility.NEVER);
            team.getPlayers().add(memberName);
            observer.connection.send(
                    net.minecraft.network.protocol.game.ClientboundSetPlayerTeamPacket
                            .createAddOrModifyPacket(team, true));
        } catch (Exception e) {
            DisguisesMod.LOGGER.debug("[Disguises] Could not send nametag-hide team: {}", e.getMessage());
        }
    }

    /** Removes the nametag-hide team for this observer/entity pair. Safe to call unconditionally. */
    private static void removeNametagHideTeam(ServerPlayer observer, UUID entityUUID) {
        try {
            net.minecraft.world.scores.Scoreboard tempSb = new net.minecraft.world.scores.Scoreboard();
            net.minecraft.world.scores.PlayerTeam team =
                    new net.minecraft.world.scores.PlayerTeam(tempSb, nametagHideTeamName(entityUUID));
            observer.connection.send(
                    net.minecraft.network.protocol.game.ClientboundSetPlayerTeamPacket
                            .createRemovePacket(team));
        } catch (Exception ignored) {}
    }

    // =========================================================================
    // Shared helpers
    // =========================================================================

    private static void sendMetadataPacket(ServerPlayer observer, Entity entity,
                                           Disguise disguise) {
        try {
            // Pass the entity so MetadataBuilder can resolve registry-backed values
            // (cat/frog/mooshroom variants) via the entity's level RegistryAccess.
            List<net.minecraft.network.syncher.SynchedEntityData.DataValue<?>> values =
                    MetadataBuilder.build(disguise.getWatcher(), disguise.getType(), entity);
            if (!values.isEmpty()) {
                // Set bypass flag so EntityDataUpdateMixin knows this packet came from
                // MetadataBuilder (correct types for the disguise) and must not be filtered.
                SENDING_DISGUISE_METADATA.set(true);
                try {
                    observer.connection.send(new ClientboundSetEntityDataPacket(entity.getId(), values));
                } finally {
                    SENDING_DISGUISE_METADATA.set(false);
                }
            }
        } catch (Exception e) {
            DisguisesMod.LOGGER.warn("Failed to send disguise metadata for {}: {}",
                    entity.getUUID(), e.getMessage());
        }
    }

    private static void sendEquipmentPacket(ServerPlayer observer, Entity entity) {
        if (!(entity instanceof LivingEntity living)) return;
        Disguise disguise = DisguiseManager.INSTANCE.getDisguise(entity);
        java.util.Map<EquipmentSlot, ItemStack> custom =
                (disguise != null) ? disguise.getWatcher().getCustomEquipment() : null;
        List<com.mojang.datafixers.util.Pair<EquipmentSlot, ItemStack>> equipment = new ArrayList<>();
        for (EquipmentSlot slot : EquipmentSlot.values()) {
            ItemStack item = (custom != null && custom.containsKey(slot))
                    ? custom.get(slot).copy()
                    : DisguisesMod.CONFIG.showEquipmentThroughDisguise
                            ? living.getItemBySlot(slot).copy()
                            : ItemStack.EMPTY;
            equipment.add(com.mojang.datafixers.util.Pair.of(slot, item));
        }
        observer.connection.send(new ClientboundSetEquipmentPacket(entity.getId(), equipment));
    }

    private static void enqueueEquipmentResend(ServerPlayer observer, Entity entity) {
        if (entity.level() instanceof ServerLevel level && level.getServer() != null) {
            pendingEquipment.add(new PendingEquipment(
                    level.getServer().getTickCount() + 1, observer, entity));
        }
    }

    // =========================================================================
    // Refresh helpers (on apply / change / remove)
    // =========================================================================

    /**
     * Sends Remove + (disguised or vanilla) spawn packets to every observer whose
     * client currently has this entity: those vanilla tracks, plus those the vanish
     * position sync is maintaining by hand.  Also refreshes the disguised player
     * themselves if isSelfDisguise is set.
     *
     * Observers outside that set are skipped on purpose.  Spawning the entity on a
     * client vanilla does not track leaves a ghost there, because vanilla only sends
     * its eventual remove to the observers it tracks.
     *
     * @param entity  the entity whose disguise changed
     * @param disguise the new disguise, or null to restore vanilla appearance
     */
    public static void refreshForNearbyPlayers(Entity entity, Disguise disguise) {
        if (!(entity.level() instanceof ServerLevel level)) return;
        MinecraftServer server = level.getServer();
        if (server == null) return;

        java.util.Set<net.minecraft.server.network.ServerPlayerConnection> seenBy =
                getVanillaSeenBy(entity, level);
        ConcurrentHashMap<UUID, long[]> manual = lastSyncPos.get(entity.getUUID());

        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            // For the player themselves:
            //   - if selfDisguise is on, apply self-view separately (applySelfView / removeSelfView)
            //   - standard entity refresh path skips self to avoid corrupting the client's
            //     LocalPlayer object
            if (player == entity) continue;

            boolean vanillaTracks = seenBy != null
                    ? seenBy.contains(player.connection)
                    : isWithinVanillaTrackingRange(player, entity);
            long[] last = manual != null ? manual.get(player.getUUID()) : null;
            boolean manuallySynced = !vanillaTracks && isSyncSnapshot(last);
            if (!vanillaTracks && !manuallySynced) continue;

            SENDING_DISGUISE_REMOVE.set(true);
            try { player.connection.send(new ClientboundRemoveEntitiesPacket(entity.getId())); }
            finally { SENDING_DISGUISE_REMOVE.set(false); }
            // Clear any previously-injected fake tab entry for this observer/entity pair.
            // sendPlayerDisguiseSpawn() also clears+injects, so this is the no-op redundancy
            // safety net when the new state is non-player disguise or vanilla (undisguise),
            // ensuring leftover "Notch" entries are removed from the tab list.
            clearInjectedTabEntry(player, entity.getUUID());
            // Tear down any prior player-disguise nametag-hide team; sendPlayerDisguiseSpawn
            // re-adds it when the new disguise is a hidden-name player disguise.  Required so
            // that switching to a non-player disguise or undisguising restores the nametag.
            removeNametagHideTeam(player, entity.getUUID());
            if (disguise != null) {
                sendDisguisedSpawn(player, entity, disguise);
                if (manuallySynced) {
                    // Keep the sync loop's view of this client accurate: sendDisguisedSpawn
                    // sends nothing when the entity is vanished from this observer.
                    manual.put(player.getUUID(), VanishCompat.isVanishedFrom(entity, player)
                            ? HIDDEN : syncSnapshot(entity));
                }
            } else if (manuallySynced) {
                // Vanilla is not tracking this entity for them — in practice because a
                // vanish mod hides it — so the disguise was the only thing they could
                // see.  Undisguising must not reveal the real entity: the remove above
                // is the whole refresh.
                manual.remove(player.getUUID());
            } else {
                sendVanillaRespawn(player, entity);
            }
        }

        // Refresh self-view separately (isSelf path above was skipped)
        if (entity instanceof ServerPlayer selfPlayer) {
            if (disguise != null && disguise.isSelfDisguise()) {
                applySelfView(selfPlayer, disguise);
            } else if (disguise == null) {
                // Check if the previous disguise had selfDisguise set.
                // DisguiseManager calls removeSelfView directly before refreshForNearbyPlayers(null),
                // so we only need to handle it if somehow reached here without that call.
                // No-op: removeSelfView is called from DisguiseManager.removeDisguise.
            }
        }
    }

    // =========================================================================
    // Vanished + disguised position sync
    // =========================================================================

    /**
     * Called every server tick from DisguisesMod.
     *
     * When a player is vanished, their vanish mod removes unauthorized observers
     * from vanilla's ServerEntity.seenBy set. This stops ALL movement/rotation
     * packets to those observers, so the disguise entity freezes on their client.
     *
     * This method detects exactly which observers vanilla has stopped tracking
     * (by reading ChunkMap.TrackedEntity.seenBy via mixin accessor) even though they
     * are within vanilla's tracking range, and manually sends compact delta-position
     * + head-rotation packets to those observers every tick.
     *
     * This approach works regardless of which vanish mod is used — it detects
     * the effect (observer removed from vanilla tracking) rather than relying on
     * a VanishProvider integration.  Where a VanishProvider does report the entity
     * as hidden from an observer, that wins: the entity is removed from their client.
     *
     * Because vanilla only ever sends removes to its own seenBy set, every client
     * this method puts the entity on is also this method's to clean up — when the
     * observer leaves range, or the entity dies, unloads or logs out.  Missing that
     * cleanup is what used to leave frozen ghosts behind.
     */
    public static void syncVanishedDisguisedPositions(MinecraftServer server) {
        // Entities no longer disguised were cleaned up by their undisguise path
        // (refreshForNearbyPlayers / cleanupForRemovedEntity); just drop the state.
        lastSyncPos.keySet().removeIf(uuid -> !DisguiseManager.INSTANCE.isDisguised(uuid));

        for (UUID uuid : DisguiseManager.INSTANCE.getAllDisguisedUUIDs()) {
            // Find the entity across all loaded levels.
            Entity entity = null;
            for (ServerLevel lvl : server.getAllLevels()) {
                entity = lvl.getEntity(uuid);
                if (entity != null) break;
            }
            if (entity == null || !entity.isAlive()) {
                removeFromManuallySyncedObservers(server, uuid);
                continue;
            }
            if (!(entity.level() instanceof ServerLevel level)) continue;

            Disguise disguise = DisguiseManager.INSTANCE.getDisguise(entity);
            if (disguise == null) continue;

            // Get vanilla's seenBy set for this entity via the ChunkMapAccessor.
            // seenBy contains every ServerPlayerConnection that vanilla ServerEntity
            // is currently broadcasting movement to.
            java.util.Set<net.minecraft.server.network.ServerPlayerConnection> seenBy =
                    getVanillaSeenBy(entity, level);

            // Vanilla hides spectating players from non-spectators on purpose
            // (GameModeChangeMixin shows them the vanilla entity for that reason);
            // that untrack must not be mistaken for a vanish and resynced.
            boolean spectating = entity instanceof ServerPlayer sp && sp.isSpectator();

            ConcurrentHashMap<UUID, long[]> perObserver = lastSyncPos.get(uuid);

            // Observers within vanilla's range that vanilla is NOT tracking are ours.
            // Everyone else is not: drop their state, and take the entity off any
            // client we had put it on that vanilla will never clean up.
            List<ServerPlayer> targets = new ArrayList<>();
            for (ServerPlayer observer : server.getPlayerList().getPlayers()) {
                if (observer == entity) continue;
                boolean vanillaTracks = seenBy != null && seenBy.contains(observer.connection);
                if (!vanillaTracks && !spectating && isWithinVanillaTrackingRange(observer, entity)) {
                    targets.add(observer);
                    continue;
                }
                long[] last = perObserver != null ? perObserver.remove(observer.getUUID()) : null;
                // If vanilla tracks them now, its pairing already re-sent the entity.
                // If they changed level, their client dropped it with the old level.
                if (isSyncSnapshot(last) && !vanillaTracks && observer.level() == entity.level()) {
                    sendControlledRemove(observer, entity.getId());
                }
            }

            if (targets.isEmpty()) {
                if (perObserver != null && perObserver.isEmpty()) lastSyncPos.remove(uuid, perObserver);
                continue;
            }

            if (perObserver == null) {
                perObserver = lastSyncPos.computeIfAbsent(uuid, k -> new ConcurrentHashMap<>());
            }

            long[] now = syncSnapshot(entity);
            byte yRot     = (byte) ((int) (entity.getYRot()     * 256.0F / 360.0F));
            byte xRot     = (byte) ((int) (entity.getXRot()     * 256.0F / 360.0F));
            byte headYRot = (byte) ((int) (entity.getYHeadRot() * 256.0F / 360.0F));

            for (ServerPlayer observer : targets) {
                long[] last = perObserver.get(observer.getUUID());

                if (VanishCompat.isVanishedFrom(entity, observer)) {
                    // A VanishProvider hides the entity from this observer.  Take it off
                    // their client once; this also covers a remove EntityDataUpdateMixin
                    // suppressed because the vanish mod sent it before setting its flag.
                    if (last != HIDDEN) {
                        sendControlledRemove(observer, entity.getId());
                        perObserver.put(observer.getUUID(), HIDDEN);
                    }
                    continue;
                }

                boolean known = isSyncSnapshot(last);
                long dx = known ? now[0] - last[0] : 0;
                long dy = known ? now[1] - last[1] : 0;
                long dz = known ? now[2] - last[2] : 0;

                boolean bigJump = !known
                        || Math.abs(dx) > Short.MAX_VALUE
                        || Math.abs(dy) > Short.MAX_VALUE
                        || Math.abs(dz) > Short.MAX_VALUE;

                if (bigJump) {
                    // First appearance, reappearance after a vanish, or teleport:
                    // do a clean respawn of the disguise.
                    sendControlledRemove(observer, entity.getId());
                    sendDisguisedSpawn(observer, entity, disguise);
                    observer.connection.send(new ClientboundRotateHeadPacket(entity, headYRot));
                } else if (dx != 0 || dy != 0 || dz != 0) {
                    observer.connection.send(PacketCompat.posRot(
                            entity.getId(), (short) dx, (short) dy, (short) dz,
                            yRot, xRot, entity.onGround()));
                    observer.connection.send(new ClientboundRotateHeadPacket(entity, headYRot));
                } else {
                    observer.connection.send(new ClientboundMoveEntityPacket.Rot(
                            entity.getId(), yRot, xRot, entity.onGround()));
                    observer.connection.send(new ClientboundRotateHeadPacket(entity, headYRot));
                }
                perObserver.put(observer.getUUID(), now);
            }
        }
    }

    /**
     * Marker stored in {@link #lastSyncPos} for an observer we deliberately took the
     * entity away from because it is vanished from them.  Distinguishes "client has
     * nothing, already removed" from "never synced" (null) so the remove is sent once.
     */
    private static final long[] HIDDEN = new long[0];

    /**
     * Per-observer sync state for a client that has the entity:
     * {fixed-point x, y, z, entity id}.  The id is kept so the entity can still be
     * removed from that client after it has left every level.
     */
    private static long[] syncSnapshot(Entity entity) {
        return new long[]{
                (long) Math.floor(entity.getX() * 4096.0),
                (long) Math.floor(entity.getY() * 4096.0),
                (long) Math.floor(entity.getZ() * 4096.0),
                entity.getId()
        };
    }

    /** Whether this sync state means the observer's client currently has the entity. */
    private static boolean isSyncSnapshot(long[] state) {
        return state != null && state.length == 4;
    }

    private static void sendControlledRemove(ServerPlayer observer, int entityId) {
        SENDING_DISGUISE_REMOVE.set(true);
        try { observer.connection.send(new ClientboundRemoveEntitiesPacket(entityId)); }
        finally { SENDING_DISGUISE_REMOVE.set(false); }
    }

    /**
     * Removes the entity from every client the vanish sync had put it on and drops
     * its sync state.  Vanilla's own remove never reaches those clients, since they
     * are by definition not in its seenBy set.
     */
    private static void removeFromManuallySyncedObservers(MinecraftServer server, UUID entityUUID) {
        ConcurrentHashMap<UUID, long[]> perObserver = lastSyncPos.remove(entityUUID);
        if (perObserver == null || server == null) return;
        perObserver.forEach((observerUUID, state) -> {
            if (!isSyncSnapshot(state)) return;
            ServerPlayer observer = server.getPlayerList().getPlayer(observerUUID);
            if (observer != null) sendControlledRemove(observer, (int) state[3]);
        });
    }

    /**
     * Whether vanilla's entity tracker would pair {@code observer} with {@code entity}
     * on distance grounds — mirroring {@code ChunkMap.TrackedEntity.updatePlayer}:
     * horizontal distance within min(scaled type range incl. passengers, the player's
     * view distance), and the entity's chunk tracked by the player.
     *
     * Deliberately omits {@code Entity.broadcastToPlayer}, the hook vanish mods use.
     * The mod's contract is that a vanished-but-disguised entity stays visible as its
     * disguise (unless a {@link com.coffee.disguises.compat.VanishProvider} says otherwise), so a
     * vanish-induced untrack must still read as "in range" here.
     *
     * Every "should this observer see it" decision uses this rather than a fixed
     * radius.  A fixed 128 blocks is wider than most entity ranges (items 96, most
     * defaults 80, arrows 64) and than any low client render distance; the gap is
     * where observers were sent — or kept — entities vanilla would never remove,
     * leaving frozen ghosts on their client.
     */
    public static boolean isWithinVanillaTrackingRange(ServerPlayer observer, Entity entity) {
        if (entity.level() != observer.level()) return false;
        if (!(entity.level() instanceof ServerLevel level)) return false;

        int range = entity.getType().clientTrackingRange() * 16;
        for (Entity passenger : entity.getIndirectPassengers()) {
            range = Math.max(range, passenger.getType().clientTrackingRange() * 16);
        }
        range = level.getServer().getScaledTrackingDistance(range);

        net.minecraft.server.level.ChunkMap chunkMap = level.getChunkSource().chunkMap;
        int viewRange = ((com.coffee.disguises.mixin.ChunkMapAccessor) chunkMap)
                .disguises$getPlayerViewDistance(observer) * 16;
        double maxDist = Math.min(range, viewRange);

        double dx = observer.getX() - entity.getX();
        double dz = observer.getZ() - entity.getZ();
        if (dx * dx + dz * dz > maxDist * maxDist) return false;

        // Shift rather than ChunkPos.x: that is a field on 1.21.11 but a method on 26.x.
        return chunkMap.isChunkTracked(observer, entity.getBlockX() >> 4, entity.getBlockZ() >> 4);
    }

    /**
     * Returns the set of ServerPlayerConnections that vanilla's ServerEntity is
     * currently broadcasting movement to for the given entity.
     *
     * Returns null if the entity is not currently tracked (in which case the caller
     * should treat all in-range observers as needing manual sync).
     */
    private static java.util.Set<net.minecraft.server.network.ServerPlayerConnection>
    getVanillaSeenBy(Entity entity, ServerLevel level) {
        try {
            com.coffee.disguises.mixin.ChunkMapAccessor chunkMapAccessor =
                    (com.coffee.disguises.mixin.ChunkMapAccessor) level.getChunkSource().chunkMap;
            // Raw type: ChunkMap.TrackedEntity is private and cannot be named in source.
            @SuppressWarnings("rawtypes")
            it.unimi.dsi.fastutil.ints.Int2ObjectMap entityMap =
                    chunkMapAccessor.disguises$getEntityMap();
            Object tracked = entityMap.get(entity.getId());
            if (tracked == null) return null;
            com.coffee.disguises.mixin.TrackedEntityAccessor trackedAccessor =
                    (com.coffee.disguises.mixin.TrackedEntityAccessor) tracked;
            return trackedAccessor.disguises$getSeenBy();
        } catch (Exception e) {
            DisguisesMod.LOGGER.warn("[Disguises] getVanillaSeenBy failed: {}", e.getMessage());
            return null;
        }
    }

    public static void sendVanillaRespawn(ServerPlayer observer, Entity entity) {
        Vec3 vel = entity.getDeltaMovement();
        observer.connection.send(new ClientboundAddEntityPacket(
                entity.getId(), entity.getUUID(),
                entity.getX(), entity.getY(), entity.getZ(),
                entity.getXRot(), entity.getYRot(),
                entity.getType(), 0, vel, entity.getYHeadRot()
        ));
        List<net.minecraft.network.syncher.SynchedEntityData.DataValue<?>> values =
                entity.getEntityData().getNonDefaultValues();
        if (values != null && !values.isEmpty()) {
            observer.connection.send(new ClientboundSetEntityDataPacket(entity.getId(), values));
        }
        if (entity instanceof LivingEntity) {
            sendEquipmentPacket(observer, entity);
        }
    }
}
