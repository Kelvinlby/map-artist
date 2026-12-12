package plugin.kelvinlby.mapartist.build.edit;

import plugin.kelvinlby.mapartist.build.BuildContext;
import plugin.kelvinlby.mapartist.build.plan.ColumnEdit;
import plugin.kelvinlby.mapartist.build.plan.MapGeometry;
import plugin.kelvinlby.mapartist.build.plan.Surface;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * AUDIT (§5.4): re-read every edited column from the WorldView with map surface semantics and return those that do not
 * match. Keeps per-column round counts; a column wrong after 3 rounds is dropped from the result and reported once
 * (warning), VERIFY catches its pixels. Columns in unloaded chunks are returned (to retry).
 *
 * <p>A column matches when its surface is at the wanted level with the wanted color ({@code ANY}: any color); a dead
 * column is not audited (the editor checks it with BuildPlanner#holdsPlaced).
 */
public final class Audit {
	/** Failed rounds after which a column is given up. */
	public static final int MAX_ROUNDS = 3;

	private final BuildContext ctx;
	private final Map<Integer, Integer> rounds = new HashMap<>();
	private final Set<Integer> dropped = new HashSet<>();

	public Audit(BuildContext ctx) {
		this.ctx = ctx;
	}

	public List<ColumnEdit> mismatches(List<ColumnEdit> edits) {
		List<ColumnEdit> out = new ArrayList<>();
		for (ColumnEdit e : edits) {
			// dead columns are only recycling: their pixels are on the map already, and one out of reach (behind the
			// band) is harmless where it stands
			if (e.dead() || dropped.contains(e.key())) continue;
			Surface s = ctx.world.at(MapGeometry.px(e.key()), MapGeometry.py(e.key()));
			if (s == null) {
				out.add(e);
				continue;
			}
			if (matches(e, s)) {
				rounds.remove(e.key());
				continue;
			}
			int n = rounds.merge(e.key(), 1, Integer::sum);
			if (n >= MAX_ROUNDS) {
				dropped.add(e.key());
				rounds.remove(e.key());
				ctx.reporter.warn("column still wrong after " + MAX_ROUNDS + " edits",
					Map.of("px", MapGeometry.px(e.key()), "py", MapGeometry.py(e.key()), "level", s.level(), "color", s.color(),
						"wantLevel", e.want().level(), "wantColor", e.want().color(), "dead", e.dead()));
				continue;
			}
			out.add(e);
		}
		return out;
	}

	/** Whether a column read with map surface semantics meets the edit. */
	public static boolean matches(ColumnEdit e, Surface s) {
		if (e.dead()) return s.level() <= 1;
		return s.level() == e.want().level() && (e.want().any() || s.color() == e.want().color());
	}

	/** Keys given up on (wrong after {@link #MAX_ROUNDS} rounds). */
	public Set<Integer> dropped() {
		return Set.copyOf(dropped);
	}
}
