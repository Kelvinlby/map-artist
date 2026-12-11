package plugin.kelvinlby.mapartist.navigate.walk;

import com.zenith.mc.block.BlockRegistry;
import com.zenith.mc.block.BlockTags;
import com.zenith.mc.block.FluidState;
import com.zenith.mc.block.properties.api.BlockStateProperties;
import plugin.kelvinlby.mapartist.navigate.geom.AABB;
import plugin.kelvinlby.mapartist.navigate.geom.Direction;
import plugin.kelvinlby.mapartist.navigate.geom.Mth;
import plugin.kelvinlby.mapartist.navigate.geom.Vec3;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The vanilla player's movement on land, one client tick at a time, as Minecraft 26.3 runs it: {@code LocalPlayer.aiStep}
 * (the crouching pose read from last tick's shift key, sprint start and stop), {@code LivingEntity.aiStep} (tiny
 * velocities zeroed, {@code LocalPlayer.modifyInput}'s 0.98, sneaking speed and square-movement factor, jumps with their
 * 10-tick {@code noJumpDelay}), {@code travelInAir} ({@code getFrictionInfluencedSpeed}: ground acceleration
 * {@code speed * 0.216 / friction^3}, air acceleration 0.02 or 0.026 sprinting; {@code handleOnClimbable}'s clamps and
 * the 0.2 climb, gravity, friction), {@code Entity.move} ({@code Player.maybeBackOffFromEdge}, collisions in vanilla's
 * axis order against the blocks' real shapes, the 0.6 step, {@code restituteMovementAfterCollisions}' landing and
 * bounce, soul sand and honey) and {@code Player.updatePlayerPose} (standing, crouching, or crawling where nothing else
 * fits). Attributes the model has no parameter for are at their defaults.
 *
 * <p>Scaffolding collides as vanilla's entity shape context has it: its top only under feet above it and not sneaking
 * (sneaking descends through it), a hanging bottom block's 2-pixel floor once the feet are above its base, nothing
 * otherwise - so it is climbed on the jump key, sneaked down, and stood on from above.
 *
 * <p>Water as {@code travelInWater} has it: 0.02 of acceleration under 0.8 drag, sinking at a sixteenth of gravity, the
 * jump key swimming up (or jumping, standing in water no deeper than 0.4), sneak sinking, no sprint, the 0.3 hop out
 * against a bank ({@code jumpOutOfFluid}), and every tick in it clearing the fall; its current pushing as vanilla's
 * {@code FlowingFluid.getFlow}. A falling column (a waterfall) is never entered.
 *
 * <p>Out of it: lava (never entered), entities' collisions, cobwebs, powder snow and berry bushes (never walked into),
 * and slime's stepping drag. The planner prices its moves with it and the controller times its jumps with it; both read
 * the world through a {@link BlockSource}. Ported from Singularity; the shapes are ZenithProxy's collision boxes.
 */
public final class WalkPhysics {
	public static final double WIDTH = 0.6;
	private static final double HALF = WIDTH / 2;
	private static final double EPSILON = 1.0E-7;

	private WalkPhysics() {
	}

	/** The player's poses on land, with the box height and eye height of each. */
	public enum Pose {
		STANDING(1.8, 1.62),
		CROUCHING(1.5, 1.27),
		/** Vanilla's swimming pose: swum in (sprinting in water), and crawled in out of water under a 1-high ceiling. */
		CRAWLING(0.6, 0.4);

		public final double height, eye;

		Pose(double height, double eye) {
			this.height = height;
			this.eye = eye;
		}
	}

	/**
	 * What the movement depends on besides the world: the movement speed attribute without the sprint's 30% (speed and
	 * slowness effects in), the jump strength attribute (0.42) and Jump Boost's extra ({@code 0.1 * (amplifier + 1)}),
	 * gravity (0.08), step height (0.6), the sneaking speed attribute (0.3), and whether the hunger bar allows sprinting.
	 */
	public record Params(double walkSpeed, double jumpStrength, double jumpBoost, double gravity, double stepHeight,
						 double sneakSpeed, boolean canSprint) {
		public static final Params VANILLA = new Params(0.1, 0.42, 0, 0.08, 0.6, 0.3, true);

		/** The jump's take-off speed off a block that does not change it (honey halves it). */
		public double jumpVelocity() {
			return jumpStrength + jumpBoost;
		}
	}

	/**
	 * One tick's keys: the yaw they turn with, W/S ({@code forward} 1/-1), A/D ({@code strafe} 1 = left), jump, sneak, sprint,
	 * and the pitch looked at - which only a swimmer's movement reads (up or down the water).
	 */
	public record Input(float yaw, int forward, int strafe, boolean jump, boolean sneak, boolean sprint, float pitch) {
		public static final Input NONE = new Input(0, 0, 0, false, false, false);

		/** The same keys turned to {@code yaw}. */
		public Input withYaw(float yaw) {
			return new Input(yaw, forward, strafe, jump, sneak, sprint, pitch);
		}

