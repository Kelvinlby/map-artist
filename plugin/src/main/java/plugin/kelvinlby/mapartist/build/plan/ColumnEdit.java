package plugin.kelvinlby.mapartist.build.plan;

/**
 * One column to edit in a load: pixel key, the requirement, and why. {@code dead} = recycling a column no later row needs
 * (mine it down to level 1, the untouched ground height; {@code want} is then (1, ANY)).
 */
public record ColumnEdit(int key, ColumnReq want, boolean dead) {}
