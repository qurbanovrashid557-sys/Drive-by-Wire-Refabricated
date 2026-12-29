package edn.stratodonut.drivebywire.client;

import com.simibubi.create.content.kinetics.mechanicalArm.ArmInteractionPoint;
import edn.stratodonut.drivebywire.WireItems;
import edn.stratodonut.drivebywire.WirePackets;
import edn.stratodonut.drivebywire.blocks.WireNetworkBackupBlock;
import edn.stratodonut.drivebywire.network.WireAddConnectionPacket;
import edn.stratodonut.drivebywire.network.WireLinkNetworksPacket;
import edn.stratodonut.drivebywire.network.WireNetworkRequestSyncPacket;
import edn.stratodonut.drivebywire.network.WireRemoveConnectionPacket;
import edn.stratodonut.drivebywire.util.BlockFace;
import edn.stratodonut.drivebywire.util.FaceOutlines;
import edn.stratodonut.drivebywire.util.ImmutableHashMap;
import edn.stratodonut.drivebywire.wire.IChannelSet;
import edn.stratodonut.drivebywire.wire.MultiChannelWireSource;
import edn.stratodonut.drivebywire.wire.ShipWireNetworkManager;
import edn.stratodonut.drivebywire.wire.WorldChannelSet;
import edn.stratodonut.drivebywire.wire.graph.WireNetworkNode.WireNetworkSink;
import net.createmod.catnip.data.Pair;
import net.createmod.catnip.outliner.Outliner;
import net.createmod.catnip.theme.Color;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.valkyrienskies.core.api.ships.Ship;
import org.valkyrienskies.mod.common.VSGameUtilsKt;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

@Environment(EnvType.CLIENT)
public class ClientWireNetworkHandler {
    private static final ImmutableHashMap<Long, Map<String, Set<WireNetworkSink>>> EMPTY_MAP = new ImmutableHashMap<>();
    @Nonnull
    static ImmutableHashMap<Long, Map<String, Set<WireNetworkSink>>> currentNetwork = new ImmutableHashMap<>();
    @Nullable
    static BlockPos selectedSource;
    @Nonnull
    static IChannelSet channelSet = WorldChannelSet.INSTANCE;

    static long shipId = -1;
    @Nonnull
    static Map<Long, ShipWireNetworkManager> clientManagers = new HashMap<>();
    static int syncCooldown = 0;

