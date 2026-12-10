package meridian.autominer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import meridian.core.api.Block;
import meridian.core.api.BlockBox;
import meridian.core.api.BlockPos;
import meridian.core.api.BlockView;
import meridian.core.api.Movement;
import meridian.core.api.Vec3;
import meridian.core.api.Worker;
import meridian.core.api.World;
import org.slf4j.Logger;

/**
 * What to dig, and in what order: a box out (bands 2 high from the top, a snake of rows, each
 * column top down - see plan), or the blocks of a kind around where
 * it started, nearest first. Each block is core's {@link Worker}'s to get at and break - with a
 * shovel for soil, if asked. The drops around what was broken are picked up as {@link Options}
 * says, and what the job dug is put into a chest when the inventory is full and at the end, if
 * asked. A game's player's body is held for the whole job, so it stays held between blocks; the
 * player taking it back, or a Go or Stop in core's panel, ends the job.
 */
final class AutoMiner {

    /** The most blocks of a kind the search looks at in one go. */
    static final int FIND_LIMIT = 512;
    /** Blocks of a kind are looked for this far round where the body is: about what the game has loaded. */
    static final double SEARCH = 48.0;
    /** The id of the box that outlines the block being dug ({@link meridian.core.api.DebugRender#worldBox}). */
    static final String TARGET_BOX = "meridian-auto-miner:target";
    /**
     * The next block is the one cheapest to go on to: its distance from the eyes, plus this many
     * blocks for each radian the head turns to it - a quarter turn costs as much as 8 blocks, so the
     * one behind a block just broken comes before one beside it nearer by: dug on the way the head
     * looks, not round and round again for each ring.
     */
    static final double PER_RADIAN = 5.0;
    /** Past this far from the eyes the turn of the head weighs less, by the distance. */
    static final double TURN_NEAR = 6.0;
    /** A block beside the one broken last comes this much nearer: a player digs on from where they dug. */
    static final double BESIDE = 1.5;
    /**
     * A box is dug in pieces: a band {@link #BAND} high of a square this wide - the bands from the
     * top, in each the squares as a snake. Only the piece being dug is planned, so a box of any size
     * costs what one piece does.
     */
    static final int SECTION = 32;
    /** How often the body walks towards a piece's cells not loaded yet before they are left. */
    static final int LOAD_TRIES = 2;
    /** A walk towards cells not loaded yet ends this near them: the chunks come in on the way. */
    static final double LOAD_NEAR = 8.0;
    /** How often one block may come back after it was broken - a block that breaks into another. */
    static final int MAX_DIGS_AT = 3;
    /** Drops are looked for this far around what was broken. */
    static final int DROP_AROUND = 4;
    /** An item first seen this near a broken block's middle is that block's drop. */
    static final double DROP_FROM = 1.5;
    /** The longest the last block's drop is waited for before the drops are picked up. */
    static final long SETTLE_MS = 800;
    /** A chest to unload into is looked for this far from the body. */
    static final double CHEST_AROUND = 32;
    /** Every chest within the radius is looked at, nearest first - no count to stop at. */
    static final int CHESTS_TRIED = Integer.MAX_VALUE;
    /** The player's own sections what the job dug can be in, by the names core keeps them under. */
    static final java.util.Set<String> CARRIED = java.util.Set.of("Hotbar", "Storage", "Backpack");

    /** When the drops are picked up. */
    enum PickUp {
        /** Never: they stay where they fell. */
        NONE,
        /** Once everything is dug. */
        AT_END,
        /** Whenever {@link Options#every} items lie about, and the rest at the end. */
        EVERY,
        /**
         * Once everything is dug: every item the job dropped, wherever it went since - rolled, fell
         * down a hole, floated off - not only those still about what was broken. Items that lay
         * there before are left.
         */
        ALL
    }

    /** Where what the job dug goes. */
    enum Unload {
        /** It stays with the player. */
        OFF,
        /** Into the nearest chest with room. */
        NEAREST,
        /**
         * Into the chests by {@link Options#chest}: it first, then the others within
         * {@link Options#chestRadius} of it, nearest to it first - one chest fills at once.
         */
        CHOSEN
    }

    /**
     * How a job goes.
     *
     * @param shovel take a shovel for soil - dirt, gravel, sand - when the hotbar has one (at the
     *               edge of a selection core takes a tool that does not sweep past it)
     * @param pickUp when the drops are picked up
     * @param every  with {@link PickUp#EVERY}, how many items on the ground make a round of picking up
     * @param unload where what the job dug goes, when the inventory is full and at the end
     * @param chest  with {@link Unload#CHOSEN}, the chest
     * @param cover  a box's floor is covered with rubble as it is dug, so that nothing spawns on it
     *               ({@link #cover})
     */
    record Options(boolean shovel, PickUp pickUp, int every, Unload unload, BlockPos chest, boolean repair,
                   boolean drill, double chestRadius, boolean cover) {

        static final Options DEFAULT = new Options(true, PickUp.AT_END, 20, Unload.OFF, null, false, false,
                CHEST_AROUND, false);

        Options(boolean shovel, PickUp pickUp, int every, Unload unload, BlockPos chest) {
            this(shovel, pickUp, every, unload, chest, false, false, CHEST_AROUND, false);
        }

        Options(boolean shovel, PickUp pickUp, int every, Unload unload, BlockPos chest, boolean repair) {
            this(shovel, pickUp, every, unload, chest, repair, false, CHEST_AROUND, false);
        }

        Options(boolean shovel, PickUp pickUp, int every, Unload unload, BlockPos chest, boolean repair,
                boolean drill, double chestRadius) {
            this(shovel, pickUp, every, unload, chest, repair, drill, chestRadius, false);
        }

        /**
         * The tools preferred: a shovel for soils; with the drill, the drill for everything else it
         * breaks - core takes it where a swing of it takes at least what the best single tool does
         * (not the hardest ores) and where it breaks nothing outside the box.
         */
        Worker.Tools tools() {
            Map<String, String> prefer = new java.util.HashMap<>();
            if (drill) {
                prefer.put("*", "Drill");
            }
            if (shovel) {
                prefer.put("Soils", "Shovel");
            }
            return prefer.isEmpty() ? Worker.Tools.BEST : new Worker.Tools(Map.copyOf(prefer));
        }
    }

    /** How a job ended. */
    enum Status { DONE, NOTHING, INTERRUPTED, NOT_AVAILABLE }

    /**
     * What a job did: the blocks it broke (those it came for, and those in the way), how many of
     * those it came for, the ones it left, the drops it picked up, and how many of those it came for
     * are still there.
     */
    record Result(Status status, int broken, int dug, int skipped, int picked, int left, int unloaded, int covered,
                  int bare) {

        Result(Status status, int broken, int dug, int skipped, int picked, int left) {
            this(status, broken, dug, skipped, picked, left, 0, 0, 0);
        }

        Result(Status status, int broken, int dug, int skipped, int picked, int left, int unloaded) {
            this(status, broken, dug, skipped, picked, left, unloaded, 0, 0);
        }
    }

    private final Movement movement;
    private final World world;
    private final Worker worker;
    /** What the player holds; {@code null} where core does not offer it - then nothing is unloaded. */
    private final meridian.core.api.PlayerState inventory;
    /** The drops lying about; {@code null} where core does not offer it - then no round is counted. */
    private final meridian.core.api.EntityTracker entities;
    private final Executor executor;
    private final Logger log;
    /** The job under way; a new one, or a cancel, moves it on. */
    private final AtomicInteger job = new AtomicInteger();
    /** The job last started, done once it has ended and given the body back. */
    private volatile CompletableFuture<Result> running = CompletableFuture.completedFuture(null);
    private volatile String status = "Idle.";

    AutoMiner(Movement movement, World world, Worker worker, meridian.core.api.PlayerState inventory,
              meridian.core.api.EntityTracker entities, meridian.core.api.DebugRender debug, Executor executor,
              Logger log) {
        this(movement, world, worker, inventory, entities, debug, null, executor, log);
    }

    AutoMiner(Movement movement, World world, Worker worker, meridian.core.api.PlayerState inventory,
              meridian.core.api.EntityTracker entities, meridian.core.api.DebugRender debug,
              meridian.core.api.InteractionControl hands, Executor executor, Logger log) {
        this.hands = hands;
        this.debug = debug;
        this.navigator = null;
        this.movement = movement;
        this.world = world;
        this.worker = worker;
        this.inventory = inventory;
        this.entities = entities;
        this.executor = executor;
        this.log = log;
    }

    /** Walks to the cells of a box not loaded yet; {@code null}: they are left. */
    private meridian.core.api.Navigator navigator;

    /** The navigator the job walks to a box's cells not loaded yet with. */
    AutoMiner navigator(meridian.core.api.Navigator navigator) {
        this.navigator = navigator;
        return this;
    }

    /** Repairs a tool with a kit ({@link Options#repair}); {@code null} where core does not offer it. */
    private final meridian.core.api.InteractionControl hands;
    /** A tool with less than this share of its durability left is broken, as far as repair goes. */
    static final double BROKEN = 0.02;

