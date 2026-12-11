package plugin.kelvinlby.mapartist.build.edit;

import plugin.kelvinlby.mapartist.build.BuildContext;
import plugin.kelvinlby.mapartist.build.plan.ColumnEdit;

import java.util.List;

/**
 * AUDIT (§5.4): re-read every edited column from the WorldView with map surface semantics and return those that do not
 * match. Keeps per-column round counts; a column wrong after 3 rounds is dropped from the result and reported once
 * (warning), VERIFY catches its pixels. Columns in unloaded chunks are returned (to retry).
 */
public final class Audit {
	public Audit(BuildContext ctx) { throw new UnsupportedOperationException("TODO edit"); }

	public List<ColumnEdit> mismatches(List<ColumnEdit> edits) { throw new UnsupportedOperationException("TODO edit"); }
}
