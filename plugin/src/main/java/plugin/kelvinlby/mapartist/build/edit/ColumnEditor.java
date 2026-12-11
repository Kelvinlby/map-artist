package plugin.kelvinlby.mapartist.build.edit;

import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.build.BuildContext;
import plugin.kelvinlby.mapartist.build.plan.ColumnEdit;

import java.util.List;

/**
 * EDIT of one load (build-state-machine.md §5.3): for each column in order, mine from the top down, place supports
 * bottom-up (filler first: dirt from dug ground, then the filler item, then only colors with a surplus), place the
 * color last, always clicking the UP face of the block below. Never places a NONE-color block. Walks into the band
 * from the south as the north part gets done (Walker with mine/place on). Safe point between columns.
 * Counts placed/mined in {@code record.counters}. FAILED with missingItem when a needed block is not carried
 * (the machine goes back to the depot); "inventory full" when mining has no free slot (finish the column first).
 */
public final class ColumnEditor implements Activity {
	public ColumnEditor(BuildContext ctx, List<ColumnEdit> edits) { throw new UnsupportedOperationException("TODO edit"); }

	/** Columns not finished yet (for resuming after an interrupt: a new editor gets these). */
	public List<ColumnEdit> remaining() { throw new UnsupportedOperationException("TODO edit"); }

	@Override public Status tick() { throw new UnsupportedOperationException("TODO edit"); }
	@Override public void abort() { throw new UnsupportedOperationException("TODO edit"); }
}
