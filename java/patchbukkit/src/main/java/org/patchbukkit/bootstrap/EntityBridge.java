package org.patchbukkit.bootstrap;

import static org.patchbukkit.bridge.BridgeUtils.currentBytes;
import static org.patchbukkit.bridge.BridgeUtils.remember;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.EntityLookup;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.dynamic.loading.ClassReloadingStrategy;
import net.bytebuddy.implementation.MethodDelegation;
import net.bytebuddy.implementation.bind.annotation.Argument;
import net.bytebuddy.implementation.bind.annotation.RuntimeType;
import net.bytebuddy.matcher.ElementMatchers;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.entity.Visibility;
import org.bukkit.Location;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.craftbukkit.entity.CraftLivingEntity;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Pose;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import io.papermc.paper.entity.TeleportFlag;
import org.bukkit.util.Vector;
import org.patchbukkit.bridge.BridgeUtils;
import org.patchbukkit.bridge.NativeFastPathFfi;
import patchbukkit.bridge.NativeBridgeFfi;
import patchbukkit.entity.DamageEntityRequest;
import patchbukkit.entity.EntityHealthResponse;
import patchbukkit.entity.EntityVelocityResponse;
import patchbukkit.entity.GetEntityIdResponse;
import patchbukkit.entity.IsOnGroundResponse;
import patchbukkit.entity.SetEntityHealthRequest;
import patchbukkit.entity.SetEntityCustomNameRequest;
import patchbukkit.entity.SetEntityPoseRequest;
import patchbukkit.entity.SetEntityVelocityRequest;
import patchbukkit.entity.TeleportEntityRequest;
import patchbukkit.world.EntitySummaryProto;
import patchbukkit.world.GetWorldEntitiesRequest;
import patchbukkit.world.GetWorldEntitiesResponse;
import patchbukkit.world.SpawnWorldEntityRequest;
import patchbukkit.world.SpawnWorldEntityResponse;

/**
 * Bridges Paper's NMS entity tracking, lifecycle, and state mutations to headless mode and Pumpkin.
 *
 * <p>In Paper's Moonrise chunk system, entity accessibility and ticking normally depend
 * on active chunk ticking threads. In headless mode, we intercept {@link EntityLookup#getEntityStatus(Entity)}
 * to always treat tracked entities as {@link Visibility#TICKING}, ensuring that entities
 * added to {@link ServerLevel} are immediately accessible to {@link org.bukkit.World#getEntities()}
 * and {@link org.bukkit.World#getEntity(UUID)}.
 *
 * <p>Additionally bridges entity spawn, removal, teleportation, and velocity between Bukkit/NMS
 * and Pumpkin's Rust-native entity system via FFI.
 */
public final class EntityBridge {

    private static final Logger LOGGER = Logger.getLogger("PatchBukkit");
    private static final Set<UUID> MIRRORED_FROM_PUMPKIN = ConcurrentHashMap.newKeySet();
    /** Paper copies of Pumpkin entities and the tick each was made: Pumpkin removes entities without telling Paper. */
    private static final java.util.Map<UUID, Integer> PUMPKIN_MIRRORS = new ConcurrentHashMap<>();
    /** Hash of the persistent data last sent to Pumpkin, per entity: unchanged data is not sent again. */
    private static final java.util.Map<UUID, Integer> PUSHED_PDC = new ConcurrentHashMap<>();
    /** Tick until which sweepMirrors must not copy an entity: Paper removed it (a plugin merged it away, Pumpkin's
     *  removal may lag) or the copy could not be made (no retry every second). */
    private static final java.util.Map<UUID, Integer> NO_MIRROR_UNTIL = new ConcurrentHashMap<>();

    private EntityBridge() {}