    public static void register() {
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> clearSource());
        UseBlockCallback.EVENT.register(ClientWireNetworkHandler::onRightClickBlock);
        ClientTickEvents.END_CLIENT_TICK.register(ClientWireNetworkHandler::onTick);
    }

    public static InteractionResult onRightClickBlock(Player player, Level world, InteractionHand hand, BlockHitResult hitResult) {
        if (player == null || player.isSpectator() || hand != InteractionHand.MAIN_HAND)
            return InteractionResult.PASS;

        ItemStack heldItemMainhand = player.getMainHandItem();
        if (!WireItems.WIRE.isIn(heldItemMainhand)) {
            return InteractionResult.PASS;
        }

        BlockPos pos = hitResult.getBlockPos();
        Direction side = hitResult.getDirection();
        if (side == null) side = Direction.UP;
        Ship s = VSGameUtilsKt.getShipManagingPos(world, pos);
        if (!world.isClientSide)
            return InteractionResult.CONSUME;

        if (selectedSource == null) {
            if (s == null) return InteractionResult.PASS;
            selectedSource = pos;
            shipId = s.getId();
            changeChannel(world.getBlockState(selectedSource).getBlock(), true);
            if (clientManagers.containsKey(shipId)) {
                currentNetwork = new ImmutableHashMap<>(clientManagers.get(shipId).getNetwork());

                if (world.getBlockState(selectedSource).getBlock() instanceof WireNetworkBackupBlock) {
                    player.displayClientMessage(Component.literal(String.format("Relinking from %s", clientManagers.get(shipId).getName())), true);
                }
            } else {
                syncManager(shipId);
            }
        } else {
            if (selectedSource.equals(pos)) {
                clearSource();
            } else {
                if (world.getBlockState(selectedSource).getBlock() instanceof WireNetworkBackupBlock &&
                        world.getBlockState(pos).getBlock() instanceof WireNetworkBackupBlock) {
                    WirePackets.sendToServer(new WireLinkNetworksPacket(selectedSource, pos));
                } else {
                    Map<String, Set<WireNetworkSink>> currentSelection = currentNetwork.get(selectedSource.asLong());
                    WireNetworkSink node = new WireNetworkSink(pos, side);
                    if (currentSelection != null &&
                            (currentSelection.containsKey(channelSet.currentChannel()) && currentSelection.get(channelSet.currentChannel()).contains(node))) {
                        WirePackets.sendToServer(new WireRemoveConnectionPacket(
                                shipId, selectedSource, pos, side, channelSet.currentChannel()));
                    } else {
                        WirePackets.sendToServer(new WireAddConnectionPacket(
                                shipId, selectedSource, pos, side, channelSet.currentChannel()));
                    }
                }
            }
        }

        return InteractionResult.CONSUME;
    }

    public static void onTick(Minecraft client) {
        Player player = client.player;
        if (player == null)
            return;

        ItemStack heldItemMainhand = player.getMainHandItem();
        if (!WireItems.WIRE.isIn(heldItemMainhand) && !WireItems.WIRE_CUTTER.isIn(heldItemMainhand)) {
            clearSource();
            return;
        }

        Ship s = null;
        if (selectedSource == null) {
            HitResult hitResult = client.hitResult;
            if (hitResult instanceof BlockHitResult bhr)
                s = VSGameUtilsKt.getShipManagingPos(player.level(), bhr.getBlockPos());
        } else {
            s = VSGameUtilsKt.getShipManagingPos(player.level(), selectedSource);
        }

        if (s == null) return;

        if (s.getId() != shipId) {
            clearSource();
            shipId = s.getId();
            syncManager(shipId);
            return;
        } else {
            syncCooldown--;
            if (syncCooldown <= 0) {
                syncManager(shipId);
                syncCooldown = 20;
            }
        }

        if (selectedSource != null) drawOutline(player.level(), selectedSource, LineColor.SOURCE.SELECTED.getColor());
        if (clientManagers.containsKey(shipId)) drawOutlines(player.level(), selectedSource, clientManagers.get(shipId).getNetwork(), channelSet.currentChannel());
    }

    public static boolean onMouseScroll(double delta) {
        Player p = Minecraft.getInstance().player;
        if (p == null || selectedSource == null) return false;

        ItemStack heldItemMainhand = p.getMainHandItem();
        if (!WireItems.WIRE.isIn(heldItemMainhand)) {
            return false;
        }

        changeChannel(p.level().getBlockState(selectedSource).getBlock(), delta > 0);
        return true;
    }

    public static void changeChannel(Block source, boolean forward) {
        if (source instanceof MultiChannelWireSource channelWireSource) {
            if (!channelSet.equals(channelWireSource.wire$getChannelSet())) channelSet = channelWireSource.wire$getChannelSet();
            if (forward) {
                channelSet.nextChannel();
            } else {
                channelSet.previousChannel();
            }
        } else {
            channelSet = WorldChannelSet.INSTANCE;
        }
        Player p = Minecraft.getInstance().player;
        if (p != null) p.displayClientMessage(Component.literal("Selected Channel: " + channelSet.currentChannel()), true);
    }

    public static void clearSource() {
        currentNetwork = EMPTY_MAP;
        selectedSource = null;
        channelSet = WorldChannelSet.INSTANCE;
        shipId = -1;
    }

    @Nullable
    public static ShipWireNetworkManager getClientManagers(long id) {
        return clientManagers.get(id);
    }

    public static void syncManager(long shipId) {
        WirePackets.sendToServer(new WireNetworkRequestSyncPacket(shipId));
    }

    public static void loadFrom(Level level, long id, CompoundTag nbt) {
        ShipWireNetworkManager incoming = clientManagers.computeIfAbsent(id, k ->
                ShipWireNetworkManager.client());
        incoming.deserialiseFromNbt(level, nbt, BlockPos.ZERO, Rotation.NONE);
        incoming.deserialiseForeignOnClient(level, nbt, BlockPos.ZERO, Rotation.NONE);
        if (selectedSource != null && id == shipId && clientManagers.containsKey(shipId))
            currentNetwork = new ImmutableHashMap<>(clientManagers.get(shipId).getNetwork());
    }

    public interface LineColor {
        int getColor();
        enum WIRE implements LineColor {
            SELECTED(Color.RED.getRGB()),
            SAME_SOURCE_DIFFERENT_CHANNEL(ChatFormatting.DARK_GRAY.getColor());
            private final int color;
            WIRE(int c) { this.color = c; }
            