		/** Looking level. */
		public Input(float yaw, int forward, int strafe, boolean jump, boolean sneak, boolean sprint) {
			this(yaw, forward, strafe, jump, sneak, sprint, 0);
		}
	}

	/** A player's air supply, in ticks: one less each tick with the eyes under water, four more each tick out of it. */
	public static final int MAX_AIR = 300;

	/** The player's movement state between ticks. */
	public static final class Body {
		public double x, y, z, vx, vy, vz;
		public boolean onGround, horizontalCollision, collidedSoftly, sprinting;
		/** Last tick's shift key ({@code isShiftKeyDown}), which this tick's sneaking pose is read from. */
		public boolean sneakInput;
		public boolean inSneakingPose;
		public Pose pose = Pose.STANDING;
		public double fallDistance;
		public int jumpCooldown;
		/** Vanilla's swimming flag (sprinting in water, in the 0.6-high pose), and the eyes under water this tick. */
		public boolean swimming, submerged;
		public int air = MAX_AIR;

		public Body() {
		}

		/** Standing still on the ground: falling at the speed one tick of gravity gives, as every tick on the ground does. */
		public Body(double x, double y, double z) {
			this.x = x;
			this.y = y;
			this.z = z;
			vy = -0.0784;
			onGround = true;
		}

		public Body copy() {
			Body b = new Body();
			b.x = x;
			b.y = y;
			b.z = z;
			b.vx = vx;
			b.vy = vy;
			b.vz = vz;
			b.onGround = onGround;
			b.horizontalCollision = horizontalCollision;
			b.collidedSoftly = collidedSoftly;
			b.sprinting = sprinting;
			b.sneakInput = sneakInput;
			b.inSneakingPose = inSneakingPose;
			b.pose = pose;
			b.fallDistance = fallDistance;
			b.jumpCooldown = jumpCooldown;
			b.swimming = swimming;
			b.submerged = submerged;
			b.air = air;
			return b;
		}

		public Vec3 pos() {
			return new Vec3(x, y, z);
		}

		public double horizontalSpeed() {
			return Math.sqrt(vx * vx + vz * vz);
		}

		public AABB box() {
			return box(pose);
		}

		public AABB box(Pose p) {
			return new AABB(x - HALF, y, z - HALF, x + HALF, y + p.height, z + HALF);
		}

		@Override
		public String toString() {
			return String.format("(%.3f, %.3f, %.3f) v(%.3f, %.3f, %.3f)%s%s%s %s%s", x, y, z, vx, vy, vz, onGround ? " ground" : "",
				sprinting ? " sprint" : "", swimming ? " swim" : "", pose, air < MAX_AIR ? " air " + air : "");
		}
	}

	// Tick

	/** Advances {@code b} by one client tick of {@code in}. */
	public static void tick(BlockSource world, Params p, Body b, Input in) {
		// Entity.baseTick: the water touched this tick, which pushes along its current and clears the fall.
		double fluid = pushByWater(world, b);
		boolean water = fluid >= 0;
		if (water) b.fallDistance = 0;
		// The eyes in water, the air and updateSwimming: swimming starts sprinting with the eyes under water, in water, and
		// goes on while sprinting and touching water.
		b.submerged = eyesUnderWater(world, b);
		b.air = b.submerged ? b.air - 1 : Math.min(b.air + 4, MAX_AIR);
		b.swimming = b.swimming ? b.sprinting && water
			: b.sprinting && b.submerged && States.water(world.state(Mth.floor(b.x), Mth.floor(b.y), Mth.floor(b.z)));

		// LocalPlayer.aiStep: the crouching that slows is decided from last tick's sneak key, before the keys are read.
		b.inSneakingPose = !b.swimming && fits(world, b, Pose.CROUCHING, b.sneakInput) && (b.sneakInput || !fits(world, b, Pose.STANDING, b.sneakInput));
		b.sneakInput = in.sneak();
		// The swimming pose slows only out of water (crawling).
		boolean slowDown = b.inSneakingPose || b.pose == Pose.CRAWLING && !water;
		// isSprintingPossible: never in shallow water (touching it, the eyes out of it).
		boolean canSprint = p.canSprint() && !(water && !b.submerged);
		if (!b.sprinting && in.forward() > 0 && canSprint && (!slowDown || b.submerged) && in.sprint()) b.sprinting = true;
		if (b.sprinting) {
			boolean stop = b.swimming
				? !p.canSprint() || !water || in.forward() <= 0 && !b.onGround && !in.sneak()
				: in.forward() <= 0 || !canSprint || b.horizontalCollision && !b.collidedSoftly;
			if (stop) b.sprinting = false;
		}
		if (water && in.sneak()) b.vy -= 0.04F; // goDownInWater

		// LivingEntity.aiStep
		if (b.jumpCooldown > 0) b.jumpCooldown--;
		if (b.vx * b.vx + b.vz * b.vz < 9.0E-6) {
			b.vx = 0;
			b.vz = 0;
		}
		if (Math.abs(b.vy) < 0.003) b.vy = 0;

		float sideways = 0, forward = 0;
		float len = (float) Math.sqrt(in.strafe() * in.strafe() + in.forward() * in.forward());
		if (len > 0) {
			// KeyboardInput's normalized vector, then LocalPlayer.modifyInput.
			float sx = in.strafe() / len * 0.98F, fz = in.forward() / len * 0.98F;
			if (slowDown) {
				sx *= (float) p.sneakSpeed();
				fz *= (float) p.sneakSpeed();
			}
			float f = (float) Math.sqrt(sx * sx + fz * fz);
			if (f > 0) {
				float ux = sx / f, uz = fz / f;
				float ax = Math.abs(ux), az = Math.abs(uz);
				float ratio = az > ax ? ax / az : az / ax;
				float h = Math.min(f * Mth.sqrt(1 + ratio * ratio), 1);
				sideways = ux * h;
				forward = uz * h;
			}
		}

		if (in.jump()) {
			// In water deeper than the swim height (0.4), or floating, the jump key swims up instead.
			boolean swimming = water && fluid > 0;
			if (!swimming || b.onGround && !(fluid > SWIM_HEIGHT)) {
				if ((b.onGround || swimming && fluid <= SWIM_HEIGHT) && b.jumpCooldown == 0) {
					jump(world, p, b, in.yaw());
					b.jumpCooldown = 10;
				}
			} else {
				b.vy += 0.04F;
			}
		} else {
			b.jumpCooldown = 0;
		}

		if (water) {
			if (b.swimming) {
				// Player.travel: a swimmer heads up or down the water as it looks (down faster), held at its depth looking
				// level - except rising looking up with the head out of the water and not jumping.
				double look = -Mth.sin(in.pitch() * (float) (Math.PI / 180.0));
				double e = look < -0.2 ? 0.085 : 0.06;
				int head = world.state(Mth.floor(b.x), Mth.floor(b.y + 1.0 - 0.1), Mth.floor(b.z));
				if (look <= 0 || in.jump() || States.hasFluid(head)) b.vy += (look - b.vy) * e;
			}
			travelInWater(world, p, b, in, sideways, forward);
		} else {
			travel(world, p, b, in, sideways, forward);
		}
		updatePose(world, b, in.sneak());
	}