    public static void patch() {
        try {
            ByteBuddyAgent.install();
            ByteBuddy byteBuddy = new ByteBuddy();

            // 1. Intercept EntityLookup.getEntityStatus
            byteBuddy
                .redefine(EntityLookup.class)
                .method(ElementMatchers.named("getEntityStatus").and(ElementMatchers.takesArguments(Entity.class)))
                .intercept(MethodDelegation.to(EntityLookupInterceptor.class))
                // Give the entity its Pumpkin id before Paper indexes it: Paper's lookup and chunk slices are keyed
                // by id, so changing it later made Paper unable to remove the entity (GSit seats never went away).
                .visit(Advice.to(OnAddEntityAdvice.class).on(ElementMatchers.named("addEntity").and(ElementMatchers.takesArguments(Entity.class, boolean.class, boolean.class))))
                .make()
                .load(EntityLookup.class.getClassLoader(), ClassReloadingStrategy.fromInstalledAgent());

            // Area lookups (getNearbyEntities: StackMob merging, CarryOn, mob AI) skip entity chunks below FULL, and
            // headless Paper never loads a chunk, so they found nothing. Every entity already counts as TICKING above.
            try {
                Class<?> slices = Class.forName("ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices");
                byteBuddy
                    .redefine(slices)
                    .visit(Advice.to(SlicesCreatedAdvice.class).on(ElementMatchers.isConstructor()))
                    .visit(Advice.to(SlicesStatusAdvice.class).on(ElementMatchers.named("updateStatus")))
                    .make()
                    .load(slices.getClassLoader(), ClassReloadingStrategy.fromInstalledAgent());
            } catch (Throwable t) {
                LOGGER.log(Level.WARNING, "[PatchBukkit] Failed to hook ChunkEntitySlices: area entity lookups find nothing", t);
            }

            // 2. Intercept ServerLevel$EntityCallbacks for tracking start/end
            try {
                Class<?> callbacksClass = Class.forName("net.minecraft.server.level.ServerLevel$EntityCallbacks");
                byteBuddy
                    .redefine(callbacksClass)
                    .visit(Advice.to(OnTrackingStartAdvice.class).on(ElementMatchers.named("onTrackingStart").and(ElementMatchers.takesArguments(Entity.class))))
                    .visit(Advice.to(OnTrackingEndAdvice.class).on(ElementMatchers.named("onTrackingEnd").and(ElementMatchers.takesArguments(Entity.class))))
                    .make()
                    .load(callbacksClass.getClassLoader(), ClassReloadingStrategy.fromInstalledAgent());
            } catch (Throwable t) {
                LOGGER.log(Level.WARNING, "[PatchBukkit] Failed to hook ServerLevel$EntityCallbacks", t);
            }

            // Riding changes on Paper entities: Pumpkin owns what clients see, so mount or dismount there too.
            try {
                byteBuddy
                    .redefine(Entity.class)
                    .visit(Advice.to(OnAddPassengerAdvice.class).on(ElementMatchers.named("addPassenger").and(ElementMatchers.takesArguments(Entity.class))))
                    .visit(Advice.to(OnRemovePassengerAdvice.class).on(ElementMatchers.named("removePassenger").and(ElementMatchers.takesArguments(Entity.class, boolean.class))))
                    // A plugin killing or discarding a mob (ClickMobs picking it up) must remove Pumpkin's copy too:
                    // onTrackingEnd does that only for entities Paper tracked, which mirrored Pumpkin mobs never are.
                    .visit(Advice.to(OnSetRemovedAdvice.class).on(ElementMatchers.named("setRemoved").and(ElementMatchers.takesArguments(2))))
                    .make()
                    .load(Entity.class.getClassLoader(), ClassReloadingStrategy.fromInstalledAgent());
            } catch (Throwable t) {
                LOGGER.log(Level.WARNING, "[PatchBukkit] Failed to hook Entity passengers", t);
            }

            // 3. Intercept CraftEntity mutations (teleport and velocity) and live state queries (getLocation / getVelocity)
            try {
                remember(byteBuddy
                    .redefine(CraftEntity.class, currentBytes(CraftEntity.class))
                    .visit(Advice.to(OnTeleportAdvice.class).on(ElementMatchers.named("teleport0")))
                    .visit(Advice.to(OnTeleportAsyncAdvice.class).on(ElementMatchers.named("teleportAsync").and(ElementMatchers.takesArguments(3))))
                    .visit(Advice.to(OnSetVelocityAdvice.class).on(ElementMatchers.named("setVelocity").and(ElementMatchers.takesArguments(Vector.class))))
                    .visit(Advice.to(OnSyncStateAdvice.class).on(
                        ElementMatchers.named("getLocation")
                            .or(ElementMatchers.named("getVelocity").and(ElementMatchers.takesNoArguments()))
                    ))
                    .visit(Advice.to(OnLiveLocationAdvice.class).on(
                        ElementMatchers.named("getLocation").and(ElementMatchers.takesNoArguments()).and(ElementMatchers.returns(Location.class))
                    ))
                    .visit(Advice.to(OnIsOnGroundAdvice.class).on(
                        ElementMatchers.named("isOnGround").and(ElementMatchers.takesNoArguments())
                    ))
                    .visit(Advice.to(OnSetPoseAdvice.class).on(
                        ElementMatchers.named("setPose").and(ElementMatchers.takesArguments(Pose.class, boolean.class))
                    ))
                    .visit(Advice.to(OnGetEntityIdAdvice.class).on(
                        ElementMatchers.named("getEntityId").and(ElementMatchers.takesNoArguments())
                    ))
                    .visit(Advice.to(OnSetPersistentAdvice.class).on(
                        ElementMatchers.named("setPersistent").and(ElementMatchers.takesArguments(boolean.class))
                    ))
                    .visit(Advice.to(OnSetCustomNameAdvice.class).on(
                        ElementMatchers.named("setCustomName").and(ElementMatchers.takesArguments(String.class))
                            .or(ElementMatchers.named("customName").and(ElementMatchers.takesArguments(1)))
                            .or(ElementMatchers.named("setCustomNameVisible").and(ElementMatchers.takesArguments(boolean.class)))
                    ))
                    .make())
                    .load(CraftEntity.class.getClassLoader(), ClassReloadingStrategy.fromInstalledAgent());
            } catch (Throwable t) {
                LOGGER.log(Level.WARNING, "[PatchBukkit] Failed to hook CraftEntity mutations", t);
            }

            // Text displays a plugin spawns (StackMob's "Cow (5)" tag): Pumpkin's copy has no text until it is pushed.
            try {
                byteBuddy
                    .redefine(org.bukkit.craftbukkit.entity.CraftTextDisplay.class)
                    .visit(Advice.to(OnSetDisplayTextAdvice.class).on(
                        ElementMatchers.named("text").and(ElementMatchers.takesArguments(1))
                            .or(ElementMatchers.named("setText").and(ElementMatchers.takesArguments(String.class)))
                    ))
                    .make()
                    .load(CraftEntity.class.getClassLoader(), ClassReloadingStrategy.fromInstalledAgent());
            } catch (Throwable t) {
                LOGGER.log(Level.WARNING, "[PatchBukkit] Failed to hook CraftTextDisplay text", t);
            }

            // Babies a plugin makes (StackMob's bred child calls setBaby on an entity it just spawned).
            try {
                byteBuddy
                    .redefine(org.bukkit.craftbukkit.entity.CraftAgeable.class)
                    .visit(Advice.to(OnSetAgeAdvice.class).on(
                        ElementMatchers.named("setAge").and(ElementMatchers.takesArguments(int.class))
                            .or(ElementMatchers.namedOneOf("setBaby", "setAdult").and(ElementMatchers.takesNoArguments()))
                    ))
                    .make()
                    .load(CraftEntity.class.getClassLoader(), ClassReloadingStrategy.fromInstalledAgent());
            } catch (Throwable t) {
                LOGGER.log(Level.WARNING, "[PatchBukkit] Failed to hook CraftAgeable age", t);
            }

            // 4. Intercept CraftLivingEntity health & damage for non-player living entities
            try {
                remember(byteBuddy
                    .redefine(CraftLivingEntity.class, currentBytes(CraftLivingEntity.class))
                    .visit(Advice.to(OnLivingGetHealthAdvice.class).on(
                        ElementMatchers.named("getHealth").and(ElementMatchers.takesNoArguments())
                    ))
                    .visit(Advice.to(OnLivingSetHealthAdvice.class).on(
                        ElementMatchers.named("setHealth").and(ElementMatchers.takesArguments(double.class))
                    ))
                    .visit(Advice.to(OnLivingDamageAdvice.class).on(
                        ElementMatchers.named("damage").and(ElementMatchers.takesArguments(double.class, org.bukkit.entity.Entity.class))
                    ))
                    .visit(Advice.to(OnLivingDamageItemStackAdvice.class).on(
                        ElementMatchers.named("damageItemStack")
                    ))
                    .make())
                    .load(CraftLivingEntity.class.getClassLoader(), ClassReloadingStrategy.fromInstalledAgent());
            } catch (Throwable t) {
                LOGGER.log(Level.WARNING, "[PatchBukkit] Failed to hook CraftLivingEntity mutations", t);
            }

            LOGGER.info("[PatchBukkit] Successfully patched EntityLookup and entity lifecycle with ByteBuddy");
        } catch (Throwable t) {
            LOGGER.log(Level.WARNING, "[PatchBukkit] Failed to patch entity system with ByteBuddyAgent", t);
        }
    }

