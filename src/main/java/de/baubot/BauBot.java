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
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.util.*;

public class BauBot implements ClientModInitializer {
    private static final Item HELPER = Items.DIRT;
    private static final Item FOOD = Items.COOKED_PORKCHOP;

    private KeyMapping chestKey, startKey;
    private final List<BlockPos> chests = new ArrayList<>();
    private final Set<BlockPos> triedChests = new HashSet<>();
    private final Deque<BlockPos> scaffold = new ArrayDeque<>();
    /** Item -> wie viele noch gebraucht werden */
    private final Map<Item, Integer> needed = new HashMap<>();
    private boolean running, fetching, eating, breaking;
    private int cooldown, chestWait, stuckTicks;
    private BlockPos openChest, lastFeet, current, jumpFrom;
    private int jumpTicks, stuckCount;
    /** eigene Säule, auf der der Spieler gerade steht */
    private final Deque<BlockPos> tower = new ArrayDeque<>();
    private final Set<BlockPos> avoid = new HashSet<>();

    private record Aim(Direction face, Vec3 point, float yaw, float pitch) {}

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
            chests.clear();
            scaffold.clear();
            tower.clear();
            return;
        }
        while (chestKey.consumeClick()) markChest(mc);
        while (startKey.consumeClick()) {
            if (running) stop(mc, "Gestoppt");
            else if (chests.isEmpty()) say(mc, "Erst eine Truhe anschauen und H drücken");
            else {
                running = true;
                fetching = false;
                stuckTicks = 0;
                triedChests.clear();
                avoid.clear();
                stuckCount = 0;
                jumpFrom = null;
                say(mc, "BauBot gestartet");
            }
        }
        if (!running) return;
        release(mc);
        if (eating) mc.options.keyUse.setDown(true);

        boolean chestOpen = mc.player.containerMenu instanceof ChestMenu;
        if (!mc.mouseHandler.isMouseGrabbed() && !(fetching && chestOpen)) return;
        if (jumpFrom != null) { jump(mc); return; }
        if (cooldown > 0) { cooldown--; return; }
        if (!chestOpen && eat(mc)) return;

        if (fetching) fetch(mc);
        else build(mc);
    }

    private void markChest(Minecraft mc) {
        if (mc.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK) {
            BlockPos pos = hit.getBlockPos();
            if (chests.remove(pos)) say(mc, "Truhe entfernt, noch " + chests.size());
            else {
                chests.add(pos);
                say(mc, "Truhe markiert (" + chests.size() + ")");
            }
        }
    }

    private BlockGetter schematic() {
        try {
            Object world = Class.forName("fi.dy.masa.litematica.world.SchematicWorldHandler")
                    .getMethod("getSchematicWorld").invoke(null);
            return world instanceof BlockGetter view ? view : null;
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    // ---------- Essen ----------

    private boolean eat(Minecraft mc) {
        int food = mc.player.getFoodData().getFoodLevel();
        int slot = find(mc.player.getInventory(), FOOD);
        if (food <= 6 && slot >= 0) eating = true;
        if (food >= 18 || slot < 0) eating = false;
        if (!eating) return false;
        if (!select(mc, slot)) return true;
        mc.player.setXRot(-90); // nach oben schauen
        mc.options.keyUse.setDown(true);
        return true;
    }

    // ---------- Bauen ----------

    private void build(Minecraft mc) {
        LocalPlayer player = mc.player;
        BlockGetter plan = schematic();
        if (plan == null) { stop(mc, "Keine Litematica-Schematic gefunden"); return; }

        BlockPos feet = player.blockPosition();
        List<BlockPos> open = new ArrayList<>(), floating = new ArrayList<>(), water = new ArrayList<>();
        needed.clear();
        for (BlockPos p : BlockPos.betweenClosed(feet.offset(-24, -30, -24), feet.offset(24, 30, 24))) {
            BlockState want = plan.getBlockState(p);
            if (want.isAir()) continue;
            BlockState have = mc.level.getBlockState(p);
            if (want.is(Blocks.WATER)) {
                if (want.getFluidState().isSource() && !have.getFluidState().isSource() && have.canBeReplaced()) water.add(p.immutable());
                continue;
            }
            // Comparator-Modus und Repeater-Verzögerung per Rechtsklick einstellen
            if (have.is(want.getBlock()) && needsClick(have, want)
                    && player.getEyePosition().distanceTo(Vec3.atCenterOf(p)) < 4.3) {
                mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND,
                        new BlockHitResult(Vec3.atCenterOf(p), Direction.UP, p.immutable(), false));
                cooldown = 6;
                return;
            }
            if (!have.canBeReplaced() || !(want.getBlock().asItem() instanceof BlockItem)) continue;
            if (want.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
                    && want.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER) continue;
            if (want.hasProperty(BlockStateProperties.BED_PART)
                    && want.getValue(BlockStateProperties.BED_PART) == BedPart.HEAD) continue;
            if (want.hasProperty(BlockStateProperties.SLAB_TYPE)
                    && want.getValue(BlockStateProperties.SLAB_TYPE) == SlabType.DOUBLE) continue;
            needed.merge(want.getBlock().asItem(), 1, Integer::sum);
            if (support(mc, p, want) != null) open.add(p.immutable());
            else if (!want.hasProperty(BlockStateProperties.VERTICAL_DIRECTION)) floating.add(p.immutable());
        }
        // Wasser erst ganz am Ende
        boolean waterTurn = open.isEmpty() && floating.isEmpty() && !water.isEmpty();
        if (waterTurn) needed.put(Items.WATER_BUCKET, water.size());
        boolean done = needed.isEmpty();
        if (player.getFoodData().getFoodLevel() <= 6 && find(player.getInventory(), FOOD) < 0) needed.put(FOOD, 8);

        if (!scaffold.isEmpty() && !helper(mc, scaffold.peek())) scaffold.pop();
        BlockPos chest = chests.get(0);
        open.sort(Comparator.<BlockPos>comparingInt(BlockPos::getY)
                .thenComparingInt(p -> -Math.abs(p.getX() - chest.getX()))
                .thenComparingInt(p -> p.getZ())
                .thenComparingDouble(p -> p.distSqr(feet)));

        if (!tower.isEmpty()) { onTower(mc, plan, open); return; }

        if (done) {
            if (scaffold.isEmpty()) { stop(mc, "Fertig"); return; }
        }
        Map<BlockPos, BlockPos> paths = explore(mc, feet);
        boolean missing = false;

        for (BlockPos p : open) {
            if (avoid.contains(p)) continue;
            BlockState want = plan.getBlockState(p);
            if (find(player.getInventory(), want.getBlock().asItem()) < 0) { missing = true; continue; }
            BlockPos stand = standFor(paths, p, hanging(want));
            if (stand == null) continue;
            current = p;
            if (!stand.equals(feet)) { follow(mc, paths, stand); return; }
            Aim aim = solve(mc, p, want);
            if (aim == null) { avoid.add(p); continue; }
            place(mc, p, aim, want.getBlock().asItem());
            return;
        }
        if (waterTurn) {
            if (find(player.getInventory(), Items.WATER_BUCKET) < 0) { startFetch(); return; }
            for (BlockPos p : water) {
                if (avoid.contains(p)) continue;
                BlockPos stand = standFor(paths, p, false);
                if (stand == null) continue;
                current = p;
                if (!stand.equals(feet)) { follow(mc, paths, stand); return; }
                if (pourWater(mc, p)) return;
                avoid.add(p);
            }
        }
        if (missing) { startFetch(); return; }

        // Zu hoch: Erdsäule unter dem eigenen Spieler hochbauen
        List<BlockPos> high = new ArrayList<>(open);
        if (done) high.addAll(scaffold);
        for (BlockPos p : high) {
            if (avoid.contains(p) || (!done && standFor(paths, p, false) != null)) continue;
            BlockPos base = towerBase(mc, plan, paths, p);
            if (base == null) continue;
            if (find(player.getInventory(), HELPER) < 0) { needed.put(HELPER, 64); startFetch(); return; }
            current = p;
            if (!base.equals(feet)) { follow(mc, paths, base); return; }
            startJump(mc);
            return;
        }

        // Schwebende Blöcke: Erdsäule darunter
        floating.sort(Comparator.<BlockPos>comparingInt(BlockPos::getY).thenComparingDouble(p -> p.distSqr(feet)));
        for (BlockPos p : floating) {
            BlockPos q = p.below();
            int height = 0;
            while (height < 30 && mc.level.getBlockState(q).canBeReplaced() && plan.getBlockState(q).isAir()) {
                q = q.below();
                height++;
            }
            if (height == 0 || mc.level.getBlockState(q).canBeReplaced()) continue;
            BlockPos next = q.above();
            if (find(player.getInventory(), HELPER) < 0) { needed.put(HELPER, 64); startFetch(); return; }
            BlockPos stand = standFor(paths, next, false);
            if (stand == null) {
                BlockPos base = towerBase(mc, plan, paths, next);
                if (base == null) continue;
                if (!base.equals(feet)) { follow(mc, paths, base); return; }
                startJump(mc);
                return;
            }
            if (!stand.equals(feet)) { follow(mc, paths, stand); return; }
            place(mc, next, new Aim(Direction.DOWN, Vec3.atBottomCenterOf(next), player.getYRot(), 60), HELPER);
            scaffold.push(next);
            return;
        }

        // Alles Erreichbare erledigt: Hilfsblöcke abbauen
        for (BlockPos p : scaffold) {
            BlockPos stand = done ? standFor(paths, p, false) : null;
            if (stand == null) continue;
            if (!stand.equals(feet)) { follow(mc, paths, stand); return; }
            dig(mc, p);
            if (!helper(mc, p)) scaffold.remove(p);
            return;
        }
        if (!avoid.isEmpty() && stuckCount < 10) { avoid.clear(); stuckCount++; return; }
        stop(mc, "Komme an " + (open.size() + floating.size() + water.size() + scaffold.size()) + " Blöcke nicht ran");
    }

    private void onTower(Minecraft mc, BlockGetter plan, List<BlockPos> open) {
        LocalPlayer player = mc.player;
        BlockPos top = tower.peek();
        if (!helper(mc, top)) { tower.pop(); breaking = false; return; }
        Vec3 eye = player.getEyePosition();
        boolean higher = false;
        for (BlockPos p : open) {
            BlockState want = plan.getBlockState(p);
            if (find(player.getInventory(), want.getBlock().asItem()) < 0) continue;
            if (eye.distanceTo(Vec3.atCenterOf(p)) <= 4.3 && !p.equals(player.blockPosition())) {
                Aim aim = solve(mc, p, want);
                if (aim != null) { place(mc, p, aim, want.getBlock().asItem()); return; }
            }
            if (p.getY() > eye.y + 1 && Math.hypot(p.getX() + 0.5 - player.getX(), p.getZ() + 0.5 - player.getZ()) <= 3.5) higher = true;
        }
        for (BlockPos p : scaffold) {
            if (needed.isEmpty() && eye.distanceTo(Vec3.atCenterOf(p)) <= 4.3) {
                dig(mc, p);
                if (!helper(mc, p)) scaffold.remove(p);
                return;
            }
            if (needed.isEmpty() && p.getY() > eye.y) higher = true;
        }
        BlockPos feet = player.blockPosition();
        if (higher && tower.size() < 30 && find(player.getInventory(), HELPER) >= 0
                && free(mc, feet.above(2)) && plan.getBlockState(feet).isAir()) {
            startJump(mc);
            return;
        }
        // wieder runter: den Block unter den Füßen abbauen
        dig(mc, top);
    }

    private BlockPos towerBase(Minecraft mc, BlockGetter plan, Map<BlockPos, BlockPos> paths, BlockPos target) {
        for (BlockPos b : paths.keySet()) {
            double dist = Math.hypot(b.getX() - target.getX(), b.getZ() - target.getZ());
            if (dist < 1 || dist > 3 || target.getY() - b.getY() < 3 || target.getY() - b.getY() > 30) continue;
            boolean clear = true;
            for (int y = b.getY(); y < target.getY(); y++) {
                BlockPos c = new BlockPos(b.getX(), y, b.getZ());
                if (!plan.getBlockState(c).isAir() || !free(mc, c)) { clear = false; break; }
            }
            if (clear) return b;
        }
        return null;
    }

    private void startJump(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (!select(mc, find(player.getInventory(), HELPER)) || !player.onGround()) return;
        BlockPos feet = player.blockPosition();
        double dx = feet.getX() + 0.5 - player.getX(), dz = feet.getZ() + 0.5 - player.getZ();
        if (Math.hypot(dx, dz) > 0.2) { // genau auf den Block stellen
            look(player, new Vec3(feet.getX() + 0.5, player.getEyeY(), feet.getZ() + 0.5));
            mc.options.keyShift.setDown(true);
            mc.options.keyUp.setDown(true);
            return;
        }
        jumpFrom = feet;
        jumpTicks = 0;
    }

    private void jump(Minecraft mc) {
        LocalPlayer player = mc.player;
        player.setXRot(90);
        mc.options.keyJump.setDown(true);
        if (player.getY() >= jumpFrom.getY() + 1.0) {
            place(mc, jumpFrom, new Aim(Direction.DOWN, Vec3.atBottomCenterOf(jumpFrom), player.getYRot(), 90), HELPER);
            tower.push(jumpFrom);
            jumpFrom = null;
            cooldown = 8;
        } else if (++jumpTicks > 20) jumpFrom = null;
    }

    private boolean helper(Minecraft mc, BlockPos p) {
        BlockState s = mc.level.getBlockState(p);
        return s.is(Blocks.DIRT) || s.is(Blocks.GRASS_BLOCK);
    }

    private void dig(Minecraft mc, BlockPos p) {
        look(mc.player, Vec3.atCenterOf(p));
        if (breaking) mc.gameMode.continueDestroyBlock(p, Direction.UP);
        else mc.gameMode.startDestroyBlock(p, Direction.UP);
        breaking = helper(mc, p);
        mc.player.swing(InteractionHand.MAIN_HAND);
    }

    private boolean hanging(BlockState want) {
        return want.hasProperty(BlockStateProperties.VERTICAL_DIRECTION)
                && want.getValue(BlockStateProperties.VERTICAL_DIRECTION) == Direction.DOWN;
    }

    private boolean needsClick(BlockState have, BlockState want) {
        return !same(have, want, BlockStateProperties.MODE_COMPARATOR) || !same(have, want, BlockStateProperties.DELAY);
    }

    private boolean same(BlockState a, BlockState b, Property<?> prop) {
        return !b.hasProperty(prop) || (a.hasProperty(prop) && a.getValue(prop).equals(b.getValue(prop)));
    }

    /** Probiert Blickrichtungen und Seiten durch, bis das Spiel genau die gewünschte Drehung ergibt. */
    private Aim solve(Minecraft mc, BlockPos pos, BlockState want) {
        LocalPlayer player = mc.player;
        BlockItem item = (BlockItem) want.getBlock().asItem();
        float oldYaw = player.getYRot(), oldPitch = player.getXRot();
        Aim result = null;
        search:
        for (Direction d : Direction.values()) {
            BlockPos n = pos.relative(d);
            BlockState neighbor = mc.level.getBlockState(n);
            if (neighbor.canBeReplaced() || neighbor.hasBlockEntity()) continue;
            if (want.hasProperty(BlockStateProperties.VERTICAL_DIRECTION)
                    && d != want.getValue(BlockStateProperties.VERTICAL_DIRECTION).getOpposite()) continue;
            for (float yaw : new float[]{0, 90, 180, -90}) for (float pitch : new float[]{0, 90, -90}) for (double dy : new double[]{-0.25, 0.25}) {
                Vec3 point = Vec3.atCenterOf(pos).add(d.getStepX() * 0.5,
                        d.getStepY() * 0.5 + (d.getStepY() == 0 ? dy : 0), d.getStepZ() * 0.5);
                player.setYRot(yaw);
                player.setXRot(pitch);
                BlockState got = item.getBlock().getStateForPlacement(new BlockPlaceContext(player, InteractionHand.MAIN_HAND,
                        new ItemStack(item), new BlockHitResult(point, d.getOpposite(), n, false)));
                if (got != null && got.is(want.getBlock()) && got.canSurvive(mc.level, pos)
                        && same(got, want, BlockStateProperties.FACING)
                        && same(got, want, BlockStateProperties.HORIZONTAL_FACING)
                        && same(got, want, BlockStateProperties.AXIS)
                        && same(got, want, BlockStateProperties.HALF)
                        && same(got, want, BlockStateProperties.SLAB_TYPE)
                        && same(got, want, BlockStateProperties.ATTACH_FACE)) {
                    result = new Aim(d, point, yaw, pitch);
                    break search;
                }
            }
        }
        player.setYRot(oldYaw);
        player.setXRot(oldPitch);
        return result;
    }

    /** Blickrichtung sofort an den Server schicken. */
    private void turn(LocalPlayer player, float yaw, float pitch) {
        player.setYRot(yaw);
        player.setXRot(pitch);
        player.connection.send(new ServerboundMovePlayerPacket.Rot(yaw, pitch, player.onGround(), player.horizontalCollision));
    }

    private boolean pourWater(Minecraft mc, BlockPos pos) {
        LocalPlayer player = mc.player;
        if (!select(mc, find(player.getInventory(), Items.WATER_BUCKET))) return true;
        for (Direction d : Direction.values()) {
            if (d == Direction.UP || mc.level.getBlockState(pos.relative(d)).canBeReplaced()) continue;
            look(player, Vec3.atCenterOf(pos).add(d.getStepX() * 0.5, d.getStepY() * 0.5, d.getStepZ() * 0.5));
            if (player.pick(4.5, 0, false) instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK
                    && hit.getBlockPos().relative(hit.getDirection()).equals(pos)) {
                turn(player, player.getYRot(), player.getXRot());
                mc.gameMode.useItem(player, InteractionHand.MAIN_HAND);
                cooldown = 8;
                return true;
            }
        }
        return false;
    }

    private Direction support(Minecraft mc, BlockPos pos, BlockState want) {
        if (want.hasProperty(BlockStateProperties.VERTICAL_DIRECTION)) {
            Direction d = want.getValue(BlockStateProperties.VERTICAL_DIRECTION).getOpposite();
            return mc.level.getBlockState(pos.relative(d)).canBeReplaced() ? null : d;
        }
        for (Direction d : Direction.values()) {
            BlockState s = mc.level.getBlockState(pos.relative(d));
            if (!s.canBeReplaced() && !s.hasBlockEntity()) return d;
        }
        return null;
    }

    // ---------- Wegfindung ----------

    private boolean free(Minecraft mc, BlockPos p) {
        BlockState s = mc.level.getBlockState(p);
        return s.getCollisionShape(mc.level, p).isEmpty() && s.getFluidState().isEmpty();
    }

    private boolean standable(Minecraft mc, BlockPos p) {
        return free(mc, p) && free(mc, p.above()) && !free(mc, p.below());
    }

    /** Alle erreichbaren Standplätze, jeweils mit dem Vorgänger auf dem Weg. */
    private Map<BlockPos, BlockPos> explore(Minecraft mc, BlockPos start) {
        Map<BlockPos, BlockPos> from = new LinkedHashMap<>();
        Deque<BlockPos> queue = new ArrayDeque<>();
        from.put(start, start);
        queue.add(start);
        while (!queue.isEmpty() && from.size() < 6000) {
            BlockPos p = queue.poll();
            for (Direction d : Direction.Plane.HORIZONTAL) {
                BlockPos side = p.relative(d);
                for (int dy = 1; dy >= -3; dy--) {
                    BlockPos n = side.above(dy);
                    if (!standable(mc, n)) continue;
                    if (dy == 1 && !free(mc, p.above(2))) continue;
                    if (dy < 0 && !free(mc, side.above())) continue;
                    if (from.putIfAbsent(n, p) == null) queue.add(n);
                    break;
                }
            }
        }
        return from;
    }

    /** Nächster Standplatz, von dem aus man den Block erreicht. */
    private BlockPos standFor(Map<BlockPos, BlockPos> paths, BlockPos target, boolean fromBelow) {
        Vec3 center = Vec3.atCenterOf(target);
        for (BlockPos s : paths.keySet()) {
            Vec3 eye = new Vec3(s.getX() + 0.5, s.getY() + 1.62, s.getZ() + 0.5);
            if (eye.distanceTo(center) > 4.0) continue;
            if (fromBelow && eye.y >= target.getY() + 1) continue;
            // nicht dort stehen, wo der Block hin soll
            if (s.equals(target) || s.above().equals(target)) continue;
            return s;
        }
        return null;
    }

    private void follow(Minecraft mc, Map<BlockPos, BlockPos> paths, BlockPos goal) {
        LocalPlayer player = mc.player;
        BlockPos feet = player.blockPosition();
        BlockPos next = goal;
        while (!paths.get(next).equals(feet) && !paths.get(next).equals(next)) next = paths.get(next);
        Vec3 target = new Vec3(next.getX() + 0.5, player.getEyeY(), next.getZ() + 0.5);
        look(player, target);
        mc.options.keyUp.setDown(true);
        mc.options.keyJump.setDown(next.getY() > feet.getY());
        stuckCheck(mc, feet);
    }

    private void stuckCheck(Minecraft mc, BlockPos feet) {
        if (!feet.equals(lastFeet)) { lastFeet = feet; stuckTicks = 0; }
        else if (++stuckTicks > 60) { // anderes Ziel nehmen statt aufzugeben
            stuckTicks = 0;
            if (current != null) avoid.add(current);
            if (++stuckCount > 30) stop(mc, "Ich hänge fest");
        }
    }

    // ---------- Inventar und Truhen ----------

    private int find(Inventory inv, Item item) {
        for (int i = 0; i < 36; i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty() && stack.is(item)) return i;
        }
        return -1;
    }

    private int count(Inventory inv, Item item) {
        int n = 0;
        for (int i = 0; i < 36; i++) if (inv.getItem(i).is(item)) n += inv.getItem(i).getCount();
        return n;
    }

    /** true, sobald das Item in der Hand ist. */
    private boolean select(Minecraft mc, int slot) {
        Inventory inv = mc.player.getInventory();
        if (slot < 9) {
            inv.setSelectedSlot(slot);
            return true;
        }
        mc.gameMode.handleContainerInput(mc.player.inventoryMenu.containerId, slot,
                inv.getSelectedSlot(), ContainerInput.SWAP, mc.player);
        cooldown = 3;
        return false;
    }

    private void place(Minecraft mc, BlockPos pos, Aim aim, Item item) {
        if (!select(mc, find(mc.player.getInventory(), item))) return;
        turn(mc.player, aim.yaw(), aim.pitch());
        mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND,
                new BlockHitResult(aim.point(), aim.face().getOpposite(), pos.relative(aim.face()), false));
        mc.player.swing(InteractionHand.MAIN_HAND);
        cooldown = 4;
    }

    private void startFetch() {
        fetching = true;
        chestWait = 0;
        openChest = null;
        triedChests.clear();
    }

    private void fetch(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (player.containerMenu instanceof ChestMenu menu) {
            takeItems(mc, menu);
            player.closeContainer();
            if (openChest != null) triedChests.add(openChest);
            openChest = null;
            cooldown = 10;
            // weitersuchen, solange noch eine Sorte ganz fehlt und Truhen übrig sind
            boolean lacking = needed.keySet().stream().anyMatch(it -> count(player.getInventory(), it) == 0);
            if (!lacking || triedChests.size() >= chests.size()) {
                fetching = false;
                if (needed.keySet().stream().noneMatch(it -> count(player.getInventory(), it) > 0)) {
                    Item missing = needed.keySet().iterator().next();
                    stop(mc, "Material fehlt (oder Inventar voll): " + new ItemStack(missing).getHoverName().getString());
                }
            }
            return;
        }
        BlockPos feet = player.blockPosition();
        Map<BlockPos, BlockPos> paths = explore(mc, feet);
        for (BlockPos chest : chests) {
            if (triedChests.contains(chest)) continue;
            BlockPos stand = standFor(paths, chest, false);
            if (stand == null) continue;
            if (!stand.equals(feet)) { chestWait = 0; follow(mc, paths, stand); return; }
            if (++chestWait > 5) { triedChests.add(chest); chestWait = 0; return; }
            openChest = chest;
            Vec3 target = Vec3.atCenterOf(chest);
            look(player, target);
            mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND,
                    new BlockHitResult(target, Direction.UP, chest, false));
            cooldown = 15;
            return;
        }
        stop(mc, "Keine Truhe mehr erreichbar oder Material fehlt");
    }

    /** Nimmt nur so viel, wie gebraucht wird (höchstens ein Stapel pro Sorte). */
    private void takeItems(Minecraft mc, ChestMenu menu) {
        LocalPlayer player = mc.player;
        int size = menu.getRowCount() * 9;
        for (var entry : needed.entrySet()) {
            Item item = entry.getKey();
            int want = Math.min(entry.getValue(), 64) - count(player.getInventory(), item);
            for (int i = 0; i < size && want > 0; i++) {
                ItemStack stack = menu.getSlot(i).getItem();
                if (!stack.is(item)) continue;
                int target = -1;
                for (int j = size; j < size + 36; j++) {
                    ItemStack own = menu.getSlot(j).getItem();
                    if (own.isEmpty() || (own.is(item) && own.getCount() < own.getMaxStackSize())) { target = j; break; }
                }
                if (target < 0) return;
                ItemStack there = menu.getSlot(target).getItem();
                int room = there.isEmpty() ? stack.getMaxStackSize() : there.getMaxStackSize() - there.getCount();
                int n = Math.min(want, Math.min(room, stack.getCount()));
                click(mc, menu, i, 0);                              // Stapel aufnehmen
                for (int k = 0; k < n; k++) click(mc, menu, target, 1); // einzeln ablegen
                click(mc, menu, i, 0);                              // Rest zurück
                want -= n;
            }
        }
    }

    private void click(Minecraft mc, ChestMenu menu, int slot, int button) {
        mc.gameMode.handleContainerInput(menu.containerId, slot, button, ContainerInput.PICKUP, mc.player);
    }

    // ---------- Sonstiges ----------

    private void look(LocalPlayer player, Vec3 target) {
        Vec3 d = target.subtract(player.getEyePosition());
        player.setYRot((float) Math.toDegrees(Math.atan2(-d.x, d.z)));
        player.setXRot((float) -Math.toDegrees(Math.atan2(d.y, Math.hypot(d.x, d.z))));
    }

    private void release(Minecraft mc) {
        mc.options.keyUp.setDown(false);
        mc.options.keyJump.setDown(false);
        mc.options.keyUse.setDown(false);
        mc.options.keyShift.setDown(false);
    }

    private void stop(Minecraft mc, String reason) {
        running = false;
        fetching = false;
        eating = false;
        breaking = false;
        release(mc);
        say(mc, reason);
    }

    private void say(Minecraft mc, String msg) {
        mc.player.sendSystemMessage(Component.literal(msg));
    }
}