	/**
	 * Whether the eyes are under the water's surface: a water block the box reaches into, in the eyes' column, with its
	 * bottom at or under them and its surface for the camera at or over them.
	 */
	public static boolean eyesUnderWater(BlockSource world, Body b) {
		double eye = b.y + b.pose.eye;
		AABB box = b.box().deflate(0.001);
		int x = Mth.floor(b.x), z = Mth.floor(b.z);
		for (int y = Mth.floor(box.minY()); y < Mth.ceil(box.maxY()) && y <= eye; y++) {
			int s = world.state(x, y, z);
			FluidState f = States.fluid(s);
			if (f == null || !f.water()) continue;
			if (y + fluidHeight(world, f, x, y, z) >= box.minY() && eye <= y + cameraHeight(world, f, x, y, z)) return true;
		}
		return false;
	}

	/** FluidState.getHeightForCamera: a source under a block with a sturdy bottom face is full, else as {@link #fluidHeight}. */
	private static float cameraHeight(BlockSource world, FluidState f, int x, int y, int z) {
		if (f.source()) {
			int above = world.state(x, y + 1, z);
			if (above >= 0 && States.faceFull(above, x, y + 1, z, Direction.DOWN)) return 1.0F;
		}
		return fluidHeight(world, f, x, y, z);
	}

	private static void jump(BlockSource world, Params p, Body b, float yaw) {
		double v = p.jumpStrength() * jumpMultiplier(world, b) + p.jumpBoost();
		if (v <= 1.0E-5) return;
		b.vy = Math.max(v, b.vy);
		if (b.sprinting) {
			float r = yaw * (float) (Math.PI / 180.0);
			b.vx += -Mth.sin(r) * 0.2;
			b.vz += Mth.cos(r) * 0.2;
		}
	}

	/** A player's swim height: in water deeper than this over the feet, the jump key swims. */
	static final double SWIM_HEIGHT = 0.4;

	/** LivingEntity.travelInWater (no Depth Strider or Dolphin's Grace), then the hop out against a bank. */
	private static void travelInWater(BlockSource world, Params p, Body b, Input in, float sideways, float forward) {
		boolean falling = b.vy <= 0;
		double y0 = b.y;
		float drag = b.sprinting ? 0.9F : 0.8F;
		accelerate(b, in, sideways, forward, 0.02F);
		move(world, p, b, in);
		if (b.horizontalCollision && climbing(world, b)) b.vy = 0.2;
		b.vx *= drag;
		b.vy *= 0.8F;
		b.vz *= drag;
		if (!b.sprinting) {
			double g = p.gravity();
			b.vy = falling && Math.abs(b.vy - 0.005) >= 0.003 && Math.abs(b.vy - g / 16.0) < 0.003 ? -0.003 : b.vy - g / 16.0;
		}
		// jumpOutOfFluid: against a bank with room 0.6 up (and no water there), a hop out.
		if (b.horizontalCollision) {
			AABB up = b.box().move(b.vx, b.vy + 0.6F - b.y + y0, b.vz);
			if (empty(world, up, up.minY(), false) && waterHeight(world, up) < 0) b.vy = 0.3F;
		}
	}