    public static void syncEntitiesFromPumpkin(ServerLevel level, UUID worldUuid) {
        if (level == null || worldUuid == null) return;
        try {
            GetWorldEntitiesRequest req = GetWorldEntitiesRequest.newBuilder()
                .setWorldUuid(BridgeUtils.convertUuid(worldUuid))
                .build();
            GetWorldEntitiesResponse res = NativeBridgeFfi.getWorldEntities(req);
            if (res != null && !res.getEntitiesList().isEmpty()) {
                for (EntitySummaryProto proto : res.getEntitiesList()) {
                    if (proto.getIsPlayer()) continue;
                    UUID entityUuid = BridgeUtils.convertUuid(proto.getUuid());
                    if (entityUuid == null || level.getEntity(entityUuid) != null) continue;

                    addMirror(level, entityUuid, proto.getEntityId(), proto.getEntityType(), proto.getX(), proto.getY(),
                        proto.getZ(), proto.getYaw(), proto.getPitch(), proto.getCustomName(), proto.getBukkitValues());
                }
            }
        } catch (Throwable t) {
            // Was swallowed silently, which hid that no Pumpkin entity was ever mirrored.
            java.util.logging.Logger.getLogger("PatchBukkit").log(java.util.logging.Level.WARNING, "Mirroring Pumpkin entities failed", t);
        }
    }

    /** Adds Paper's copy of a Pumpkin entity (no echo back to Pumpkin); null if the type cannot be made. */
    private static Entity addMirror(ServerLevel level, UUID entityUuid, int entityId, String type, double x, double y, double z,
                                    float yaw, float pitch, String customName, com.google.protobuf.ByteString bukkitValues) {
        String typeStr = type.toLowerCase(Locale.ROOT);
        Identifier key = typeStr.contains(":") ? Identifier.parse(typeStr) : Identifier.fromNamespaceAndPath("minecraft", typeStr);
        net.minecraft.world.entity.EntityType<?> entityType = BuiltInRegistries.ENTITY_TYPE.getValue(key);
        if (entityType == null) {
            entityType = net.minecraft.world.entity.EntityTypes.PIG;
        }
        Entity entity = entityType.create(level, EntitySpawnReason.LOAD);
        if (entity == null) return null;
        if (entityId != 0) {
            entity.setId(entityId);
        }
        entity.setUUID(entityUuid);
        entity.setPos(x, y, z);
        entity.setYRot(yaw);
        entity.setXRot(pitch);
        if (!customName.isEmpty()) {
            entity.setCustomName(io.papermc.paper.adventure.PaperAdventure.asVanilla(
                net.kyori.adventure.text.Component.text(customName)
            ));
        }
        // before the add: Paper fires EntityAddToWorldEvent in it, where StackMob registers mobs that carry a stack size
        if (bukkitValues != null) loadBukkitValues(entity, bukkitValues);
        MIRRORED_FROM_PUMPKIN.add(entityUuid);
        if (!level.addWithUUID(entity)) {
            MIRRORED_FROM_PUMPKIN.remove(entityUuid);
            return null;
        }
        PUMPKIN_MIRRORS.put(entityUuid, net.minecraft.server.MinecraftServer.currentTick);
        return entity;
    }

    /**
     * Every second: copies entities Pumpkin loaded since (with their persistent data), sends changed persistent data
     * back, and moves the Paper copies of Pumpkin entities to where Pumpkin has them, firing EntityMoveEvent. Paper
     * only moved a copy when a plugin asked for its location, and even then not its bounding box, so area lookups
     * (getNearbyEntities: StackMob merging) saw mobs where they spawned. Every 30 s: discards the copies whose Pumpkin entity is gone (died,
     * despawned, unloaded), so the Paper level does not grow forever and plugins do not merge into ghosts. Copies younger
     * than 5 s are kept: one made in CreatureSpawnEvent is in Pumpkin only once the event has returned.
     */
    public static void sweepMirrors(Iterable<ServerLevel> levels) {
        int now = net.minecraft.server.MinecraftServer.currentTick;
        if (now % 20 != 0) return;
        boolean sweep = now % 600 == 0;
        boolean moveListened = io.papermc.paper.event.entity.EntityMoveEvent.getHandlerList().getRegisteredListeners().length > 0;
        try {
            for (ServerLevel level : levels) {
                if (level.getWorld() == null) continue;
                GetWorldEntitiesResponse res = NativeBridgeFfi.getWorldEntities(GetWorldEntitiesRequest.newBuilder()
                    .setWorldUuid(BridgeUtils.convertUuid(level.getWorld().getUID())).build());
                if (res == null) continue; // no Pumpkin world for this level: keep its copies
                Set<UUID> alive = new java.util.HashSet<>();
                for (EntitySummaryProto p : res.getEntitiesList()) {
                    UUID uuid = BridgeUtils.convertUuid(p.getUuid());
                    alive.add(uuid);
                    if (p.getIsPlayer()) continue;
                    Entity copy = level.getEntity(uuid);
                    if (copy == null) {
                        // loaded from disk after the start (syncEntitiesFromPumpkin ran before any chunk had entities):
                        // without a copy plugins never see it, and StackMob stacks came back as single mobs.
                        // Not items or orbs: the summary has no stack or value, and an empty copy would reach plugins.
                        String type = p.getEntityType().toLowerCase(Locale.ROOT).replace("minecraft:", "");
                        if (type.equals("item") || type.equals("experience_orb") || NO_MIRROR_UNTIL.getOrDefault(uuid, 0) > now) continue;
                        if (addMirror(level, uuid, p.getEntityId(), p.getEntityType(), p.getX(), p.getY(), p.getZ(), p.getYaw(),
                                p.getPitch(), p.getCustomName(), p.getBukkitValues()) == null) {
                            NO_MIRROR_UNTIL.put(uuid, now + 600);
                        }
                        continue;
                    }
                    pushBukkitValues(copy);
                    if (!PUMPKIN_MIRRORS.containsKey(uuid) || copy.moonrise$isUpdatingSectionStatus()) continue;
                    double ox = copy.getX(), oy = copy.getY(), oz = copy.getZ();
                    float oyaw = copy.getYRot(), opitch = copy.getXRot();
                    copy.setPos(p.getX(), p.getY(), p.getZ());
                    copy.setYRot(p.getYaw());
                    copy.setXRot(p.getPitch());
                    // Paper fires this from the mob's own tick, which Pumpkin runs: StackMob moves its stack tag on it.
                    // shortcut: once a second and not cancellable (Pumpkin owns the movement); fire per move if a plugin needs that.
                    if ((ox != p.getX() || oy != p.getY() || oz != p.getZ()) && moveListened
                        && copy.getBukkitEntity() instanceof org.bukkit.entity.LivingEntity living) {
                        org.bukkit.World w = level.getWorld();
                        new io.papermc.paper.event.entity.EntityMoveEvent(living, new Location(w, ox, oy, oz, oyaw, opitch),
                            new Location(w, p.getX(), p.getY(), p.getZ(), p.getYaw(), p.getPitch())).callEvent();
                    }
                }
                if (!sweep) continue;
                for (var e : PUMPKIN_MIRRORS.entrySet()) {
                    if (now - e.getValue() < 100 || alive.contains(e.getKey())) continue;
                    Entity copy = level.getEntity(e.getKey());
                    if (copy == null) continue; // a copy in another level
                    PUMPKIN_MIRRORS.remove(e.getKey());
                    copy.discard();
                }
            }
            // copies Paper removed by a path that skipped handleEntityRemoved
            if (sweep) PUMPKIN_MIRRORS.entrySet().removeIf(e -> now - e.getValue() >= 100 && org.bukkit.Bukkit.getEntity(e.getKey()) == null);
            if (sweep) PUSHED_PDC.keySet().removeIf(u -> org.bukkit.Bukkit.getEntity(u) == null);
            if (sweep) NO_MIRROR_UNTIL.values().removeIf(until -> until <= now);
        } catch (Throwable t) {
            LOGGER.log(Level.WARNING, "[PatchBukkit] Syncing Paper copies of Pumpkin entities failed", t);
        }
    }

