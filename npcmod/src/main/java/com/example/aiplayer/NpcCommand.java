package com.example.aiplayer;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.IntegerArgument;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.component.ResolvableProfile;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.eventbus.api.listener.SubscribeEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;

/**
 * Registers the /ai-player command tree:
 *   /ai-player spawn <name>
 *   /ai-player setbehavior <behavior>
 *   /ai-player setradius <radius>
 *   /ai-player setjump <true|false>
 *   /ai-player skin <name>
 *   /ai-player remove
 *   /ai-player list
 */
public final class NpcCommand {
    private NpcCommand() {}

    public static void register(final FMLJavaModLoadingContext context) {
        RegisterCommandsEvent.BUS.addListener(NpcCommand::onRegister);
    }

    @SubscribeEvent
    static void onRegister(final RegisterCommandsEvent event) {
        event.getDispatcher().register(buildCommand());
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildCommand() {
        return Commands.literal("ai-player")
            .then(
                Commands.literal("spawn")
                    .requires(CHEAT_CHECK)
                    .then(Commands.argument("name", StringArgument.word())
                        .executes(NpcCommand::spawn)
                        .then(Commands.argument("personality", StringArgument.word())
                            .suggests(SUGGEST_PERSONALITIES)
                            .executes(NpcCommand::spawn)
                            .then(Commands.argument("grow", StringArgument.word())
                                .suggests(SUGGEST_GROW)
                                .executes(NpcCommand::spawn))))
            )
            .then(
                Commands.literal("setbehavior")
                    .requires(CHEAT_CHECK)
                    .then(Commands.argument("target", StringArgument.word()).suggests(SUGGEST_NPC_NAMES)
                        .then(Commands.argument("behavior", StringArgument.word()).executes(NpcCommand::setBehavior)))
            )
            .then(
                Commands.literal("setfriend")
                    .requires(CHEAT_CHECK)
                    .then(Commands.argument("target", StringArgument.word()).suggests(SUGGEST_NPC_NAMES)
                        .then(Commands.argument("player", StringArgument.word()).executes(NpcCommand::setFriend)))
            )
            .then(
                Commands.literal("setenemy")
                    .requires(CHEAT_CHECK)
                    .then(Commands.argument("target", StringArgument.word()).suggests(SUGGEST_NPC_NAMES)
                        .then(Commands.argument("player", StringArgument.word()).executes(NpcCommand::setEnemy)))
            )
            .then(
                Commands.literal("follow")
                    .requires(CHEAT_CHECK)
                    .then(Commands.argument("target", StringArgument.word()).suggests(SUGGEST_NPC_NAMES)
                        .then(Commands.argument("player", StringArgument.word()).executes(NpcCommand::follow)))
            )
            .then(
                Commands.literal("setradius")
                    .requires(CHEAT_CHECK)
                    .then(Commands.argument("target", StringArgument.word()).suggests(SUGGEST_NPC_NAMES)
                        .then(Commands.argument("radius", IntegerArgument.integer(1, 64)).executes(NpcCommand::setRadius)))
            )
            .then(
                Commands.literal("setjump")
                    .requires(CHEAT_CHECK)
                    .then(Commands.argument("target", StringArgument.word()).suggests(SUGGEST_NPC_NAMES)
                        .then(Commands.argument("jump", StringArgument.word()).executes(NpcCommand::setJump)))
            )
            .then(
                Commands.literal("skin")
                    .requires(CHEAT_CHECK)
                    .then(Commands.argument("target", StringArgument.word()).suggests(SUGGEST_NPC_NAMES)
                        .then(Commands.argument("name", StringArgument.word()).executes(NpcCommand::setSkin)))
            )
            .then(
                Commands.literal("setfood")
                    .requires(CHEAT_CHECK)
                    .then(Commands.argument("target", StringArgument.word()).suggests(SUGGEST_NPC_NAMES)
                        .then(Commands.argument("item", StringArgument.word()).executes(NpcCommand::setFood)))
            )
            .then(
                Commands.literal("feed")
                    .requires(CHEAT_CHECK)
                    .then(Commands.argument("target", StringArgument.word()).suggests(SUGGEST_NPC_NAMES).executes(NpcCommand::feed))
            )
            .then(
                Commands.literal("inventory")
                    .requires(CHEAT_CHECK)
                    .then(Commands.argument("target", StringArgument.word()).suggests(SUGGEST_NPC_NAMES).executes(NpcCommand::openInventory))
            )
            .then(
                Commands.literal("enable-autonomy")
                    .requires(CHEAT_CHECK)
                    .then(Commands.argument("target", StringArgument.word()).suggests(SUGGEST_NPC_NAMES).executes(NpcCommand::enableAutonomy))
            )
            .then(
                Commands.literal("disable-autonomy")
                    .requires(CHEAT_CHECK)
                    .then(Commands.argument("target", StringArgument.word()).suggests(SUGGEST_NPC_NAMES).executes(NpcCommand::disableAutonomy))
            )
            .then(
                Commands.literal("config")
                    .then(Commands.literal("set")
                        .requires(CHEAT_CHECK)
                        .then(Commands.argument("key", StringArgument.word())
                            .suggests(SUGGEST_CONFIG_KEYS)
                            .then(Commands.argument("value", StringArgument.greedyString())
                                .executes(NpcCommand::configSet))))
                    .then(Commands.literal("show").executes(NpcCommand::configShow))
                    .then(Commands.literal("models").executes(NpcCommand::configModels))
            )
            .then(
                Commands.literal("remove")
                    .requires(CHEAT_CHECK)
                    .then(Commands.argument("target", StringArgument.word()).suggests(SUGGEST_NPC_NAMES).executes(NpcCommand::remove))
            )
            .then(
                Commands.literal("spectate")
                    .requires(CHEAT_CHECK)
                    .then(Commands.literal("stop").executes(NpcCommand::stopSpectating))
                    .then(Commands.argument("target", StringArgument.word()).suggests(SUGGEST_NPC_NAMES).executes(NpcCommand::spectate))
            )
            .then(            Commands.literal("debug")
                .requires(CHEAT_CHECK)
                .then(Commands.argument("target", StringArgument.word()).suggests(SUGGEST_NPC_NAMES)
                    .suggests(SUGGEST_NPC_NAMES)
                    .then(Commands.literal("state").executes(NpcCommand::debugState))
                    .then(Commands.literal("sync").executes(NpcCommand::debugSync))
                    .then(Commands.literal("pathfinding").executes(NpcCommand::debugPathfinding))
                    .then(Commands.literal("test-job").executes(NpcCommand::debugTestJob))
                    .then(Commands.literal("perception").executes(NpcCommand::debugPerception))))
            .then(Commands.literal("list").executes(NpcCommand::list))
            .then(Commands.literal("sleepall").requires(CHEAT_CHECK).executes(NpcCommand::sleepAll));
    }

    /**
     * Permission gate for commands that can affect the world or NPC state (including inventory
     * access). Requires the executor to have command permission level 2 (OP / creative), matching
     * Minecraft's own "commands are cheats" rule. Read-only commands (list, config show/models)
     * stay available to everyone.
     *
     * <p>Minecraft 26.4 requires a {@link net.minecraft.server.permissions.PermissionProviderCheck}
     * (built via {@link Commands#hasPermission}) rather than a plain predicate for {@code .requires}
     * — a raw lambda crashes the command-tree rebuild with "Unsupported predicate". So we build the
     * check once and reuse it.</p>
     */
    private static final net.minecraft.server.permissions.PermissionProviderCheck<CommandSourceStack> CHEAT_CHECK =
        Commands.hasPermission(new net.minecraft.server.permissions.PermissionCheck.Require(
            net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER));

    private static int spawn(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String name = StringArgument.getString(ctx, "name");

        // Optional personality and grow arguments. /ai-player spawn <name> [personality] [grow].
        // personality: one of the 24 types (see NpcPersonality.ALL); grow: true/false (default true).
        String personality = NpcPersonality.TRUE_NEUTRAL;
        boolean grow = true;
        final String personalityArg = optionalString(ctx, "personality");
        if (personalityArg != null) {
            if (!NpcPersonality.isValid(personalityArg)) {
                throw new SimpleCommandExceptionType(Component.literal(
                    "Unknown personality '" + personalityArg + "'. Valid options: " + String.join(", ", NpcPersonality.ALL))).create();
            }
            personality = NpcPersonality.normalize(personalityArg);
        }
        final String growArg = optionalString(ctx, "grow");
        if (growArg != null) {
            final String g = growArg.toLowerCase();
            if (g.equals("true") || g.equals("yes") || g.equals("on") || g.equals("1")) {
                grow = true;
            } else if (g.equals("false") || g.equals("no") || g.equals("off") || g.equals("0")) {
                grow = false;
            } else {
                throw new SimpleCommandExceptionType(Component.literal("Grow must be true or false")).create();
            }
        }

        // Resolve the player profile for the skin.
        // Try to look up the named player's real profile (so the NPC gets that player's skin).
        // Fall back to the executing player's profile, then to an unresolved name-based profile.
        final ResolvableProfile profile;
        final java.util.Optional<com.mojang.authlib.GameProfile> lookedUp = source.getServer().services().profileResolver().fetchByName(name);
        if (lookedUp.isPresent()) {
            profile = ResolvableProfile.createResolved(lookedUp.get());
        } else if (source.getPlayer() != null) {
            profile = ResolvableProfile.createResolved(source.getPlayer().getGameProfile());
        } else {
            profile = ResolvableProfile.createUnresolved(name);
        }

        // Position in front of the executor.
        final Vec3 position;
        final float yaw;
        final Entity executor = source.getEntity();
        if (executor != null) {
            final float executorYaw = executor.getYRot();
            final double offsetX = -Math.sin(Math.toRadians(executorYaw)) * 2.0D;
            final double offsetZ = Math.cos(Math.toRadians(executorYaw)) * 2.0D;
            position = new Vec3(executor.getX() + offsetX, executor.getY(), executor.getZ() + offsetZ);
            yaw = executorYaw;
        } else {
            position = source.getPosition();
            yaw = source.getRotation().y;
        }

        final net.minecraft.world.entity.decoration.Mannequin spawned = NpcManager.spawnNpc(source.getLevel(), name, profile, position, yaw);
        if (spawned == null) {
            source.sendFailure(Component.literal("Failed to spawn AI Player '" + name + "' (could not add entity to world)"));
            return 0;
        }
        // Apply the chosen personality and grow flag.
        NpcData.setPersonality(spawned, personality);
        NpcData.setGrow(spawned, grow);
        // Persist the new NPC to disk immediately.
        NpcManager.forceSave(source.getLevel());
        NpcFileStorage.save(source.getServer(), spawned);
        final UUID spawnedUuid = spawned.getUUID();
        final String finalPersonality = personality;
        final boolean finalGrow = grow;
        source.sendSuccess(() -> Component.literal("Added AI Player '" + name + "' [" + spawnedUuid + "] personality: "
            + finalPersonality + (finalGrow ? " (growable)" : " (locked)")), true);
        return 1;
    }

    /**
     * Reads an optional command argument, returning null if it wasn't provided. Brigadier has no
     * hasArgument check, so we inspect the raw input: if the argument name appears as a literal token
     * in the input, it was provided.
     */
    private static String optionalString(final CommandContext<CommandSourceStack> ctx, final String name) {
        try {
            return ctx.getArgument(name, String.class);
        } catch (final IllegalArgumentException e) {
            // The argument wasn't registered/provided for this invocation.
            return null;
        }
    }

    private static int setBehavior(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String target = StringArgument.getString(ctx, "target");
        final net.minecraft.world.entity.decoration.Mannequin mannequin = requireNpcByTarget(source, target);
        final NpcManager.NpcState state = NpcManager.getState(mannequin.getUUID());
        final String behaviorName = StringArgument.getString(ctx, "behavior");
        state.behavior = NpcManager.Behavior.byName(behaviorName);
        final String npcName = mannequin.getCustomName() != null ? mannequin.getCustomName().getString() : target;
        source.sendSuccess(() -> Component.literal("AI Player '" + npcName + "' behavior set to " + state.behavior.name()), true);
        return 1;
    }

    /** Marks a player as a friend of the targeted AI Player. */
    private static int setFriend(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String target = StringArgument.getString(ctx, "target");
        final net.minecraft.world.entity.decoration.Mannequin mannequin = requireNpcByTarget(source, target);
        final String playerName = StringArgument.getString(ctx, "player");
        NpcData.setRelationship(mannequin, playerName, NpcData.RELATION_FRIEND);
        NpcFileStorage.save(source.getServer(), mannequin);
        final String npcName = mannequin.getCustomName() != null ? mannequin.getCustomName().getString() : target;
        source.sendSuccess(() -> Component.literal("AI Player '" + npcName + "' now considers '" + playerName + "' a friend."), true);
        return 1;
    }

    /** Marks a player as an enemy of the targeted AI Player (it will defend itself against them). */
    private static int setEnemy(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String target = StringArgument.getString(ctx, "target");
        final net.minecraft.world.entity.decoration.Mannequin mannequin = requireNpcByTarget(source, target);
        final String playerName = StringArgument.getString(ctx, "player");
        NpcData.setRelationship(mannequin, playerName, NpcData.RELATION_ENEMY);
        NpcFileStorage.save(source.getServer(), mannequin);
        final String npcName = mannequin.getCustomName() != null ? mannequin.getCustomName().getString() : target;
        source.sendSuccess(() -> Component.literal("AI Player '" + npcName + "' now considers '" + playerName + "' an enemy."), true);
        return 1;
    }

    /** Makes the targeted AI Player follow a player. */
    private static int follow(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String target = StringArgument.getString(ctx, "target");
        final net.minecraft.world.entity.decoration.Mannequin mannequin = requireNpcByTarget(source, target);
        final String playerName = StringArgument.getString(ctx, "player");
        // Resolve the player to a UUID.
        final net.minecraft.server.level.ServerPlayer player = source.getServer().getPlayerList().getPlayerByName(playerName);
        if (player == null) {
            throw new SimpleCommandExceptionType(Component.literal("No online player named '" + playerName + "'")).create();
        }
        final NpcManager.NpcState state = NpcManager.getState(mannequin.getUUID());
        state.followTarget = player.getUUID();
        state.behavior = NpcManager.Behavior.FOLLOW;
        // Also mark them a friend so the NPC is inclined to stay close.
        NpcData.setRelationship(mannequin, playerName, NpcData.RELATION_FRIEND);
        NpcFileStorage.save(source.getServer(), mannequin);
        final String npcName = mannequin.getCustomName() != null ? mannequin.getCustomName().getString() : target;
        source.sendSuccess(() -> Component.literal("AI Player '" + npcName + "' is now following '" + playerName + "'."), true);
        return 1;
    }

    private static int setRadius(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String target = StringArgument.getString(ctx, "target");
        final net.minecraft.world.entity.decoration.Mannequin mannequin = requireNpcByTarget(source, target);
        final NpcManager.NpcState state = NpcManager.getState(mannequin.getUUID());
        state.radius = IntegerArgument.getInteger(ctx, "radius");
        final String npcName = mannequin.getCustomName() != null ? mannequin.getCustomName().getString() : target;
        source.sendSuccess(() -> Component.literal("AI Player '" + npcName + "' circle radius set to " + state.radius), true);
        return 1;
    }

    private static int setJump(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String target = StringArgument.getString(ctx, "target");
        final net.minecraft.world.entity.decoration.Mannequin mannequin = requireNpcByTarget(source, target);
        final NpcManager.NpcState state = NpcManager.getState(mannequin.getUUID());
        final String jumpArg = StringArgument.getString(ctx, "jump");
        state.jumping = jumpArg.equalsIgnoreCase("true") || jumpArg.equalsIgnoreCase("yes") || jumpArg.equals("1");
        final String npcName = mannequin.getCustomName() != null ? mannequin.getCustomName().getString() : target;
        source.sendSuccess(() -> Component.literal("AI Player '" + npcName + "' jumping set to " + state.jumping), true);
        return 1;
    }

    private static int setSkin(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String target = StringArgument.getString(ctx, "target");
        final net.minecraft.world.entity.decoration.Mannequin mannequin = requireNpcByTarget(source, target);
        final String name = StringArgument.getString(ctx, "name");

        final ResolvableProfile profile;
        final java.util.Optional<com.mojang.authlib.GameProfile> lookedUp = source.getServer().services().profileResolver().fetchByName(name);
        if (lookedUp.isPresent()) {
            profile = ResolvableProfile.createResolved(lookedUp.get());
        } else {
            profile = ResolvableProfile.createUnresolved(name);
        }

        mannequin.setComponent(net.minecraft.core.component.DataComponents.PROFILE, profile);
        final String npcName = mannequin.getCustomName() != null ? mannequin.getCustomName().getString() : target;
        source.sendSuccess(() -> Component.literal("AI Player '" + npcName + "' skin set to '" + name + "'"), true);
        return 1;
    }

    /** Designates the NPC's food item (the NPC auto-eats it when hunger is low). */
    private static int setFood(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String target = StringArgument.getString(ctx, "target");
        final net.minecraft.world.entity.decoration.Mannequin mannequin = requireNpcByTarget(source, target);
        final String itemArg = StringArgument.getString(ctx, "item");

        // Validate the item exists in the registry.
        final net.minecraft.resources.Identifier itemId = net.minecraft.resources.Identifier.parse(itemArg);
        final net.minecraft.world.item.Item item = net.minecraft.core.registries.BuiltInRegistries.ITEM.getValue(itemId);
        if (item == null) {
            throw new SimpleCommandExceptionType(Component.literal("Unknown item: " + itemArg)).create();
        }

        NpcData.setFoodItem(mannequin, itemId.toString());
        NpcFileStorage.save(source.getServer(), mannequin);
        final String npcName = mannequin.getCustomName() != null ? mannequin.getCustomName().getString() : target;
        source.sendSuccess(() -> Component.literal("AI Player '" + npcName + "' food set to '" + itemId + "' (auto-eats when hunger < " + NpcManager.AUTO_EAT_THRESHOLD + ")"), true);
        return 1;
    }

    private static int remove(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String target = StringArgument.getString(ctx, "target");

        // Find the NPC by GUID (UUID) or by name (custom name).
        final Entity entity = findNpcByTarget(source, target);
        if (entity == null) {
            throw new SimpleCommandExceptionType(Component.literal("No AI Player found matching '" + target + "'")).create();
        }

        final UUID npcUuid = entity.getUUID();
        final String npcName = entity.getCustomName() != null ? entity.getCustomName().getString() : "(unnamed)";
        com.example.aiplayer.network.NpcTracePacket.stopSpectatorsOf(source.getServer(), npcUuid);
        NpcManager.removeNpc(npcUuid);
        // Remove the chunk-loader ticket before discarding so we can still read its position.
        if (entity instanceof net.minecraft.world.entity.decoration.Mannequin mannequin) {
            NpcManager.unloadChunksForNpc(source.getLevel(), mannequin);
        }
        entity.discard();
        // Persist the removal to disk. Vanilla removes the entity from memory but does not always
        // re-write the entity region file immediately, so a removed NPC can reappear on reload.
        NpcManager.forceSave(source.getLevel());
        // Delete the NPC's readable JSON folder (AI-player/<uuid>/).
        NpcFileStorage.delete(source.getServer(), npcUuid);
        source.sendSuccess(() -> Component.literal("Removed AI Player '" + npcName + "' (" + npcUuid + ")"), true);
        return 1;
    }

    /**
     * Finds a tracked AI Player by GUID (UUID string) or by name (custom name, case-insensitive).
     * Returns null if no match is found.
     */
    private static Entity findNpcByTarget(final CommandSourceStack source, final String target) {
        // Try GUID first.
        try {
            final UUID uuid = UUID.fromString(target);
            for (final net.minecraft.server.level.ServerLevel level : source.getServer().getAllLevels()) {
                final Entity entity = level.getEntity(uuid);
                if (entity != null && NpcManager.getState(uuid) != null) {
                    return entity;
                }
            }
        } catch (final IllegalArgumentException ignored) {
            // Not a valid UUID; fall through to name matching.
        }

        // Try name (case-insensitive).
        final String lowerTarget = target.toLowerCase();
        for (final UUID uuid : NpcManager.trackedUuids()) {
            for (final net.minecraft.server.level.ServerLevel level : source.getServer().getAllLevels()) {
                final Entity entity = level.getEntity(uuid);
                if (entity != null && entity.getCustomName() != null
                    && entity.getCustomName().getString().toLowerCase().equals(lowerTarget)) {
                    return entity;
                }
            }
        }
        return null;
    }

    private static int debugState(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String target = StringArgument.getString(ctx, "target");
        final net.minecraft.world.entity.decoration.Mannequin mannequin = findNpcByName(source, target);
        if (mannequin == null) {
            source.sendFailure(Component.literal("NPC not found: " + target));
            return 0;
        }
        
        // Find the linked NpcMob (brain)
        final NpcMob brain = findNpcMobForMannequin(source, mannequin);
        
        final String summary = NpcDebug.getNpcStateSummary(mannequin, brain);
        source.sendSuccess(() -> Component.literal(summary), false);
        return 1;
    }

    /**
     * Shows exactly what the NPC "sees" this turn — its passive perception (the compact observation
     * + the nearby-in-view glance). This reveals whether the NPC can actually perceive the world
     * (water, trees, etc.) well enough to plan, or if its view is too narrow.
     */
    private static int debugPerception(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String target = StringArgument.getString(ctx, "target");
        final net.minecraft.world.entity.decoration.Mannequin mannequin = findNpcByName(source, target);
        if (mannequin == null) {
            source.sendFailure(Component.literal("NPC not found: " + target));
            return 0;
        }
        final String passive = NpcAgent.describePassiveState(mannequin);
        final String nearbyView = NpcAgent.describeNearbyInView(mannequin);
        final StringBuilder sb = new StringBuilder();
        sb.append("=== What ").append(target).append(" SEES this turn ===\n");
        sb.append("Passive state: ").append(passive).append("\n");
        sb.append("In front of you (6 blocks ahead): ")
            .append(nearbyView.isEmpty() ? "(nothing notable in view)" : nearbyView).append("\n");
        sb.append("\nNote: the NPC only passively sees ~6 blocks ahead in the direction it faces. ");
        sb.append("For a wider view it must call the perceive tool. If this looks too narrow to plan ");
        sb.append("with (can't spot water/trees), the passive perception range may need widening.");
        source.sendSuccess(() -> Component.literal(sb.toString()), false);
        return 1;
    }
    
    private static int debugSync(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String target = StringArgument.getString(ctx, "target");
        final net.minecraft.world.entity.decoration.Mannequin mannequin = findNpcByName(source, target);
        if (mannequin == null) {
            source.sendFailure(Component.literal("NPC not found: " + target));
            return 0;
        }
        
        final NpcMob brain = findNpcMobForMannequin(source, mannequin);
        if (brain == null) {
            source.sendFailure(Component.literal("NpcMob (brain) not found for NPC: " + target));
            return 0;
        }
        
        final String syncInfo = NpcDebug.checkEntitySync(mannequin, brain);
        source.sendSuccess(() -> Component.literal(syncInfo), false);
        return 1;
    }
    
    private static int debugPathfinding(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String target = StringArgument.getString(ctx, "target");
        final net.minecraft.world.entity.decoration.Mannequin mannequin = findNpcByName(source, target);
        if (mannequin == null) {
            source.sendFailure(Component.literal("NPC not found: " + target));
            return 0;
        }
        
        final NpcMob brain = findNpcMobForMannequin(source, mannequin);
        if (brain == null) {
            source.sendFailure(Component.literal("NpcMob (brain) not found for NPC: " + target));
            return 0;
        }
        
        final String pathInfo = NpcDebug.monitorPathfinding(brain);
        source.sendSuccess(() -> Component.literal(pathInfo), false);
        return 1;
    }
    
    private static int debugTestJob(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String target = StringArgument.getString(ctx, "target");
        final net.minecraft.world.entity.decoration.Mannequin mannequin = findNpcByName(source, target);
        if (mannequin == null) {
            source.sendFailure(Component.literal("NPC not found: " + target));
            return 0;
        }
        
        final NpcMob brain = findNpcMobForMannequin(source, mannequin);
        if (brain == null) {
            source.sendFailure(Component.literal("NpcMob (brain) not found for NPC: " + target));
            return 0;
        }
        
        final String testResult = NpcDebug.testJobSystem(brain, source.getLevel());
        source.sendSuccess(() -> Component.literal(testResult), false);
        return 1;
    }
    
    private static net.minecraft.world.entity.decoration.Mannequin findNpcByName(
            final CommandSourceStack source, final String nameOrUuid) {
        // Try UUID first
        try {
            final UUID uuid = UUID.fromString(nameOrUuid);
            for (final net.minecraft.server.level.ServerLevel level : source.getServer().getAllLevels()) {
                final Entity entity = level.getEntity(uuid);
                if (entity instanceof net.minecraft.world.entity.decoration.Mannequin mannequin) {
                    return mannequin;
                }
            }
        } catch (final IllegalArgumentException e) {
            // Not a UUID, try name
        }
        
        // Try name
        for (final UUID uuid : NpcManager.trackedUuids()) {
            for (final net.minecraft.server.level.ServerLevel level : source.getServer().getAllLevels()) {
                final Entity entity = level.getEntity(uuid);
                if (entity instanceof net.minecraft.world.entity.decoration.Mannequin mannequin) {
                    final String entityName = mannequin.getCustomName() != null 
                        ? mannequin.getCustomName().getString() : "";
                    if (entityName.equalsIgnoreCase(nameOrUuid)) {
                        return mannequin;
                    }
                }
            }
        }
        
        return null;
    }
    
    private static NpcMob findNpcMobForMannequin(final CommandSourceStack source, 
            final net.minecraft.world.entity.decoration.Mannequin mannequin) {
        final net.minecraft.world.entity.EntityType<NpcMob> npcMobType = 
            (net.minecraft.world.entity.EntityType<NpcMob>) net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE
                .getValue(net.minecraft.resources.Identifier.tryParse("aiplayer:npc_mob"));
        if (npcMobType == null) {
            return null;
        }
        
        for (final net.minecraft.server.level.ServerLevel level : source.getServer().getAllLevels()) {
            for (final Entity entity : level.getAllEntities()) {
                if (entity instanceof NpcMob mob) {
                    if (mob.getLinkedMannequinUuid() != null 
                            && mob.getLinkedMannequinUuid().equals(mannequin.getUUID())) {
                        return mob;
                    }
                }
            }
        }
        return null;
    }

    private static int list(final CommandContext<CommandSourceStack> ctx) {
        final CommandSourceStack source = ctx.getSource();
        final StringBuilder sb = new StringBuilder("Active AI Players:");
        int live = 0;
        for (final UUID uuid : NpcManager.trackedUuids()) {
            for (final net.minecraft.server.level.ServerLevel level : source.getServer().getAllLevels()) {
                final Entity entity = level.getEntity(uuid);
                if (entity != null) {
                    final String name = entity.getCustomName() != null ? entity.getCustomName().getString() : "(unnamed)";
                    final int hunger = entity instanceof net.minecraft.world.entity.decoration.Mannequin mannequin
                        ? NpcData.getHunger(mannequin) : -1;
                    sb.append("\n - ").append(name).append(" [").append(uuid).append("]");
                    if (hunger >= 0) {
                        sb.append(" hunger: ").append(hunger).append("/20");
                    }
                    live++;
                    break;
                }
            }
        }
        if (live == 0) {
            sb.append(" (none)");
        }
        final String message = sb.toString();
        source.sendSuccess(() -> Component.literal(message), false);
        return 1;
    }

    /**
     * /ai-player sleepall — puts all AI Players to sleep for the end of the day: each processes its
     * compaction + dreams, and once they've all finished, the world advances to the next day.
     */
    private static int sleepAll(final CommandContext<CommandSourceStack> ctx) {
        final CommandSourceStack source = ctx.getSource();
        source.sendSuccess(() -> Component.literal("Putting all AI Players to sleep for the night..."), true);
        // Run off-thread so the LLM sleep cycles don't block the server thread.
        final net.minecraft.server.MinecraftServer server = source.getServer();
        net.minecraft.util.Util.backgroundExecutor().execute(() -> {
            final int count = NpcManager.sleepAllAndAdvanceDay(server);
            server.execute(() -> {
                if (count == 0) {
                    source.sendFailure(Component.literal("There are no AI Players to put to sleep."));
                } else {
                    source.sendSuccess(() -> Component.literal(
                        count + " AI Player(s) slept, processed their dreams, and the world advanced to the next day."), true);
                }
            });
        });
        return 1;
    }

    private static int spectate(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final net.minecraft.server.level.ServerPlayer player = source.getPlayerOrException();
        final String target = StringArgument.getString(ctx, "target");
        final net.minecraft.world.entity.decoration.Mannequin npc = requireNpcByTarget(source, target);
        com.example.aiplayer.network.NpcTracePacket.startSpectating(player, npc);
        final String npcName = npc.getCustomName() == null ? target : npc.getCustomName().getString();
        source.sendSuccess(() -> Component.literal("Spectating AI Player '" + npcName
            + "'. Use /ai-player spectate stop to return."), false);
        return 1;
    }

    private static int stopSpectating(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final net.minecraft.server.level.ServerPlayer player = source.getPlayerOrException();
        com.example.aiplayer.network.NpcTracePacket.stopSpectating(player);
        source.sendSuccess(() -> Component.literal("Stopped spectating the AI Player."), false);
        return 1;
    }

    private static NpcManager.NpcState requireNpcState(final CommandSourceStack source) throws CommandSyntaxException {
        final Entity entity = source.getEntityOrException();
        final NpcManager.NpcState state = NpcManager.getState(entity.getUUID());
        if (state == null) {
            throw new SimpleCommandExceptionType(Component.literal("You must be looking at an AI Player")).create();
        }
        return state;
    }

    /**
     * Resolves a command target (name or GUID) to a tracked AI Player mannequin. Throws a
     * command error if no NPC matches.
     */
    private static net.minecraft.world.entity.decoration.Mannequin requireNpcByTarget(
        final CommandSourceStack source, final String target
    ) throws CommandSyntaxException {
        final Entity entity = findNpcByTarget(source, target);
        if (entity == null) {
            throw new SimpleCommandExceptionType(Component.literal("No AI Player found matching '" + target + "'")).create();
        }
        if (!(entity instanceof net.minecraft.world.entity.decoration.Mannequin mannequin)) {
            throw new SimpleCommandExceptionType(Component.literal("The entity '" + target + "' is not an AI Player")).create();
        }
        return mannequin;
    }

    /** Feeds the targeted NPC, restoring its hunger. */
    private static int feed(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String target = StringArgument.getString(ctx, "target");
        final net.minecraft.world.entity.decoration.Mannequin mannequin = requireNpcByTarget(source, target);
        NpcData.setHunger(mannequin, 20);
        NpcFileStorage.save(source.getServer(), mannequin);
        final String npcName = mannequin.getCustomName() != null ? mannequin.getCustomName().getString() : target;
        source.sendSuccess(() -> Component.literal("Fed AI Player '" + npcName + "'"), true);
        return 1;
    }

    /** Opens the targeted NPC's inventory as a container UI for the executing player. */
    private static int openInventory(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String target = StringArgument.getString(ctx, "target");
        final net.minecraft.world.entity.decoration.Mannequin mannequin = requireNpcByTarget(source, target);
        final String npcName = mannequin.getCustomName() != null ? mannequin.getCustomName().getString() : target;
        final net.minecraft.server.level.ServerPlayer player = source.getPlayerOrException();
        player.openMenu(new net.minecraft.world.MenuProvider() {
            @Override
            public Component getDisplayName() {
                return Component.literal(npcName + "'s Inventory");
            }

            @Override
            public net.minecraft.world.inventory.AbstractContainerMenu createMenu(final int containerId, final net.minecraft.world.entity.player.Inventory playerInventory, final net.minecraft.world.entity.player.Player playerEntity) {
                // Mirror changes back to the NPC's persistent inventory so taking an item cannot
                // leave the original stack behind.
                final boolean[] initialized = {false};
                final net.minecraft.world.SimpleContainer container =
                    new net.minecraft.world.SimpleContainer(NpcData.INVENTORY_SIZE) {
                        @Override
                        public void setChanged() {
                            super.setChanged();
                            if (initialized[0]) {
                                for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                                    NpcData.setItem(mannequin, slot, getItem(slot));
                                }
                                NpcFileStorage.save(source.getServer(), mannequin);
                            }
                        }
                    };
                for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                    container.setItem(slot, NpcData.getItem(mannequin, slot));
                }
                initialized[0] = true;
                return net.minecraft.world.inventory.ChestMenu.threeRows(containerId, playerInventory, container);
            }
        });
        source.sendSuccess(() -> Component.literal("Opening inventory of AI Player '" + npcName + "'"), true);
        return 1;
    }

    /** Enables LLM-driven autonomy for the targeted NPC. */
    private static int enableAutonomy(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String target = StringArgument.getString(ctx, "target");
        final net.minecraft.world.entity.decoration.Mannequin mannequin = requireNpcByTarget(source, target);
        NpcManager.setAutonomy(mannequin, true);
        final String npcName = mannequin.getCustomName() != null ? mannequin.getCustomName().getString() : target;
        source.sendSuccess(() -> Component.literal("Autonomy enabled for AI Player '" + npcName + "'"), true);
        return 1;
    }

    /** Disables LLM-driven autonomy for the targeted NPC. */
    private static int disableAutonomy(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String target = StringArgument.getString(ctx, "target");
        final net.minecraft.world.entity.decoration.Mannequin mannequin = requireNpcByTarget(source, target);
        NpcManager.setAutonomy(mannequin, false);
        final String npcName = mannequin.getCustomName() != null ? mannequin.getCustomName().getString() : target;
        source.sendSuccess(() -> Component.literal("Autonomy disabled for AI Player '" + npcName + "'"), true);
        return 1;
    }

    /** /ai-player config set <key> <value> — update the LLM config. */
    private static int configSet(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String key = StringArgument.getString(ctx, "key");
        final String value = StringArgument.getString(ctx, "value");
        final NpcConfig config = NpcConfig.load(source.getServer());

        switch (key.toLowerCase()) {
            case "baseurl", "base_url", "url" -> config.setBaseUrl(value);
            case "apikey", "api_key", "key" -> config.setApiKey(value);
            case "model" -> config.setModel(value);
            case "sleepthreshold", "sleep_threshold", "threshold" -> {
                try {
                    config.setSleepThreshold(Integer.parseInt(value));
                } catch (final NumberFormatException e) {
                    source.sendFailure(Component.literal("Sleep threshold must be a number (1-100)"));
                    return 0;
                }
            }
            case "maxtokens", "max_tokens" -> {
                try {
                    config.setMaxTokens(Integer.parseInt(value));
                } catch (final NumberFormatException e) {
                    source.sendFailure(Component.literal("Max tokens must be a number"));
                    return 0;
                }
            }
            case "debugticks", "debug_ticks", "debug" -> {
                final String v = value.toLowerCase();
                if (v.equals("true") || v.equals("on") || v.equals("1") || v.equals("yes")) {
                    config.setDebugTicks(true);
                } else if (v.equals("false") || v.equals("off") || v.equals("0") || v.equals("no")) {
                    config.setDebugTicks(false);
                } else {
                    source.sendFailure(Component.literal("Debug ticks must be true/false (or on/off/yes/no)"));
                    return 0;
                }
            }
            default -> {
                source.sendFailure(Component.literal("Unknown config key: " + key + ". Use: baseurl, apikey, model, sleepthreshold, maxtokens, debugticks"));
                return 0;
            }
        }

        config.save(source.getServer());
        source.sendSuccess(() -> Component.literal("Config updated: " + key + " = " + value), true);
        return 1;
    }

    /** /ai-player config show — display the current LLM config. */
    private static int configShow(final CommandContext<CommandSourceStack> ctx) {
        final CommandSourceStack source = ctx.getSource();
        final NpcConfig config = NpcConfig.load(source.getServer());
        final String maskedKey = config.getApiKey().isEmpty() ? "(not set)" : "(set)";
        source.sendSuccess(() -> Component.literal(
            "LLM config — baseUrl: " + (config.getBaseUrl().isEmpty() ? "(not set)" : config.getBaseUrl())
                + ", model: " + (config.getModel().isEmpty() ? "(not set)" : config.getModel())
                + ", apiKey: " + maskedKey
                + ", sleepThreshold: " + config.getSleepThreshold() + "%, maxTokens: " + config.getMaxTokens()
                + ", debugTicks: " + (config.isDebugTicks() ? "on" : "off")
        ), false);
        return 1;
    }

    /** /ai-player config models — list available models from the LLM server. */
    private static int configModels(final CommandContext<CommandSourceStack> ctx) {
        final CommandSourceStack source = ctx.getSource();
        final NpcConfig config = NpcConfig.load(source.getServer());
        if (config.getBaseUrl().isEmpty()) {
            source.sendFailure(Component.literal("No base URL configured. Use /ai-player config set baseurl <url>"));
            return 0;
        }

        source.sendSuccess(() -> Component.literal("Fetching models..."), false);
        // Fetch on a background thread so we don't block the server.
        net.minecraft.util.Util.backgroundExecutor().execute(() -> {
            try {
                final java.util.List<String> models = new com.example.aiplayer.llm.LlmClient()
                    .listModels(config.getBaseUrl(), config.getApiKey());
                final String joined = String.join(", ", models);
                source.getServer().execute(() -> source.sendSuccess(
                    () -> Component.literal("Available models: " + (joined.isEmpty() ? "(none)" : joined)), false));
            } catch (final Exception e) {
                source.getServer().execute(() -> source.sendFailure(Component.literal("Failed to fetch models: " + e.getMessage())));
            }
        });
        return 1;
    }

    // ---- Tab-completion suggestions for selectable options ----

    /**
     * Suggests the valid config keys for /ai-player config set <key>. Wrapped as a CustomSuggestion
     * (via toBrigadier) because Minecraft 26.4's command system rejects raw lambda suggestion
     * providers — they must be CustomSuggestion instances.
     */
    private static final SuggestionProvider<CommandSourceStack> SUGGEST_CONFIG_KEYS =
        suggestKeys(new String[] {"baseurl", "apikey", "model", "sleepthreshold", "maxtokens", "debugticks", "parallellm"});

    /** Suggests the 24 personality types for /ai-player spawn <name> <personality>. */
    private static final SuggestionProvider<CommandSourceStack> SUGGEST_PERSONALITIES =
        suggestKeys(NpcPersonality.ALL.toArray(new String[0]));

    /** Suggests true/false for the grow argument. */
    private static final SuggestionProvider<CommandSourceStack> SUGGEST_GROW = suggestKeys(new String[] {"true", "false"});

    /**
     * Suggests the names of spawned NPCs for commands that take a target argument. Wrapped as a
     * ServerOnlyCustomSuggestion (via toBrigadier) because Minecraft 26.4's command system rejects
     * raw lambda SuggestionProviders — they must be CustomSuggestion instances.
     */
    private static final SuggestionProvider<CommandSourceStack> SUGGEST_NPC_NAMES =
        ((net.minecraft.commands.suggestions.ServerOnlyCustomSuggestion) (server, ctx, builder) -> {
            for (final UUID uuid : NpcManager.trackedUuids()) {
                for (final net.minecraft.server.level.ServerLevel level : server.getAllLevels()) {
                    final Entity entity = level.getEntity(uuid);
                    if (entity instanceof net.minecraft.world.entity.decoration.Mannequin mannequin) {
                        final String name = mannequin.getCustomName() != null
                            ? mannequin.getCustomName().getString() : "(unnamed)";
                        builder.suggest(name);
                        break;
                    }
                }
            }
            return builder.buildFuture();
        }).toBrigadier();

    /**
     * Builds a suggestion provider that suggests the given fixed set of options. Uses a
     * ServerOnlyCustomSuggestion wrapped via toBrigadier() so it's compatible with Minecraft 26.4's
     * command system (which rejects raw lambda SuggestionProviders).
     */
    private static SuggestionProvider<CommandSourceStack> suggestKeys(final String[] options) {
        final net.minecraft.commands.suggestions.ServerOnlyCustomSuggestion suggestion =
            (server, ctx, builder) -> {
                for (final String option : options) {
                    builder.suggest(option);
                }
                return builder.buildFuture();
            };
        return suggestion.toBrigadier();
    }

}