	/**
	 * Every water block the box (a hair smaller) reaches into adds its current, scaled down by the depth found so far
	 * while under 0.4; their mean times 0.014 is added to the speed (raised to 0.0045 when nearly still). Returns the depth
	 * as {@link #waterHeight}.
	 */
	static double pushByWater(BlockSource world, Body b) {
		AABB box = b.box().deflate(0.001);
		double depth = 0, px = 0, py = 0, pz = 0;
		boolean touching = false;
		int n = 0;
		for (int x = Mth.floor(box.minX()); x < Mth.ceil(box.maxX()); x++) {
			for (int y = Mth.floor(box.minY()); y < Mth.ceil(box.maxY()); y++) {
				for (int z = Mth.floor(box.minZ()); z < Mth.ceil(box.maxZ()); z++) {
					FluidState f = States.fluid(world.state(x, y, z));
					if (f == null || !f.water()) continue;
					double top = y + fluidHeight(world, f, x, y, z);
					if (top < box.minY()) continue;
					touching = true;
					depth = Math.max(top - b.y, depth);
					Vec3 v = flow(world, f, x, y, z);
					if (depth < 0.4) v = v.scale(depth);
					px += v.x();
					py += v.y();
					pz += v.z();
					n++;
				}
			}
		}
		if (n != 0 && !(px * px + py * py + pz * pz < 1.0E-5F)) {
			Vec3 push = new Vec3(px, py, pz).scale(1.0 / n).scale(0.014);
			if (Math.abs(b.vx) < 0.003 && Math.abs(b.vz) < 0.003 && push.length() < 0.0045000000000000005) push = push.normalize().scale(0.0045000000000000005);
			b.vx += push.x();
			b.vy += push.y();
			b.vz += push.z();
		}
		return touching ? depth : -1;
	}

	/** FluidState.getHeight(level, pos): full under more of the same fluid, else its level / 9. */
	private static float fluidHeight(BlockSource world, FluidState f, int x, int y, int z) {
		FluidState above = States.fluid(world.state(x, y + 1, z));
		return above != null && above.water() == f.water() ? 1.0F : States.ownHeight(f);
	}

	/** FlowingFluid.getFlow for water: toward the lower neighbours, and down a falling column beside a wall. */
	static Vec3 flow(BlockSource world, FluidState f, int x, int y, int z) {
		if (f == null) return Vec3.ZERO;
		double d = 0, e = 0;
		for (Direction dir : Direction.HORIZONTAL) {
			int nx = x + dir.getStepX(), nz = z + dir.getStepZ();
			int ns = world.state(nx, y, nz);
			if (ns < 0) continue;
			FluidState nf = States.fluid(ns);
			if (nf != null && !nf.water()) continue;
			float h = States.ownHeight(nf);
			float g = 0;
			if (h == 0) {
				if (!States.tagged(ns, BlockTags.BLOCKS_FLUID_FLOW)) {
					FluidState bf = States.fluid(world.state(nx, y - 1, nz));
					if (bf == null || bf.water()) {
						h = States.ownHeight(bf);
						if (h > 0) g = States.ownHeight(f) - (h - 0.8888889F);
					}
				}
			} else if (h > 0) {
				g = States.ownHeight(f) - h;
			}
			if (g != 0) {
				d += dir.getStepX() * g;
				e += dir.getStepZ() * g;
			}
		}
		Vec3 v = new Vec3(d, 0, e);
		if (f.falling()) {
			for (Direction dir : Direction.HORIZONTAL) {
				int nx = x + dir.getStepX(), nz = z + dir.getStepZ();
				if (flowBlocked(world, nx, y, nz, dir) || flowBlocked(world, nx, y + 1, nz, dir)) {
					v = v.normalize().add(0, -6, 0);
					break;
				}
			}
		}
		return v.normalize();
	}

	/** FlowingFluid.isSolidFace, sideways: a full face of a block that is not water (ice aside). */
	private static boolean flowBlocked(BlockSource world, int x, int y, int z, Direction dir) {
		int s = world.state(x, y, z);
		if (s < 0 || States.water(s)) return false;
		if (States.tagged(s, BlockTags.ICE)) return false;
		return States.faceFull(s, x, y, z, dir.getOpposite());
	}

