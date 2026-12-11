package plugin.kelvinlby.mapartist.build.plan;

import java.util.List;
import java.util.Map;

/**
 * One depot round trip of a trip (build-state-machine.md §5.2): the columns to edit in order (one contiguous arc segment,
 * worked in ~4-column slices, north to south within a slice), the items to withdraw at RESTOCK (item id -> count, an
 * estimate plus margin), and the standing block south of the segment where TO_BAND walks.
 */
public record Load(int index, List<ColumnEdit> edits, Map<String, Integer> withdraw, int approachPx, int approachPy) {}
