package meridian.autominer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import meridian.api.module.ModuleContext;
import meridian.api.module.ProxyModule;
import meridian.api.settings.SettingBinding;
import meridian.api.settings.SettingsSpec;
import meridian.core.api.BlockBox;
import meridian.core.api.BuilderSelection;
import meridian.core.api.Movement;
import meridian.core.api.Worker;
import meridian.core.api.World;

/**
 * meridian-auto-miner: digs, with the player's own character or a headless one - the box dragged
 * with the game's selection tool (put in the first slot from here), or the blocks of a kind around
 * the player. What to dig is decided here ({@link AutoMiner}); getting at each block and breaking
 * it is core's {@link Worker}. In the proxy's window: the Mine section - what to dig, a shovel for
 * soil, when the drops are picked up, a chest to unload into, and which blocks: the Mine list (empty:
 * every block of the selection) less the Ignore list, ids with {@code *} for any run of characters
 * ({@link BlockFilter}). On the command channel:
 * {@code mine <conn> box <x y z x y z> | selection | blocks [<ids>] [count] | cancel}, and
 * {@code mine <conn> set shovel on|off | pickup none|end|every <n> | unload off|nearest|chest <x y z>
 * | disconnect on|off | cover on|off | mine <ids> | ignore <ids> | through on|off} - {@code disconnect}:
 * out of the server once a job has ended by itself; {@code cover}: a selection's floor covered with
 * rubble as it is dug, so nothing spawns on it; {@code through}: other blocks broken to get at the
 * listed ones (ignored ones never).
 */
public class AutoMinerModule implements ProxyModule {

    private static final String USAGE = "box <x y z x y z> | selection | blocks [<ids,...>] [count, -1 no end] | cancel"
            + " | set shovel on|off | set pickup none|end|every <n>|all | set unload off|nearest|chest <x y z>"
            + " | set disconnect on|off | set cover on|off | set mine <ids,...|-> | set ignore <ids,...|->"
            + " | set through on|off";

    /** When the drops are picked up, as the panel offers it. */
    enum PickUpChoice {
        NONE("Leave them", AutoMiner.PickUp.NONE),
        AT_END("After the clearing", AutoMiner.PickUp.AT_END),
        EVERY("Whenever enough lie about", AutoMiner.PickUp.EVERY),
        ALL("Everything it dropped, wherever it went", AutoMiner.PickUp.ALL);

        private final String label;
        final AutoMiner.PickUp mode;