	/**
	 * How deep the water touching the box reaches over its bottom (the blocks the box a hair smaller reaches into, each
	 * water block's surface at its level / 9, a full block under more water), or -1 where it touches none.
	 */
	public static double waterHeight(BlockSource world, AABB box) {
		AABB b = box.deflate(0.001);
		double height = -1;
		for (int x = Mth.floor(b.minX()); x < Mth.ceil(b.maxX()); x++) {
			for (int y = Mth.floor(b.minY()); y < Mth.ceil(b.maxY()); y++) {
				for (int z = Mth.floor(b.minZ()); z < Mth.ceil(b.maxZ()); z++) {
					FluidState f = States.fluid(world.state(x, y, z));
					if (f == null || !f.water()) continue;
					FluidState above = States.fluid(world.state(x, y + 1, z));
					boolean full = above != null && above.water();
					double top = y + (full ? 1.0 : States.ownHeight(f));
					if (top >= b.minY()) height = Math.max(height, top - box.minY());
				}
			}
		}
		return height;
	}

	private static void travel(BlockSource world, Params p, Body b, Input in, float sideways, float forward) {
		float slip = b.onGround ? slipperiness(world, b) : 1.0F;
		float friction = slip * 0.91F;
		float movementSpeed = (float) (p.walkSpeed() * (b.sprinting ? 1.3 : 1));
		float speed = b.onGround ? slip > 0.6 ? movementSpeed * (0.21600002F / (slip * slip * slip)) : movementSpeed
			: b.sprinting ? 0.025999999F : 0.02F;

		accelerate(b, in, sideways, forward, speed);

		// handleOnClimbable
		if (climbing(world, b)) {
			b.fallDistance = 0;
			b.vx = Mth.clamp(b.vx, -0.15F, 0.15F);
			b.vz = Mth.clamp(b.vz, -0.15F, 0.15F);
			b.vy = Math.max(b.vy, -0.15F);
			if (b.vy < 0 && in.sneak() && !States.is(blockAt(world, b), BlockRegistry.SCAFFOLDING)) b.vy = 0;
		}

		move(world, p, b, in);

		if ((b.horizontalCollision || in.jump()) && climbing(world, b)) b.vy = 0.2;
		b.vy -= p.gravity();
		b.vx *= friction;
		b.vy *= 0.98F;
		b.vz *= friction;
	}

	/** Entity.moveRelative: the input, normalised past 1, times {@code speed}, turned by the yaw. */
	private static void accelerate(Body b, Input in, float sideways, float forward, float speed) {
		double lenSq = sideways * sideways + forward * forward;
		if (lenSq < 1.0E-7) return;
		double ix = sideways, iz = forward;
		if (lenSq > 1) {
			double l = Math.sqrt(lenSq);
			ix /= l;
			iz /= l;
		}
		ix *= speed;
		iz *= speed;
		float s = Mth.sin(in.yaw() * (float) (Math.PI / 180.0)), c = Mth.cos(in.yaw() * (float) (Math.PI / 180.0));
		b.vx += ix * c - iz * s;
		b.vz += iz * c + ix * s;
	}

	private static void move(BlockSource world, Params p, Body b, Input in) {
		Vec3 movement = new Vec3(b.vx, b.vy, b.vz);
		if (in.sneak() && !(movement.y() > 0) && standingOnSurface(world, p, b)) movement = clipAtLedge(world, p, b, movement);
		Vec3 adjusted = collide(world, p, b, movement, in.sneak());
		double d = adjusted.lengthSqr();
		if (d > 1.0E-7 || movement.lengthSqr() - d < 1.0E-7) {
			b.x += adjusted.x();
			b.y += adjusted.y();
			b.z += adjusted.z();
		}
		boolean hx = !Mth.equal(movement.x(), adjusted.x());
		boolean hz = !Mth.equal(movement.z(), adjusted.z());
		b.horizontalCollision = hx || hz;
		boolean vertical = movement.y() != adjusted.y();
		b.onGround = vertical && movement.y() < 0;
		b.collidedSoftly = b.horizontalCollision && collidedSoftly(in, adjusted);
		if (b.onGround) b.fallDistance = 0;
		else if (adjusted.y() < 0) b.fallDistance -= adjusted.y();
		if (hx) b.vx = 0;
		if (hz) b.vz = 0;
		if (vertical) {
			// Entity.restituteMovementAfterCollisions, of the block under the feet: landing faster than a tick of gravity, not
			// sneaking, on a block with a bounce restitution (slime 1, beds 0.75) not tagged suppresses_bounce, the fall turns
			// up by it, less the gravity and air drag of the part of the tick it fell; anything else (a ceiling too) stops it.
			int landing = world.state(Mth.floor(b.x), Mth.floor(b.y - 0.2), Mth.floor(b.z));
			double restitution = b.onGround && landing >= 0 && !(-b.vy <= p.gravity()) && !in.sneak()
				&& !States.tagged(landing, BlockTags.SUPPRESSES_BOUNCE) ? States.bounceRestitution(landing) : 0;
			if (restitution > 0) {
				double portion = adjusted.y() / b.vy;
				b.vy = (portion * p.gravity() - b.vy) * Mth.lerp(portion, 1.0, 0.98F) * restitution;
			} else {
				b.vy = 0;
			}
		}
		float multiplier = velocityMultiplier(world, b);
		b.vx *= multiplier;
		b.vz *= multiplier;
	}

