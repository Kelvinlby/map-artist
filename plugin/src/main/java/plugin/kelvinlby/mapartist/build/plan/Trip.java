package plugin.kelvinlby.mapartist.build.plan;

/** One trip (build-paradigm.md §5): standing rows {@code firstRow .. lastRow} (inclusive) with one static world. */
public record Trip(int index, int firstRow, int lastRow) {
	public int rows() { return lastRow - firstRow + 1; }
}
