package plugin.kelvinlby.mapartist.build;

import org.junit.jupiter.api.Test;
import plugin.kelvinlby.mapartist.config.MapArtistConfig;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class YardTest {
	private static MapArtistConfig.Platform platform() {
		var p = new MapArtistConfig.Platform();
		p.configured = true;
		p.a = 2;
		p.b = -1;
		p.groundY = -61;
		return p;
	}

	@Test
	void stationsFollowThePlatformDoc() {
		BuildTask t = new BuildTask();
		t.palette = Map.of(29, "minecraft:black_concrete", 28, "minecraft:red_concrete");
		Yard.apply(t, platform());
		assertEquals(2, t.platform.a);
		assertEquals(-61, t.platform.groundY);
		assertEquals(new BlockPos(254, -60, -62), t.dumpChest);
		assertEquals(new BlockPos(254, -60, -56), t.cartographyTable);
		assertEquals(new BlockPos(254, -60, -48), t.spawnPoint);
		assertNull(t.xpBath);
		assertFalse(t.settings.airplace);
		// which chest holds what is read at SURVEY: no list in the config means the doc's grid of spots
		assertTrue(t.restockChests.isEmpty());
		assertEquals(Yard.GRID_CHESTS, t.chestSpots.size());
		assertEquals(new BlockPos(258, -60, -62), t.chestSpots.get(0));
		assertEquals(new BlockPos(258, -60, -54), t.chestSpots.get(4));
	}

	@Test
	void overflowColumnsAndPlatformFlags() {
		var p = platform();
		p.xpBath = true;
		p.airplace = true;
		assertEquals(new BlockPos(261, -60, -62), Yard.restockChest(p, 20));
		assertEquals(new BlockPos(264, -60, -60), Yard.restockChest(p, 41));
		BuildTask t = new BuildTask();
		t.palette = Map.of(28, "color:28");
		t.restockChests = Map.of("minecraft:dirt", new BlockPos(0, 0, 0)); // whatever a request carried is replaced
		Yard.apply(t, p);
		assertTrue(t.restockChests.isEmpty());
		assertEquals(new BlockPos(253, -60, -52), t.xpBath);
		assertTrue(t.settings.airplace);
		assertTrue(t.cell().airplace());
	}

	@Test
	void configuredChestListReplacesTheGrid() {
		var p = platform();
		p.restockChests = new java.util.ArrayList<>(List.of(new int[] {1, 2, 3}, new int[] {4, 5, 6}, new int[] {1, 2, 3}, new int[] {7}));
		assertEquals(List.of(new BlockPos(1, 2, 3), new BlockPos(4, 5, 6)), Yard.chestSpots(p));
	}

	@Test
	void assignTakesEachKeyFromTheChestHoldingMostOfIt() {
		BlockPos a = new BlockPos(0, 0, 0), b = new BlockPos(0, 0, 2), c = new BlockPos(0, 0, 4), d = new BlockPos(0, 0, 6);
		List<TaskRecord.ChestRead> chests = List.of(
			new TaskRecord.ChestRead(a, Map.of("color:28", 64, "minecraft:resin_block", 640)),
			new TaskRecord.ChestRead(b, Map.of("color:28", 1728)),
			new TaskRecord.ChestRead(c, Map.of()),
			new TaskRecord.ChestRead(d, Map.of("minecraft:map", 3)));
		Map<String, BlockPos> got = Yard.assign(List.of("minecraft:resin_block", "minecraft:map", "minecraft:glass_pane", "color:28", "color:29"), chests);
		assertEquals(a, got.get("minecraft:resin_block"));
		assertEquals(d, got.get("minecraft:map"));
		assertEquals(b, got.get("color:28"));
		assertEquals(c, got.get("minecraft:glass_pane")); // held nowhere: the one empty chest, first come
		assertNull(got.get("color:29")); // no empty chest left
		assertEquals(a, Yard.another("color:28", b, chests));
		assertNull(Yard.another("color:29", null, chests));
	}

	@Test
	void redactRemovesPositionsOnly() {
		assertEquals("could not reach the container at (position)", Redact.text("could not reach the container at 254, -60, 66"));
		assertEquals("walk to (position): STUCK", Redact.text("walk to 12 ~ -40: STUCK"));
		assertEquals("unbreakable block at (position)", Redact.text("unbreakable block at [1, 2, 3]"));
		assertEquals("Goal[(position), (position)]", Redact.text("Goal[x=1, z=-2.5]"));
		assertEquals("pixels still wrong after 3 rounds", Redact.text("pixels still wrong after 3 rounds"));
		assertEquals("missing minecraft:red_concrete", Redact.text("missing minecraft:red_concrete"));
		assertEquals(Map.of("drops", List.of("3 minecraft:dirt at (position)"), "px", 5),
			Redact.detail(Map.of("drops", List.of("3 minecraft:dirt at 1, -60, 4"), "px", 5)));
		assertEquals(Redact.POSITION, Redact.detail(new BlockPos(1, 2, 3)));
	}

	@Test
	void configuredStationsReplaceTheirStandardSpots() {
		var p = platform();
		p.xpBath = true;
		p.stations.anvil = new int[] {254, -60, -57};
		p.stations.xpBath = new int[] {253, -60, -53};
		BuildTask t = new BuildTask();
		Yard.apply(t, p);
		assertEquals(new BlockPos(254, -60, -57), t.anvil);
		assertEquals(new BlockPos(253, -60, -53), t.xpBath);
		// the rest keep the standard layout
		assertEquals(new BlockPos(254, -60, -62), t.dumpChest);
		assertEquals(new BlockPos(254, -60, -56), t.cartographyTable);
		// no xp bath: none, wherever it was configured
		p.xpBath = false;
		BuildTask u = new BuildTask();
		Yard.apply(u, p);
		assertNull(u.xpBath);
	}
}
