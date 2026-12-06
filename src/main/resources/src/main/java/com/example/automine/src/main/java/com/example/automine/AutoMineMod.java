package com.example.automine;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

public class AutoMineMod implements ClientModInitializer {

    private enum Mode { NONE, MINE, GOTO, FOLLOW, TUNNEL, SELCLEAR, SELFILL, FARM, BUILD }

    private static final int SCAN_RADIUS = 24;
    private static final double REACH = 4.5;

    private Mode mode = Mode.NONE;
    private boolean paused = false;
    private final Set<Block> targets = new HashSet<>();
    private BlockPos current;
    private BlockPos gotoPos;
    private BlockPos goalPos;
    private String followName;
    private int tdx, tdz, tunnelLeft;
    private BlockPos lastTunnelPos;
    private final Map<String, BlockPos> waypoints = new TreeMap<>();
    private int ticks = 0;
    private int stuck = 0;
    private BlockPos sel1, sel2;
    private BlockPos fillTarget, farmCurrent, pendingReplant;

    private static final class BEntry {
        final BlockPos pos; final Block block;
        BEntry(BlockPos pos, Block block) { this.pos = pos; this.block = block; }
    }
    private final List<BEntry> buildList = new ArrayList<>();
    private BEntry buildTarget;
    private final Set<String> missing = new HashSet<>();
    private boolean skippedPlayer;

    @Override
    public void onInitializeClient() {
        ClientSendMessageEvents.ALLOW_CHAT.register(this::onChat);
        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
    }

    // ---------------------------------------------------------------- chat

    private void msg(Minecraft mc, String text) {
        if (mc.player != null) mc.player.displayClientMessage(Component.literal("[AutoMine] " + text), false);
    }

    private boolean onChat(String message) {
        if (!message.startsWith("#")) return true;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return true;
        String[] a = message.substring(1).trim().split("\\s+");
        String cmd = a[0].toLowerCase();
        LocalPlayer p = mc.player;

        switch (cmd) {
            case "help" -> help(mc);

            case "mine" -> {
                if (a.length < 2) { msg(mc, "Kullanim: #mine diamond_ore [baska_blok ...]"); return false; }
                Set<Block> found = new HashSet<>();
                for (int i = 1; i < a.length; i++) {
                    Block b = findBlock(a[i]);
                    if (b == null) { msg(mc, "Boyle bir blok yok: " + a[i]); return false; }
                    found.add(b);
                }
                stopQuiet(mc);
                targets.clear(); targets.addAll(found);
                current = null; stuck = 0; mode = Mode.MINE;
                msg(mc, "Araniyor: " + String.join(", ", java.util.Arrays.copyOfRange(a, 1, a.length)));
            }

            case "goto" -> {
                BlockPos dest = null;
                try {
                    if (a.length == 4) {
                        dest = new BlockPos(Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]));
                    } else if (a.length == 3) {
                        dest = new BlockPos(Integer.parseInt(a[1]), p.blockPosition().getY(), Integer.parseInt(a[2]));
                    } else if (a.length == 2) {
                        Block b = findBlock(a[1]);
                        if (b == null) { msg(mc, "Boyle bir blok yok: " + a[1]); return false; }
                        Set<Block> one = new HashSet<>(); one.add(b);
                        dest = findNearest(mc, one);
                        if (dest == null) { msg(mc, "Yakinda " + a[1] + " yok."); return false; }
                    } else if (goalPos != null) {
                        dest = goalPos;
                    } else {
                        msg(mc, "Kullanim: #goto x y z | #goto x z | #goto blok_adi"); return false;
                    }
                } catch (NumberFormatException e) { msg(mc, "Koordinatlar sayi olmali."); return false; }
                startGoto(mc, dest);
            }

