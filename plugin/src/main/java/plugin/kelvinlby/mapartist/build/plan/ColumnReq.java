package plugin.kelvinlby.mapartist.build.plan;

/** What a column must be during a trip: surface at planner {@code level} (0..3), top of map color {@code color} or {@link #ANY}. */
public record ColumnReq(int level, int color) {
	public static final int ANY = -1;
	public boolean any() { return color == ANY; }
}
