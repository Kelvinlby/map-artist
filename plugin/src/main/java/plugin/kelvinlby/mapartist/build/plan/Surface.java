package plugin.kelvinlby.mapartist.build.plan;

import java.util.List;

/**
 * A column as the planner sees it, read with map surface semantics (build-state-machine.md §5.4).
 * {@code level} is the surface's planner level (may be outside 0..3 for a column nobody built yet; untouched ground is 1),
 * {@code color} the map color id of the top non-NONE block (fluid color if the top holds a fluid without a sturdy top).
 * {@code stack} is the item id of each block from level 0 (G-1) up to the surface, bottom to top, for slot accounting
 * and recycling; may be empty when unknown.
 */
public record Surface(int level, int color, List<String> stack) {}