            case "goal" -> {
                if (a.length == 1) { goalPos = p.blockPosition(); msg(mc, "Hedef bulundugun yer: " + fmt(goalPos)); }
                else if (a[1].equalsIgnoreCase("clear")) { goalPos = null; msg(mc, "Hedef silindi."); }
                else {
                    try {
                        if (a.length >= 4) goalPos = new BlockPos(Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]));
                        else if (a.length == 3) goalPos = new BlockPos(Integer.parseInt(a[1]), p.blockPosition().getY(), Integer.parseInt(a[2]));
                        else { msg(mc, "Kullanim: #goal x y z"); return false; }
                        msg(mc, "Hedef: " + fmt(goalPos) + " (#path ile git)");
                    } catch (NumberFormatException e) { msg(mc, "Koordinatlar sayi olmali."); }
                }
            }

            case "path" -> {
                if (goalPos == null) { msg(mc, "Once #goal ile hedef koy."); return false; }
                startGoto(mc, goalPos);
            }

            case "thisway" -> {
                int n = 10;
                try { if (a.length > 1) n = Integer.parseInt(a[1]); } catch (NumberFormatException e) { msg(mc, "Sayi gir: #thisway 50"); return false; }
                Direction d = p.getDirection();
                goalPos = p.blockPosition().offset(d.getStepX() * n, 0, d.getStepZ() * n);
                startGoto(mc, goalPos);
            }

            case "follow" -> {
                if (a.length < 2) { msg(mc, "Kullanim: #follow oyuncu_adi"); return false; }
                stopQuiet(mc);
                followName = a[1]; mode = Mode.FOLLOW; stuck = 0;
                msg(mc, a[1] + " takip ediliyor.");
            }

            case "tunnel", "explore" -> {
                stopQuiet(mc);
                Direction d = p.getDirection();
                tdx = d.getStepX(); tdz = d.getStepZ();
                tunnelLeft = -1;
                if (cmd.equals("tunnel") && a.length > 1) {
                    try { tunnelLeft = Integer.parseInt(a[1]); } catch (NumberFormatException e) { msg(mc, "Sayi gir: #tunnel 30"); return false; }
                }
                lastTunnelPos = null; stuck = 0; mode = Mode.TUNNEL;
                msg(mc, "Tunel basladi (baktigin yone), #stop ile durdur.");
            }

            case "sel", "selection" -> selCmd(mc, a);

            case "build" -> { if (a.length == 1) startFill(mc); else startBuild(mc, a); }

            case "schem", "schematic" -> schemCmd(mc);

            case "farm" -> {
                stopQuiet(mc);
                farmCurrent = null; pendingReplant = null; stuck = 0; mode = Mode.FARM;
                msg(mc, "Ciftlik basladi: olgun urunler kirilir, elindeki tohumla yeniden ekilir.");
            }

            case "wp" -> waypointCmd(mc, a);

            case "pause" -> { paused = true; releaseKeys(mc); if (mc.gameMode != null) mc.gameMode.stopDestroyBlock(); msg(mc, "Duraklatildi."); }
            case "resume" -> { paused = false; msg(mc, "Devam."); }

            case "status", "proc" -> msg(mc, "Mod: " + mode + (paused ? " (duraklatildi)" : "")
                    + (goalPos != null ? " | hedef: " + fmt(goalPos) : ""));

            case "stop", "cancel" -> { stop(mc); msg(mc, "Durduruldu."); }

            default -> msg(mc, "Bilinmeyen komut. #help yaz.");
        }
        return false; // mesaj sunucuya gitmesin
    }

    private void help(Minecraft mc) {
        msg(mc, "#mine <blok> [blok...]  - blok kir");
        msg(mc, "#goto x y z | x z | <blok>  - git");
        msg(mc, "#goal [x y z|clear], #path  - hedef koy / git");
        msg(mc, "#thisway <n>  - baktigin yone n blok");
        msg(mc, "#follow <oyuncu>  - takip et");
        msg(mc, "#tunnel [n], #explore  - bakilan yone kaz");
        msg(mc, "#sel pos1|pos2|clear|cleararea|fill|info  - secim alani");
        msg(mc, "#build  - secimi elindeki blokla doldur");
        msg(mc, "#build <dosya> [x y z]  - .litematic insa et");
        msg(mc, "#schem  - schematics klasorundeki dosyalari listele");
        msg(mc, "#farm  - olgun urunleri kir ve yeniden ek");
        msg(mc, "#wp save|goto|list|delete <ad>  - nokta");
        msg(mc, "#pause, #resume, #status, #stop (#cancel)");
    }

    private void selCmd(Minecraft mc, String[] a) {
        String sub = a.length > 1 ? a[1].toLowerCase() : "info";
        switch (sub) {
            case "pos1", "1" -> { sel1 = mc.player.blockPosition(); msg(mc, "pos1: " + fmt(sel1)); }
            case "pos2", "2" -> { sel2 = mc.player.blockPosition(); msg(mc, "pos2: " + fmt(sel2)); }
            case "clear" -> { sel1 = null; sel2 = null; msg(mc, "Secim silindi."); }
            case "info" -> msg(mc, sel1 == null || sel2 == null ? "Secim yok. #sel pos1 ve #sel pos2 kullan."
                    : "Secim: " + fmt(sel1) + " -> " + fmt(sel2) + " (" + volume() + " blok)");
            case "cleararea" -> {
                if (!selReady(mc)) return;
                stopQuiet(mc); current = null; stuck = 0; mode = Mode.SELCLEAR;
                msg(mc, "Alan temizleniyor (ustten asagi).");
            }
            case "fill" -> startFill(mc);
            default -> msg(mc, "Kullanim: #sel pos1|pos2|clear|cleararea|fill|info");
        }
    }

    private long volume() {
        return (long) (Math.abs(sel1.getX() - sel2.getX()) + 1)
                * (Math.abs(sel1.getY() - sel2.getY()) + 1)
                * (Math.abs(sel1.getZ() - sel2.getZ()) + 1);
    }

    private boolean selReady(Minecraft mc) {
        if (sel1 == null || sel2 == null) { msg(mc, "Once #sel pos1 ve #sel pos2 ile alan sec."); return false; }
        if (volume() > 200000) { msg(mc, "Alan cok buyuk (en fazla 200000 blok)."); return false; }
        return true;
    }

    private void startFill(Minecraft mc) {
        if (!selReady(mc)) return;
        if (!(mc.player.getMainHandItem().getItem() instanceof BlockItem)) {
            msg(mc, "Elinde blok tut (doldurmak icin kullanilir).");
            return;
        }
        stopQuiet(mc); fillTarget = null; stuck = 0; mode = Mode.SELFILL;
        msg(mc, "Alan dolduruluyor (alttan uste). Elindeki blok bitince durur.");
    }

    private void waypointCmd(Minecraft mc, String[] a) {
        if (a.length < 2) { msg(mc, "Kullanim: #wp save|goto|list|delete <ad>"); return; }
        String sub = a[1].toLowerCase();
        if (sub.equals("list")) {
            if (waypoints.isEmpty()) { msg(mc, "Kayitli nokta yok."); return; }
            for (Map.Entry<String, BlockPos> e : waypoints.entrySet()) msg(mc, e.getKey() + ": " + fmt(e.getValue()));
            return;
        }
        if (a.length < 3) { msg(mc, "Bir ad yaz: #wp " + sub + " <ad>"); return; }
        String name = a[2].toLowerCase();
        switch (sub) {
            case "save" -> { waypoints.put(name, mc.player.blockPosition()); msg(mc, name + " kaydedildi: " + fmt(mc.player.blockPosition())); }
            case "goto" -> {
                BlockPos pos = waypoints.get(name);
                if (pos == null) msg(mc, "Boyle nokta yok: " + name); else startGoto(mc, pos);
            }
            case "delete" -> { waypoints.remove(name); msg(mc, name + " silindi."); }
            default -> msg(mc, "Kullanim: #wp save|goto|list|delete <ad>");
        }
    }

    private String fmt(BlockPos p) { return p.getX() + " " + p.getY() + " " + p.getZ(); }

    private void startGoto(Minecraft mc, BlockPos dest) {
        stopQuiet(mc);
        gotoPos = dest; mode = Mode.GOTO; stuck = 0;
        msg(mc, "Gidiliyor: " + fmt(dest));
    }

    // ------------------------------------------------------------- helpers

    private Block findBlock(String name) {
        String n = name.toLowerCase().replace("minecraft:", "");
        for (Block b : BuiltInRegistries.BLOCK) {
            if (BuiltInRegistries.BLOCK.getKey(b).getPath().equals(n)) return b;
        }
        return null;
    }

    private void stopQuiet(Minecraft mc) {
        mode = Mode.NONE; current = null; paused = false;
        releaseKeys(mc);
        if (mc.gameMode != null) mc.gameMode.stopDestroyBlock();
    }

    private void stop(Minecraft mc) { stopQuiet(mc); }

    private void releaseKeys(Minecraft mc) {
        mc.options.keyUp.setDown(false);
        mc.options.keyJump.setDown(false);
    }

    private BlockPos findNearest(Minecraft mc, Set<Block> set) {
        LocalPlayer p = mc.player;
        BlockPos origin = p.blockPosition();
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.betweenClosed(
                origin.offset(-SCAN_RADIUS, -SCAN_RADIUS, -SCAN_RADIUS),
                origin.offset(SCAN_RADIUS, SCAN_RADIUS, SCAN_RADIUS))) {
            if (!set.contains(mc.level.getBlockState(pos).getBlock())) continue;
            double d = pos.distSqr(origin);
            if (d < bestD) { bestD = d; best = pos.immutable(); }
        }
        return best;
    }

    private boolean solid(Minecraft mc, BlockPos pos) {
        BlockState s = mc.level.getBlockState(pos);
        return !s.getCollisionShape(mc.level, pos).isEmpty();
    }

    private void lookAt(LocalPlayer p, Vec3 t) {
        Vec3 eye = p.getEyePosition();
        double dx = t.x - eye.x, dy = t.y - eye.y, dz = t.z - eye.z;
        double h = Math.sqrt(dx * dx + dz * dz);
        p.setYRot((float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0));
        p.setXRot((float) -Math.toDegrees(Math.atan2(dy, h)));
    }

    private void digAt(Minecraft mc, BlockPos pos) {
        BlockState s = mc.level.getBlockState(pos);
        if (s.getDestroySpeed(mc.level, pos) < 0) {
            msg(mc, "Kirilamaz blok (bedrock?), durduruldu.");
            stop(mc);
            return;
        }
        mc.gameMode.continueDestroyBlock(pos, Direction.UP);
    }

    // ---------------------------------------------------------------- tick

    private void onTick(Minecraft mc) {
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null || mc.gameMode == null) { mode = Mode.NONE; return; }
        if (mode == Mode.NONE || paused) return;
        ticks++;
        releaseKeys(mc);

        switch (mode) {
            case MINE -> tickMine(mc, p);
            case GOTO -> tickGoto(mc, p);
            case FOLLOW -> tickFollow(mc, p);
            case TUNNEL -> tickTunnel(mc, p);
            case SELCLEAR -> tickSelClear(mc, p);
            case SELFILL -> tickSelFill(mc, p);
            case FARM -> tickFarm(mc, p);
            case BUILD -> tickBuild(mc, p);
            default -> { }
        }
    }

    private void tickMine(Minecraft mc, LocalPlayer p) {
        if (current == null || !targets.contains(mc.level.getBlockState(current).getBlock()) || ticks % 40 == 0) {
            current = findNearest(mc, targets);
        }
        if (current == null) { msg(mc, "Yakinda blok kalmadi."); stop(mc); return; }
        Vec3 c = Vec3.atCenterOf(current);
        if (p.getEyePosition().distanceTo(c) <= REACH) {
            lookAt(p, c);
            mc.gameMode.continueDestroyBlock(current, Direction.UP);
            return;
        }
        walkTo(mc, p, c, true);
    }

    private void tickGoto(Minecraft mc, LocalPlayer p) {
        Vec3 c = Vec3.atCenterOf(gotoPos);
        if (Math.hypot(p.getX() - c.x, p.getZ() - c.z) < 1.5 && Math.abs(p.getY() - gotoPos.getY()) < 3) {
            msg(mc, "Vardim.");
            stop(mc);
            return;
        }
        walkTo(mc, p, c, true);
    }

    private void tickFollow(Minecraft mc, LocalPlayer p) {
        Player target = null;
        for (Player pl : mc.level.players()) {
            if (pl != p && pl.getName().getString().equalsIgnoreCase(followName)) { target = pl; break; }
        }
        if (target == null) { msg(mc, followName + " bulunamadi (yakinda degil)."); stop(mc); return; }
        Vec3 c = new Vec3(target.getX(), target.getY(), target.getZ());
        if (Math.hypot(p.getX() - c.x, p.getZ() - c.z) > 3.0) walkTo(mc, p, c, true);
        else lookAt(p, c.add(0, 1.6, 0));
    }

    private void tickTunnel(Minecraft mc, LocalPlayer p) {
        BlockPos base = p.blockPosition();
        if (!base.equals(lastTunnelPos)) {
            if (lastTunnelPos != null && tunnelLeft > 0) tunnelLeft--;
            lastTunnelPos = base;
        }
        if (tunnelLeft == 0) { msg(mc, "Tunel bitti."); stop(mc); return; }
        BlockPos feet = base.offset(tdx, 0, tdz);
        BlockPos head = feet.above();
        if (solid(mc, head)) { lookAt(p, Vec3.atCenterOf(head)); digAt(mc, head); return; }
        if (solid(mc, feet)) { lookAt(p, Vec3.atCenterOf(feet)); digAt(mc, feet); return; }
        mc.gameMode.stopDestroyBlock();
        lookAt(p, new Vec3(p.getX() + tdx * 5, p.getEyePosition().y, p.getZ() + tdz * 5));
        mc.options.keyUp.setDown(true);
    }

    // ------------------------------------------------------ litematic

    private Path schemDir() {
        return FabricLoader.getInstance().getGameDir().resolve("schematics");
    }

    private void schemCmd(Minecraft mc) {
        Path dir = schemDir();
        msg(mc, "Klasor: " + dir);
        try {
            if (!Files.isDirectory(dir)) { Files.createDirectories(dir); msg(mc, "Klasor bos, .litematic dosyalarini buraya at."); return; }
            int n = 0;
            try (var s = Files.list(dir)) {
                for (Path f : (Iterable<Path>) s::iterator) {
                    String nm = f.getFileName().toString();
                    if (nm.toLowerCase().endsWith(".litematic")) { msg(mc, nm); n++; }
                }
            }
            if (n == 0) msg(mc, "Hic .litematic dosyasi yok.");
        } catch (Exception e) { msg(mc, "Klasor okunamadi: " + e.getMessage()); }
    }

    private void startBuild(Minecraft mc, String[] a) {
        String name = a[1];
        if (!name.toLowerCase().endsWith(".litematic")) name = name + ".litematic";
        Path file = schemDir().resolve(name);
        if (!Files.isRegularFile(file)) { msg(mc, "Dosya yok: " + file + " (#schem ile bak)"); return; }

        BlockPos origin;
        try {
            if (a.length >= 5) origin = new BlockPos(Integer.parseInt(a[2]), Integer.parseInt(a[3]), Integer.parseInt(a[4]));
            else {
                Direction d = mc.player.getDirection();
                origin = mc.player.blockPosition().offset(d.getStepX() * 2, 0, d.getStepZ() * 2);
            }
        } catch (NumberFormatException e) { msg(mc, "Koordinatlar sayi olmali."); return; }

        List<Litematic.Entry> entries;
        try { entries = Litematic.load(file); }
        catch (Exception e) { msg(mc, "Dosya okunamadi: " + e.getMessage()); return; }
        if (entries.size() > 100000) { msg(mc, "Cok buyuk (" + entries.size() + " blok, en fazla 100000)."); return; }

        buildList.clear();
        int unknown = 0;
        fo
