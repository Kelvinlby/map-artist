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
		// filler, map, pane, then the palette by color id: R0..R4
		assertEquals(List.of("minecraft:resin_block", "minecraft:map", "minecraft:glass_pane", "minecraft:red_concrete", "minecraft:black_concrete"),
			List.copyOf(t.restockChests.keySet()));
		assertEquals(new BlockPos(258, -60, -62), t.restockChests.get("minecraft:resin_block"));
		assertEquals(new BlockPos(258, -60, -54), t.restockChests.get("minecraft:black_concrete"));
	}

	@Test
	void overflowColumnsAndPlatformFlags() {
		var p = platform();
		p.xpBath = true;
		p.airplace = true;
		assertEquals(new BlockPos(261, -60, -62), Yard.restockChest(p, 20));
		assertEquals(new BlockPos(264, -60, -60), Yard.restockChest(p, 41));
		BuildTask t = new BuildTask();
		t.palette = Map.of(28, "minecraft:resin_block"); // same item as the filler: one chest
		t.restockChests = Map.of("minecraft:dirt", new BlockPos(0, 0, 0)); // whatever a request carried is replaced
		Yard.apply(t, p);
		assertEquals(3, t.restockChests.size());
		assertEquals(new BlockPos(253, -60, -52), t.xpBath);
		assertTrue(t.settings.airplace);
		assertTrue(t.cell().airplace());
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
}
