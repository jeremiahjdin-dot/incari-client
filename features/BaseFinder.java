package incari.features.basefinder;

import incari.framework.Category;
import incari.framework.Module;
import incari.framework.event.Events;
import incari.framework.game.Blocks;
import incari.framework.game.PlayerView;
import incari.framework.hud.Anchor;
import incari.framework.hud.HudCanvas;
import incari.framework.hud.HudElement;
import incari.framework.hud.Tone;
import incari.framework.hud.WorldCanvas;
import incari.framework.setting.BooleanSetting;
import incari.framework.setting.IntSetting;
import java.util.Arrays;
import java.util.Set;

/**
 * Base Finder: looks through the blocks the client has loaded around the player for chests,
 * furnaces, shulker boxes and other things players build with, groups them in 16 by 16 block
 * cells, and says where the biggest groups are. It only reads the world and shows a line of text;
 * it never acts for the player (ADR 0073).
 *
 * <p>Hot path, so nothing allocates while scanning: the scan spends a fixed number of block reads
 * per tick and carries on where it stopped, and what each block state is gets looked up once.
 */
public final class BaseFinder extends Module {

    /** The blocks that say a player has been here, by the id of the item that places them. */
    static final Set<String> STRONG = Set.of(
            "minecraft:chest",
            "minecraft:trapped_chest",
            "minecraft:barrel",
            "minecraft:ender_chest",
            "minecraft:furnace",
            "minecraft:blast_furnace",
            "minecraft:smoker",
            "minecraft:hopper",
            "minecraft:dropper",
            "minecraft:dispenser",
            "minecraft:enchanting_table",
            "minecraft:brewing_stand",
            "minecraft:beacon",
            "minecraft:anvil",
            "minecraft:chipped_anvil",
            "minecraft:damaged_anvil");

    /** Villages have these too, so they only count when the player asks. */
    static final Set<String> WEAK = Set.of("minecraft:crafting_table", "minecraft:lectern");

    private static final byte UNSEEN = 0;
    private static final byte NOT_A_TARGET = 1;
    private static final byte STRONG_TARGET = 2;
    private static final byte WEAK_TARGET = 3;

    /** Block states are small numbers; a state above this is looked up each time instead. */
    private static final int MAX_CACHED_STATE = 1 << 18;

    private static final int MIN_Y = -64;
    private static final int MAX_Y = 319;
    private static final int MAX_RADIUS = 128;
    private static final int CELL_SHIFT = 4;
    private static final int MAX_CELL_SIDE = ((2 * MAX_RADIUS) >> CELL_SHIFT) + 1;
    private static final int RESCAN_DELAY_TICKS = 40;
    private static final int BEAM_COLOR = 0xFFAA00;

    private static final String[] DIRECTIONS = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
    private static final String WIDEST = "Bases: 99 | nearest 9999 blocks NE (999)";

    final IntSetting radius = settings()
            .integer("radius", "Search radius", 16, MAX_RADIUS, 64)
            .formattedAs(blocks -> blocks + " blocks")
            .describedAs("How far around you to look. Only blocks your game has loaded can be seen.");
    final IntSetting height = settings()
            .integer("height", "Search up and down", 8, 128, 40)
            .formattedAs(blocks -> blocks + " blocks")
            .describedAs("How far above and below you to look.");
    final IntSetting minimum = settings()
            .integer("minimum", "Blocks to count as a base", 2, 20, 4)
            .describedAs("How many of these blocks must sit in one 16 by 16 area. Higher means fewer false alarms.");
    final IntSetting speed = settings()
            .integer("speed", "Scan speed", 2000, 60000, 15000)
            .formattedAs(reads -> reads + " blocks a tick")
            .describedAs("Lower is easier on a slow computer; a full look takes longer.");
    final BooleanSetting weak = settings()
            .bool("weak", "Count crafting tables and lecterns", false)
            .describedAs("Villages have these too, so they cause more false alarms.");

    final BooleanSetting beam = settings()
            .bool("beam", "Beam over the nearest base", true)
            .describedAs("Draws a beam into the sky over the nearest base, visible from far away.");

