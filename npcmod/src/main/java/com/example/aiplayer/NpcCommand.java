package com.example.aiplayer;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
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
                    .then(Commands.argument("name", StringArgument.word()).executes(NpcCommand::spawn))
            )
            .then(
                Commands.literal("setbehavior")
                    .then(Commands.argument("behavior", StringArgument.word()).executes(NpcCommand::setBehavior))
            )
            .then(
                Commands.literal("setradius")
                    .then(Commands.argument("radius", IntegerArgument.integer(1, 64)).executes(NpcCommand::setRadius))
            )
            .then(
                Commands.literal("setjump")
                    .then(Commands.argument("jump", StringArgument.word()).executes(NpcCommand::setJump))
            )
            .then(
                Commands.literal("skin")
                    .then(Commands.argument("name", StringArgument.word()).executes(NpcCommand::setSkin))
            )
            .then(Commands.literal("feed").executes(NpcCommand::feed))
            .then(Commands.literal("inventory").executes(NpcCommand::openInventory))
            .then(Commands.literal("remove").executes(NpcCommand::remove))
            .then(Commands.literal("list").executes(NpcCommand::list));
    }

    private static int spawn(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final String name = StringArgument.getString(ctx, "name");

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
            source.sendFailure(Component.literal("Failed to spawn NPC '" + name + "' (could not add entity to world)"));
            return 0;
        }
        // Persist the new NPC to disk immediately.
        NpcManager.forceSave(source.getLevel());
        source.sendSuccess(() -> Component.literal("Spawned NPC '" + name + "'"), true);
        return 1;
    }

    private static int setBehavior(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final NpcManager.NpcState state = requireNpcState(source);
        final String behaviorName = StringArgument.getString(ctx, "behavior");
        state.behavior = NpcManager.Behavior.byName(behaviorName);
        source.sendSuccess(() -> Component.literal("NPC behavior set to " + state.behavior.name()), true);
        return 1;
    }

    private static int setRadius(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final NpcManager.NpcState state = requireNpcState(source);
        state.radius = IntegerArgument.getInteger(ctx, "radius");
        source.sendSuccess(() -> Component.literal("NPC circle radius set to " + state.radius), true);
        return 1;
    }

    private static int setJump(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final NpcManager.NpcState state = requireNpcState(source);
        final String jumpArg = StringArgument.getString(ctx, "jump");
        state.jumping = jumpArg.equalsIgnoreCase("true") || jumpArg.equalsIgnoreCase("yes") || jumpArg.equals("1");
        source.sendSuccess(() -> Component.literal("NPC jumping set to " + state.jumping), true);
        return 1;
    }

    private static int setSkin(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final Entity entity = source.getEntityOrException();
        final String name = StringArgument.getString(ctx, "name");

        final ResolvableProfile profile;
        final java.util.Optional<com.mojang.authlib.GameProfile> lookedUp = source.getServer().services().profileResolver().fetchByName(name);
        if (lookedUp.isPresent()) {
            profile = ResolvableProfile.createResolved(lookedUp.get());
        } else {
            profile = ResolvableProfile.createUnresolved(name);
        }

        entity.setComponent(net.minecraft.core.component.DataComponents.PROFILE, profile);
        source.sendSuccess(() -> Component.literal("NPC skin set to '" + name + "'"), true);
        return 1;
    }

    private static int remove(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final Entity entity = source.getEntityOrException();
        NpcManager.removeNpc(entity.getUUID());
        // Remove the chunk-loader ticket before discarding so we can still read its position.
        if (entity instanceof net.minecraft.world.entity.decoration.Mannequin mannequin) {
            NpcManager.unloadChunksForNpc(source.getLevel(), mannequin);
        }
        entity.discard();
        // Persist the removal to disk. Vanilla removes the entity from memory but does not always
        // re-write the entity region file immediately, so a removed NPC can reappear on reload.
        NpcManager.forceSave(source.getLevel());
        source.sendSuccess(() -> Component.literal("NPC removed"), true);
        return 1;
    }

    private static int list(final CommandContext<CommandSourceStack> ctx) {
        final CommandSourceStack source = ctx.getSource();
        int live = 0;
        for (final java.util.UUID uuid : NpcManager.trackedUuids()) {
            for (final net.minecraft.server.level.ServerLevel level : source.getServer().getAllLevels()) {
                if (level.getEntity(uuid) != null) {
                    live++;
                    break;
                }
            }
        }
        final int finalLive = live;
        source.sendSuccess(() -> Component.literal("Active NPCs: " + finalLive), false);
        return 1;
    }

    private static NpcManager.NpcState requireNpcState(final CommandSourceStack source) throws CommandSyntaxException {
        final Entity entity = source.getEntityOrException();
        final NpcManager.NpcState state = NpcManager.getState(entity.getUUID());
        if (state == null) {
            throw new SimpleCommandExceptionType(Component.literal("You must be looking at an AI Player NPC")).create();
        }
        return state;
    }

    /** Feeds the looked-at NPC, restoring its hunger. */
    private static int feed(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final Entity entity = source.getEntityOrException();
        if (!(entity instanceof net.minecraft.world.entity.decoration.Mannequin mannequin)) {
            throw new SimpleCommandExceptionType(Component.literal("You must be looking at an AI Player NPC")).create();
        }
        NpcData.setHunger(mannequin, 20);
        source.sendSuccess(() -> Component.literal("Fed the NPC"), true);
        return 1;
    }

    /** Opens the looked-at NPC's inventory as a container UI for the executing player. */
    private static int openInventory(final CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        final CommandSourceStack source = ctx.getSource();
        final Entity entity = source.getEntityOrException();
        if (!(entity instanceof net.minecraft.world.entity.decoration.Mannequin mannequin)) {
            throw new SimpleCommandExceptionType(Component.literal("You must be looking at an AI Player NPC")).create();
        }
        final net.minecraft.server.level.ServerPlayer player = source.getPlayerOrException();
        player.openMenu(new net.minecraft.world.MenuProvider() {
            @Override
            public Component getDisplayName() {
                return mannequin.getCustomName() != null ? mannequin.getCustomName() : Component.literal("AI Player NPC");
            }

            @Override
            public net.minecraft.world.inventory.AbstractContainerMenu createMenu(final int containerId, final net.minecraft.world.entity.player.Inventory playerInventory, final net.minecraft.world.entity.player.Player playerEntity) {
                // Build a container backed by the NPC's persisted inventory.
                final net.minecraft.world.SimpleContainer container = new net.minecraft.world.SimpleContainer(NpcData.INVENTORY_SIZE);
                for (int slot = 0; slot < NpcData.INVENTORY_SIZE; slot++) {
                    container.setItem(slot, NpcData.getItem(mannequin, slot));
                }
                // Note: changes made in this UI are not written back automatically; a follow-up
                // can persist them by listening to container changes.
                return net.minecraft.world.inventory.ChestMenu.threeRows(containerId, playerInventory, container);
            }
        });
        return 1;
    }
}