    /** Outlines the block being dug; {@code null} where core does not draw - then nothing is outlined. */
    private final meridian.core.api.DebugRender debug;
    private volatile boolean showTarget = true;

    /** Leaves the server ({@link Leaver}); {@code null} where core cannot - then the session stays. */
    private java.util.function.Predicate<String> leaver;
    /** The session leaves the server once a job has ended by itself ({@link #endedByItself}). */
    private volatile boolean leaveWhenDone;

    AutoMiner leaver(java.util.function.Predicate<String> leaver) {
        this.leaver = leaver;
        return this;
    }

    /** Asked at a job's end, not its start: ticked while it digs, it holds for that job too. */
    void leaveWhenDone(boolean on) {
        leaveWhenDone = on;
    }

    boolean leavesWhenDone() {
        return leaveWhenDone;
    }

    String status() {
        return status;
    }

    /** Whether a job is under way. */
    boolean busy() {
        return !running.isDone();
    }

    /** Digs out the box, inside itself only, by its {@link #plan}. */
    CompletableFuture<Result> mine(BlockBox box, Options options) {
        return mine(box, BlockFilter.ANY, options);
    }

    /**
     * Digs the blocks of the box the filter is for, inside the box only, by its {@link #plan}; the
     * others are broken only to get at those, and only where the filter lets them be.
     */
    CompletableFuture<Result> mine(BlockBox box, BlockFilter filter, Options options) {
        BlockFilter f = filter == null ? BlockFilter.ANY : filter;
        Predicate<BlockView> type = f.everything() ? null : f.target();
        return start(new Job(job.incrementAndGet(), box, f.everything() ? null : f.describe(), type, 0, 0, null,
                options, f));
    }

    /**
     * Digs {@code count} blocks the filter is for - with {@code count} under 1, as long as there are
     * any - each looked for round where the body is then ({@link #SEARCH}), the one cheapest to go on
     * to first.
     */
    CompletableFuture<Result> mine(BlockFilter filter, int count, Options options) {
        if (filter == null || filter.mine().isEmpty()) {
            status = "Say which blocks: add them to the Mine list - an id like Ore_Copper_Stone, or Ore_Copper_*.";
            return CompletableFuture.completedFuture(new Result(Status.NOTHING, 0, 0, 0, 0, 0));
        }
        Vec3 from = movement.position();
        return start(new Job(job.incrementAndGet(), null, filter.describe(), filter.target(), count < 1 ? -1 : count,
                SEARCH, from, options, filter));
    }

    /** Ends the job under way; completes once it has ended and given the body back. */
    CompletableFuture<Void> cancel() {
        job.incrementAndGet();
        worker.cancel();
        return running.handle((r, e) -> null);
    }

    private CompletableFuture<Result> start(Job j) {
        worker.cancel();
        CompletableFuture<Result> before = running;
        CompletableFuture<Result> done = new CompletableFuture<>();
        running = done;
        try {
            runJob(j, before, done);
        } catch (java.util.concurrent.RejectedExecutionException over) {
            // The module's own session is over - its runtime shut down: a button of a settings page
            // left open from it (22.11, a proxy window that kept the page across a reconnect).
            running = before;
            status = "Not connected: this page is of a session that is over - open the module's settings again.";
            log.warn("auto-miner: asked to mine after its session was shut down");
            done.complete(new Result(Status.NOT_AVAILABLE, 0, 0, 0, 0, 0));
        }
        return done;
    }

    private void runJob(Job j, CompletableFuture<Result> before, CompletableFuture<Result> done) {
        executor.execute(() -> {
            try {
                // The one before gives its hold back first: it was told to stop (its job is over, the
                // worker's work cancelled), and ends where it is.
                try {
                    before.get();
                } catch (java.util.concurrent.ExecutionException ignored) {
                    // it ended badly: this one goes on
                }
                Result r = run(j);
                status = describe(j, r);
                log.info("auto-miner: {}", status);
                done.complete(r);
                if (leaveWhenDone && endedByItself(j, r)) {
                    leave();
                }
            } catch (Throwable t) {
                log.warn("auto-miner: mining failed", t);
                job.compareAndSet(j.id, j.id + 1);
                worker.cancel();        // nothing of it goes on digging by itself
                status = "Failed: " + t;
                done.completeExceptionally(t);
            }
        });
    }

    /**
     * The job came to its own end: everything dug, nothing there to dig, or no way to go on (no room
     * left in the inventory nor in a chest). Not one that was stopped - the Stop button, another job,
     * the player taking the body - and not a death: core sees to that one itself (back for the
     * things, then out).
     */
    private static boolean endedByItself(Job j, Result r) {
        return r.status() == Status.DONE || r.status() == Status.NOTHING || j.gaveUp;
    }

    /** "Disconnect after done": out of the server, as a player quitting. */
    private void leave() {
        String ended = status;
        boolean left = false;
        try {
            left = leaver != null && leaver.test("the miner's job is over (" + ended + ")");
        } catch (LinkageError olderCore) {
            // a core that cannot leave
        }
        if (left) {
            status = ended + " Left the server.";
            log.info("auto-miner: left the server - the job is over");
        } else {
            status = ended + " Could not leave the server: this core does not offer it.";
            log.warn("auto-miner: asked to leave the server once done - this core does not offer it");
        }
    }

    // ------------------------------------------------------------------

    /** One job's state; only its own thread touches it. */
    private final class Job {
        final int id;
        final BlockBox box;
        final String name;
        final Predicate<BlockView> type;
        final int count;
        final double radius;
        final Vec3 from;
        final Options options;
        /** Which blocks the job is for, and which it may break to get at them. */
        final BlockFilter filter;
        /** What the worker may break on the way to a block: the box's, the filter's. */
        Worker.Access access;
        /** What the player held when it started, by item - the rest is what the job dug. */
        Map<String, Integer> start = Map.of();
        int unloaded;
        /** Chests the last unloading got open: none, with the inventory full still, is no way to one. */
        int chestsOpened;
        /** Blocks left behind: no place to break them from, lava beside, or they would not break. */
        final Set<BlockPos> skipped = new HashSet<>();
        /** Everything broken, those in the way too - where the drops lie. */
        final List<BlockPos> broken = new ArrayList<>();
        /** How often each block was broken - one that breaks into another comes back. */
        final Map<BlockPos, Integer> digs = new HashMap<>();
        /** The blocks it came for that it broke. */
        int dug;
        int picked;
        /** The worker was stopped under it - the player took the body, or a Go or Stop. */
        boolean stopped;
        /** The items on the ground core saw when it started: not the job's drops. */
        final Set<Integer> lying = new HashSet<>();
        /** The items the job dropped: first seen beside a block it broke. */
        final Set<Integer> drops = new HashSet<>();
        /** A box's order of digging ({@link #plan}), worked out at its first block, and each block's place in it. */
        List<BlockPos> plan;
        Map<BlockPos, Integer> planned;
        /** Tools repaired with a kit. */
        int repairs;
        /** Why the job stopped by itself, for the status; {@code null} when it did not. */
        String why;
        /** It stopped because it could not go on - no room for what it digs: an end of its own. */
        boolean gaveUp;
        /** Floor cells bare and not covered yet ({@link Options#cover}), in the order they came bare. */
        final java.util.LinkedHashSet<BlockPos> bare = new java.util.LinkedHashSet<>();
        /** Rubble put down on the floor; taken up again with a use. */
        int covered;
        int takenUp;
        /** Floor cells left bare - no rubble for them, or it would not go down: not gone back to. */
        final Set<BlockPos> leftBare = new HashSet<>();
        /** Why the floor is being left bare, said once: no rubble, no hotbar slot for it. */
        String bareWhy;
        /** This core cannot cover (too old to take rubble up with a use): the job digs on without. */
        boolean cannotCover;
        /** Tools the server would not repair this job: {@link #REPAIR_TRIES} tries in a row came to nothing. */
        final Set<String> refused = new HashSet<>();
        /** Repairs of a tool that came to nothing in a row, and when the next try may be. */
        final Map<String, Integer> repairFails = new HashMap<>();
        final Map<String, Long> repairAgain = new HashMap<>();
        /** The server teleported the player: the hold is to be taken again. */
        volatile boolean teleported;
        int retakes;
        /** The block the job went for last - what the next is looked for beside. */
        BlockPos target;
        /** Whether the plan's rows run along x ({@link #rowsAlongX}). */
        boolean alongX;
        /** The piece of the box being dug ({@link #SECTION}), its number, and how many there are. */
        BlockBox piece;
        long pieceAt;
        long pieces = -1;
        /** How often the body has walked towards the piece's cells not loaded yet. */
        int loadTries;
        /** Cells of the box left because they never loaded - too far, or no way to them. */
        long notLoaded;
        /** The sections across the box, and which corner the snake of them starts from. */
        int nL;
        int nS;
        boolean piecesAlongX;
        boolean lUp;
        boolean sUp;

