package plugin.kelvinlby.mapartist.build.service;

import com.zenith.cache.data.entity.EntityPlayer;
import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.build.io.Inventory;

import java.util.function.BooleanSupplier;

import static com.zenith.Globals.BOT;
import static com.zenith.Globals.CACHE;

/**
 * Eats from the food slot (hotbar 7) until {@code enough} holds (§6.3), then selects hotbar 0. Never with a container
 * open; never selects hotbar 8 (selecting 7 is itself the deselection when the map was in hand). FAILED with missingItem
 * {@link Items#FOOD} when the food slot is empty and more is needed.
 */
public final class Eat implements Activity {
	private static final int BITE_TIMEOUT_TICKS = 60, MAX_RETRIES = 3;

	private final BooleanSupplier enough;
	private int waitTicks, biteTicks, retries;
	private int foodBefore = -1, countBefore = -1;
	private boolean finishing;
	private String failure, missing;

	public Eat(BooleanSupplier enough) {
		this.enough = enough;
	}

	/** Eat while one more item fits without waste: until {@code food > 20 - nutrition}. */
	public static Eat noWaste() {
		return new Eat(() -> food() > 20 - Math.max(1, Inventory.foodNutrition()));
	}

	/** Eat until the hunger bar is full (low health: regenerate on saturation). */
	public static Eat toFull() {
		return new Eat(() -> food() >= 20);
	}

	static int food() {
		EntityPlayer p = CACHE.getPlayerCache().getThePlayer();
		return p == null ? 20 : p.getFood();
	}

	@Override
	public Status tick() {
		if (failure != null) return Status.FAILED;
		if (Hands.containerOpen()) {
			Hands.still(this);
			if (++waitTicks > 100) return fail("a container is open", null);
			return Status.RUNNING;
		}
		if (finishing || (!BOT.isUsingItem() && enough.getAsBoolean())) {
			finishing = true;
			Hands.still(this);
			return Hands.select(this, Hands.PICKAXE) ? Status.DONE : Status.RUNNING;
		}
		if (Inventory.food() <= 0) {
			finishing = true;
			return fail("no food carried", Items.FOOD);
		}
		if (!Hands.select(this, Hands.FOOD)) {
			Hands.still(this);
			return Status.RUNNING;
		}
		int food = food(), count = Inventory.food();
		if (foodBefore < 0) {
			foodBefore = food;
			countBefore = count;
			biteTicks = 0;
		}
		if (count < countBefore || food > foodBefore) {
			// One item eaten: the next one starts from here
			foodBefore = -1;
			retries = 0;
			Hands.still(this);
			return Status.RUNNING;
		}
		if (++biteTicks > BITE_TIMEOUT_TICKS) {
			foodBefore = -1;
			if (++retries > MAX_RETRIES) return fail("eating does not progress", null);
		}
		Hands.use(this);
		return Status.RUNNING;
	}

	private Status fail(String reason, String item) {
		failure = reason;
		missing = item;
		Hands.select(this, Hands.PICKAXE);
		return Status.FAILED;
	}

	@Override public String failure() { return failure; }
	@Override public String missingItem() { return missing; }
	@Override public boolean atSafePoint() { return !BOT.isUsingItem(); }

	@Override
	public void abort() {
		Hands.still(this);
		Hands.select(this, Hands.PICKAXE);
	}
}