    /** What each block state is, filled in as states are met. */
    private byte[] kinds = new byte[1 << 12];

    private final int[] counts = new int[MAX_CELL_SIDE * MAX_CELL_SIDE];
    private final int[] sumX = new int[counts.length];
    private final int[] sumY = new int[counts.length];
    private final int[] sumZ = new int[counts.length];

    private boolean sweeping;
    private int cooldown;
    private int sweepRadius;
    private int cellSide;
    private int minX;
    private int minZ;
    private int maxX;
    private int maxZ;
    private int minY;
    private int maxY;
    private int curX;
    private int curZ;
    private int curY;

    private boolean hasResult;
    private int basesFound;
    private int nearestX;
    private int nearestY;
    private int nearestZ;
    private int nearestCount;

    /** Base Finder, off until the player turns it on. */
    public BaseFinder() {
        super(
                "basefinder",
                "Base Finder",
                "Looks through nearby loaded blocks for chests and workstations, and tells you where they cluster.",
                Category.HUD);
        on(Events.TICK, this::tick);
        on(Events.WORLD, this::drawBeam);
        hud(new Readout());
    }

    @Override
    protected void onEnable() {
        sweeping = false;
        hasResult = false;
        cooldown = 0;
    }

    private void tick() {
        PlayerView player = system().game().player();
        if (player == null || player.isDead()) {
            return;
        }
        if (!sweeping) {
            if (cooldown > 0) {
                cooldown--;
                return;
            }
            start(player);
        }
        Blocks blocks = system().game().blocks();
        boolean countWeak = weak.get();
        for (int budget = speed.get(); budget > 0; budget--) {
            int state = blocks.at(curX, curY, curZ);
            if (state > Blocks.AIR) {
                byte kind = kind(blocks, state);
                if (kind == STRONG_TARGET || (kind == WEAK_TARGET && countWeak)) {
                    record(curX, curY, curZ);
                }
            }
            if (!advance()) {
                finish(player);
                return;
            }
        }
    }

    private void start(PlayerView player) {
        sweeping = true;
        sweepRadius = radius.get();
        int reach = height.get();
        int x = (int) Math.floor(player.x());
        int z = (int) Math.floor(player.z());
        int y = (int) Math.floor(player.y());
        minX = x - sweepRadius;
        maxX = x + sweepRadius;
        minZ = z - sweepRadius;
        maxZ = z + sweepRadius;
        minY = Math.max(MIN_Y, y - reach);
        maxY = Math.min(MAX_Y, y + reach);
        curX = minX;
        curZ = minZ;
        curY = minY;
        cellSide = ((2 * sweepRadius) >> CELL_SHIFT) + 1;
        Arrays.fill(counts, 0, cellSide * cellSide, 0);
        Arrays.fill(sumX, 0, cellSide * cellSide, 0);
        Arrays.fill(sumY, 0, cellSide * cellSide, 0);
        Arrays.fill(sumZ, 0, cellSide * cellSide, 0);
    }

    /** Moves to the next block of the sweep; false when there are no more. */
    private boolean advance() {
        if (++curY > maxY) {
            curY = minY;
            if (++curZ > maxZ) {
                curZ = minZ;
                return ++curX <= maxX;
            }
        }
        return true;
    }

    private void record(int x, int y, int z) {
        int cell = ((x - minX) >> CELL_SHIFT) * cellSide + ((z - minZ) >> CELL_SHIFT);
        counts[cell]++;
        sumX[cell] += x - minX;
        sumY[cell] += y - minY;
        sumZ[cell] += z - minZ;
    }

