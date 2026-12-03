package io.github.misode.packtest.commands;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.Dynamic2CommandExceptionType;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import io.github.misode.packtest.dummy.Dummy;
import net.minecraft.advancements.triggers.CriteriaTriggers;
import net.minecraft.commands.CommandPermissionLevels;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.*;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.suggestions.ServerOnlyCustomSuggestion;
import net.minecraft.commands.suggestions.SuggestLiteralString;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.util.Prediction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.NonNull;

import java.util.concurrent.CompletableFuture;

import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.literal;

public class DummyCommand {

    public static final SuggestionProvider<CommandSourceStack> SUGGEST_DUMMY_NAME = (ctx, builder) -> {
        builder.suggest("@s");
        PlayerList playerList = ctx.getSource().getServer().getPlayerList();
        playerList.getPlayers().forEach(player -> {
            if (player instanceof Dummy dummy) {
                builder.suggest(dummy.getUsername());
            }
        });
        return builder.buildFuture();
    };
    private static final SimpleCommandExceptionType ERROR_DUMMY_NOT_FOUND = new SimpleCommandExceptionType(
            Component.literal("No dummy was found")
    );
    private static final SimpleCommandExceptionType ERROR_NO_NAME = new SimpleCommandExceptionType(
            Component.literal("Cannot spawn dummy without a name")
    );
    private static final SimpleCommandExceptionType ERROR_INVALID_DIRECTION = new SimpleCommandExceptionType(
            Component.literal("Not a valid direction")
    );
    private static final DynamicCommandExceptionType ERROR_DUMMY_EXISTS = createError("is already logged on");
    private static final DynamicCommandExceptionType ERROR_PLAYER_EXISTS = createError("is already a player");
    private static final DynamicCommandExceptionType ERROR_NOT_ON_GROUND = createError("is not on the ground");
    private static final DynamicCommandExceptionType ERROR_SNEAKING = createError("is already sneaking");
    private static final DynamicCommandExceptionType ERROR_NOT_SNEAKING = createError("is already not sneaking");
    private static final DynamicCommandExceptionType ERROR_SPRINTING = createError("is already sprinting");
    private static final DynamicCommandExceptionType ERROR_NOT_SPRINTING = createError("is already not sprinting");
    private static final DynamicCommandExceptionType ERROR_NOT_HOLDING_ITEM = createError("is not holding an item in their mainhand");
    private static final Dynamic2CommandExceptionType ERROR_SLOT_SELECTED = new Dynamic2CommandExceptionType(
            (name, slot) -> Component.literal("Dummy " + name + " already has slot " + slot + " selected")
    );
    private static final DynamicCommandExceptionType ERROR_USE_ITEM = createError("cannot use that item");
    private static final DynamicCommandExceptionType ERROR_INTERACT_BLOCK = createError("cannot interact with that block");
    private static final DynamicCommandExceptionType ERROR_INTERACT_ENTITY = createError("cannot interact with that entity");
    private static final DynamicCommandExceptionType ERROR_MINE_BLOCK = createError("failed to mine block");

    private static DynamicCommandExceptionType createError(String message) {
        return new DynamicCommandExceptionType(name -> Component.literal("Dummy " + name + " " + message));
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(literal("dummy")
                .requires(Commands.hasPermission(CommandPermissionLevels.LEVEL_GAMEMASTERS))
                .then(argument("dummy", EntityArgument.entity())
                        .suggests(SuggestDummyNames.suggestDummyNames())
                        .then(literal("spawn")
                                .executes(asPacket(DummyCommand::spawn)))
                        .then(literal("leave")
                                .executes(asPacket(DummyCommand::leave)))
                        .then(literal("respawn")
                                .executes(asPacket(DummyCommand::respawn)))
                        .then(literal("jump")
                                .executes(asPacket(DummyCommand::jump)))
                        .then(literal("sneak")
                                .then(argument("active", BooleanArgument.bool())
                                    .executes(asPacket(DummyCommand::sneak))))
                        .then(literal("sprint")
                                .then(argument("active", BooleanArgument.bool())
                                        .executes(asPacket(DummyCommand::sprint))))
                        .then(literal("drop")
                                .executes(asPacket(ctx -> dropMainhand(ctx, false)))
                                .then(literal("all")
                                        .executes(asPacket(ctx -> dropMainhand(ctx, true))))
                                .then(literal("from")
                                        .then(argument("slot", SlotArgument.slot())
                                                .executes(asPacket(ctx -> dropFromSlot(ctx, false)))
                                                .then(literal("all")
                                                        .executes(asPacket(ctx -> dropFromSlot(ctx, true)))))))
                        .then(literal("swap")
                                .executes(asPacket(DummyCommand::swap)))
                        .then(literal("selectslot")
                                .then(argument("slot", IntegerArgument.integer(1, 9))
                                    .executes(asPacket(ctx -> selectSlot(ctx, 1)))))
                        .then(literal("mainhand")
                                .then(argument("slot", IntegerArgument.integer(0, 8))
                                    .executes(asPacket(ctx -> selectSlot(ctx, 0)))))
                        .then(literal("use")
                                .executes(asPacket(DummyCommand::useItem))
                                .then(literal("item")
                                        .executes(asPacket(DummyCommand::useItem)))
                                .then(literal("block")
                                        .then(argument("pos", Vec3Argument.vec3(false))
                                                .executes(asPacket(ctx -> useBlock(ctx, Direction.UP)))
                                                .then(argument("direction", StringArgument.word())
                                                        .suggests(SuggestLiteralString.suggestLiteral(Direction.stream().map(Direction::getName).toArray(String[]::new)))
                                                        .executes(asPacket(ctx -> useBlock(ctx, Direction.byName(StringArgument.getString(ctx, "direction"))))))))
                                .then(literal("entity")
                                        .then(argument("entity", EntityArgument.entity())
                                                .executes(asPacket(ctx -> useEntity(ctx, null)))
                                                .then(argument("pos", Vec3Argument.vec3(false))
                                                        .executes(asPacket(ctx -> useEntity(ctx, Vec3Argument.getVec3(ctx, "pos"))))))))
                        .then(literal("attack")
                                .then(argument("entity", EntityArgument.entity())
                                        .executes(asPacket(DummyCommand::attackEntity))))
                        .then(literal("mine")
                                .then(argument("pos", BlockPosArgument.blockPos())
                                        .executes(asPacket(DummyCommand::mineBlock))))
        ));
    }

