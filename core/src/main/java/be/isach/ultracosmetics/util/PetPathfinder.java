package be.isach.ultracosmetics.util;

import be.isach.ultracosmetics.UltraCosmeticsData;
import be.isach.ultracosmetics.util.SmartLogger.LogLevel;
import com.cryptomorin.xseries.XEntityType;
import com.tcoded.folialib.impl.PlatformScheduler;
import me.gamercoder215.mobchip.EntityBrain;
import me.gamercoder215.mobchip.ai.goal.CustomPathfinder;
import me.gamercoder215.mobchip.bukkit.BukkitBrain;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.entity.Slime;
import org.bukkit.util.Vector;

public class PetPathfinder extends CustomPathfinder {
    private final Player target;
    private final EntityBrain brain;
    private final double maxRange;
    private final double tpRange;
    private final double yOffset;
    private final double speed;
    private final boolean useEyeLocation;
    private boolean stopped = false;
    /**
     * Chunks of margin around a destination that must also belong to the current region.
     * Move controls may read blocks slightly beyond the exact destination.
     */
    private static final int REGION_MARGIN_CHUNKS = 1;
    private static final int MAX_TELEPORT_WAIT_TICKS = 40;
    private volatile boolean teleporting = false;
    private int teleportWaitTicks = 0;

    public PetPathfinder(Mob mob, Player target, double maxRange, double tpRange, double yOffset) {
        super(mob);
        this.target = target;
        this.brain = BukkitBrain.getBrain(mob);
        this.maxRange = maxRange;
        this.tpRange = tpRange;
        this.yOffset = yOffset;
        double speed = 1.15;
        boolean useEyeLocation = false;
        if (mob.getType() == EntityType.VEX) {
            speed = 0.75;
            useEyeLocation = true;
        } else if (mob instanceof Slime) {
            speed = 2.5;
        }
        this.speed = speed;
        this.useEyeLocation = useEyeLocation;
    }

    public PetPathfinder(Mob mob, Player target) {
        this(mob, target, 3, 10, 0);
    }

    @Override
    public boolean canStart() {
        return true;
    }

    @Override
    public PathfinderFlag[] getFlags() {
        return new PathfinderFlag[] {PathfinderFlag.MOVEMENT, PathfinderFlag.JUMPING};
    }

    @Override
    public void start() {

    }

    @Override
    public void tick() {
        Location targetLoc = useEyeLocation ? target.getEyeLocation() : target.getLocation();
        Location ourLoc = entity.getLocation().add(0, yOffset, 0);
        // Entity will be respawned by Pet instance
        if (ourLoc.getWorld() != targetLoc.getWorld()) {
            holdPosition();
            return;
        }
        // A teleport is in flight: don't steer toward stale positions until it lands.
        // Bounded wait so the pet never freezes if the teleport future is never completed.
        if (teleporting) {
            if (++teleportWaitTicks < MAX_TELEPORT_WAIT_TICKS) {
                return;
            }
            teleporting = false;
        }

        // Slime or magma cube
        if (entity instanceof Slime) {
            Location deltaLoc = ourLoc.clone().subtract(targetLoc);
            double direction = -Math.atan2(deltaLoc.getX(), deltaLoc.getZ());
            float degrees = (float) (Math.toDegrees(direction) + 180);
            brain.getBody().setRotation(degrees, 0);
        }

        if (entity.isLeashed()) {
            return;
        }

        double distSquared = ourLoc.distanceSquared(targetLoc);
        // Note: Location#add/subtract mutate the instance, so every derived location is cloned first.
        if (distSquared > tpRange * tpRange || !scheduler().isOwnedByCurrentRegion(targetLoc, REGION_MARGIN_CHUNKS)) {
            // Very far from target (or in a region we can't touch on Folia): teleport instead of pathfinding.
            teleportToTarget(targetLoc.clone().subtract(0, yOffset, 0));
            return;
        }
        if (distSquared > maxRange * maxRange) {
            // Far from target, move toward it
            // Approach the target location but stop a little short of it
            Vector direction = targetLoc.clone().subtract(ourLoc).toVector().normalize().multiply(0.5);
            safeMoveTo(targetLoc.clone().subtract(direction).subtract(0, yOffset, 0), speed);
        } else if (entity.getType() == XEntityType.HAPPY_GHAST.get()) {
            // Close enough to the target: keep the happy ghast hovering in place by pinning its
            // wanted position to where it already is. The previous code mutated ourLoc while
            // computing a "mirror" point, which sent the ghast toward ~(0, y, 0) and made
            // GhastMoveControl#canReach scan blocks across the world (cross-region chunk loads on Folia).
            holdPosition();
        }
    }

    /**
     * Moves toward {@code destination} only if it is safe to do so from the current thread.
     * Flying move controls (notably GhastMoveControl#canReach) read every block on the straight
     * line to the destination, so it must be loaded and owned by the region ticking this pet.
     */
    private void safeMoveTo(Location destination, double moveSpeed) {
        if (!isReachableFromHere(destination)) {
            holdPosition();
            return;
        }
        brain.getController().moveTo(destination, moveSpeed);
    }

    private boolean isReachableFromHere(Location destination) {
        World world = destination.getWorld();
        if (world == null || world != entity.getWorld()) {
            return false;
        }
        if (!scheduler().isOwnedByCurrentRegion(destination, REGION_MARGIN_CHUNKS)) {
            return false;
        }
        return world.isChunkLoaded(destination.getBlockX() >> 4, destination.getBlockZ() >> 4);
    }

    /**
     * Resets the move control's wanted position to the pet's own location, so the vanilla
     * tick doesn't keep chasing a stale (possibly far away) destination.
     */
    private void holdPosition() {
        brain.getController().moveTo(entity.getLocation(), 0);
    }

    private void teleportToTarget(Location destination) {
        holdPosition();
        teleporting = true;
        teleportWaitTicks = 0;
        PlatformScheduler scheduler = scheduler();
        scheduler.teleportAsync(entity, destination).whenComplete((success, error) -> {
            if (error != null) {
                UltraCosmeticsData.get().getPlugin().getSmartLogger().write(LogLevel.WARNING,
                        "Failed to teleport pet to its owner: " + error.getMessage());
            }
            if (!entity.isValid()) {
                teleporting = false;
                return;
            }
            // Re-pin the wanted position at the new location, on the thread that owns the pet.
            scheduler.runAtEntityWithFallback(entity, task -> {
                teleporting = false;
                holdPosition();
            }, () -> teleporting = false);
        });
    }

    private static PlatformScheduler scheduler() {
        return UltraCosmeticsData.get().getPlugin().getScheduler();
    }

}