	/** LocalPlayer.isHorizontalCollisionMinor: running into a wall within 8 degrees of along it keeps the sprint. */
	private static boolean collidedSoftly(Input in, Vec3 adjusted) {
		float r = in.yaw() * (float) (Math.PI / 180.0);
		double s = Mth.sin(r), c = Mth.cos(r);
		double g = in.strafe() * c - in.forward() * s, h = in.forward() * c + in.strafe() * s;
		double i = g * g + h * h, j = adjusted.x() * adjusted.x() + adjusted.z() * adjusted.z();
		if (i < 1.0E-5 || j < 1.0E-5) return false;
		double k = g * adjusted.x() + h * adjusted.z();
		return Math.acos(k / Math.sqrt(i * j)) < 0.13962634F;
	}

	// Collisions

	/** Entity.collide, with the step up. */
	private static Vec3 collide(BlockSource world, Params p, Body b, Vec3 movement, boolean descending) {
		AABB box = b.box();
		List<AABB> shapes = shapes(world, box.expandTowards(movement), b.y, descending);
		Vec3 adjusted = movement.lengthSqr() == 0 ? movement : collideAxes(movement, box, shapes);
		boolean bx = movement.x() != adjusted.x(), by = movement.y() != adjusted.y(), bz = movement.z() != adjusted.z();
		boolean down = by && movement.y() < 0;
		float step = (float) p.stepHeight();
		if (step > 0 && (down || b.onGround) && (bx || bz)) {
			AABB box2 = down ? box.move(0, adjusted.y(), 0) : box;
			AABB box3 = box2.expandTowards(movement.x(), step, movement.z());
			if (!down) box3 = box3.expandTowards(0, -1.0E-5F, 0);
			List<AABB> shapes2 = shapes(world, box3, b.y, descending);
			for (float g : stepHeights(box2, shapes2, step, (float) adjusted.y())) {
				Vec3 stepped = collideAxes(new Vec3(movement.x(), g, movement.z()), box2, shapes2);
				if (stepped.horizontalDistanceSqr() > adjusted.horizontalDistanceSqr()) {
					return stepped.subtract(0, box.minY() - box2.minY(), 0);
				}
			}
		}
		return adjusted;
	}

	/** The heights the step tries, lowest first: every box edge between the feet and the step height. */
	private static float[] stepHeights(AABB box, List<AABB> shapes, float maxStep, float skip) {
		float[] heights = new float[shapes.size() * 2];
		int n = 0;
		for (AABB s : shapes) {
			for (double d : new double[] {s.minY(), s.maxY()}) {
				float g = (float) (d - box.minY());
				if (g < 0 || g == skip || g > maxStep) continue;
				boolean seen = false;
				for (int i = 0; i < n && !seen; i++) seen = heights[i] == g;
				if (!seen) heights[n++] = g;
			}
		}
		float[] out = Arrays.copyOf(heights, n);
		Arrays.sort(out);
		return out;
	}

	private static Vec3 collideAxes(Vec3 movement, AABB box, List<AABB> shapes) {
		if (shapes.isEmpty()) return movement;
		Vec3 result = Vec3.ZERO;
		for (Vec3.Axis axis : Vec3.axisStepOrder(movement)) {
			double d = movement.get(axis);
			if (d != 0) result = result.with(axis, collide(axis, box.move(result), shapes, d));
		}
		return result;
	}

	/** Shapes.collide along one axis: how far {@code box} moves by {@code d} before it meets any of the boxes. */
	private static double collide(Vec3.Axis axis, AABB box, List<AABB> shapes, double d) {
		for (AABB s : shapes) {
			if (Math.abs(d) < EPSILON) return 0;
			if (!overlapsOthers(axis, box, s)) continue;
			if (d > 0) {
				double gap = s.get(axis, false) - box.get(axis, true);
				if (gap >= -EPSILON) d = Math.min(d, gap);
			} else {
				double gap = s.get(axis, true) - box.get(axis, false);
				if (gap <= EPSILON) d = Math.max(d, gap);
			}
		}
		return d;
	}

	private static boolean overlapsOthers(Vec3.Axis axis, AABB a, AABB b) {
		boolean x = a.maxX() - EPSILON > b.minX() && a.minX() + EPSILON < b.maxX();
		boolean y = a.maxY() - EPSILON > b.minY() && a.minY() + EPSILON < b.maxY();
		boolean z = a.maxZ() - EPSILON > b.minZ() && a.minZ() + EPSILON < b.maxZ();
		return switch (axis) {
			case X -> y && z;
			case Y -> x && z;
			case Z -> x && y;
		};
	}