    private static Command<CommandSourceStack> asPacket(Command<CommandSourceStack> action) {
        return ctx -> {
            ExecutionContext<CommandSourceStack> running = Commands.CURRENT_EXECUTION_CONTEXT.get();
            Commands.CURRENT_EXECUTION_CONTEXT.remove();
            try {
                return action.run(ctx);
            } finally {
                Commands.CURRENT_EXECUTION_CONTEXT.set(running);
            }
        };
    }

    private static Dummy getDummy(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        EntitySelector selector = ctx.getArgument("dummy", EntitySelector.class);
        ServerPlayer player;
        try {
            player = selector.findSinglePlayer(ctx.getSource());
        } catch (CommandSyntaxException e) {
            throw ERROR_DUMMY_NOT_FOUND.create();
        }
        if (player instanceof Dummy dummy) {
            return dummy;
        }
        throw ERROR_DUMMY_NOT_FOUND.create();
    }

    private static int spawn(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        EntitySelector selector = ctx.getArgument("dummy", EntitySelector.class);
        String name = selector.playerName;
        if (name == null) {
            throw ERROR_NO_NAME.create();
        }
        CommandSourceStack source = ctx.getSource();
        MinecraftServer server = source.getServer();
        ServerPlayer player = server.getPlayerList().getPlayerByName(name);
        if (player instanceof Dummy) {
            throw ERROR_DUMMY_EXISTS.create(name);
        }
        if (player != null) {
            throw ERROR_PLAYER_EXISTS.create(name);
        }
        Dummy.create(name, source.getLevel(), source.getPosition(), source.getRotation());
        return 1;
    }

    private static int leave(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        Dummy dummy = getDummy(ctx);
        dummy.leave(Component.literal("Forced to leave"));
        return 1;
    }

    private static int respawn(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        Dummy dummy = getDummy(ctx);
        dummy.respawn();
        return 1;
    }

    private static int jump(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        Dummy dummy = getDummy(ctx);
        if (!dummy.onGround()) {
            throw ERROR_NOT_ON_GROUND.create(dummy.getUsername());
        }
        dummy.jumpFromGround();
        return 1;
    }

    private static int sneak(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        Dummy dummy = getDummy(ctx);
        boolean active = BooleanArgument.getBool(ctx, "active");
        if (dummy.isShiftKeyDown() == active) {
            throw (active ? ERROR_SNEAKING : ERROR_NOT_SNEAKING).create(dummy.getUsername());
        }
        dummy.setShiftKeyDown(active);
        return 1;
    }

    private static int sprint(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        Dummy dummy = getDummy(ctx);
        boolean active = BooleanArgument.getBool(ctx, "active");
        if (dummy.isSprinting() == active) {
            throw (active ? ERROR_SPRINTING : ERROR_NOT_SPRINTING).create(dummy.getUsername());
        }
        dummy.setSprinting(active);
        return 1;
    }

    private static int dropMainhand(CommandContext<CommandSourceStack> ctx, boolean stack) throws CommandSyntaxException {
        Dummy dummy = getDummy(ctx);
        if (dummy.getInventory().getSelectedItem().isEmpty()) {
            throw ERROR_NOT_HOLDING_ITEM.create(dummy.getUsername());
        }
        dummy.drop(stack);
        return 1;
    }

    private static int swap(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        Dummy dummy = getDummy(ctx);
        ItemStack offhandItem = dummy.getItemInHand(InteractionHand.OFF_HAND);
        dummy.setItemInHand(InteractionHand.OFF_HAND, dummy.getItemInHand(InteractionHand.MAIN_HAND));
        dummy.setItemInHand(InteractionHand.MAIN_HAND, offhandItem);
        return 1;
    }

