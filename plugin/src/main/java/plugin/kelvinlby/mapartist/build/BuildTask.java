package plugin.kelvinlby.mapartist.build;

import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The task input (build-state-machine.md §1), stored in {@code task.json}. {@code PUT /v2/task} carries only the
 * blueprint, the palette and the settings; {@link Yard#apply} fills in the site (platform, chests, stations, filler,
 * {@code settings.airplace}) from the agent's local config, so no coordinate ever crosses the API.
 * Public mutable fields, deserialized with Gson. Positions are block positions; a station is used from within reach.
 */
public class BuildTask {
	public String taskId = "";
	/** The name the finished map gets at the anvil (the website's name for the task); null or blank: not renamed. */
	public String name;
	/** 16384 bytes, base64: {@code colorId * 4 + shade} (0 LOW, 1 NORMAL, 2 HIGH), indexed {@code x + 128 * y}. */
	public String blueprint = "";
	/**
	 * Map color id -> {@code color:N} (any block of that color, the usual case) or one block item id that gives the color
	 * ({@code minecraft:red_concrete}). An empty palette in a request means a token for every color the blueprint uses.
	 */
	public Map<Integer, String> palette = new LinkedHashMap<>();
	public Platform platform = new Platform();
	/** Where the restock chests are (the agent's config); what each holds is read at PREPARE.SURVEY. */
	public java.util.List<BlockPos> chestSpots = new java.util.ArrayList<>();
	/**
	 * Key (a palette value, the filler, {@code minecraft:map}, {@code minecraft:glass_pane}) -> the chest it is taken from
	 * and put back into, chosen at PREPARE.SURVEY from what the chests hold. A key no chest holds may have an empty chest.
	 */
	public Map<String, BlockPos> restockChests = new LinkedHashMap<>();
	/** Item id used as filler (supports and references; any non-NONE block). */
	public String filler = "minecraft:resin_block";
	/** The bot's original items go here; tools and totems come from here. */
	public BlockPos dumpChest;
	public BlockPos foodChest;
	public BlockPos productChest;
	public BlockPos cartographyTable;
	/** The anvil the locked map is renamed at (an anvil, chipped or damaged); renaming is skipped while none stands there. */
	public BlockPos anvil;
	/** The feet block for mending; its lever is in this block or the one above. Null when no tool has mending. */
	public BlockPos xpBath;
	/** The xp bath runs while its lever is off (platform.xpLeverInverted). */
	public boolean xpLeverInverted;
	public BlockPos spawnPoint;
	public BuildSettings settings = new BuildSettings();

	public static class Platform {
		/** Map cell: the map covers X [128a-64, 128a+63], Z [128b-64, 128b+63]. */
		public int a, b;
		/**
		 * Y of the floor block (ground, or a platform of any block). The build uses groundY-1 .. groundY+2 (digging into
		 * the floor), or with {@code settings.airplace} the four blocks above it (the floor untouched).
		 */
		public int groundY;
	}

	/** Decoded blueprint; throws IllegalArgumentException when not 16384 bytes of base64. */
	public byte[] blueprintBytes() {
		byte[] bytes = Base64.getDecoder().decode(blueprint);
		if (bytes.length != 128 * 128) throw new IllegalArgumentException("blueprint must be 16384 bytes, got " + bytes.length);
		return bytes;
	}

	public Cell cell() {
		boolean air = settings != null && settings.airplace;
		return air ? new Cell(platform.a, platform.b, platform.groundY + 2, true) : new Cell(platform.a, platform.b, platform.groundY);
	}
}