        Job(int id, BlockBox box, String name, Predicate<BlockView> type, int count, double radius, Vec3 from,
            Options options, BlockFilter filter) {
            this.options = options == null ? Options.DEFAULT : options;
            this.filter = filter == null ? BlockFilter.ANY : filter;
            this.id = id;
            this.box = box;
            this.name = name;
            this.type = type;
            this.count = count;
            this.radius = radius;
            this.from = from;
        }

        boolean live() {
            return job.get() == id && !stopped;
        }
    }

    private Result run(Job j) throws Exception {
        if (!worker.available() || (j.box == null && j.from == null)) {
            return new Result(Status.NOT_AVAILABLE, 0, 0, 0, 0, 0);
        }
        // The job's own hold on a game's body: it stays held between blocks.
        Movement.Wheel first = movement.take().orElse(null);
        if (first == null) {
            return new Result(Status.NOT_AVAILABLE, 0, 0, 0, 0, 0);
        }
        Movement.Wheel[] wheel = {first};
        watch(j, first);
        try {
            int found = 0;
            j.start = carried();
            unloadAtStart(j);
            if (entities != null) {
                for (int e : entities.trackedEntities()) {
                    if (entities.itemOf(e).isPresent()) {
                        j.lying.add(e);
                    }
                }
            }
            Worker.Access access = access(j);
            j.access = access;
            Worker.Tools tools = j.options.tools();
            while (j.live()) {
                if (j.teleported && !retake(j, wheel)) {
                    break;
                }
                if (j.options.unload() != Unload.OFF && full()) {
                    unload(j);
                    if (full()) {
                        // No room left in the inventory nor in any chest within reach: digging on would
                        // only leave the drops on the ground. Stopped, saying so.
                        j.why = j.chestsOpened == 0
                                ? "the inventory is full, and no chest within " + (int) j.options.chestRadius()
                                        + " blocks could be got to - set one up nearer, then Mine again"
                                : "the inventory is full, and so is every chest within "
                                        + (int) j.options.chestRadius() + " blocks - make room, then Mine again";
                        log.info("auto-miner: stopped: {}", j.why);
                        j.stopped = true;
                        j.gaveUp = true;
                        break;
                    }
                }
                Block target = next(j);
                if (target == null) {
                    break;
                }
                found++;
                BlockPos at = new BlockPos(target.x(), target.y(), target.z());
                if (j.digs.merge(at, 1, Integer::sum) > MAX_DIGS_AT) {
                    j.skipped.add(at);
                    continue;
                }
                if (j.options.repair()) {
                    repairBroken(j);
                }
                if (covers(j)) {
                    uncover(j, at);
                    if (!j.live()) {
                        break;
                    }
                }
                status = progress(j, "digging " + text(at));
                j.target = at;
                mark(at);
                Worker.Dug d = worker.dig(at, access, tools).get();
                j.broken.addAll(d.broken());
                if (covers(j)) {
                    for (BlockPos p : d.broken()) {
                        if (j.box.contains(p.x(), p.y(), p.z()) && floorOfBand(j.box, p.y())) {
                            j.bare.add(p);
                        }
                    }
                }
                if (j.options.pickUp() == PickUp.ALL && !d.broken().isEmpty()) {
                    // Its drop taken as the job's while it is still in sight: once the body has
                    // gone on and it is out of view, it comes back as an item like any other.
                    settle(j);
                }
                claim(j);
                switch (d.outcome()) {
                    case BROKEN -> j.dug++;
                    case INTERRUPTED, NOT_AVAILABLE -> {
                        // The server's teleport ends the job's hold, not the job: taken again, it goes on.
                        if (!j.teleported || !retake(j, wheel)) {
                            j.stopped = true;
                        }
                    }
                    default -> {
                        j.skipped.add(at);
                        log.info("auto-miner: left the block at {} ({})", text(at), d.outcome());
                    }
                }
                if (j.live() && j.options.pickUp() == PickUp.EVERY && !j.broken.isEmpty()
                        && lyingAbout(area(j.broken).grow(DROP_AROUND)) >= j.options.every()) {
                    pickUp(j);
                }
                if (j.live() && covers(j)) {
                    cover(j, false);
                }
            }
            if (j.live() && !j.broken.isEmpty() && j.options.pickUp() != PickUp.NONE) {
                settle(j);
            }
            if (j.live() && !j.broken.isEmpty() && j.options.pickUp() == PickUp.ALL) {
                claim(j);
                status = progress(j, "picking up all it dropped");
                j.picked += worker.pickUp(j.drops).get();
            } else if (j.live() && !j.broken.isEmpty() && j.options.pickUp() != PickUp.NONE) {
                pickUp(j);
            }
            if (j.live() && covers(j)) {
                cover(j, true);         // what is left bare - the cell the body stood in too
            }
            if (j.live() && j.options.unload() != Unload.OFF) {
                unload(j);
            }
            Status s = !j.live() ? Status.INTERRUPTED : found == 0 ? Status.NOTHING : Status.DONE;
            return new Result(s, j.broken.size(), j.dug, j.skipped.size(), j.picked, left(j), j.unloaded, j.covered,
                    j.leftBare.size() + j.bare.size());
        } finally {
            unmark();
            wheel[0].release();
        }
    }

    /** At most this many server teleports a job is taken up again after. */
    static final int MAX_RETAKES = 10;

    /**
     * Ends the job when its hold goes - the player pressing a key, a death, a Go or Stop - but not when
     * the server teleports the player (a correction of where it stands): then it is taken again.
     */
    private void watch(Job j, Movement.Wheel w) {
        w.released().thenAccept(why -> {
            if (why == Movement.Release.TELEPORT && j.retakes < MAX_RETAKES && job.get() == j.id) {
                j.teleported = true;
                log.info("auto-miner: the server teleported the player - the job goes on");
            } else {
                if (why == Movement.Release.DEATH && job.get() == j.id) {
                    j.why = "the player died";
                    log.info("auto-miner: the player died - the job is over");
                }
                job.compareAndSet(j.id, j.id + 1);
            }
        });
    }

