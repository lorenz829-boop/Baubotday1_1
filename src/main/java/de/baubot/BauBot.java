package de.baubot;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.util.HashSet;
import java.util.Set;

public class BauBot implements ClientModInitializer {
    private KeyMapping chestKey, startKey;
    private BlockPos chest;
    private boolean running;
    private int cooldown, chestWait, stuckTicks;
    private boolean fetching;
    private Vec3 lastPos = Vec3.ZERO;
    private final Set<Item> needed = new HashSet<>();

    @Override
    public void onInitializeClient() {
        chestKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "BauBot: Truhe markieren", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_H, KeyMapping.Category.MISC));
        startKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "BauBot: Start/Stopp", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_J, KeyMapping.Category.MISC));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    private void tick(Minecraft mc) {
        if (mc.player == null || mc.level == null) {
            running = false;
            chest = null;
            return;
        }
        while (chestKey.consumeClick()) markChest(mc);
        while (startKey.consumeClick()) {
            if (running) stop(mc, "Gestoppt");
            else if (chest == null) say(mc, "Erst eine Truhe anschauen und H drücken");
            else {
                running = true;
                fetching = false;
                stuckTicks = 0;
                chestWait = 0;
                say(mc, "BauBot gestartet");
            }
        }
        if (!running) return;
        release(mc);

        boolean chestOpen = mc.player.containerMenu instanceof ChestMenu;
        if (!mc.mouseHandler.isMouseGrabbed() && !(fetching && chestOpen)) return; // Pause bei offenem Menü
        if (cooldown > 0) { cooldown--; return; }

        if (fetching) fetch(mc);
        else build(mc);
    }

    private void markChest(Minecraft mc) {
        if (mc.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK) {
            chest = hit.getBlockPos();
            say(mc, "Truhe markiert");
        }
    }

    /** Liest die Vorschau-Welt von Litematica. */
    private BlockGetter schematic() {
        try {
            Object world = Class.forName("fi.dy.masa.litematica.world.SchematicWorldHandler")
                    .getMethod("getSchematicWorld").invoke(null);
            return world instanceof BlockGetter view ? view : null;
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private void build(Minecraft mc) {
        LocalPlayer player = mc.player;
        BlockGetter plan = schematic();
        if (plan == null) { stop(mc, "Keine Litematica-Schematic gefunden"); return; }

        BlockPos feet = player.blockPosition();
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        needed.clear();
        int layer = Integer.MAX_VALUE;

        for (BlockPos p : BlockPos.betweenClosed(feet.offset(-24, -5, -24), feet.offset(24, 5, 24))) {
            BlockState want = plan.getBlockState(p);
            if (want.isAir() || !mc.level.getBlockState(p).canBeReplaced()) continue;
            boolean spike = want.hasProperty(BlockStateProperties.VERTICAL_DIRECTION);
            // Nur Spikes und ganze Blöcke ohne Drehrichtung
            if (!spike && (want.hasProperty(BlockStateProperties.FACING)
                    || !Block.isShapeFullBlock(want.getCollisionShape(plan, p)))) continue;
            if (support(mc, p, want) == null) continue;
            // Hängende Spikes gehen nur von unten
            if (spike && want.getValue(BlockStateProperties.VERTICAL_DIRECTION) == Direction.DOWN
                    && player.getEyeY() >= p.getY() + 1) continue;
            // Strikt Schicht für Schicht: erst die unterste offene Schicht fertig bauen
            if (p.getY() > layer) continue;
            if (p.getY() < layer) {
                layer = p.getY();
                needed.clear();
                best = null;
                bestScore = Double.MAX_VALUE;
            }
            Item item = want.getBlock().asItem();
            needed.add(item);
            if (find(player.getInventory(), item) < 0) continue;
            // in der Schicht der nächste Block zuerst
            // Spikes von hinten nach vorne (weg von der Truhe zuerst), damit sie nicht den Weg versperren
            double score = spike ? -p.distSqr(chest) : p.distSqr(feet);
            if (score < bestScore) { bestScore = score; best = p.immutable(); }
        }

        if (needed.isEmpty()) { stop(mc, "Fertig (oder Rest nicht erreichbar)"); return; }
        if (best == null) { fetching = true; chestWait = 0; return; }

        // Steht der Spieler im Weg? Dann wegtreten.
        if (new AABB(best).intersects(player.getBoundingBox())) {
            Vec3 away = player.getEyePosition().subtract(Vec3.atCenterOf(best));
            double dx = Math.abs(away.x) + Math.abs(away.z) < 0.1 ? 1 : away.x;
            walk(mc, new Vec3(player.getX() + dx * 3, player.getY(), player.getZ() + away.z * 3));
            return;
        }
        if (player.getEyePosition().distanceTo(Vec3.atCenterOf(best)) > 4.2) {
            walk(mc, Vec3.atCenterOf(best));
            return;
        }
        stuckTicks = 0;
        BlockState want = plan.getBlockState(best);
        place(mc, best, want, find(player.getInventory(), want.getBlock().asItem()));
    }

    private Direction support(Minecraft mc, BlockPos pos, BlockState want) {
        if (want.hasProperty(BlockStateProperties.VERTICAL_DIRECTION)) {
            // Hängender Spike braucht den Block darüber, stehender den darunter
            Direction d = want.getValue(BlockStateProperties.VERTICAL_DIRECTION).getOpposite();
            return mc.level.getBlockState(pos.relative(d)).canBeReplaced() ? null : d;
        }
        for (Direction d : Direction.values()) {
            BlockState s = mc.level.getBlockState(pos.relative(d));
            // Nicht an Truhen & Co. klicken, die würden sich öffnen
            if (!s.canBeReplaced() && !s.hasBlockEntity()) return d;
        }
        return null;
    }

    private int find(Inventory inv, Item item) {
        for (int i = 0; i < 36; i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty() && stack.is(item)) return i;
        }
        return -1;
    }

    private void place(Minecraft mc, BlockPos pos, BlockState want, int slot) {
        Inventory inv = mc.player.getInventory();
        if (slot < 9) {
            inv.setSelectedSlot(slot);
        } else {
            mc.gameMode.handleContainerInput(mc.player.inventoryMenu.containerId, slot,
                    inv.getSelectedSlot(), ContainerInput.SWAP, mc.player);
            cooldown = 3;
            return;
        }
        Direction d = support(mc, pos, want);
        Vec3 point = Vec3.atCenterOf(pos).add(d.getStepX() * 0.5, d.getStepY() * 0.5, d.getStepZ() * 0.5);
        look(mc.player, point);
        mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND,
                new BlockHitResult(point, d.getOpposite(), pos.relative(d), false));
        mc.player.swing(InteractionHand.MAIN_HAND);
        cooldown = 4;
    }

    private void fetch(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (player.containerMenu instanceof ChestMenu handler) {
            int size = handler.getRowCount() * 9;
            if (player.getInventory().getFreeSlot() >= 0) {
                for (int i = 0; i < size; i++) {
                    ItemStack stack = handler.getSlot(i).getItem();
                    if (!stack.isEmpty() && needed.contains(stack.getItem())) {
                        mc.gameMode.handleContainerInput(handler.containerId, i, 0, ContainerInput.QUICK_MOVE, player);
                        cooldown = 3;
                        return;
                    }
                }
            }
            player.closeContainer();
            fetching = false;
            cooldown = 10;
            if (needed.stream().noneMatch(it -> find(player.getInventory(), it) >= 0)) {
                Item missing = needed.iterator().next();
                stop(mc, "Material fehlt (oder Inventar voll): " + new ItemStack(missing).getHoverName().getString());
            }
            return;
        }
        Vec3 target = Vec3.atCenterOf(chest);
        if (player.getEyePosition().distanceTo(target) > 3.5) {
            chestWait = 0;
            walk(mc, target);
            return;
        }
        if (++chestWait > 5) { stop(mc, "Truhe lässt sich nicht öffnen"); return; }
        look(player, target);
        mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND,
                new BlockHitResult(target, Direction.UP, chest, false));
        cooldown = 15;
    }

    /** Läuft geradeaus zum Ziel und springt bei Hindernissen. */
    private void walk(Minecraft mc, Vec3 target) {
        LocalPlayer player = mc.player;
        look(player, new Vec3(target.x, player.getEyeY(), target.z));
        mc.options.keyUp.setDown(true);
        mc.options.keyJump.setDown(player.horizontalCollision);
        Vec3 now = new Vec3(player.getX(), 0, player.getZ());
        if (++stuckTicks % 60 == 0) {
            if (now.distanceTo(lastPos) < 1) stop(mc, "Ich hänge fest");
            lastPos = now;
        }
    }

    private void look(LocalPlayer player, Vec3 target) {
        Vec3 d = target.subtract(player.getEyePosition());
        player.setYRot((float) Math.toDegrees(Math.atan2(-d.x, d.z)));
        player.setXRot((float) -Math.toDegrees(Math.atan2(d.y, Math.hypot(d.x, d.z))));
    }

    private void release(Minecraft mc) {
        mc.options.keyUp.setDown(false);
        mc.options.keyJump.setDown(false);
    }

    private void stop(Minecraft mc, String reason) {
        running = false;
        fetching = false;
        release(mc);
        say(mc, reason);
    }

    private void say(Minecraft mc, String msg) {
        mc.player.sendSystemMessage(Component.literal(msg));
    }
}