        PickUpChoice(String label, AutoMiner.PickUp mode) {
            this.label = label;
            this.mode = mode;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    /** Where what was dug goes, as the panel offers it. */
    enum UnloadChoice {
        OFF("Keep it", AutoMiner.Unload.OFF),
        NEAREST("The nearest chest with room", AutoMiner.Unload.NEAREST),
        CHOSEN("The chests by the chosen one", AutoMiner.Unload.CHOSEN);

        private final String label;
        final AutoMiner.Unload mode;

        UnloadChoice(String label, AutoMiner.Unload mode) {
            this.label = label;
            this.mode = mode;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    /** What the Mine button digs. */
    enum MineMode {
        SELECTION("The listed blocks in the selection"),
        BLOCKS("The listed blocks around");

        private final String label;

        MineMode(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    private volatile MineMode mode = MineMode.SELECTION;
    /** Blocks to dig (empty: every block of the selection), and blocks never broken. */
    private volatile List<String> mineList = List.of();
    private volatile List<String> ignoreList = List.of();
    /** Other blocks broken to get at the listed ones. */
    private volatile boolean through = true;
    /** How many blocks of the kind to dig; -1, as long as there are any. */
    private volatile int count = -1;
    private volatile boolean showTarget = true;
    private volatile String note = "";
    private volatile boolean shovel = true;
    private volatile AutoMiner.PickUp pickUp = AutoMiner.PickUp.AT_END;
    private volatile int every = 20;
    private volatile AutoMiner.Unload unload = AutoMiner.Unload.OFF;
    private volatile meridian.core.api.BlockPos chest;
    /** Repair a broken tool with a kit from the hotbar before digging on. */
    private volatile boolean repair;
    /** Dig with a drill from the hotbar where it pays (core weighs it block by block). */
    private volatile boolean drill;
    /** How far chests are looked for: from the body (the nearest), from the chosen chest (by it). */
    private volatile int chestRadius = (int) AutoMiner.CHEST_AROUND;
    /** Leave the server once a job has ended by itself - dug out, nothing to dig, no room left. */
    private volatile boolean disconnect;
    /** Cover a selection's floor with rubble as it is dug: nothing spawns on a covered floor. */
    private volatile boolean cover;
    /** The selection last seen - a setting kept like the others: it outlives the session. */
    private volatile BlockBox kept;
    private final SettingBinding<String> keptSetting = new SettingBinding<>();   // no start value: the saved one stands
    /** The chosen chest, a setting kept like the others; set by the button or the command. */
    private final SettingBinding<String> chestSetting = new SettingBinding<>();
    private volatile AutoMiner miner;

    @Override
    public void onEnable(ModuleContext ctx) {
        adoptOldData(ctx, "meridian-auto-miner");
        Movement movement = ctx.services().require(Movement.class);
        World world = ctx.services().require(World.class);
        Worker worker = ctx.services().require(Worker.class);
        // The selection tool is the game's own, forced into the toolbar - on 0.6 and later only.
        BuilderSelection selection = ctx.services().get(BuilderSelection.class).orElse(null);
        meridian.core.api.Containers containers = ctx.services().get(meridian.core.api.Containers.class).orElse(null);
        AutoMiner miner = new AutoMiner(movement, world, worker,
                ctx.services().get(meridian.core.api.PlayerState.class).orElse(null),
                ctx.services().get(meridian.core.api.EntityTracker.class).orElse(null),
                ctx.services().get(meridian.core.api.DebugRender.class).orElse(null),
                ctx.services().get(meridian.core.api.InteractionControl.class).orElse(null), ctx.offloadExecutor(),
                ctx.getLogger());
        miner.navigator(ctx.services().get(meridian.core.api.Navigator.class).orElse(null)).containers(containers);
        try {
            miner.leaver(Leaver.of(ctx));
        } catch (LinkageError olderCore) {
            // a core with no way to leave the server: "Disconnect after done" says so when it comes to it
        }
        this.miner = miner;
        if (selection != null) {
            selection.onSelection(b -> {
                if (b != null) {
                    keep(BlockBox.of(b.xMin(), b.yMin(), b.zMin(), b.xMax(), b.yMax(), b.zMax()));
                }
            });
        }
        try {
            ctx.registerCommand("mine", USAGE, (args, json) -> command(miner, selection, args));
        } catch (NoSuchMethodError olderProxy) {
            // no command channel there
        }
        SettingsSpec.Builder spec = SettingsSpec.builder();
        if (selection != null) {
            spec.bool("selectionTool", "Selection tool in slot 1", false, on -> selection.forceTools(
                            on ? List.of(BuilderSelection.SELECTION_TOOL) : List.of()))
                    .liveText("Selection", () -> describe(selection.current().orElse(null), kept));
        }
        spec.string("mineKept", "Kept selection (x y z  x y z)", "", v -> kept = box(v), keptSetting);
        spec.enum_("mineMode", "What to mine", MineMode.class, MineMode.SELECTION, v -> mode = v);
        lists(spec, world);
        spec.bool("mineThrough", "Dig other blocks to get at these", through, v -> through = v)
                .int_("mineCount", "How many to dig around (-1: no end)", -1, 100000, count, v -> count = v)
                .bool("mineShovel", "Shovel for dirt, gravel and sand", shovel, v -> shovel = v)
                .bool("mineRepair", "Repair a broken tool with a kit it carries", repair, v -> repair = v)
                .bool("mineCover", "Cover with rubble to prevent spawn", cover, v -> cover = v)
                .bool("mineDrill", "Use the drill (2x2 a swing) where it pays", drill, v -> drill = v)
                .enum_("minePickUp", "Pick up the drops", PickUpChoice.class, PickUpChoice.AT_END,
                        v -> pickUp = v.mode)
                .int_("minePickUpEvery", "... whenever this many lie about", 1, 1000, every, v -> every = v)
                .enum_("mineUnload", "Unload what was dug", UnloadChoice.class, UnloadChoice.OFF, v -> unload = v.mode)
                .int_("mineChestRadius", "... chests within (blocks) of the body / the chosen one", 4, 2048, chestRadius,
                        v -> chestRadius = v)
                .button("Choose the chest I opened last", () -> {
                    meridian.core.api.BlockPos last = containers == null ? null : containers.lastOpened().orElse(null);
                    if (last == null) {
                        note = "No chest opened yet - open the one to unload into in the game.";
                        return;
                    }
                    choose(last);
                    note = "";
                })
                .string("mineChest", "Chest (x y z)", "", v -> chest = pos(v), chestSetting)
                .bool("mineShowTarget", "Outline the block being dug", showTarget, v -> {
                    showTarget = v;
                    miner.showTarget(v);
                })
                .bool("mineDisconnect", "Disconnect after done", disconnect, v -> {
                    disconnect = v;
                    miner.leaveWhenDone(v);
                })
                .button("Mine", () -> mine(miner, selection))
                .button("Stop", () -> {
                    note = "";
                    miner.cancel();
                })
                .liveText("Mining", () -> note.isEmpty() ? miner.status() : note);
        // Kept across restarts, every choice of the panel: saved values come back through the same
        // setters at the start.
        spec.persistent("mineMode", "mineList", "mineIgnore", "mineThrough", "mineCount", "mineShovel", "minePickUp", "minePickUpEvery",
                "mineUnload", "mineShowTarget", "mineRepair", "mineDrill", "mineKept", "mineChest", "mineChestRadius",
                "mineDisconnect", "mineCover");
        if (selection != null) {
            spec.persistent("selectionTool");
        }
        ctx.registerSettings(spec.build());
        ctx.getLogger().info("meridian-auto-miner enabled{}", kept == null ? "" : " - selection kept: " + kept);
    }

    /**
     * The Mine and Ignore lists: a row clicked fills the field, Add and Remove change the list, and
     * the field fills from the item in the hand or the block looked at. A proxy too old for such a
     * list gets a box of lines.
     */
    private void lists(SettingsSpec.Builder spec, World world) {
        try {
            meridian.api.settings.SettingNode.ItemList.Filler hand = new meridian.api.settings.SettingNode.ItemList.Filler(
                    "From hand", () -> world.player().map(meridian.core.api.Player::heldItem).orElse(null));
            meridian.api.settings.SettingNode.ItemList.Filler look = new meridian.api.settings.SettingNode.ItemList.Filler(
                    "Looked at", () -> lookedAt(world));
            spec.itemList("mineList", "Mine (empty: every block of the selection; * for any run of letters)",
                            mineList, v -> mineList = List.copyOf(v), hand, look)
                    .itemList("mineIgnore", "Ignore - never broken", ignoreList, v -> ignoreList = List.copyOf(v),
                            hand, look);
        } catch (LinkageError olderProxy) {
            spec.stringList("mineList", "Mine, one id a line (empty: every block of the selection)", mineList,
                            v -> mineList = List.copyOf(v))
                    .stringList("mineIgnore", "Ignore - never broken, one id a line", ignoreList,
                            v -> ignoreList = List.copyOf(v));
        }
    }

    /** The id of the block the player looks at, its state's part taken off; {@code null} for none. */
    private static String lookedAt(World world) {
        meridian.core.api.Player p = world.player().orElse(null);
        meridian.core.api.BlockPos at = p == null ? null : p.lookedAtBlock().orElse(null);
        if (at == null) {
            return null;
        }
        meridian.core.api.Block b = world.blockAt(at.x(), at.y(), at.z());
        return b == null || b.isAir() ? null : BlockFilter.id(b.type());
    }

    private BlockFilter filter() {
        return new BlockFilter(mineList, ignoreList, through);
    }

    /** How a job goes, as the panel (or the command channel) set it. */
    private AutoMiner.Options options() {
        return new AutoMiner.Options(shovel, pickUp, every, unload, chest, repair, drill, chestRadius, cover);
    }

    /** Mines what the mode says; the Mining line says how it goes. */
    private void mine(AutoMiner miner, BuilderSelection selection) {
        note = "";
        if (unload == AutoMiner.Unload.CHOSEN && chest == null) {
            note = "No chest chosen - open it in the game, then press \"Choose the chest I opened last\".";
            return;
        }
        if (mode == MineMode.BLOCKS) {
            miner.mine(filter(), count, options());
            return;
        }
        BlockBox box = box(selection);
        if (box != null && !box.equals(kept)) {
            keep(box);
        }
        if (box == null) {
            box = kept;                       // the one from before: a new session has none of its own yet
        }
        if (box == null) {
            note = "No selection - tick the selection tool, then drag a box with it in the game.";
            return;
        }
        miner.mine(box, filter(), options());
    }

    private static BlockBox box(BuilderSelection selection) {
        BuilderSelection.Box b = selection == null ? null : selection.current().orElse(null);
        return b == null ? null : BlockBox.of(b.xMin(), b.yMin(), b.zMin(), b.xMax(), b.yMax(), b.zMax());
    }

    private static String describe(BuilderSelection.Box b, BlockBox kept) {
        if (b == null && kept != null) {
            b = new BuilderSelection.Box(kept.xMin(), kept.yMin(), kept.zMin(), kept.xMax(), kept.yMax(), kept.zMax());
            return describe(b, null) + ", kept from before";
        }
        if (b == null) {
            return "None - drag a box with the selection tool.";
        }
        long n = (long) (b.xMax() - b.xMin() + 1) * (b.yMax() - b.yMin() + 1) * (b.zMax() - b.zMin() + 1);
        return b.xMin() + " " + b.yMin() + " " + b.zMin() + " to " + b.xMax() + " " + b.yMax() + " " + b.zMax() + " ("
                + n + " blocks)";
    }

    /** The selection kept: the field at once, the setting (saved with the others) through its binding. */
    private void keep(BlockBox b) {
        kept = b;
        keptSetting.set(b.xMin() + " " + b.yMin() + " " + b.zMin() + "  " + b.xMax() + " " + b.yMax() + " " + b.zMax());
    }

    /** The chest chosen: the field at once, the setting through its binding. */
    private void choose(meridian.core.api.BlockPos p) {
        chest = p;
        chestSetting.set(p.x() + " " + p.y() + " " + p.z());
    }

    /** A kept selection's text: six numbers; {@code null} when it is not one. */
    private static BlockBox box(String text) {
        int[] n = numbers(text, 6);
        return n == null ? null : BlockBox.of(n[0], n[1], n[2], n[3], n[4], n[5]);
    }

    /** A chest's text: three numbers; {@code null} when it is not one. */
    private static meridian.core.api.BlockPos pos(String text) {
        int[] n = numbers(text, 3);
        return n == null ? null : new meridian.core.api.BlockPos(n[0], n[1], n[2]);
    }

    private static int[] numbers(String text, int count) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String[] v = text.trim().split("\s+");
        if (v.length != count) {
            return null;
        }
        try {
            int[] n = new int[count];
            for (int i = 0; i < count; i++) {
                n[i] = Integer.parseInt(v[i]);
            }
            return n;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** {@code set shovel on|off | set pickup none|end|every <n> | set unload off|nearest|chest <x y z>}. */
    private CompletableFuture<?> set(List<String> args) {
        String what = args.size() > 1 ? args.get(1).toLowerCase(Locale.ROOT) : "";
        String value = args.size() > 2 ? args.get(2).toLowerCase(Locale.ROOT) : "";
        switch (what) {
            case "shovel" -> shovel = value.equals("on") || value.equals("true");
            case "repair" -> repair = value.equals("on") || value.equals("true");
            case "drill" -> drill = value.equals("on") || value.equals("true");
            case "cover" -> cover = value.equals("on") || value.equals("true");
            case "through" -> through = value.equals("on") || value.equals("true");
            case "mine" -> mineList = ids(args);
            case "ignore" -> ignoreList = ids(args);
            case "disconnect" -> {
                disconnect = value.equals("on") || value.equals("true");
                miner.leaveWhenDone(disconnect);
            }
            case "pickup" -> {
                pickUp = switch (value) {
                    case "none" -> AutoMiner.PickUp.NONE;
                    case "every" -> AutoMiner.PickUp.EVERY;
                    case "all" -> AutoMiner.PickUp.ALL;
                    default -> AutoMiner.PickUp.AT_END;
                };
                if (pickUp == AutoMiner.PickUp.EVERY && args.size() > 3) {
                    every = Integer.parseInt(args.get(3));
                }
            }
            case "unload" -> {
                unload = switch (value) {
                    case "nearest" -> AutoMiner.Unload.NEAREST;
                    case "chest" -> AutoMiner.Unload.CHOSEN;
                    default -> AutoMiner.Unload.OFF;
                };
                if (unload == AutoMiner.Unload.CHOSEN) {
                    if (args.size() < 6) {
                        throw new IllegalArgumentException(USAGE);
                    }
                    choose(new meridian.core.api.BlockPos(Integer.parseInt(args.get(3)), Integer.parseInt(args.get(4)),
                            Integer.parseInt(args.get(5))));
                }
            }
            default -> throw new IllegalArgumentException(USAGE);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("shovel", shovel);
        out.put("pickup", pickUp.name());
        out.put("every", every);
        out.put("unload", unload.name());
        out.put("chest", chest);
        out.put("disconnect", disconnect);
        out.put("cover", cover);
        out.put("mine", mineList);
        out.put("ignore", ignoreList);
        out.put("through", through);
        return CompletableFuture.completedFuture(out);
    }

    /** The ids after {@code set mine|ignore}, as given (case kept); {@code -} for none. */
    private static List<String> ids(List<String> args) {
        List<String> out = new java.util.ArrayList<>();
        for (int i = 2; i < args.size(); i++) {
            if (!args.get(i).equals("-")) {
                out.addAll(BlockFilter.parse(args.get(i)));
            }
        }
        return List.copyOf(out);
    }

    /** {@code box <x y z x y z> | selection | blocks <name> [count] | cancel | set ...}. */
    private CompletableFuture<?> command(AutoMiner miner, BuilderSelection selection, List<String> args) {
        String how = args.isEmpty() ? "" : args.get(0).toLowerCase(Locale.ROOT);
        if (how.equals("set")) {
            return set(args);
        }
        CompletableFuture<AutoMiner.Result> run = switch (how) {
            case "cancel" -> {
                miner.cancel();
                yield null;
            }
            case "box" -> {
                if (args.size() < 7) {
                    throw new IllegalArgumentException(USAGE);
                }
                int[] v = new int[6];
                for (int i = 0; i < 6; i++) {
                    v[i] = Integer.parseInt(args.get(1 + i));
                }
                yield miner.mine(BlockBox.of(v[0], v[1], v[2], v[3], v[4], v[5]), filter(), options());
            }
            case "selection" -> {
                BlockBox box = box(selection);
                if (box == null) {
                    throw new IllegalStateException("no selection");
                }
                yield miner.mine(box, filter(), options());
            }
            case "blocks" -> {
                // blocks [<ids>] [count]: the ids given, else the Mine list.
                BlockFilter f = filter();
                int n = -1;
                int at = 1;
                if (args.size() > at && !args.get(at).matches("-?\\d+")) {
                    f = new BlockFilter(BlockFilter.parse(args.get(at)), ignoreList, through);
                    at++;
                }
                if (args.size() > at) {
                    n = Integer.parseInt(args.get(at));
                }
                yield miner.mine(f, n, options());
            }
            default -> throw new IllegalArgumentException(USAGE);
        };
        if (run == null) {
            return CompletableFuture.completedFuture(Map.of("cancelled", true));
        }
        return run.thenApply(AutoMinerModule::result);
    }

    private static Map<String, Object> result(AutoMiner.Result r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", r.status().name());
        out.put("broken", r.broken());
        out.put("dug", r.dug());
        out.put("skipped", r.skipped());
        out.put("picked", r.picked());
        out.put("left", r.left());
        out.put("unloaded", r.unloaded());
        out.put("covered", r.covered());
        out.put("bare", r.bare());
        return out;
    }

    /**
     * The module was named "meridian-auto-miner" before it took the family's name ("Meridian Auto Miner"); the proxy keeps a module's
     * data under its name, so the old folder's files (the panel's settings and all) move over once.
     * A file already in the new folder is kept.
     */
    static void adoptOldData(ModuleContext ctx, String oldName) {
        try {
            java.nio.file.Path now = ctx.getDataDir();
            java.nio.file.Path oldDir = now.getParent().getParent().resolve(oldName);
            java.nio.file.Path old = oldDir.resolve("data");
            if (!java.nio.file.Files.isDirectory(old)) {
                return;
            }
            int moved = 0;
            try (var files = java.nio.file.Files.list(old)) {
                for (java.nio.file.Path f : files.toList()) {
                    java.nio.file.Path to = now.resolve(f.getFileName());
                    if (!java.nio.file.Files.exists(to)) {
                        java.nio.file.Files.move(f, to);
                        moved++;
                    }
                }
            }
            try { java.nio.file.Files.delete(old); java.nio.file.Files.delete(oldDir); } catch (java.io.IOException notEmpty) { }
            if (moved > 0) {
                org.slf4j.LoggerFactory.getLogger("meridian-auto-miner").info("auto-miner: {} file(s) moved over from the old folder {}", moved, oldDir);
            }
        } catch (java.io.IOException | RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger("meridian-auto-miner").warn("auto-miner: the old folder's data could not be moved over: {}", e.toString());
        }
    }
}