    private static int dropFromSlot(CommandContext<CommandSourceStack> ctx, boolean stack) throws CommandSyntaxException {
        Dummy dummy = getDummy(ctx);
        int slot = SlotArgument.getSlot(ctx, "slot");
        SlotAccess access = dummy.getSlot(slot);
        if (access == null) {
            return 0;
        }
        ItemStack current = access.get();
        ItemStack removed = current.split(stack ? current.count() : 1);
        access.set(current);
        dummy.containerMenu.findSlot(dummy.getInventory(), slot).ifPresent(i -> dummy.containerMenu.setRemoteSlot(i, access.get()));
        dummy.drop(removed, true, Prediction.PREDICTED);
        return removed.count();
    }

    private static int selectSlot(CommandContext<CommandSourceStack> ctx, int first) throws CommandSyntaxException {
        Dummy dummy = getDummy(ctx);
        int slot = IntegerArgument.getInteger(ctx, "slot");
        if (dummy.getInventory().getSelectedSlot() == slot - first) {
            throw ERROR_SLOT_SELECTED.create(dummy.getUsername(), slot);
        }
        dummy.getInventory().setSelectedSlot(slot - first);
        return 1;
    }

    private static int useItem(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        Dummy dummy = getDummy(ctx);
        for (InteractionHand hand : InteractionHand.values()) {
            ItemStack handItem = dummy.getItemInHand(hand);
            if (dummy.gameMode.useItem(dummy, dummy.level(), handItem, hand).consumesAction()) {
                return 1;
            }
        }
        throw ERROR_USE_ITEM.create(dummy.getUsername());
    }

    private static int useBlock(CommandContext<CommandSourceStack> ctx, Direction hitDirection) throws CommandSyntaxException {
        if (hitDirection == null) {
            throw ERROR_INVALID_DIRECTION.create();
        }
        Dummy dummy = getDummy(ctx);
        Vec3 pos = Vec3Argument.getVec3(ctx, "pos");
        for (InteractionHand hand : InteractionHand.values()) {
            ItemStack handItem = dummy.getItemInHand(hand);
            BlockHitResult blockHit = new BlockHitResult(pos, hitDirection, BlockPos.containing(pos), false);
            InteractionResult result = dummy.gameMode.useItemOn(dummy, dummy.level(), handItem, hand, blockHit);
            if (result.consumesAction()) {
                CriteriaTriggers.ANY_BLOCK_USE.trigger(dummy, blockHit.getBlockPos(), handItem);
                dummy.swing(hand, SwingAnimation.DEFAULT, false);
                return 1;
            }
        }
        throw ERROR_INTERACT_BLOCK.create(dummy.getUsername());
    }

    @SuppressWarnings("SameReturnValue")
    private static int useEntity(CommandContext<CommandSourceStack> ctx, Vec3 pos) throws CommandSyntaxException {
        Dummy dummy = getDummy(ctx);
        Entity entity = EntityArgument.getEntity(ctx, "entity");
        if (pos == null) {
            pos = entity.position();
        }
        for (InteractionHand hand : InteractionHand.values()) {
            ItemStack used = dummy.getItemInHand(hand).copy();
            InteractionResult result = dummy.interactOn(entity, hand, pos);
            if (result instanceof InteractionResult.Success success) {
                CriteriaTriggers.PLAYER_INTERACTED_WITH_ENTITY.trigger(dummy, success.wasItemInteraction() ? used : ItemStack.EMPTY, entity);
                return 1;
            }
        }
        throw ERROR_INTERACT_ENTITY.create(dummy.getUsername());
    }

    private static int attackEntity(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        Dummy dummy = getDummy(ctx);
        Entity entity = EntityArgument.getEntity(ctx, "entity");
        dummy.attack(entity);
        dummy.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
        return 1;
    }

    private static int mineBlock(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        Dummy dummy = getDummy(ctx);
        BlockPos pos = BlockPosArgument.getBlockPos(ctx, "pos");
        if (!dummy.gameMode.destroyBlock(pos)) {
            throw ERROR_MINE_BLOCK.create(dummy.getUsername());
        }
        return 1;
    }

    static class SuggestDummyNames implements ServerOnlyCustomSuggestion {
        private static final SuggestDummyNames INSTANCE = new SuggestDummyNames();

        private static SuggestionProvider<CommandSourceStack> suggestDummyNames() {
            return INSTANCE.toBrigadier();
        }

        @Override
        public @NonNull CompletableFuture<Suggestions> generate(MinecraftServer server, @NonNull CommandContext<? extends SuggestionContext> context, SuggestionsBuilder builder) throws CommandSyntaxException {
            builder.suggest("@s");
            PlayerList playerList = server.getPlayerList();
            playerList.getPlayers().forEach(player -> {
                if (player instanceof Dummy dummy) {
                    builder.suggest(dummy.getUsername());
                }
            });
            return builder.buildFuture();
        }
    }
}