	/** Player.maybeBackOffFromEdge: holding sneak, never step off whatever is underfoot by more than the step height. */
	private static Vec3 clipAtLedge(BlockSource world, Params p, Body b, Vec3 movement) {
		double step = p.stepHeight();
		double d = movement.x(), e = movement.z();
		double h = Math.signum(d) * 0.05, i = Math.signum(e) * 0.05;
		while (d != 0 && spaceBelowEmpty(world, b, d, 0, step)) {
			if (Math.abs(d) <= 0.05) {
				d = 0;
				break;
			}
			d -= h;
		}
		while (e != 0 && spaceBelowEmpty(world, b, 0, e, step)) {
			if (Math.abs(e) <= 0.05) {
				e = 0;
				break;
			}
			e -= i;
		}
		while (d != 0 && e != 0 && spaceBelowEmpty(world, b, d, e, step)) {
			if (Math.abs(d) <= 0.05) d = 0;
			else d -= h;
			if (Math.abs(e) <= 0.05) e = 0;
			else e -= i;
		}
		return new Vec3(d, movement.y(), e);
	}

	private static boolean standingOnSurface(BlockSource world, Params p, Body b) {
		return b.onGround || b.fallDistance < p.stepHeight() && !spaceBelowEmpty(world, b, 0, 0, p.stepHeight() - b.fallDistance);
	}

	private static boolean spaceBelowEmpty(BlockSource world, Body b, double dx, double dz, double depth) {
		AABB box = b.box();
		// Only checked holding sneak: descending, so scaffolding underfoot gives way.
		return empty(world, new AABB(box.minX() + 1.0E-7 + dx, box.minY() - depth - 1.0E-7, box.minZ() + 1.0E-7 + dz,
			box.maxX() - 1.0E-7 + dx, box.minY(), box.maxZ() - 1.0E-7 + dz), b.y, true);
	}

	/** Player.updatePlayerPose: the wanted pose (swimming's, sneaking's or standing) if it fits, else crouching, else crawling. */
	private static void updatePose(BlockSource world, Body b, boolean sneak) {
		if (!fits(world, b, Pose.CRAWLING, sneak)) return;
		Pose wanted = b.swimming ? Pose.CRAWLING : sneak ? Pose.CROUCHING : Pose.STANDING;
		if (fits(world, b, wanted, sneak)) b.pose = wanted;
		else if (fits(world, b, Pose.CROUCHING, sneak)) b.pose = Pose.CROUCHING;
		else b.pose = Pose.CRAWLING;
	}

	/** canPlayerFitWithinBlocksAndEntitiesWhen: the pose's box, a hair smaller, clear of every block. */
	public static boolean fits(BlockSource world, Body b, Pose pose, boolean descending) {
		return empty(world, b.box(pose).deflate(1.0E-7), b.y, descending);
	}

	/** Whether nothing solid (or unknown: an unloaded chunk counts as solid) overlaps {@code box}, for a body standing at its bottom, not sneaking. */
	public static boolean empty(BlockSource world, AABB box) {
		return empty(world, box, box.minY(), false);
	}

	/** As {@link #empty(BlockSource, AABB)}, judged for a body with its feet at {@code feet} (scaffolding depends on it). */
	public static boolean empty(BlockSource world, AABB box, double feet, boolean descending) {
		int x0 = Mth.floor(box.minX()), x1 = Mth.floor(box.maxX());
		int y0 = Mth.floor(box.minY()) - 1, y1 = Mth.floor(box.maxY());
		int z0 = Mth.floor(box.minZ()), z1 = Mth.floor(box.maxZ());
		for (int x = x0; x <= x1; x++) {
			for (int z = z0; z <= z1; z++) {
				for (int y = y0; y <= y1; y++) {
					int state = world.state(x, y, z);
					if (state < 0) return false;
					for (AABB part : boxes(state, x, y, z, feet, descending)) {
						if (part.minX() + x < box.maxX() && part.maxX() + x > box.minX() && part.minY() + y < box.maxY() && part.maxY() + y > box.minY()
							&& part.minZ() + z < box.maxZ() && part.maxZ() + z > box.minZ()) return false;
					}
				}
			}
		}
		return true;
	}

	private static final List<AABB> FULL = List.of(new AABB(0, 0, 0, 1, 1, 1));

	/** Every block box near {@code box} (one block of slack for blocks taller than a cube), in world coordinates. */
	private static List<AABB> shapes(BlockSource world, AABB box, double feet, boolean descending) {
		List<AABB> out = new ArrayList<>();
		int x0 = Mth.floor(box.minX() - 1.0E-7) - 1, x1 = Mth.floor(box.maxX() + 1.0E-7) + 1;
		int y0 = Mth.floor(box.minY() - 1.0E-7) - 1, y1 = Mth.floor(box.maxY() + 1.0E-7) + 1;
		int z0 = Mth.floor(box.minZ() - 1.0E-7) - 1, z1 = Mth.floor(box.maxZ() + 1.0E-7) + 1;
		for (int x = x0; x <= x1; x++) {
			for (int z = z0; z <= z1; z++) {
				for (int y = y0; y <= y1; y++) {
					int state = world.state(x, y, z);
					for (AABB part : state < 0 ? FULL : boxes(state, x, y, z, feet, descending)) out.add(part.move(x, y, z));
				}
			}
		}
		return out;
	}