    private void finish(PlayerView player) {
        sweeping = false;
        cooldown = RESCAN_DELAY_TICKS;
        int needed = minimum.get();
        double playerX = player.x();
        double playerZ = player.z();
        int found = 0;
        double best = Double.MAX_VALUE;
        for (int i = 0; i < cellSide * cellSide; i++) {
            int count = counts[i];
            if (count < needed) {
                continue;
            }
            found++;
            int x = minX + sumX[i] / count;
            int y = minY + sumY[i] / count;
            int z = minZ + sumZ[i] / count;
            double dx = x - playerX;
            double dz = z - playerZ;
            double distance = dx * dx + dz * dz;
            if (distance < best) {
                best = distance;
                nearestX = x;
                nearestY = y;
                nearestZ = z;
                nearestCount = count;
            }
        }
        basesFound = found;
        hasResult = true;
    }

    /** A beam over the nearest base, drawn into the world every frame. Render thread. */
    private void drawBeam(WorldCanvas canvas) {
        if (beam.get() && hasResult && basesFound > 0) {
            canvas.beam(nearestX, nearestY, nearestZ, BEAM_COLOR);
        }
    }

    /** What a block state is, remembered so each state is only looked up once. */
    private byte kind(Blocks blocks, int state) {
        if (state < kinds.length) {
            byte known = kinds[state];
            if (known != UNSEEN) {
                return known;
            }
        }
        byte kind = classify(blocks.itemId(state));
        if (state < MAX_CACHED_STATE) {
            if (state >= kinds.length) {
                kinds = Arrays.copyOf(kinds, Math.min(MAX_CACHED_STATE, Math.max(state + 1, kinds.length * 2)));
            }
            kinds[state] = kind;
        }
        return kind;
    }

    static byte classify(String itemId) {
        if (STRONG.contains(itemId) || itemId.endsWith("shulker_box")) {
            return STRONG_TARGET;
        }
        if (WEAK.contains(itemId) || itemId.endsWith("_bed")) {
            return WEAK_TARGET;
        }
        return NOT_A_TARGET;
    }

    /** The compass point of {@code dx, dz} from the player: x is east, z is south. */
    static String compass(double dx, double dz) {
        double bearing = Math.toDegrees(Math.atan2(dx, -dz));
        if (bearing < 0) {
            bearing += 360;
        }
        return DIRECTIONS[(int) ((bearing + 22.5) / 45) % DIRECTIONS.length];
    }

    /** The line on the HUD. Its text is only rebuilt when a number in it changes. */
    private final class Readout extends HudElement {

        private String text = "";
        private int shownBases = -1;
        private int shownDistance = -1;
        private int shownCount = -1;
        private String shownDirection = "";

        Readout() {
            super("readout", "Base finder", Anchor.BOTTOM, 0, 100);
        }

        @Override
        public boolean isVisible() {
            return system().game().player() != null;
        }

        @Override
        public boolean isPlaceable() {
            return true;
        }

        @Override
        public int width(HudCanvas canvas) {
            return canvas.textWidth(WIDEST);
        }

        @Override
        public int height(HudCanvas canvas) {
            return canvas.lineHeight();
        }

        @Override
        public void draw(HudCanvas canvas) {
            PlayerView player = system().game().player();
            if (player == null) {
                if (canvas.editing()) {
                    canvas.text("Bases: 2 | nearest 54 blocks NE (7)", 0, 0, Tone.WARNING);
                }
                return;
            }
            if (!hasResult) {
                canvas.text("Base Finder: looking...", 0, 0, Tone.TEXT);
                return;
            }
            if (basesFound == 0) {
                canvas.text("No bases nearby", 0, 0, Tone.TEXT);
                return;
            }
            double dx = nearestX - player.x();
            double dz = nearestZ - player.z();
            int distance = (int) Math.round(Math.sqrt(dx * dx + dz * dz));
            String direction = compass(dx, dz);
            if (basesFound != shownBases
                    || distance != shownDistance
                    || nearestCount != shownCount
                    || !direction.equals(shownDirection)) {
                shownBases = basesFound;
                shownDistance = distance;
                shownCount = nearestCount;
                shownDirection = direction;
                text = "Bases: " + basesFound + " | nearest " + distance + " blocks " + direction + " (" + nearestCount
                        + ")";
            }
            canvas.text(text, 0, 0, Tone.WARNING);
        }
    }
}