    /** The body taken again after the server's teleport: waits up to 5 s for core to give it. */
    private boolean retake(Job j, Movement.Wheel[] wheel) {
        j.teleported = false;
        j.retakes++;
        long until = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < until && job.get() == j.id) {
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            Movement.Wheel w = movement.take().orElse(null);
            if (w != null) {
                wheel[0] = w;
                watch(j, w);
                return true;
            }
        }
        log.info("auto-miner: the body was not given back after the teleport");
        return false;
    }

    /** Whether the block being dug is outlined. */
    void showTarget(boolean on) {
        showTarget = on;
        if (!on) {
            unmark();
        }
    }

    /** Outlines the block the job goes to dig now, seen through walls. */
    private void mark(BlockPos p) {
        if (debug != null && showTarget) {
            debug.worldBox(TARGET_BOX, p.x() + 0.5, p.y() + 0.5, p.z() + 0.5, 1.02, 1.02, 1.02, 1f, 0.55f, 0.1f, 0.35f);
        }
    }

    private void unmark() {
        if (debug != null) {
            debug.clearWorldBox(TARGET_BOX);
        }
    }

    /**
     * Waits for the last block's drop to show: the server sends it a moment after the block goes, and
     * a round of picking up straight after would not see it. Done once an item shows by that block,
     * or after {@link #SETTLE_MS}.
     */
    private void settle(Job j) throws InterruptedException {
        if (entities == null) {
            return;
        }
        // Done when an item shows whose nearest broken block is the last one. An item merely near
        // it is not enough: the cobble of the block before (one cell off, within DROP_FROM) used
        // to end the wait, and the copper the server sent a moment later was left out of claim().
        BlockPos last = j.broken.get(j.broken.size() - 1);
        for (long waited = 0; waited < SETTLE_MS && j.live(); waited += 50) {
            for (int e : entities.trackedEntities()) {
                if (j.lying.contains(e) || j.drops.contains(e) || entities.itemOf(e).isEmpty()) {
                    continue;
                }
                Vec3 first = entities.firstSeenAt(e).orElse(entities.positionOf(e).orElse(null));
                if (first != null && last.equals(nearestBroken(j, first))) {
                    return;
                }
            }
            Thread.sleep(50);
        }
    }

    /** The broken block an item first seen at {@code at} came from: the nearest within DROP_FROM, or null. */
    private static BlockPos nearestBroken(Job j, Vec3 at) {
        BlockPos best = null;
        double bestD = DROP_FROM * DROP_FROM;
        for (BlockPos b : j.broken) {
            double dx = at.x() - (b.x() + 0.5);
            double dy = at.y() - (b.y() + 0.5);
            double dz = at.z() - (b.z() + 0.5);
            double d = dx * dx + dy * dy + dz * dz;
            if (d <= bestD) {
                bestD = d;
                best = b;
            }
        }
        return best;
    }

    /**
     * Takes as the job's the items that came since it started and were first seen by a block it broke
     * (a block's drop shows up in or by its cell) - wherever they are now.
     */
    private void claim(Job j) {
        if (entities == null || j.broken.isEmpty()) {
            return;
        }
        BlockBox near = area(j.broken).grow(1);
        for (int e : entities.trackedEntities()) {
            if (j.lying.contains(e) || j.drops.contains(e) || entities.itemOf(e).isEmpty()) {
                continue;
            }
            Vec3 first = entities.firstSeenAt(e).orElse(null);
            if (first == null || !near.contains((int) Math.floor(first.x()), (int) Math.floor(first.y()),
                    (int) Math.floor(first.z()))) {
                continue;
            }
            for (BlockPos b : j.broken) {
                double dx = first.x() - (b.x() + 0.5);
                double dy = first.y() - (b.y() + 0.5);
                double dz = first.z() - (b.z() + 0.5);
                if (dx * dx + dy * dy + dz * dz <= DROP_FROM * DROP_FROM) {
                    j.drops.add(e);
                    break;
                }
            }
        }
    }

    /** A round of picking up the drops around what was broken. */
    private void pickUp(Job j) throws Exception {
        status = progress(j, "picking up the drops");
        j.picked += worker.pickUp(area(j.broken).grow(DROP_AROUND)).get();
    }

    /** How many items lie on the ground in the area. */
    private int lyingAbout(BlockBox area) {
        if (entities == null) {
            return 0;
        }
        int n = 0;
        for (int e : entities.trackedEntities()) {
            if (entities.itemOf(e).isEmpty()) {
                continue;
            }
            Vec3 at = entities.positionOf(e).orElse(null);
            if (at != null && area.contains((int) Math.floor(at.x()), (int) Math.floor(at.y()), (int) Math.floor(at.z()))) {
                n += Math.max(1, entities.itemQuantityOf(e));
            }
        }
        return n;
    }

    /** How many of each item the player carries: the hotbar, the storage and the backpack. */
    private Map<String, Integer> carried() {
        Map<String, Integer> out = new HashMap<>();
        if (inventory == null) {
            return out;
        }
        for (Map.Entry<String, meridian.core.api.PlayerState.Section> e : inventory.inventories().entrySet()) {
            if (CARRIED.contains(e.getKey())) {
                for (meridian.core.api.Containers.Item item : e.getValue().items().values()) {
                    if (item != null) {
                        out.merge(item.id(), item.quantity(), Integer::sum);
                    }
                }
            }
        }
        return out;
    }

    /** Whether no slot is left free in the hotbar, the storage or the backpack. */
    private boolean full() {
        if (inventory == null) {
            return false;
        }
        int free = 0;
        boolean any = false;
        for (Map.Entry<String, meridian.core.api.PlayerState.Section> e : inventory.inventories().entrySet()) {
            if (CARRIED.contains(e.getKey())) {
                any = true;
                free += Math.max(0, e.getValue().capacity() - e.getValue().items().size());
            }
        }
        return any && free == 0;
    }

    /**
     * Puts what the job dug - what the player carries more of than when it started - into the chosen
     * chest, or the nearest ones with room in turn.
     */
    /**
     * Chests found full: what was carried there did not all go in. The unloads after go to the others
     * first and come back to these only for what is left - until one shows a free slot again.
     */
    private final Set<BlockPos> fullChests = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Where a chest found full is seen to have room again. */
    AutoMiner containers(meridian.core.api.Containers containers) {
        if (containers != null) {
            containers.subscribe((block, contents) -> {
                if (contents != null && contents.items().size() < contents.capacity() && fullChests.remove(block)) {
                    log.info("auto-miner: the chest at {} has room again", text(block));
                }
                if (contents != null && contents.items().values().stream().anyMatch(i -> i != null && rubble(i.id()))) {
                    noRubble.remove(block);
                }
            });
        }
        return this;
    }

    private void unload(Job j) throws Exception {
        Map<String, Integer> dug = new HashMap<>();
        carried().forEach((item, n) -> {
            int more = n - j.start.getOrDefault(item, 0);
            if (more > 0 && !(covers(j) && rubble(item))) {     // the rubble is the floor's, not the chest's
                dug.put(item, more);
            }
        });
        unload(j, dug);
    }

    /**
     * Begun with no room left at all (and unloading on): the blocks and ores carried from before go
     * to the chests first - building stuff, ores and bars; gear, food and kits stay. Then the job
     * counts from what is left.
     */
    private void unloadAtStart(Job j) throws Exception {
        if (j.options.unload() == Unload.OFF || !full()) {
            return;
        }
        meridian.core.api.Player p = world.player().orElse(null);
        Map<String, Integer> stuff = new HashMap<>();
        carried().forEach((item, n) -> {
            if (covers(j) && rubble(item)) {
                return;                 // what the floor is covered with stays
            }
            if (item.startsWith("Ore_") || item.startsWith("Ingredient_Bar_") || (p != null && p.placesBlock(item))) {
                stuff.put(item, n);
            }
        });
        log.info("auto-miner: no room left at the start - unloading the blocks and ores first ({} kind(s))",
                stuff.size());
        unload(j, stuff);
        j.start = carried();
    }

    /** Puts {@code what} (item to how many) into the chosen chest, or the nearest ones with room, in turn. */
    private void unload(Job j, Map<String, Integer> what) throws Exception {
        Map<String, Integer> dug = new HashMap<>(what);
        if (dug.isEmpty()) {
            return;
        }
        j.chestsOpened = 0;
        List<BlockPos> chests = chests(j);
        // The chests found full come last: tried again only when the others did not take it all - one
        // may have been emptied, or broken and set up anew, out of the player's sight.
        List<BlockPos> order = new ArrayList<>();
        chests.stream().filter(c -> !fullChests.contains(c)).forEach(order::add);
        chests.stream().filter(fullChests::contains).forEach(order::add);
        unloadInto(j, dug, order);
    }

    /** The chests of the job: the chosen one and those by it, or those round the body - nearest first. */
    private List<BlockPos> chests(Job j) {
        List<BlockPos> chests = new ArrayList<>();
        if (j.options.unload() == Unload.CHOSEN) {
            BlockPos chosen = j.options.chest();
            if (chosen != null) {
                chests.add(chosen);
                Vec3 at = new Vec3(chosen.x() + 0.5, chosen.y() + 0.5, chosen.z() + 0.5);
                for (Block b : world.find(at, j.options.chestRadius(), t -> t.name() != null && t.name().contains("Chest"),
                        CHESTS_TRIED)) {
                    BlockPos p = b.base();
                    if (!chests.contains(p)) {
                        chests.add(p);
                    }
                }
            }
        } else {
            Vec3 me = movement.position();
            if (me != null) {
                for (Block b : world.find(me, j.options.chestRadius(), t -> t.name() != null && t.name().contains("Chest"),
                        CHESTS_TRIED)) {
                    chests.add(b.base());
                }
            }
        }
        return chests;
    }

    private void unloadInto(Job j, Map<String, Integer> dug, List<BlockPos> order) throws Exception {
        for (BlockPos chest : order) {
            if (!j.live() || dug.isEmpty()) {
                break;
            }
            status = progress(j, "unloading into the chest at " + text(chest));
            java.util.Optional<Map<String, Integer>> opened;
            try {
                // However long the way to it is - a staircase out of the pit dug, rock between: it ends
                // by getting there, by there being no way, or by the job being stopped.
                opened = worker.depositOpened(chest, dug).get();
            } catch (NoSuchMethodError olderCore) {
                opened = java.util.Optional.of(worker.deposit(chest, dug).get());
            }
            if (opened.isEmpty()) {
                // Not opened - not got to, or the server would not open it (a guard wanting the head on
                // it): nothing is known of it, full or not; the next chest.
                log.info("auto-miner: the chest at {} did not open - the next one", text(chest));
                continue;
            }
            j.chestsOpened++;
            Map<String, Integer> moved = opened.get();
            moved.forEach((item, n) -> {
                j.unloaded += n;
                dug.computeIfPresent(item, (k, v) -> v - n > 0 ? v - n : null);
            });
            if (j.live() && !dug.isEmpty()) {
                if (fullChests.add(chest)) {  // something stayed with the body: no room left there
                    log.info("auto-miner: the chest at {} is full - the others first from now on", text(chest));
                }
            } else if (!moved.isEmpty()) {
                fullChests.remove(chest);     // it took it all after all
            }
        }
        if (!dug.isEmpty()) {
            log.info("auto-miner: {} item(s) found no room in a chest", dug.values().stream().mapToInt(Integer::intValue).sum());
        }
    }

    /**
     * The next block to dig, or {@code null} when none is left: a box's next by its {@link #plan};
     * of the blocks of the kind, the one cheapest to go on to - near the eyes, little turn of the head from
     * where it looks, beside the block broken last ({@link #cost}). The way a player digs, block by
     * block, not swinging round to a block behind them.
     */
    private Block next(Job j) {
        Vec3 me = movement.position();
        if (me == null) {
            return null;
        }
        Vec3 eye = new Vec3(me.x(), me.y() + movement.capabilities().eyeHeight(), me.z());
        BlockPos last = j.broken.isEmpty() ? null : j.broken.get(j.broken.size() - 1);
        // The way on is reckoned from the block broken last - where the head was meant to be - not
        // from where it stopped: a look stops short of a block's middle, and that would swap a near
        // block and a far one the same way.
        Vec3 look = last != null ? along(eye, last) : null;
        if (look == null) {
            Movement.State st = movement.state();
            look = st == null ? null : new meridian.core.api.Look(st.yaw(), st.pitch()).direction();
        }
        if (j.box == null) {
            if (j.count > 0 && j.dug >= j.count) {
                return null;
            }
            List<Block> found = world.find(me, j.radius, j.type, FIND_LIMIT);
            // First what touches the block gone for last and is dug from where the body stands -
            // the nearest of those: on along the vein, no step.
            Block beside = null;
            double besideD = Double.MAX_VALUE;
            if (j.target != null) {
                for (Block b : found) {
                    BlockPos p = new BlockPos(b.x(), b.y(), b.z());
                    if (j.skipped.contains(p) || !touches(j.target, p)) {
                        continue;
                    }
                    double d = distance(eye, p);
                    if (d < besideD && worker.digsFromHere(p, j.access == null ? Worker.Access.ANY : j.access,
                            j.options.tools())) {
                        besideD = d;
                        beside = b;
                    }
                }
            }
            if (beside != null) {
                return beside;
            }
            Block best = null;
            double bestD = Double.MAX_VALUE;
            for (Block b : found) {
                BlockPos p = new BlockPos(b.x(), b.y(), b.z());
                if (j.skipped.contains(p)) {
                    continue;
                }
                double d = cost(eye, look, last, p);
                if (d < bestD) {
                    bestD = d;
                    best = b;
                }
            }
            return best;
        }
        // A box goes piece by piece; a piece by its plan.
        if (j.pieces < 0) {
            pieces(j, me);
        }
        while (j.pieceAt < j.pieces) {
            if (j.piece == null) {
                j.piece = piece(j, j.pieceAt);
                j.plan = null;
                j.loadTries = 0;
            }
            Block b = nextIn(j, j.piece, me, last);
            if (b != null) {
                return b;
            }
            // Nothing known left in the piece: done - unless some of it is not loaded yet. Those
            // cells are walked to (the chunks come in on the way), a few times at most, then left.
            BlockPos unknown = unknownIn(j, j.piece, me);
            if (unknown != null && j.loadTries < LOAD_TRIES && navigator != null && j.live()) {
                j.loadTries++;
                status = progress(j, "walking to where the selection is not loaded yet, " + text(unknown));
                try {
                    navigator.goTo(meridian.core.api.Goal.near(unknown, LOAD_NEAR)).get();
                } catch (Exception e) {
                    log.info("auto-miner: the walk to {} failed: {}", text(unknown), e.toString());
                }
                me = movement.position();
                if (me == null) {
                    return null;
                }
                continue;
            }
            if (unknown != null) {
                long n = countUnknown(j, j.piece);
                j.notLoaded += n;
                log.info("auto-miner: {} cell(s) of {} never loaded - left", n, j.piece);
            }
            if (covers(j)) {
                sweep(j, j.piece);
            }
            j.pieceAt++;
            j.piece = null;
        }
        return null;
    }

    /** The sections across the box and the corner the snake of them starts from - the body's. */
    private void pieces(Job j, Vec3 me) {
        BlockBox box = j.box;
        j.piecesAlongX = rowsAlongX(box, me);
        int lMin = j.piecesAlongX ? box.xMin() : box.zMin();
        int lMax = j.piecesAlongX ? box.xMax() : box.zMax();
        int sMin = j.piecesAlongX ? box.zMin() : box.xMin();
        int sMax = j.piecesAlongX ? box.zMax() : box.xMax();
        j.nL = Math.floorDiv(lMax - lMin, SECTION) + 1;
        j.nS = Math.floorDiv(sMax - sMin, SECTION) + 1;
        double fl = j.piecesAlongX ? me.x() : me.z();
        double fs = j.piecesAlongX ? me.z() : me.x();
        j.lUp = Math.abs(fl - (lMin + 0.5)) <= Math.abs(fl - (lMax + 0.5));
        j.sUp = Math.abs(fs - (sMin + 0.5)) <= Math.abs(fs - (sMax + 0.5));
        long bands = Math.floorDiv(box.yMax() - box.yMin(), BAND) + 1;
        j.pieces = bands * j.nL * j.nS;
    }

    /**
     * The piece number {@code n}: bands from the top; in a band the squares a row of them one way,
     * the next back (a snake) from the body's corner; the next band snakes back from where the one
     * above ended.
     */
    private static BlockBox piece(Job j, long n) {
        BlockBox box = j.box;
        long per = (long) j.nL * j.nS;
        int band = (int) (n / per);
        long k = n % per;
        if (band % 2 == 1) {
            k = per - 1 - k;
        }
        int si = (int) (k / j.nL);
        int li = (int) (k % j.nL);
        if (si % 2 == 1) {
            li = j.nL - 1 - li;
        }
        if (!j.sUp) {
            si = j.nS - 1 - si;
        }
        if (!j.lUp) {
            li = j.nL - 1 - li;
        }
        int lMin = j.piecesAlongX ? box.xMin() : box.zMin();
        int lMax = j.piecesAlongX ? box.xMax() : box.zMax();
        int sMin = j.piecesAlongX ? box.zMin() : box.xMin();
        int sMax = j.piecesAlongX ? box.zMax() : box.xMax();
        int l0 = lMin + li * SECTION;
        int l1 = Math.min(lMax, l0 + SECTION - 1);
        int s0 = sMin + si * SECTION;
        int s1 = Math.min(sMax, s0 + SECTION - 1);
        int top = box.yMax() - band * BAND;
        int bottom = Math.max(box.yMin(), top - BAND + 1);
        return j.piecesAlongX ? BlockBox.of(l0, bottom, s0, l1, top, s1) : BlockBox.of(s0, bottom, l0, s1, top, l1);
    }

    /** The piece's cell not loaded yet nearest the body - not one left behind - or {@code null}. */
    private BlockPos unknownIn(Job j, BlockBox piece, Vec3 me) {
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int y = piece.yMax(); y >= piece.yMin(); y--) {
            for (int x = piece.xMin(); x <= piece.xMax(); x++) {
                for (int z = piece.zMin(); z <= piece.zMax(); z++) {
                    if (!world.known(x, y, z) && !j.skipped.contains(new BlockPos(x, y, z))) {
                        double d = Math.hypot(x + 0.5 - me.x(), z + 0.5 - me.z());
                        if (d < bestD) {
                            bestD = d;
                            best = new BlockPos(x, y, z);
                        }
                    }
                }
            }
        }
        return best;
    }

    private long countUnknown(Job j, BlockBox piece) {
        long n = 0;
        for (int y = piece.yMin(); y <= piece.yMax(); y++) {
            for (int x = piece.xMin(); x <= piece.xMax(); x++) {
                for (int z = piece.zMin(); z <= piece.zMax(); z++) {
                    if (!world.known(x, y, z)) {
                        n++;
                    }
                }
            }
        }
        return n;
    }

    /** The next block of one piece of the box, by its plan; {@code null} when nothing known is left in it. */
    private Block nextIn(Job j, BlockBox box, Vec3 me, BlockPos last) {
        if (j.plan == null) {
            j.plan = plan(box, me);
            j.alongX = rowsAlongX(box, me);
            j.planned = new HashMap<>();
            for (int i = 0; i < j.plan.size(); i++) {
                j.planned.put(j.plan.get(i), i);
            }
        }
        Block planned = null;
        for (BlockPos p : j.plan) {
            Block b = left(j, p.x(), p.y(), p.z());
            if (b != null) {
                planned = b;
                break;
            }
        }
        if (planned == null) {
            return null;
        }
        int band = band(box, planned.y());
        // Gone on from the block broken last - what the job went for, or one the worker broke in the
        // way to it: where the digging is now. A column is finished first: the block under it.
        BlockPos prev = last != null ? last : j.target;
        if (prev != null && band(box, prev.y() - 1) == band && box.contains(prev.x(), prev.y() - 1, prev.z())) {
            Block under = left(j, prev.x(), prev.y() - 1, prev.z());
            if (under != null) {
                return under;
            }
        }
        // Then the column nearest the block broken last - of the band being dug, its top first. Another
        // row costs a little more than the same row (ROW_CHANGE), so a whole slab goes row by row, a
        // snake; but where a row runs into a stretch dug already the blocks beside come first, not the
        // row's far end past the gap. With nothing broken yet: the one nearest the body.
        double fx;
        double fz;
        if (prev != null) {
            fx = prev.x() + 0.5;
            fz = prev.z() + 0.5;
        } else {
            // Begun at an end of the plan's first row - of what is left of it, the end nearer the body.
            int row0 = j.alongX ? planned.z() : planned.x();
            int lo = Integer.MAX_VALUE;
            int hi = Integer.MIN_VALUE;
            for (BlockPos p : j.plan) {
                if (band(box, p.y()) == band && (j.alongX ? p.z() : p.x()) == row0 && left(j, p.x(), p.y(), p.z()) != null) {
                    int l = j.alongX ? p.x() : p.z();
                    lo = Math.min(lo, l);
                    hi = Math.max(hi, l);
                }
            }
            double body = j.alongX ? me.x() - 0.5 : me.z() - 0.5;
            int end = Math.abs(body - lo) <= Math.abs(body - hi) ? lo : hi;
            fx = (j.alongX ? end : row0) + 0.5;
            fz = (j.alongX ? row0 : end) + 0.5;
        }
        int prevRow = prev == null ? Integer.MIN_VALUE : (j.alongX ? prev.z() : prev.x());
        Block nearest = null;
        double best = Double.MAX_VALUE;
        int bestAt = Integer.MAX_VALUE;
        for (BlockPos p : j.plan) {
            if (band(box, p.y()) != band) {
                continue;
            }
            Block b = left(j, p.x(), p.y(), p.z());
            if (b == null || (band(box, p.y() + 1) == band && box.contains(p.x(), p.y() + 1, p.z())
                    && left(j, p.x(), p.y() + 1, p.z()) != null)) {
                continue;                     // its top first
            }
            int row = j.alongX ? p.z() : p.x();
            double d = Math.hypot(p.x() + 0.5 - fx, p.z() + 0.5 - fz)
                    + (prevRow == Integer.MIN_VALUE ? 0 : ROW_CHANGE * Math.abs(row - prevRow));
            if (row != prevRow) {
                // Into another row at an end of what is left of it, not its middle: a middle leaves a
                // piece of the row behind, to come back for.
                int l = j.alongX ? p.x() : p.z();
                if (rowLeft(j, box, band, row, l - 1) && rowLeft(j, box, band, row, l + 1)) {
                    d += ROW_MIDDLE;
                }
            }
            int at = j.planned.get(p);
            if (d < best - 1e-6 || (Math.abs(d - best) <= 1e-6 && at < bestAt)) {
                best = d;
                bestAt = at;
                nearest = b;
            }
        }
        return nearest != null ? nearest : planned;
    }

    /**
     * Repairs, with a kit it carries (core's {@code InteractionControl.repair}: one in the hotbar, else
     * one from the storage or the backpack - taken into the hand for the repair and put back, the tool
     * in hand again after), each tool in the hotbar that is broken - or all but: under {@link #BROKEN}
     * of its durability left. Nothing without a kit.
     */
    private void repairBroken(Job j) {
        if (hands == null || inventory == null) {
            return;
        }
        meridian.core.api.PlayerState.Section hotbar = inventory.inventories().get("Hotbar");
        if (hotbar == null) {
            return;
        }
        boolean kit = carried().keySet().stream().anyMatch(id -> id != null && id.contains("Repair_Kit"));
        if (!kit) {
            return;
        }
        for (meridian.core.api.Containers.Item item : hotbar.items().values()) {
            if (item == null || item.id() == null || !item.id().startsWith("Tool_") || item.id().contains("Repair_Kit")
                    || item.maxDurability() <= 0 || item.durability() / item.maxDurability() >= BROKEN
                    || j.refused.contains(item.id())) {
                continue;
            }
            // Repaired as far as it goes - a repair gives it its floor's few points, no more: with a
            // tool of the same use in good order beside it, that one digs (core takes it first) and
            // no kit goes on this one.
            if (item.maxDurability() <= REPAIR_FLOOR && sameUseInOrder(hotbar, item)) {
                continue;
            }
            if (System.currentTimeMillis() < j.repairAgain.getOrDefault(item.id(), 0L)) {
                continue;
            }
            status = progress(j, "repairing " + item.id());
            boolean done = false;
            try {
                done = Boolean.TRUE.equals(hands.repair(item.id()).get(20, TimeUnit.SECONDS));
            } catch (Exception e) {
                log.info("auto-miner: repairing {} failed: {}", item.id(), e.toString());
            }
            if (done) {
                log.info("auto-miner: {} repaired with a kit", item.id());
                j.repairs++;
                j.repairFails.remove(item.id());
                j.repairAgain.remove(item.id());
                continue;
            }
            // A try that came to nothing is not yet the server saying no: the hands may have been
            // taken in the middle of it (a guard turning to a mob switched the slot away from the kit
            // - 20.11 the pickaxe broke so and the job dug stone with the hatchet for nine hours).
            // Tried again a while later; only REPAIR_TRIES in a row mean the server will not.
            int fails = j.repairFails.merge(item.id(), 1, Integer::sum);
            if (fails >= REPAIR_TRIES) {
                log.info("auto-miner: {} not repaired {} times in a row - left as it is this job", item.id(), fails);
                j.refused.add(item.id());
            } else {
                log.info("auto-miner: {} not repaired (try {} of {}) - again in {} s", item.id(), fails, REPAIR_TRIES,
                        REPAIR_AGAIN_MS / 1000);
                j.repairAgain.put(item.id(), System.currentTimeMillis() + REPAIR_AGAIN_MS);
            }
        }
    }

    /** Repair tries in a row that come to nothing before a tool is left as it is for the job. */
    static final int REPAIR_TRIES = 5;
    /** How long after a repair that came to nothing it is tried again. */
    static final long REPAIR_AGAIN_MS = 15_000;

    /** The most durability a repair leaves a tool at the least (the server's {@code RepairItemInteraction}). */
    static final double REPAIR_FLOOR = 10;

    /**
     * Whether the hotbar has another tool of the same use as {@code worn} - the same kind, its id up
     * to the material ({@code Tool_Pickaxe_...}) - with durability left, not repaired as far as it goes.
     */
    private static boolean sameUseInOrder(meridian.core.api.PlayerState.Section hotbar,
                                          meridian.core.api.Containers.Item worn) {
        String id = worn.id();
        int cut = id.indexOf('_', "Tool_".length());
        String kind = cut < 0 ? id : id.substring(0, cut + 1);
        for (meridian.core.api.Containers.Item other : hotbar.items().values()) {
            if (other != null && other != worn && other.id() != null && other.id().startsWith(kind)
                    && (other.maxDurability() <= 0 || (other.durability() > 0 && other.maxDurability() > REPAIR_FLOOR))) {
                return true;
            }
        }
        return false;
    }

    /** Which band of the box (see {@link #plan}) a height is in: 0 the top one. */
    private static int band(BlockBox box, int y) {
        return Math.floorDiv(box.yMax() - y, BAND);
    }

    /** Whether two blocks touch: one of the 26 around the other. */
    private static boolean touches(BlockPos a, BlockPos b) {
        return !a.equals(b) && Math.abs(a.x() - b.x()) <= 1 && Math.abs(a.y() - b.y()) <= 1
                && Math.abs(a.z() - b.z()) <= 1;
    }

    /** From the eyes to a block's middle. */
    private static double distance(Vec3 eye, BlockPos p) {
        double dx = p.x() + 0.5 - eye.x();
        double dy = p.y() + 0.5 - eye.y();
        double dz = p.z() + 0.5 - eye.z();
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /** Going on to a column of another row costs this much more per row: a row is dug along, not across. */
    static final double ROW_CHANGE = 1.5;
    /** ... and this much more into the middle of what is left of that row, rather than at an end of it. */
    static final double ROW_MIDDLE = 2.0;

    /** Whether the column at {@code l} along a row of the band being dug has anything left in it. */
    private boolean rowLeft(Job j, BlockBox box, int band, int row, int l) {
        int x = j.alongX ? l : row;
        int z = j.alongX ? row : l;
        for (int y = box.yMax(); y >= box.yMin(); y--) {
            if (band(box, y) == band && box.contains(x, y, z) && left(j, x, y, z) != null) {
                return true;
            }
        }
        return false;
    }

    /** A box is dug in bands this high, from its top: a body's height, what a player digs standing. */
    static final int BAND = 2;

    /**
     * The order a box is dug in, the way a player clears ground: bands {@link #BAND} high from the
     * top; in each, rows dug as a front - the row along the side the body comes from first, then
     * the one behind it, a row the one way and the next back (a snake), from the corner nearest
     * {@code from}; in each column of a row its blocks top down - a top, the one under it, then
     * the next column. The next band snakes back from where the one above ended. Fixed at the
     * start, so the body works along the rows instead of being drawn this way and that by
     * whichever block is nearest after each one - and the row dug is always the one it can get
     * at, nothing of the box in between.
     */
    static List<BlockPos> plan(BlockBox box, Vec3 from) {
        boolean alongX = rowsAlongX(box, from);
        int lMin = alongX ? box.xMin() : box.zMin();
        int lMax = alongX ? box.xMax() : box.zMax();
        int sMin = alongX ? box.zMin() : box.xMin();
        int sMax = alongX ? box.zMax() : box.xMax();
        double fl = from == null ? lMin : alongX ? from.x() : from.z();
        double fs = from == null ? sMin : alongX ? from.z() : from.x();
        boolean lUp = Math.abs(fl - (lMin + 0.5)) <= Math.abs(fl - (lMax + 0.5));
        boolean sUp = Math.abs(fs - (sMin + 0.5)) <= Math.abs(fs - (sMax + 0.5));
        List<BlockPos> out = new ArrayList<>();
        for (int top = box.yMax(); top >= box.yMin(); top -= BAND) {
            int bottom = Math.max(box.yMin(), top - BAND + 1);
            int sTo = sUp ? sMax : sMin;
            for (int sv = sUp ? sMin : sMax; ; sv += sUp ? 1 : -1) {
                int lTo = lUp ? lMax : lMin;
                for (int lv = lUp ? lMin : lMax; ; lv += lUp ? 1 : -1) {
                    for (int y = top; y >= bottom; y--) {
                        out.add(alongX ? new BlockPos(lv, y, sv) : new BlockPos(sv, y, lv));
                    }
                    if (lv == lTo) {
                        break;
                    }
                }
                lUp = !lUp;
                if (sv == sTo) {
                    break;
                }
            }
            sUp = !sUp;
        }
        return out;
    }

    /**
     * Whether the plan's rows run along x (else along z): the front goes away from the side the body
     * is out of the box at; from inside (or over it), rows along the box's longer side.
     */
    static boolean rowsAlongX(BlockBox box, Vec3 from) {
        double outX = from == null ? 0 : outside(from.x(), box.xMin(), box.xMax());
        double outZ = from == null ? 0 : outside(from.z(), box.zMin(), box.zMax());
        return outX == outZ ? box.xMax() - box.xMin() >= box.zMax() - box.zMin() : outZ > outX;
    }

    /** How far {@code v} is outside the cells {@code min..max} along one axis; 0 inside. */
    private static double outside(double v, int min, int max) {
        return v < min ? min - v : v > max + 1 ? v - (max + 1) : 0;
    }

    /**
     * The box's block at a cell still to dig - known, not air, not left behind - or {@code null}. A
     * rubble on a floor being covered is no block to dig: it is the cover.
     */
    private Block left(Job j, int x, int y, int z) {
        if (j.skipped.contains(new BlockPos(x, y, z)) || !world.known(x, y, z)) {
            return null;
        }
        Block b = world.blockAt(x, y, z);
        if (b.isAir() || (covers(j) && rubble(b))) {
            return null;
        }
        return j.type == null || j.type.test(b.type()) ? b : null;
    }

    /**
     * What the worker may break on the way to a block: inside the box only for a box's job; never
     * an ignored block; with "dig through" off, nothing but the job's own blocks. A core from before
     * the worker took such a rule breaks what is in the way, as it did.
     */
    private Worker.Access access(Job j) {
        Worker.Access base = j.box != null ? Worker.Access.inside(j.box) : Worker.Access.ANY;
        if (j.filter.everything() && j.filter.through()) {
            return base;            // the whole box is the job's: what is in the way goes anyway
        }
        try {
            return base.breaking(j.filter.mayBreak());
        } catch (LinkageError olderCore) {
            if (!warnedOldCore) {
                warnedOldCore = true;
                log.warn("auto-miner: this core breaks whatever is in the way - Ignore and 'dig through' need a newer core");
            }
            return base;
        }
    }

    private volatile boolean warnedOldCore;

    // ------------------------------------------------------------------
    // The floor covered with rubble
    // ------------------------------------------------------------------

    /**
     * Whether the job covers the floor it digs bare ({@link Options#cover}): a box's job, on a core
     * that can. Mobs spawn on rock and soil with room over it; a rubble on it is neither - its cell is
     * taken, and it is no block they spawn on ({@code SpawnBlockSet}: {@code Rock*}, {@code Soil*}).
     */
    private static boolean covers(Job j) {
        return j.options.cover() && j.box != null && !j.cannotCover;
    }

    /** A rubble, by its item (and block) id: {@code Rubble_Stone}, {@code Rubble_Basalt_Medium}, ... */
    static boolean rubble(String id) {
        return id != null && id.startsWith("Rubble_");
    }

    private static boolean rubble(Block b) {
        return b != null && !b.isAir() && b.type() != null && rubble(b.type().name());
    }

    /** Whether a height is the lowest of its band of the box: the cell whose floor the band leaves bare. */
    static boolean floorOfBand(BlockBox box, int y) {
        return y == box.yMin() || band(box, y - 1) != band(box, y);
    }

    /**
     * Before a block is dug: the rubble standing on it - the cover of the floor above, now being dug
     * away - is taken up with a use, as a player picks a rubble up, and goes on the floor under it
     * after. One that will not be taken up comes down with the block and is picked up with the drops.
     */
    private void uncover(Job j, BlockPos at) throws Exception {
        BlockPos above = new BlockPos(at.x(), at.y() + 1, at.z());
        if (!world.known(above.x(), above.y(), above.z()) || !rubble(world.blockAt(above.x(), above.y(), above.z()))) {
            return;
        }
        status = progress(j, "taking up the rubble at " + text(above));
        try {
            Worker.Outcome o = worker.gather(above).get();
            if (o == Worker.Outcome.TAKEN) {
                j.takenUp++;
            } else if (o == Worker.Outcome.NOT_AVAILABLE) {
                cannotCover(j, "it takes no rubble up with a use");
            } else {
                log.info("auto-miner: the rubble at {} was not taken up ({}) - it comes down with the block", text(above), o);
            }
        } catch (LinkageError olderCore) {
            cannotCover(j, "it is too old to take rubble up with a use");
        }
    }

    private void cannotCover(Job j, String why) {
        j.cannotCover = true;
        j.leftBare.addAll(j.bare);
        j.bare.clear();
        log.warn("auto-miner: the floor is not covered - this core cannot: {}", why);
    }

    /**
     * The floor cells dug bare are covered: a rubble put on each, from where the body stands when it
     * reaches, else from a step away. The cell the body stands in waits until it has moved on - or,
     * {@code all}, is covered too (the job's end: the worker steps out of it). A cell with something
     * in it already, or nothing under it to put a rubble on, is no floor to cover.
     *
     * <p>With no rubble carried it is fetched from the job's chests, as much as the box's floor takes;
     * with none there either the floor stays bare, and the job digs on.
     */
    private void cover(Job j, boolean all) throws Exception {
        if (j.bare.isEmpty()) {
            return;
        }
        Vec3 me = movement.position();
        List<BlockPos> waiting = new ArrayList<>();
        java.util.ArrayDeque<BlockPos> todo = new java.util.ArrayDeque<>(j.bare);
        j.bare.clear();
        try {
            while (!todo.isEmpty() && j.live() && !j.cannotCover) {
                BlockPos cell = todo.poll();
                if (!world.known(cell.x(), cell.y(), cell.z()) || !world.blockAt(cell.x(), cell.y(), cell.z()).isAir()) {
                    continue;                           // covered already, or filled again
                }
                if (!world.known(cell.x(), cell.y() - 1, cell.z())
                        || world.blockAt(cell.x(), cell.y() - 1, cell.z()).isAir()) {
                    continue;                           // a hole: nothing to put a rubble on, nothing to spawn on
                }
                if (!all && me != null && (int) Math.floor(me.x()) == cell.x() && (int) Math.floor(me.z()) == cell.z()
                        && Math.abs(me.y() - cell.y()) < 1.5) {
                    waiting.add(cell);                  // under the body: once it has moved on
                    continue;
                }
                String item = rubbleCarried();
                if (item == null && (pickUpRubble(j) || fetchRubble(j))) {
                    item = rubbleCarried();
                    me = movement.position();
                }
                if (item == null) {
                    bare(j, cell, "no rubble left"
                            + (j.options.unload() == Unload.OFF ? " (and no chests set to take more from)" : ", none in the chests"));
                    continue;
                }
                status = progress(j, "covering the floor at " + text(cell));
                Worker.Outcome o = worker.place(cell, item, -1).get();
                if (o == Worker.Outcome.PLACED) {
                    j.covered++;
                } else if (o == Worker.Outcome.INTERRUPTED) {
                    waiting.add(cell);
                    break;
                } else if (o == Worker.Outcome.NO_ITEM) {
                    // Carried, and not to be got into the hand: the hotbar has no slot for it.
                    bare(j, cell, "no free hotbar slot to take the rubble into");
                } else if (o == Worker.Outcome.NOT_AVAILABLE) {
                    cannotCover(j, "it places no blocks");
                } else {
                    j.leftBare.add(cell);
                    log.info("auto-miner: no rubble went down at {} ({})", text(cell), o);
                }
            }
        } catch (LinkageError olderCore) {
            cannotCover(j, "it is too old to cover a floor");
        } finally {
            if (!j.cannotCover) {
                j.bare.addAll(waiting);
                j.bare.addAll(todo);            // stopped half-way: what was not got to
            }
        }
    }

    /**
     * A band of a piece of the box is done: every cell of its floor still bare goes to be covered -
     * those the job did not dig too: a cave crossing the box left them empty before it came, and a mob
     * spawns there as well as on what was dug. Water in a cell is no floor to put a rubble on.
     */
    private void sweep(Job j, BlockBox piece) {
        int y = piece.yMin();
        if (!floorOfBand(j.box, y)) {
            return;
        }
        for (int x = piece.xMin(); x <= piece.xMax(); x++) {
            for (int z = piece.zMin(); z <= piece.zMax(); z++) {
                BlockPos cell = new BlockPos(x, y, z);
                if (!j.leftBare.contains(cell) && world.known(x, y, z) && world.known(x, y - 1, z)
                        && world.blockAt(x, y, z).isAir() && !world.blockAt(x, y - 1, z).isAir()
                        && world.fluidAt(x, y, z) == null) {
                    j.bare.add(cell);
                }
            }
        }
    }

    /** A floor cell left bare, and why - said once for each reason. */
    private void bare(Job j, BlockPos cell, String why) {
        j.leftBare.add(cell);
        if (!why.equals(j.bareWhy)) {
            j.bareWhy = why;
            log.info("auto-miner: the floor is left bare from here - {}", why);
        }
    }

    /** A rubble the player carries, by its id - one in the hotbar first; {@code null} for none. */
    private String rubbleCarried() {
        if (inventory == null) {
            return null;
        }
        for (String section : List.of("Hotbar", "Storage", "Backpack")) {
            meridian.core.api.PlayerState.Section s = inventory.inventories().get(section);
            if (s == null) {
                continue;
            }
            for (meridian.core.api.Containers.Item item : new java.util.TreeMap<>(s.items()).values()) {
                if (item != null && rubble(item.id()) && item.quantity() > 0) {
                    return item.id();
                }
            }
        }
        return null;
    }

    /**
     * The rubble lying about the box as items is walked over: one comes down with the block it stood
     * on when the worker breaks that block in the way of another, before the job has taken it up. It
     * is the floor's - picked up before any is fetched from a chest. Whether any was picked up.
     */
    private boolean pickUpRubble(Job j) throws Exception {
        if (entities == null) {
            return false;
        }
        BlockBox near = j.box.grow(DROP_AROUND);
        List<Integer> lying = new ArrayList<>();
        for (int e : entities.trackedEntities()) {
            if (!rubble(entities.itemOf(e).orElse(null))) {
                continue;
            }
            Vec3 at = entities.positionOf(e).orElse(null);
            if (at != null && near.contains((int) Math.floor(at.x()), (int) Math.floor(at.y()), (int) Math.floor(at.z()))) {
                lying.add(e);
            }
        }
        if (lying.isEmpty()) {
            return false;
        }
        status = progress(j, "picking up the rubble that came down");
        return worker.pickUp(lying).get() > 0;
    }

    /** Chests looked into for rubble that held none: not walked to again until one of them shows some. */
    private final Set<BlockPos> noRubble = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Rubble taken from the job's chests - those it unloads into - as much as the box's floor takes;
     * whether any came. The chests that held none are remembered: no walk up to them for every cell.
     */
    private boolean fetchRubble(Job j) throws Exception {
        if (j.options.unload() == Unload.OFF) {
            return false;
        }
        int want = (j.box.xMax() - j.box.xMin() + 1) * (j.box.zMax() - j.box.zMin() + 1);
        for (BlockPos chest : chests(j)) {
            if (!j.live()) {
                return false;
            }
            if (noRubble.contains(chest)) {
                continue;
            }
            status = progress(j, "fetching rubble from the chest at " + text(chest));
            Map<String, Integer> got = worker.take(chest, AutoMiner::rubble, want).get();
            int n = got.values().stream().mapToInt(Integer::intValue).sum();
            if (n > 0) {
                log.info("auto-miner: {} rubble taken from the chest at {}", n, text(chest));
                j.bareWhy = null;
                return true;
            }
            noRubble.add(chest);
        }
        return false;
    }

    /** A box bigger than this is not counted through for what is left: it would take seconds. */
    static final long LEFT_COUNTED = 4_000_000;

    /** How many of the blocks it came for are still there; {@code -1} for a box too big to count. */
    private int left(Job j) {
        if (j.box == null) {
            return j.count > 0 ? Math.max(0, j.count - j.dug) : 0;
        }
        int n = 0;
        BlockBox box = j.box;
        if (box.volume() > LEFT_COUNTED) {
            return -1;                        // too big to count each time: not known
        }
        for (int y = box.yMin(); y <= box.yMax(); y++) {
            for (int x = box.xMin(); x <= box.xMax(); x++) {
                for (int z = box.zMin(); z <= box.zMax(); z++) {
                    if (world.known(x, y, z) && !world.blockAt(x, y, z).isAir()
                            && !(covers(j) && rubble(world.blockAt(x, y, z)))) {
                        n++;
                    }
                }
            }
        }
        return n;
    }

    /** The box around what was broken. */
    private static BlockBox area(List<BlockPos> broken) {
        BlockPos first = broken.get(0);
        BlockBox a = BlockBox.of(first, first);
        for (BlockPos p : broken) {
            a = BlockBox.of(Math.min(a.xMin(), p.x()), Math.min(a.yMin(), p.y()), Math.min(a.zMin(), p.z()),
                    Math.max(a.xMax(), p.x()), Math.max(a.yMax(), p.y()), Math.max(a.zMax(), p.z()));
        }
        return a;
    }

    /** The unit way from the eyes to a block's middle; {@code null} when the eyes are in it. */
    private static Vec3 along(Vec3 eye, BlockPos p) {
        double dx = p.x() + 0.5 - eye.x();
        double dy = p.y() + 0.5 - eye.y();
        double dz = p.z() + 0.5 - eye.z();
        double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
        return d < 1e-6 ? null : new Vec3(dx / d, dy / d, dz / d);
    }

    /**
     * What going on to a block costs: its middle's distance from the eyes, {@link #PER_RADIAN} for
     * each radian the head turns from {@code look} to it, less {@link #BESIDE} when it is one of the
     * 26 around the block broken last.
     */
    static double cost(Vec3 eye, Vec3 look, BlockPos last, BlockPos p) {
        double dx = p.x() + 0.5 - eye.x();
        double dy = p.y() + 0.5 - eye.y();
        double dz = p.z() + 0.5 - eye.z();
        double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
        double c = d;
        if (look != null && d > 1e-6) {
            // The turn of the head weighs in full for a block within reach; going on to one farther,
            // the walk there is what counts.
            double dot = (look.x() * dx + look.y() * dy + look.z() * dz) / d;
            c += PER_RADIAN * Math.min(1, TURN_NEAR / d) * Math.acos(Math.max(-1, Math.min(1, dot)));
        }
        if (last != null && !last.equals(p) && Math.abs(last.x() - p.x()) <= 1 && Math.abs(last.y() - p.y()) <= 1
                && Math.abs(last.z() - p.z()) <= 1) {
            c -= BESIDE;
        }
        return c;
    }

    private static String text(BlockPos p) {
        return p.x() + " " + p.y() + " " + p.z();
    }

    private static String progress(Job j, String doing) {
        String what = j.box != null ? "the selection"
                : j.count > 0 ? j.dug + " of " + j.count + " " + j.name : j.dug + " " + j.name;
        String pieces = j.box != null && j.pieces > 1 ? ", piece " + (j.pieceAt + 1) + " of " + j.pieces : "";
        String unloaded = j.notLoaded > 0 ? ", " + j.notLoaded + " never loaded" : "";
        String covered = !j.options.cover() || j.box == null ? "" : ", " + j.covered + " floor cell(s) covered"
                + (j.leftBare.isEmpty() ? "" : " (" + j.leftBare.size() + " left bare: " + (j.bareWhy != null ? j.bareWhy : "see the log") + ")");
        return "Mining " + what + pieces + ": " + j.broken.size() + " broken, " + j.skipped.size() + " left behind"
                + unloaded + covered + " - " + doing + ".";
    }

    private static String describe(Job j, Result r) {
        String head = switch (r.status()) {
            case DONE -> "Done";
            case NOTHING -> j.box != null ? "Nothing to dig in the selection" : "No " + j.name + " about";
            case INTERRUPTED -> j.why != null ? "Stopped (" + j.why + ")" : "Stopped";
            case NOT_AVAILABLE -> "Cannot move the player here";
        };
        if (r.status() == Status.NOTHING || r.status() == Status.NOT_AVAILABLE) {
            return head + ".";
        }
        int inTheWay = Math.max(0, r.broken() - r.dug());
        return String.format(Locale.ROOT, "%s: %d dug%s, %d left behind, %d drop(s) picked up%s%s%s%s.",
                head, r.dug(), inTheWay > 0 ? " and " + inTheWay + " in the way" : "", r.skipped(), r.picked(),
                r.unloaded() > 0 ? ", " + r.unloaded() + " item(s) into chests" : "",
                r.left() > 0 ? ", " + r.left() + " still to dig" : "",
                j.notLoaded > 0 ? ", " + j.notLoaded + " cell(s) never loaded" : "",
                !j.options.cover() || j.box == null ? "" : ", " + r.covered() + " floor cell(s) covered with rubble"
                        + (r.bare() > 0 ? ", " + r.bare() + " left bare" + (j.bareWhy != null ? " (" + j.bareWhy + ")" : "") : ""));
    }
}
