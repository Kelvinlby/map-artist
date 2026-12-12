package plugin.kelvinlby.mapartist.build;

import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.geom.Vec3;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Strips world coordinates from what leaves the agent (task events, the paused reason): the website must never learn
 * where the platform is. Failure texts are written for the local log and often name a block ("could not reach the
 * container at 254, -60, 66"); the log keeps them whole, the API gets {@code (position)} instead. Map-relative numbers
 * (pixel, row, level) are not positions and pass as JSON numbers.
 */
public final class Redact {
	private Redact() {}

	public static final String POSITION = "(position)";
	/** Two or three numbers in a row, comma or space separated ("x, y, z", "x z", "x ~ z"), or a bracketed block. */
	private static final Pattern NUMBERS = Pattern.compile(
		"\\[?(?<![\\w.])-?\\d+(?:\\.\\d+)?(?:,\\s*|\\s+)(?:-?\\d+(?:\\.\\d+)?|~)(?:(?:,\\s*|\\s+)-?\\d+(?:\\.\\d+)?)?(?![\\w.])]?");
	/** Record-style fields: {@code x=12}, {@code z=-3.5}. */
	private static final Pattern KEYED = Pattern.compile("\\b[xyz]=-?\\d+(?:\\.\\d+)?");

	public static String text(String s) {
		if (s == null) return null;
		return NUMBERS.matcher(KEYED.matcher(s).replaceAll(POSITION)).replaceAll(POSITION);
	}

	/** A copy of an event detail with every position removed: strings scrubbed, block and vector values replaced. */
	public static Object detail(Object d) {
		if (d == null || d instanceof Number || d instanceof Boolean) return d;
		if (d instanceof BlockPos || d instanceof Vec3) return POSITION;
		if (d instanceof CharSequence cs) return text(cs.toString());
		if (d instanceof Map<?, ?> m) {
			Map<String, Object> out = new LinkedHashMap<>();
			for (var e : m.entrySet()) out.put(text(String.valueOf(e.getKey())), detail(e.getValue()));
			return out;
		}
		if (d instanceof Collection<?> c) {
			List<Object> out = new ArrayList<>(c.size());
			for (Object o : c) out.add(detail(o));
			return out;
		}
		if (d instanceof int[] || d instanceof long[]) return d; // pixel index lists
		return text(String.valueOf(d));
	}
}