	// Scaffolding's shapes: its top slab and four legs (the stable shape), and a hanging bottom block's 2-pixel floor.
	private static final double PX = 1 / 16.0;
	private static final List<AABB> SCAFFOLD_TOP_BOXES = List.of(new AABB(0, 14 * PX, 0, 1, 1, 1),
		new AABB(0, 0, 0, 2 * PX, 1, 2 * PX), new AABB(14 * PX, 0, 0, 1, 1, 2 * PX),
		new AABB(0, 0, 14 * PX, 2 * PX, 1, 1), new AABB(14 * PX, 0, 14 * PX, 1, 1, 1));
	private static final List<AABB> SCAFFOLD_FLOOR_BOXES = List.of(new AABB(0, 0, 0, 1, 2 * PX, 1));

	/**
	 * The block's collision boxes for a body with its feet at {@code feet}, sneaking ({@code descending}) or not: as
	 * {@link #boxes(int, int, int, int)} for every block but scaffolding, which ScaffoldingBlock.getCollisionShape works out
	 * from the body.
	 */
	public static List<AABB> boxes(int state, int x, int y, int z, double feet, boolean descending) {
		if (!States.is(state, BlockRegistry.SCAFFOLDING)) return boxes(state, x, y, z);
		return switch (scaffold(state, y, feet, descending)) {
			case 2 -> SCAFFOLD_TOP_BOXES;
			case 1 -> SCAFFOLD_FLOOR_BOXES;
			default -> List.of();
		};
	}

	/** 2: its top (feet above it, not descending), 1: a hanging bottom block's floor (feet above its base), 0: nothing. */
	private static int scaffold(int state, int y, double feet, boolean descending) {
		if (feet > y + 1 - 1.0E-5F && !descending) return 2;
		Integer distance = States.get(state, BlockStateProperties.STABILITY_DISTANCE);
		Boolean bottom = States.get(state, BlockStateProperties.BOTTOM);
		return distance != null && distance != 0 && Boolean.TRUE.equals(bottom) && feet > y - 1.0E-5F ? 1 : 0;
	}

	public static boolean isScaffolding(BlockSource world, int x, int y, int z) {
		return States.is(world.state(x, y, z), BlockRegistry.SCAFFOLDING);
	}

	/** The block's collision boxes, relative to its corner. */
	public static List<AABB> boxes(int state, int x, int y, int z) {
		return States.boxes(state, x, y, z);
	}

	// Blocks that change the movement

	private static int blockAt(BlockSource world, Body b) {
		int state = world.state(Mth.floor(b.x), Mth.floor(b.y), Mth.floor(b.z));
		return state < 0 ? States.AIR : state;
	}

	/** LivingEntity.onClimbable: a climbable block at the feet, or an open trapdoor over a ladder facing the same way. */
	public static boolean climbing(BlockSource world, Body b) {
		return climbable(world, Mth.floor(b.x), Mth.floor(b.y), Mth.floor(b.z));
	}

	public static boolean climbable(BlockSource world, int x, int y, int z) {
		int state = world.state(x, y, z);
		if (state < 0) return false;
		if (States.climbableTag(state)) return true;
		if (States.trapdoor(state) && States.open(state)) {
			int below = world.state(x, y - 1, z);
			return States.is(below, BlockRegistry.LADDER) && States.facing(below) == States.facing(state);
		}
		return false;
	}

	/**
	 * The block the movement is affected by (Entity.getBlockPosBelowThatAffectsMyMovement): half a block under the feet, in
	 * the column the player stands on - the centre's, else whichever touched column holds the block the feet rest on.
	 */
	private static int affecting(BlockSource world, Body b) {
		int y = Mth.floor(b.y - 0.500001);
		int center = world.state(Mth.floor(b.x), y, Mth.floor(b.z));
		if (center >= 0 && !States.isAir(center)) return center;
		double best = Double.MAX_VALUE;
		int found = center;
		for (int x = Mth.floor(b.x - HALF); x <= Mth.floor(b.x + HALF); x++) {
			for (int z = Mth.floor(b.z - HALF); z <= Mth.floor(b.z + HALF); z++) {
				int state = world.state(x, y, z);
				if (state < 0 || States.isAir(state)) continue;
				double d = Mth.square(x + 0.5 - b.x) + Mth.square(z + 0.5 - b.z);
				if (d < best) {
					best = d;
					found = state;
				}
			}
		}
		return found < 0 ? States.AIR : found;
	}

	private static float slipperiness(BlockSource world, Body b) {
		return States.friction(affecting(world, b));
	}

	private static float velocityMultiplier(BlockSource world, Body b) {
		int at = blockAt(world, b);
		float f = States.speedFactor(at);
		if (States.is(at, BlockRegistry.WATER) || States.is(at, BlockRegistry.BUBBLE_COLUMN) || f != 1.0F) return f;
		return States.speedFactor(affecting(world, b));
	}

	private static float jumpMultiplier(BlockSource world, Body b) {
		float f = States.jumpFactor(blockAt(world, b));
		return f == 1.0F ? States.jumpFactor(affecting(world, b)) : f;
	}
}
