package plugin.kelvinlby.mapartist.build.plan;

/**
 * One column to edit in a load: pixel key, the requirement, and why. {@code dead} = recycling a column no later row needs
 * (every placed block mined out, a block sunk into the ground at level 1 too, and a hole filled with dirt when some is
 * carried: BuildPlanner#holdsPlaced; {@code want} is then (floor, ANY)).
 */
public record ColumnEdit(int key, ColumnReq want, boolean dead) {}
