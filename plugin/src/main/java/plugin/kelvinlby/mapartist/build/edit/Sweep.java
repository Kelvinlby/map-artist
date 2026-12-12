package plugin.kelvinlby.mapartist.build.edit;

import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.geom.Vec3;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The printer sweep's rules that need no game (build-state-machine.md §5.3): where a block may go without walling in
 * the bot, the cells a walk passes through, and which item the block hotbar slots take next. Pure, JUnit-tested.
 */
public final class Sweep {
	/** Half the player's width, plus a margin. */
	static final double BODY = 0.35;

	private Sweep() {
	}

	/**
	 * Whether a block may go into cell {@code p} while the bot stands with its feet in block row {@code feet} at
	 * {@code botZ}: anything above its head or below its feet; at feet or head height only north of the bot's body
	 * (the band is worked north to south, so what it places is behind it) and off the walker's route.
	 *
	 * @param route cells of the route as {@link BlockPos#asLong}(x, 0, z), see {@link #routeCells}
	 */
	public static boolean allowed(BlockPos p, int feet, double botZ, Set<Long> route) {
		if (!bodyHeight(p, feet)) return true;
		if (p.getZ() >= (int) Math.floor(botZ - 0.3)) return false;
		return !route.contains(BlockPos.asLong(p.getX(), 0, p.getZ()));
	}

	/** Whether a block in cell {@code p} would stand at the feet or head height of a bot with its feet in row {@code feet}. */
	public static boolean bodyHeight(BlockPos p, int feet) {
		return p.getY() >= feet && p.getY() <= feet + 1;
	}

	/**
	 * The cells a walk along {@code points} passes through, with the body's width either side, as
	 * {@link BlockPos#asLong}(x, 0, z).
	 */
	public static Set<Long> routeCells(List<Vec3> points) {
		Set<Long> out = new HashSet<>();
		for (int i = 0; i < points.size(); i++) {
			Vec3 a = points.get(i), b = i + 1 < points.size() ? points.get(i + 1) : a;
			int n = Math.max(1, (int) Math.ceil(Math.hypot(b.x() - a.x(), b.z() - a.z()) / 0.25));
			for (int k = 0; k <= n; k++) {
				double x = a.x() + (b.x() - a.x()) * k / n, z = a.z() + (b.z() - a.z()) * k / n;
				for (double dx = -BODY; dx <= BODY; dx += 2 * BODY)
					for (double dz = -BODY; dz <= BODY; dz += 2 * BODY)
						out.add(BlockPos.asLong((int) Math.floor(x + dx), 0, (int) Math.floor(z + dz)));
			}
		}
		return out;
	}

	/** A move into the block hotbar: {@code item} into {@code slot} (an index of the slots given to {@link #stage}). */
	public record Stage(String item, int slot) {}

	/**
	 * Which item the block hotbar slots take next. {@code held} is the item key in each slot (null: empty, "?": a slot
	 * the edit may not use), {@code demand} item key -> placements waiting for it, {@code carried} whether a stack of
	 * the key is in the main inventory. The item wanted most that is not in a slot moves into the empty slot or the one
	 * wanted least, and only when that one is wanted less. Null when nothing should move.
	 */
	public static Stage stage(String[] held, Map<String, Integer> demand, java.util.function.Predicate<String> carried) {
		String want = null;
		int wantN = 0;
		for (Map.Entry<String, Integer> e : demand.entrySet()) {
			boolean in = false;
			for (String h : held) in |= e.getKey().equals(h);
			if (!in && e.getValue() > wantN && carried.test(e.getKey())) {
				want = e.getKey();
				wantN = e.getValue();
			}
		}
		if (want == null) return null;
		int target = -1, targetN = Integer.MAX_VALUE;
		for (int i = 0; i < held.length; i++) {
			if ("?".equals(held[i])) continue;
			int n = held[i] == null ? -1 : demand.getOrDefault(held[i], 0);
			if (n < targetN) {
				targetN = n;
				target = i;
			}
		}
		return target < 0 || targetN >= wantN ? null : new Stage(want, target);
	}
}