    /**
     * Sends the entity's persistent data (PDC) to Pumpkin when it changed, so it is saved with the entity: Paper's copy
     * is never saved, and StackMob stacks came back as single mobs after a restart.
     * shortcut: checked once a second from sweepMirrors, so a change in the last second before a stop is lost.
     */
    static void pushBukkitValues(Entity entity) {
        try {
            var pdc = ((CraftEntity) entity.getBukkitEntity()).getPersistentDataContainer();
            UUID uuid = entity.getUUID();
            Integer last = PUSHED_PDC.get(uuid);
            if (pdc.isEmpty() && last == null) return;
            net.minecraft.nbt.CompoundTag tag = pdc.toTagCompound();
            int hash = tag.hashCode();
            if (last != null && last == hash) return;
            byte[] nbt = new byte[0];
            if (!tag.isEmpty()) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                net.minecraft.nbt.NbtIo.write(tag, new java.io.DataOutputStream(out));
                nbt = out.toByteArray();
            }
            NativeBridgeFfi.setEntityBukkitValues(patchbukkit.entity.SetEntityBukkitValuesRequest.newBuilder()
                .setUuid(BridgeUtils.convertUuid(uuid))
                .setNbt(com.google.protobuf.ByteString.copyFrom(nbt))
                .build());
            PUSHED_PDC.put(uuid, hash);
        } catch (Throwable t) {
            LOGGER.log(Level.WARNING, "[PatchBukkit] Could not save the persistent data of " + entity.getType() + " " + entity.getUUID(), t);
        }
    }

    /** Puts the persistent data Pumpkin saved with an entity onto its new Paper copy. */
    static void loadBukkitValues(Entity copy, com.google.protobuf.ByteString nbt) {
        if (nbt.isEmpty()) return;
        try {
            net.minecraft.nbt.CompoundTag tag = net.minecraft.nbt.NbtIo.read(new java.io.DataInputStream(nbt.newInput()));
            var pdc = ((CraftEntity) copy.getBukkitEntity()).getPersistentDataContainer();
            pdc.putAll(tag);
            PUSHED_PDC.put(copy.getUUID(), pdc.toTagCompound().hashCode());
        } catch (Throwable t) {
            LOGGER.log(Level.WARNING, "[PatchBukkit] Could not read the persistent data of " + copy.getType() + " " + copy.getUUID(), t);
        }
    }

    /** Paper's copy of a creature Pumpkin is about to add (CreatureSpawnEvent), made now so plugins can mark it. */
    public static org.bukkit.entity.Entity mirrorPumpkinEntity(UUID worldUuid, UUID entityUuid, int entityId, String type,
                                                               double x, double y, double z) {
        if (worldUuid == null || entityUuid == null) return null;
        org.bukkit.entity.Entity known = org.bukkit.Bukkit.getEntity(entityUuid);
        if (known != null) return known;
        if (!(org.bukkit.Bukkit.getWorld(worldUuid) instanceof org.bukkit.craftbukkit.CraftWorld world)) {
            LOGGER.warning("[PatchBukkit] No Paper world for Pumpkin world " + worldUuid + ": cannot mirror spawning " + type);
            return null;
        }
        try {
            Entity entity = addMirror(world.getHandle(), entityUuid, entityId, type, x, y, z, 0f, 0f, "", null);
            if (entity == null) LOGGER.warning("[PatchBukkit] Paper refused the copy of spawning " + type + " " + entityUuid + " (id " + entityId + ")");
            return entity == null ? null : entity.getBukkitEntity();
        } catch (Throwable t) {
            LOGGER.log(Level.WARNING, "[PatchBukkit] Could not mirror spawning " + type + " " + entityUuid, t);
            return null;
        }
    }

    /**
     * The Bukkit entity for a Pumpkin entity UUID. Mobs Pumpkin spawned after the world loaded are not in Paper's
     * level yet, so a miss mirrors the world's entities once more and looks again.
     */
    public static org.bukkit.entity.Entity findOrMirror(org.bukkit.World world, String uuidStr) {
        UUID uuid;
        try {
            uuid = UUID.fromString(uuidStr);
        } catch (IllegalArgumentException e) {
            return null;
        }
        org.bukkit.entity.Entity found = org.bukkit.Bukkit.getEntity(uuid);
        if (found == null && world instanceof org.bukkit.craftbukkit.CraftWorld craftWorld) {
            syncEntitiesFromPumpkin(craftWorld.getHandle(), world.getUID());
            found = org.bukkit.Bukkit.getEntity(uuid);
        }
        return found;
    }

    private static volatile java.lang.reflect.Field entityByIdField;

    /**
     * {@link Entity#setId} that keeps Paper's entity lookup and chunk slices, both keyed by id, consistent when the
     * entity is already in a level. A bare setId there makes the entity unfindable by its new id and unremovable.
     */
    @SuppressWarnings("unchecked")
    public static void changeId(Entity entity, int newId) {
        int oldId = entity.getId();
        if (oldId == newId) return;
        EntityLookup lookup = entity.level() == null ? null : entity.level().moonrise$getEntityLookup();
        if (lookup == null || lookup.get(entity.getUUID()) != entity) {
            entity.setId(newId);
            return;
        }
        try {
            java.lang.reflect.Field f = entityByIdField;
            if (f == null) {
                f = EntityLookup.class.getDeclaredField("entityById");
                f.setAccessible(true);
                entityByIdField = f;
            }
            var byId = (ca.spottedleaf.concurrentutil.map.concurrent.ints.ConcurrentChainedInt2ReferenceHashTable<Entity>) f.get(lookup);
            var slices = lookup.getChunk(entity.moonrise$getSectionX(), entity.moonrise$getSectionZ());
            int sectionY = entity.moonrise$getSectionY();
            boolean inSlices = slices != null && slices.removeEntity(entity, sectionY);
            byId.remove(oldId, entity);
            entity.setId(newId);
            byId.put(newId, entity);
            if (inSlices) slices.addEntity(entity, sectionY);
        } catch (Throwable t) {
            LOGGER.log(Level.WARNING, "[PatchBukkit] Could not re-key entity " + entity, t);
            entity.setId(newId);
        }
    }

    /** Spawns the Pumpkin copy of a new Paper entity and takes over its id. Runs before Paper indexes the entity. */
    public static boolean mirrorNewEntity(Entity entity) {
        if (entity instanceof ServerPlayer || MIRRORED_FROM_PUMPKIN.contains(entity.getUUID())) return false;
        if (!(entity.level() instanceof ServerLevel serverLevel) || serverLevel.getWorld() == null) return false;
        try {
            Identifier key = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
            String typeName = (key != null) ? key.getPath().toUpperCase(Locale.ROOT) : "PIG";
            SpawnWorldEntityRequest.Builder reqBuilder = SpawnWorldEntityRequest.newBuilder()
                .setWorldUuid(BridgeUtils.convertUuid(serverLevel.getWorld().getUID()))
                .setEntityType(typeName)
                .setX(entity.getX())
                .setY(entity.getY())
                .setZ(entity.getZ())
                .setYaw(entity.getYRot())
                .setPitch(entity.getXRot())
                .setEntityUuid(BridgeUtils.convertUuid(entity.getUUID()))
                .setEntityId(entity.getId());
            if (entity instanceof net.minecraft.world.entity.item.ItemEntity itemEntity) {
                reqBuilder.setItemStack(InventoryBridge.nmsToProto(itemEntity.getItem()));
            } else if (entity instanceof net.minecraft.world.entity.ExperienceOrb expOrb) {
                reqBuilder.setExperience(expOrb.getValue());
            }
            SpawnWorldEntityResponse resp = NativeBridgeFfi.spawnWorldEntity(reqBuilder.build());
            if (resp == null) {
                LOGGER.warning("[PatchBukkit] Pumpkin did not spawn " + typeName + " " + entity.getUUID() + ": it exists only on Paper");
                return false;
            }
            if (resp.getEntityId() != 0) changeId(entity, resp.getEntityId());
            return true;
        } catch (Throwable t) {
            // was swallowed: the entity then lived only on Paper, invisible to players
            LOGGER.log(Level.WARNING, "[PatchBukkit] Could not spawn " + entity.getType() + " " + entity.getUUID() + " in Pumpkin", t);
            return false;
        }
    }

    /** Flags for {@link NativeFastPathFfi#mirrorEntityState}: invisible, no gravity, silent, not persistent. */
    static int stateFlags(Entity entity) {
        return (entity.isInvisible() ? 1 : 0) | (entity.isNoGravity() ? 2 : 0) | (entity.isSilent() ? 4 : 0) | (entity.persist ? 0 : 8);
    }

    /** StackMob's tags are non-persistent: Pumpkin saved them anyway and they came back, orphaned, after a restart. */
    public static void pushPersistenceToPumpkin(CraftEntity craftEntity) {
        try {
            Entity entity = craftEntity.getHandle();
            if (entity instanceof ServerPlayer) return;
            NativeFastPathFfi.mirrorEntityState(entity.getUUID(), stateFlags(entity), null, false);
        } catch (Throwable ignored) {}
    }

    public static void handleEntityAdded(Entity entity) {
        if (entity == null || entity instanceof ServerPlayer) return;
        UUID uuid = entity.getUUID();
        if (MIRRORED_FROM_PUMPKIN.remove(uuid)) return;
        try {
            // shortcut: flags are copied at spawn (and persistence on setPersistent); other later changes are not mirrored.
            int flags = stateFlags(entity);
            // Tracking can end and start again (onTrackingEnd removed the Pumpkin copy): spawn it again then.
            if (!NativeFastPathFfi.mirrorEntityState(uuid, flags, null, false)) {
                if (!mirrorNewEntity(entity)) return;
                NativeFastPathFfi.mirrorEntityState(uuid, flags, null, false);
            }
            // Passengers mounted before the spawn (GSit seats) were sent to clients with an id they never saw.
            for (Entity passenger : entity.getPassengers()) {
                NativeFastPathFfi.mirrorEntityState(uuid, -1, passenger.getUUID(), true);
            }
        } catch (Throwable ignored) {}
    }

    public static void handleEntityRemoved(Entity entity) {
        if (entity == null || entity instanceof ServerPlayer) return;
        MIRRORED_FROM_PUMPKIN.remove(entity.getUUID());
        PUMPKIN_MIRRORS.remove(entity.getUUID());
        NO_MIRROR_UNTIL.put(entity.getUUID(), net.minecraft.server.MinecraftServer.currentTick + 100);
        try {
            NativeBridgeFfi.removeEntity(BridgeUtils.convertUuid(entity.getUUID()));
        } catch (Throwable ignored) {}
    }

    public static void handleEntityTeleported(CraftEntity craftEntity, Location location) {
        if (craftEntity == null || location == null) return;
        Entity handle = craftEntity.getHandle();
        if (handle == null) return;
        try {
            UUID worldUuid = location.getWorld() != null ? location.getWorld().getUID() : null;
            if (NativeFastPathFfi.isInitialized()) {
                NativeFastPathFfi.teleportEntity(
                    handle.getUUID(),
                    worldUuid,
                    location.getX(),
                    location.getY(),
                    location.getZ(),
                    location.getYaw(),
                    location.getPitch()
                );
                return;
            }
            TeleportEntityRequest req = TeleportEntityRequest.newBuilder()
                .setUuid(BridgeUtils.convertUuid(handle.getUUID()))
                .setLocation(BridgeUtils.convertLocation(location))
                .build();
            NativeBridgeFfi.teleportEntity(req);
        } catch (Throwable ignored) {}
    }

    public static void handleEntityVelocitySet(CraftEntity craftEntity, Vector velocity) {
        if (craftEntity == null || velocity == null) return;
        Entity handle = craftEntity.getHandle();
        if (handle == null) return;
        try {
            if (NativeFastPathFfi.isInitialized()) {
                NativeFastPathFfi.setEntityVelocity(
                    handle.getUUID(),
                    velocity.getX(),
                    velocity.getY(),
                    velocity.getZ()
                );
                return;
            }
            SetEntityVelocityRequest req = SetEntityVelocityRequest.newBuilder()
                .setUuid(BridgeUtils.convertUuid(handle.getUUID()))
                .setX(velocity.getX())
                .setY(velocity.getY())
                .setZ(velocity.getZ())
                .build();
            NativeBridgeFfi.setEntityVelocity(req);
        } catch (Throwable ignored) {}
    }

    public static void syncEntityStateFromPumpkin(CraftEntity craftEntity) {
        if (craftEntity == null || !NativeFastPathFfi.isInitialized()) return;
        // Moving an NMS entity off the main thread races Paper's entity sections ("Refusing to update position");
        // async getLocation callers get Pumpkin's live position in the returned copy instead (OnLiveLocationAdvice).
        if (!org.bukkit.Bukkit.isPrimaryThread()) return;
        Entity handle = craftEntity.getHandle();
        // Re-entered from an event fired while Paper moves the entity between sections (a teleport closing a menu).
        if (handle == null || handle.moonrise$isUpdatingSectionStatus()) return;
        if (!NativeFastPathFfi.syncNmsEntityState(handle)) {
            try {
                patchbukkit.common.UUID protoUuid = BridgeUtils.convertUuid(handle.getUUID());
                patchbukkit.common.Location loc = NativeBridgeFfi.getLocation(protoUuid);
                if (loc != null && loc.hasPosition()) {
                    handle.setPos(loc.getPosition().getX(), loc.getPosition().getY(), loc.getPosition().getZ());
                    handle.setYRot(loc.getYaw());
                    handle.setXRot(loc.getPitch());
                }
                EntityVelocityResponse vel = NativeBridgeFfi.getEntityVelocity(protoUuid);
                if (vel != null) {
                    handle.setDeltaMovement(vel.getX(), vel.getY(), vel.getZ());
                }
            } catch (Throwable ignored) {}
        }
    }

    public static boolean isOnGroundFromPumpkin(CraftEntity craftEntity, boolean fallback) {
        if (craftEntity == null || !NativeFastPathFfi.isInitialized()) return fallback;
        Entity handle = craftEntity.getHandle();
        if (handle == null) return fallback;
        try {
            IsOnGroundResponse res = NativeBridgeFfi.isOnGround(BridgeUtils.convertUuid(handle.getUUID()));
            if (res != null) {
                return res.getOnGround();
            }
        } catch (Throwable ignored) {}
        return fallback;
    }

    public static void pushPoseToPumpkin(CraftEntity craftEntity, Pose pose) {
        if (craftEntity == null || pose == null || !NativeFastPathFfi.isInitialized()) return;
        Entity handle = craftEntity.getHandle();
        if (handle == null) return;
        try {
            NativeBridgeFfi.setEntityPose(
                SetEntityPoseRequest.newBuilder()
                    .setUuid(BridgeUtils.convertUuid(handle.getUUID()))
                    .setPose(pose.name())
                    .build()
            );
        } catch (Throwable ignored) {}
    }

    /** A name a plugin set (StackMob's stack size) is only in Paper's mirror; Pumpkin sends what players see. */
    public static void pushCustomNameToPumpkin(CraftEntity craftEntity) {
        if (craftEntity == null || craftEntity instanceof org.bukkit.entity.Player || !NativeFastPathFfi.isInitialized()) return;
        Entity handle = craftEntity.getHandle();
        if (handle == null) return;
        try {
            var name = handle.getCustomName();
            NativeBridgeFfi.setEntityCustomName(
                SetEntityCustomNameRequest.newBuilder()
                    .setUuid(BridgeUtils.convertUuid(handle.getUUID()))
                    .setNameJson(name == null ? "" : net.kyori.adventure.text.serializer.gson.GsonComponentSerializer.gson()
                        .serialize(io.papermc.paper.adventure.PaperAdventure.asAdventure(name)))
                    .setVisible(handle.isCustomNameVisible())
                    .build()
            );
        } catch (Throwable ignored) {}
    }

    /** Growth age from Paper's mirror to Pumpkin's mob, which is what players see (baby or adult). */
    public static void pushAgeToPumpkin(org.bukkit.craftbukkit.entity.CraftAgeable ageable) {
        if (ageable == null || !NativeFastPathFfi.isInitialized()) return;
        var handle = ageable.getHandle();
        if (handle == null) return;
        try {
            NativeBridgeFfi.setEntityAge(patchbukkit.entity.SetEntityAgeRequest.newBuilder()
                .setUuid(BridgeUtils.convertUuid(handle.getUUID()))
                .setAge(handle.getAge())
                .build());
        } catch (Throwable ignored) {}
    }

    /** Text, billboard and view range of a text display, read from Paper's entity, to Pumpkin's copy. */
    public static void pushDisplayTextToPumpkin(org.bukkit.craftbukkit.entity.CraftTextDisplay display) {
        if (display == null || !NativeFastPathFfi.isInitialized()) return;
        net.minecraft.world.entity.Display.TextDisplay handle = display.getHandle();
        if (handle == null) return;
        try {
            // shortcut: billboard and view range go along with the text only (StackMob sets them first); a plugin
            // changing them later without new text is not mirrored yet.
            float range = handle.getViewRange();
            NativeBridgeFfi.setDisplayText(patchbukkit.entity.SetDisplayTextRequest.newBuilder()
                .setUuid(BridgeUtils.convertUuid(handle.getUUID()))
                .setTextJson(net.kyori.adventure.text.serializer.gson.GsonComponentSerializer.gson()
                    .serialize(io.papermc.paper.adventure.PaperAdventure.asAdventure(handle.getText())))
                .setBillboard(handle.getBillboardConstraints().ordinal())
                // StackMob divides by a tracking range Paper may not have (0): keep Pumpkin's default then
                .setViewRange(Float.isFinite(range) && range > 0 ? range : 0)
                .build());
        } catch (Throwable ignored) {}
    }

    public static int getEntityIdFromPumpkin(CraftEntity craftEntity, int fallback) {
        if (craftEntity == null || !NativeFastPathFfi.isInitialized()) return fallback;
        Entity handle = craftEntity.getHandle();
        if (handle == null) return fallback;
        try {
            GetEntityIdResponse res = NativeBridgeFfi.getEntityId(BridgeUtils.convertUuid(handle.getUUID()));
            if (res != null && res.getEntityId() != 0) {
                return res.getEntityId();
            }
        } catch (Throwable ignored) {}
        return fallback;
    }

    public static void syncLivingHealthFromPumpkin(CraftLivingEntity living) {
        if (living == null || living instanceof CraftPlayer || !NativeFastPathFfi.isInitialized()) return;
        try {
            EntityHealthResponse res = NativeBridgeFfi.getEntityHealth(BridgeUtils.convertUuid(living.getUniqueId()));
            if (res != null && res.getMaxHealth() > 0) {
                living.getHandle().setHealth((float) res.getHealth());
            }
        } catch (Throwable ignored) {}
    }

    public static void pushLivingHealthToPumpkin(CraftLivingEntity living, double health) {
        if (living == null || living instanceof CraftPlayer || !NativeFastPathFfi.isInitialized()) return;
        try {
            NativeBridgeFfi.setEntityHealth(
                SetEntityHealthRequest.newBuilder()
                    .setUuid(BridgeUtils.convertUuid(living.getUniqueId()))
                    .setHealth(health)
                    .build()
            );
        } catch (Throwable ignored) {}
    }

    public static void pushLivingDamageToPumpkin(CraftLivingEntity living, double amount) {
        if (living == null || living instanceof CraftPlayer || !NativeFastPathFfi.isInitialized()) return;
        try {
            NativeBridgeFfi.damageEntity(
                DamageEntityRequest.newBuilder()
                    .setUuid(BridgeUtils.convertUuid(living.getUniqueId()))
                    .setAmount(amount)
                    .build()
            );
        } catch (Throwable ignored) {}
    }

    public static final class EntityLookupInterceptor {
        @RuntimeType
        public static Visibility getEntityStatus(@Argument(0) Entity entity) {
            return Visibility.TICKING;
        }
    }

    public static final class SlicesCreatedAdvice {
        @Advice.OnMethodExit
        public static void onExit(@Advice.FieldValue(value = "status", readOnly = false) net.minecraft.server.level.FullChunkStatus status) {
            status = net.minecraft.server.level.FullChunkStatus.ENTITY_TICKING;
        }
    }

    public static final class SlicesStatusAdvice {
        @Advice.OnMethodEnter
        public static void onEnter(@Advice.Argument(value = 0, readOnly = false) net.minecraft.server.level.FullChunkStatus status) {
            status = net.minecraft.server.level.FullChunkStatus.ENTITY_TICKING;
        }
    }

    public static final class OnAddEntityAdvice {
        @Advice.OnMethodEnter
        public static boolean onEnter(@Advice.Argument(0) Entity entity,
                                      @Advice.FieldValue("entityByUUID") java.util.concurrent.ConcurrentHashMap<UUID, Entity> byUuid) {
            // Paper refuses these; do not spawn a copy that would never be removed.
            if (entity == null || entity.isRemoved() || byUuid.containsKey(entity.getUUID())) return false;
            return EntityBridge.mirrorNewEntity(entity);
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class)
        public static void onExit(@Advice.Argument(0) Entity entity, @Advice.Enter boolean mirrored, @Advice.Return boolean added,
                                  @Advice.Thrown Throwable thrown) {
            if (mirrored && (!added || thrown != null)) EntityBridge.handleEntityRemoved(entity);
        }
    }

    public static final class OnTrackingStartAdvice {
        @Advice.OnMethodExit
        public static void onExit(@Advice.Argument(0) Entity entity) {
            EntityBridge.handleEntityAdded(entity);
        }
    }

    public static final class OnTrackingEndAdvice {
        @Advice.OnMethodExit
        public static void onExit(@Advice.Argument(0) Entity entity) {
            EntityBridge.handleEntityRemoved(entity);
        }
    }

    public static final class OnAddPassengerAdvice {
        @Advice.OnMethodExit
        public static void onExit(@Advice.This Entity vehicle, @Advice.Argument(0) Entity passenger) {
            EntityBridge.mirrorRiding(vehicle, passenger, true);
        }
    }

    public static final class OnSetRemovedAdvice {
        @Advice.OnMethodExit
        public static void onExit(@Advice.This Entity entity, @Advice.Argument(0) Entity.RemovalReason reason) {
            if (reason != null && reason.shouldDestroy()) EntityBridge.handleEntityRemoved(entity);
        }
    }

    public static final class OnRemovePassengerAdvice {
        @Advice.OnMethodExit
        public static void onExit(@Advice.This Entity vehicle, @Advice.Argument(0) Entity passenger, @Advice.Return boolean removed) {
            if (removed) EntityBridge.mirrorRiding(vehicle, passenger, false);
        }
    }

    /** Mounts or dismounts on the Pumpkin side; a vehicle Pumpkin does not know yet is handled when it spawns. */
    public static void mirrorRiding(Entity vehicle, Entity passenger, boolean mount) {
        if (vehicle == null || passenger == null) return;
        try {
            NativeFastPathFfi.mirrorEntityState(vehicle.getUUID(), -1, passenger.getUUID(), mount);
        } catch (Throwable ignored) {}
    }

    public static final class OnTeleportAdvice {
        @Advice.OnMethodExit
        public static void onExit(
            @Advice.This CraftEntity craftEntity,
            @Advice.Argument(0) Location location,
            @Advice.Return boolean success
        ) {
            if (success) {
                EntityBridge.handleEntityTeleported(craftEntity, location);
            }
        }
    }

    /**
     * Paper's teleportAsync waits for its own chunk system, which never loads chunks in the headless
     * runtime, so the future never completes. Pumpkin owns the chunks: teleport right away instead.
     */
    public static CompletableFuture<Boolean> teleportNow(CraftEntity entity, Location location, TeleportCause cause, TeleportFlag[] flags) {
        // Plugins often call teleportAsync from a chunk-load callback off the main thread; Paper only teleports on it.
        if (!org.bukkit.Bukkit.isPrimaryThread()) {
            CompletableFuture<Boolean> done = new CompletableFuture<>();
            SchedulerBridge.runOnMainThread(() -> teleportNow(entity, location, cause, flags).whenComplete((ok, err) -> {
                if (err != null) done.completeExceptionally(err); else done.complete(ok);
            }));
            return done;
        }
        try {
            return CompletableFuture.completedFuture(entity.teleport(location, cause, flags));
        } catch (Throwable t) {
            LOGGER.log(Level.WARNING, "[PatchBukkit] teleportAsync of " + entity.getName() + " failed", t);
            return CompletableFuture.completedFuture(false);
        }
    }

    public static final class OnTeleportAsyncAdvice {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
        public static CompletableFuture<Boolean> onEnter(
            @Advice.This CraftEntity entity,
            @Advice.Argument(0) Location location,
            @Advice.Argument(1) TeleportCause cause,
            @Advice.Argument(2) TeleportFlag[] flags
        ) {
            return EntityBridge.teleportNow(entity, location, cause, flags);
        }

        @Advice.OnMethodExit
        public static void onExit(
            @Advice.Enter CompletableFuture<Boolean> done,
            @Advice.Return(readOnly = false) CompletableFuture<Boolean> result
        ) {
            if (done != null) result = done;
        }
    }

    public static final class OnSetVelocityAdvice {
        @Advice.OnMethodExit
        public static void onExit(
            @Advice.This CraftEntity craftEntity,
            @Advice.Argument(0) Vector velocity
        ) {
            EntityBridge.handleEntityVelocitySet(craftEntity, velocity);
        }
    }

    public static final class OnSyncStateAdvice {
        @Advice.OnMethodEnter
        public static void onEnter(@Advice.This CraftEntity craftEntity) {
            EntityBridge.syncEntityStateFromPumpkin(craftEntity);
        }
    }

    public static final class OnLiveLocationAdvice {
        @Advice.OnMethodExit
        public static void onExit(@Advice.This CraftEntity craftEntity, @Advice.Return Location location) {
            EntityBridge.fillLiveLocationOffMain(craftEntity, location);
        }
    }

    /** Off the main thread getLocation returns the NMS position last synced there; FancyNpcs' async tracker needs it live. */
    public static void fillLiveLocationOffMain(CraftEntity craftEntity, Location location) {
        if (craftEntity == null || location == null || org.bukkit.Bukkit.isPrimaryThread() || !NativeFastPathFfi.isInitialized()) return;
        NativeFastPathFfi.fillLiveLocation(craftEntity.getUniqueId(), location);
    }

    public static final class OnIsOnGroundAdvice {
        @Advice.OnMethodExit
        public static void onExit(@Advice.This CraftEntity craftEntity, @Advice.Return(readOnly = false) boolean onGround) {
            onGround = EntityBridge.isOnGroundFromPumpkin(craftEntity, onGround);
        }
    }

    public static final class OnSetPoseAdvice {
        @Advice.OnMethodExit
        public static void onExit(@Advice.This CraftEntity craftEntity, @Advice.Argument(0) Pose pose) {
            EntityBridge.pushPoseToPumpkin(craftEntity, pose);
        }
    }

    public static final class OnSetCustomNameAdvice {
        @Advice.OnMethodExit
        public static void onExit(@Advice.This CraftEntity craftEntity) {
            EntityBridge.pushCustomNameToPumpkin(craftEntity);
        }
    }

    public static final class OnSetPersistentAdvice {
        @Advice.OnMethodExit
        public static void onExit(@Advice.This CraftEntity craftEntity) {
            EntityBridge.pushPersistenceToPumpkin(craftEntity);
        }
    }

    public static final class OnSetAgeAdvice {
        @Advice.OnMethodExit
        public static void onExit(@Advice.This org.bukkit.craftbukkit.entity.CraftAgeable ageable) {
            EntityBridge.pushAgeToPumpkin(ageable);
        }
    }

    public static final class OnSetDisplayTextAdvice {
        @Advice.OnMethodExit
        public static void onExit(@Advice.This org.bukkit.craftbukkit.entity.CraftTextDisplay display) {
            EntityBridge.pushDisplayTextToPumpkin(display);
        }
    }

    public static final class OnGetEntityIdAdvice {
        @Advice.OnMethodExit
        public static void onExit(@Advice.This CraftEntity craftEntity, @Advice.Return(readOnly = false) int id) {
            id = EntityBridge.getEntityIdFromPumpkin(craftEntity, id);
        }
    }

    public static final class OnLivingGetHealthAdvice {
        @Advice.OnMethodEnter
        public static void onEnter(@Advice.This CraftLivingEntity living) {
            EntityBridge.syncLivingHealthFromPumpkin(living);
        }
    }

    public static final class OnLivingSetHealthAdvice {
        @Advice.OnMethodExit
        public static void onExit(@Advice.This CraftLivingEntity living, @Advice.Argument(0) double health) {
            EntityBridge.pushLivingHealthToPumpkin(living, health);
        }
    }

    public static final class OnLivingDamageAdvice {
        @Advice.OnMethodExit
        public static void onExit(@Advice.This CraftLivingEntity living, @Advice.Argument(0) double amount) {
            EntityBridge.pushLivingDamageToPumpkin(living, amount);
        }
    }

    public static final class OnLivingDamageItemStackAdvice {
        @Advice.OnMethodExit
        public static void onExit(@Advice.This CraftLivingEntity living) {
            if (living instanceof org.bukkit.craftbukkit.entity.CraftHumanEntity human
                    && human.getHandle() != null) {
                InventoryBridge.pushAllToPumpkin(human.getHandle().getInventory());
            }
        }
    }
}
