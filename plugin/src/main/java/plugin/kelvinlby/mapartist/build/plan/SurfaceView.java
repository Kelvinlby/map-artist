package plugin.kelvinlby.mapartist.build.plan;

/** Read access to the world's columns by map pixel. Returns null when the chunk is not loaded. */
@FunctionalInterface
public interface SurfaceView {
	Surface at(int px, int py);
}
