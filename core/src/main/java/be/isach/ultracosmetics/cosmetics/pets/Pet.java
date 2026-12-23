package be.isach.ultracosmetics.cosmetics.pets;

import be.isach.ultracosmetics.UltraCosmetics;
import be.isach.ultracosmetics.config.MessageManager;
import be.isach.ultracosmetics.config.SettingsManager;
import be.isach.ultracosmetics.cosmetics.EntityCosmetic;
import be.isach.ultracosmetics.cosmetics.Updatable;
import be.isach.ultracosmetics.cosmetics.type.PetType;
import be.isach.ultracosmetics.player.UltraPlayer;
import be.isach.ultracosmetics.util.EntitySpawningManager;
import be.isach.ultracosmetics.util.ItemFactory;
import be.isach.ultracosmetics.util.PetPathfinder;
import be.isach.ultracosmetics.util.SmartLogger.LogLevel;
import com.cryptomorin.xseries.XAttribute;
import com.cryptomorin.xseries.XEntityType;
import com.cryptomorin.xseries.XMaterial;
import com.cryptomorin.xseries.particles.ParticleDisplay;
import com.cryptomorin.xseries.particles.XParticle;
import me.gamercoder215.mobchip.EntityBrain;
import me.gamercoder215.mobchip.ai.goal.PathfinderLookAtEntity;
import me.gamercoder215.mobchip.bukkit.BukkitBrain;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Difficulty;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.entity.EntityCombustEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.vehicle.VehicleEnterEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.metadata.FixedMetadataValue;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

public class Pet extends EntityCosmetic<PetType, Mob> implements Updatable {
    private static final Attribute FLYING_SPEED = XAttribute.FLYING_SPEED.get();
    private final ParticleDisplay AIRLIFT_POOF = ParticleDisplay.of(XParticle.POOF).withCount(10).offset(0.5, 0.5, 0.5);
    private final boolean canRide = SettingsManager.getConfig().getBoolean("Pets-Can-Ride", false);
    protected final boolean showName = SettingsManager.getConfig().getBoolean("Show-Pets-Names", true);

    /**
     * List of items popping out from Pet.
     */
    protected List<Item> items = new ArrayList<>();

    /**
     * ArmorStand for nametags. Only custom entity pets use this.
     */
    protected ArmorStand armorStand;

    /**
     * The {@link org.bukkit.inventory.ItemStack ItemStack} this pet drops, null if none.
     * Sometimes modified before dropping to change what is dropped
     */
    protected ItemStack dropItem;

    // While this is positive, the pet will not be removed due to being invalid.
    // This is required because the pet may become briefly invalid while teleporting.
    private int invalidBypassTicks = 0;

    // Written on the pet's own thread (see doAirlift) but read by onClear(), which can run elsewhere.
    private volatile Mob airlift;

    // True while an airlift update is queued on the pet's scheduler, so a lagging region
    // doesn't pile up one task per Pet#run() call.
    private final AtomicBoolean airliftTaskPending = new AtomicBoolean(false);

    // Set once the pet is cleared, so a queued airlift update doesn't spawn a ghast afterwards.
    private volatile boolean cleared = false;

    private int leashReattachTicks = 0;

    private String customization = null;

    public Pet(UltraPlayer owner, PetType petType, UltraCosmetics ultraCosmetics, ItemStack dropItem) {
        super(owner, petType, ultraCosmetics);
        this.dropItem = dropItem;
    }

    public Pet(UltraPlayer owner, PetType petType, UltraCosmetics ultraCosmetics, XMaterial dropItem) {
        this(owner, petType, ultraCosmetics, dropItem.parseItem());
    }

    public Pet(UltraPlayer owner, PetType petType, UltraCosmetics ultraCosmetics) {
        this(owner, petType, ultraCosmetics, petType.getItemStack());
    }

    @Override
    protected void onEquip() {
        // If this fails, entity stays null and run() unequips the pet on the next tick.
        initializeEntity();
    }

    /**
     * Spawns the pet entity and applies all of its settings.
     *
     * @return true if the entity was spawned. If false, {@link #entity} is left null
     *         and the pet must not be used any further.
     */
    private boolean initializeEntity() {
        entity = spawnEntity();
        // Another plugin (or the server itself) can refuse the spawn, in which case
        // spawnEntity() returns null. Bail out before we start dereferencing it.
        if (entity == null) {
            getUltraCosmetics().getSmartLogger().write(LogLevel.WARNING, "Failed to spawn pet "
                    + getType().getConfigName() + " for " + getOwnerUniqueId() + ", the spawn was refused.");
            return false;
        }

        if (entity instanceof Ageable ageable) {
            if (SettingsManager.getConfig().getBoolean("Pets-Are-Babies")) {
                ageable.setBaby();
            } else {
                ageable.setAdult();
            }
            if (entity instanceof Breedable breedable) {
                breedable.setAgeLock(true);
            }
        }

        if (entity instanceof Tameable) {
            ((Tameable) entity).setTamed(true);
        }

        setupNameTag();

        // Must run AFTER setting the entity to a baby
        EntityBrain brain = clearPathfinders(entity);
        brain.getGoalAI().put(new PetPathfinder(entity, getPlayer()), 0);
        brain.getGoalAI().put(new PathfinderLookAtEntity<>(entity, Player.class), 1);

        updateName();

        entity.getEquipment().clear();
        entity.setRemoveWhenFarAway(false);
        entity.setPersistent(false);
        if (SettingsManager.getConfig().getBoolean("Pets-Are-Silent")) {
            entity.setSilent(true);
        }
        if (!SettingsManager.getConfig().getBoolean("Pets-Have-Collision", true)) {
            entity.setCollidable(false);
        }

        entity.setMetadata("Pet", new FixedMetadataValue(getUltraCosmetics(), "UltraCosmetics"));
        setupEntity();
        if (customization != null) {
            customize(customization);
        }
        return true;
    }

    private EntityBrain clearPathfinders(Mob entity) {
        EntityBrain brain = BukkitBrain.getBrain(entity);
        brain.getGoalAI().clear();
        brain.getTargetAI().clear();
        brain.getScheduleManager().clear();
        return brain;
    }

    @Override
    protected void scheduleTask() {
        task = getUltraCosmetics().getScheduler().runAtEntityTimer(getPlayer(), this::run, 1, 3);
    }

    @Override
    public boolean tryEquip() {
        if (getType().isMonster() && getPlayer().getWorld().getDifficulty() == Difficulty.PEACEFUL) {
            getOwner().sendMessage(MessageManager.getMessage("Mounts.Cant-Spawn"));
            return false;
        }
        return true;
    }

    public boolean useArmorStandNameTag() {
        return false;
    }

    public boolean useMarkerArmorStand() {
        return true;
    }

    @Override
    public void run() {
        // The entity is null when it couldn't be spawned. It will never come back on its own,
        // so unequip the pet instead of letting this task run forever on a null entity.
        if (entity == null) {
            clear();
            return;
        }
        if (!entity.isValid()) {
            if (invalidBypassTicks > 0) {
                invalidBypassTicks--;
                return;
            }
            clear();
            return;
        }
        invalidBypassTicks = 0;

        if (!getOwner().isOnline() || getOwner().getCurrentPet() != this) {
            clear();
            return;
        }

        // Teleporting an entity across worlds seems to internally remove and re-add
        // the entity anyway, so we do it manually to keep pathfinders working correctly.
        if (entity.getWorld() != getPlayer().getWorld()) {
            removeEntity();
            boolean respawned;
            try {
                respawned = initializeEntity();
            } catch (Exception e) {
                getUltraCosmetics().getSmartLogger().write(LogLevel.ERROR,
                        "Failed to respawn pet " + getType().getConfigName() + " after a world change:");
                e.printStackTrace();
                respawned = false;
            }
            if (!respawned) {
                clear();
                return;
            }
        }

        if (SettingsManager.getConfig().getBoolean("Airlift-Pets")) {
            scheduleAirlift();
        }

        onUpdate();
    }

    /**
     * Pet#run() ticks on the owner's thread, but the pet (and its airlift) can be in another
     * region on Folia, e.g. when the owner flies away. Read the owner's state here, where it is
     * owned, and hand the rest to the pet's own scheduler.
     */
    private void scheduleAirlift() {
        if (!XEntityType.HAPPY_GHAST.isSupported()) {
            return;
        }
        // Nothing to start or stop: skip scheduling a task every run.
        boolean ownerFlying = getPlayer().isFlying();
        if (!ownerFlying && airlift == null) {
            return;
        }
        if (!airliftTaskPending.compareAndSet(false, true)) {
            return;
        }
        Mob pet = entity;
        getUltraCosmetics().getScheduler().runAtEntityWithFallback(pet, task -> {
            try {
                // The pet may have been cleared or respawned (world change) while queued.
                if (!cleared && pet == entity && pet.isValid()) {
                    doAirlift(pet, ownerFlying);
                }
            } finally {
                airliftTaskPending.set(false);
            }
        }, () -> airliftTaskPending.set(false));
    }

    /**
     * Must run on the thread that owns {@code pet}. Uses the parameter instead of {@link #entity},
     * which the owner's thread can set to null at any time (see onClear).
     */
    protected void doAirlift(Mob pet, boolean ownerFlying) {
        // If a mob can already fly, they don't need an airlift
        if (pet.getAttribute(FLYING_SPEED) != null) {
            return;
        }
        Mob currentAirlift = airlift;
        if (currentAirlift != null && currentAirlift.getWorld() != pet.getWorld()) {
            // The owner changed worlds: the pet was respawned but the airlift stayed behind.
            removeEntitySafe(currentAirlift);
            airlift = null;
            currentAirlift = null;
            leashReattachTicks = 0;
        }
        if (currentAirlift != null) {
            if (!ownerFlying) {
                pet.setLeashHolder(null);
                removeAirlift(currentAirlift);
                airlift = null;
            } else if (!pet.isLeashed()) {
                if (leashReattachTicks == 0) {
                    leashReattachTicks = 2;
                } else if (--leashReattachTicks == 0) {
                    // Only re-leash when the airlift is in our region. If it isn't, both the pet and
                    // the airlift teleport to the owner on their own and we retry on a later run.
                    if (currentAirlift.isValid()
                            && getUltraCosmetics().getScheduler().isOwnedByCurrentRegion(currentAirlift)) {
                        pet.setLeashHolder(currentAirlift);
                    } else {
                        leashReattachTicks = 0;
                    }
                }
            }
            return;
        }

        if (!ownerFlying) {
            return;
        }

        // Spawned at the pet's location, so it starts out in the pet's (current) region.
        Mob newAirlift = EntitySpawningManager.withBypass(() ->
                (Mob) pet.getWorld().spawnEntity(pet.getLocation(), XEntityType.HAPPY_GHAST.get())
        );
        if (newAirlift == null) {
            // Spawn refused by another plugin; try again on a later run.
            return;
        }
        pet.setLeashHolder(newAirlift);
        AIRLIFT_POOF.spawn(newAirlift.getLocation());
        newAirlift.getAttribute(FLYING_SPEED).setBaseValue(0.2);
        newAirlift.getAttribute(XAttribute.SCALE.get()).setBaseValue(0.2);
        newAirlift.setRemoveWhenFarAway(false);
        newAirlift.setPersistent(false);
        Material harness = ItemFactory.randomFromTag(Tag.ITEMS_HARNESSES);
        newAirlift.getEquipment().setItem(EquipmentSlot.BODY, new ItemStack(harness));
        newAirlift.setMetadata("Pet", new FixedMetadataValue(getUltraCosmetics(), "UltraCosmetics"));
        EntityBrain brain = clearPathfinders(newAirlift);
        brain.getGoalAI().put(new PetPathfinder(newAirlift, getPlayer(), 5, 20, -5), 0);
        airlift = newAirlift;
        // onClear() may have run on another thread while we were spawning it.
        if (cleared) {
            airlift = null;
            pet.setLeashHolder(null);
            newAirlift.remove();
        }
    }

    /**
     * Shows the poof and removes the airlift on the airlift's own thread,
     * since it can be in a different region than the pet.
     */
    private void removeAirlift(Mob airlift) {
        getUltraCosmetics().getScheduler().runAtEntity(airlift, t -> {
            AIRLIFT_POOF.spawn(airlift.getLocation());
            airlift.remove();
        });
    }

    @Override
    protected void onClear() {
        cleared = true;
        Mob currentAirlift = airlift;
        if (currentAirlift != null) {
            airlift = null;
            Mob pet = entity;
            // onClear() can run on any thread: unleash on the pet's own thread. This is queued
            // before removeEntity() below, so it runs before the pet is removed. While disabling,
            // the pet is removed right away below, so there's nothing to unleash.
            if (pet != null && getUltraCosmetics().isEnabled()) {
                getUltraCosmetics().getScheduler().runAtEntity(pet, t -> pet.setLeashHolder(null));
            }
            removeEntitySafe(currentAirlift);
        }

        // Remove Armor Stand.
        removeEntitySafe(armorStand);

        // Remove Pet Entity.
        removeEntity();

        // Remove items.
        items.stream().filter(Entity::isValid).forEach(this::removeEntitySafe);

        // Clear items.
        items.clear();
    }

    public ArmorStand getArmorStand() {
        return armorStand;
    }

    public boolean hasArmorStand() {
        return armorStand != null;
    }

    public List<Item> getItems() {
        return items;
    }

    protected void setupNameTag() {
        if (!showName) {
            return;
        }
        if (!useArmorStandNameTag()) {
            getEntity().setCustomNameVisible(true);
            return;
        }
        armorStand = (ArmorStand) entity.getWorld().spawnEntity(entity.getLocation(), EntityType.ARMOR_STAND);
        armorStand.setVisible(false);
        armorStand.setSmall(true);
        armorStand.setMarker(useMarkerArmorStand());
        armorStand.setCustomNameVisible(true);
        FixedMetadataValue metadataValue = new FixedMetadataValue(getUltraCosmetics(), "C_AD_ArmorStand");
        armorStand.setPersistent(false);
        armorStand.setMetadata("C_AD_ArmorStand", metadataValue);
        entity.addPassenger(armorStand);
    }

    public void updateName() {
        if (!showName) {
            return;
        }
        Entity rename;
        if (armorStand == null) {
            rename = entity;
        } else {
            rename = armorStand;
        }
        Component newName;
        if (getOwner().getPetName(getType()) != null) {
            newName = getOwner().getPetName(getType());
            int maxLength = SettingsManager.getConfig().getInt("Max-Pet-Name-Length", -1);
            String plainName = PlainTextComponentSerializer.plainText().serialize(newName);
            if (maxLength > 0 && plainName.length() > maxLength) {
                // This lets `Max-Pet-Name-Length` apply to existing pet names.
                // It does strip colors as a side effect but I don't know of any better way of doing it.
                newName = Component.text(plainName.substring(0, maxLength));
            }
        } else {
            newName = getType().getEntityName(getPlayer());
        }

        // Hide name if name is empty
        boolean hasName = !PlainTextComponentSerializer.plainText().serialize(newName).isEmpty();
        getEntity().setCustomNameVisible(hasName);

        if (hasName) {
            getUltraCosmetics().getPaperSupport().setCustomName(rename, newName);
        }
    }

    /**
     * Applies a renamed pet's name and makes sure players already watching the pet see it.
     * <p>
     * Some Folia forks (reported on Canvas) don't push metadata changes to players that are
     * already tracking the entity; the new name only showed up after re-tracking (relog or
     * walking away and back). Hiding and re-showing the name-carrying entity forces a fresh
     * spawn packet with the full, updated metadata.
     */
    public void rename() {
        if (entity == null) {
            return;
        }
        getUltraCosmetics().getScheduler().runAtEntity(entity, task -> {
            if (entity == null || !entity.isValid()) {
                return;
            }
            updateName();
            if (!showName) {
                return;
            }
            Entity nameHolder = armorStand != null ? armorStand : entity;
            for (Player viewer : nameHolder.getTrackedBy()) {
                // Re-spawning the vehicle client-side would visually unseat its rider.
                if (nameHolder.getPassengers().contains(viewer)) {
                    continue;
                }
                resendEntityTo(viewer, nameHolder);
            }
        });
    }

    private void resendEntityTo(Player viewer, Entity target) {
        UltraCosmetics plugin = getUltraCosmetics();
        // Player visibility must be changed on the viewer's own thread on Folia.
        plugin.getScheduler().runAtEntity(viewer, hideTask -> {
            if (!viewer.isOnline() || !target.isValid()) {
                return;
            }
            viewer.hideEntity(plugin, target);
            plugin.getScheduler().runAtEntityLater(viewer, () -> {
                if (viewer.isOnline() && target.isValid()) {
                    viewer.showEntity(plugin, target);
                }
            }, 2);
        });
    }

    @Override
    public void onUpdate() {
        if (SettingsManager.getConfig().getBoolean("Pets-Drop-Items")) {
            dropItem();
        }
    }

    public void dropItem() {
        // Not using the ItemFactory variance method for this one
        // because we want to bump the Y velocity a bit between calcs.
        Vector velocity = new Vector(RANDOM.nextDouble() - 0.5, RANDOM.nextDouble() / 2.0 + 0.3,
                RANDOM.nextDouble() - 0.5).multiply(0.4);
        final Item drop = ItemFactory.spawnUnpickableItem(dropItem, ((LivingEntity) entity).getEyeLocation(), velocity);
        items.add(drop);
        getUltraCosmetics().getScheduler().runAtEntityLater(drop, () -> {
            drop.remove();
            items.remove(drop);
        }, 5);
    }

    @EventHandler
    public void onEntityDamageByEntity(EntityDamageByEntityEvent event) {
        // Prevents (elder-)guardians from dealing damage to attacking players.
        if (event.getDamager() == getEntity()) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onPlayerTeleport(PlayerTeleportEvent event) {
        // If the player teleported to a different world, they will be respawned
        // by the main Pet task.
        if (entity != null && event.getPlayer() == getPlayer()
                && event.getFrom().getWorld() == event.getTo().getWorld()) {
            getUltraCosmetics().getScheduler().teleportAsync(entity, event.getTo());
            invalidBypassTicks = 20;
        }
    }

    @EventHandler
    public void onMount(VehicleEnterEvent event) {
        if (!canRide && event.getEntered() == entity) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onCombust(EntityCombustEvent event) {
        if (event.getEntity() == entity) {
            event.setCancelled(true);
        }
    }

    @Override
    protected Component appendActivateMessage(Component base) {
        Component name = getOwner().getPetName(getType());
        if (name == null) {
            return base;
        }
        return Component.empty().append(base).append(Component.text(" (", NamedTextColor.GRAY))
                .append(name).append(Component.text(")", NamedTextColor.GRAY));
    }

    public boolean setCustomization(String customization) {
        if (customization != null && !customize(customization)) {
            return false;
        }
        this.customization = customization;
        return true;
    }

    protected boolean customize(String customization) {
        return false;
    }

    /**
     * Generics are confusing...
     * This function accepts an enum and a string representing a key to the enum.
     * If the arg is able to be parsed as a value of the enum, func will be called
     * with the resulting value.
     *
     * @param <T>   an enum (i.e. Variant)
     * @param types the enum class (i.e. Variant.class)
     * @param arg   the key to search for in the enum
     * @param func  the function to call upon success
     * @return true if arg was able to be parsed
     */
    protected <T extends Enum<T>> boolean enumCustomize(Class<T> types, String arg, Consumer<T> func) {
        return valueCustomize(s -> Enum.valueOf(types, s), arg, func);
    }

    /**
     * This function is similar to enumCustomize, but is used for classes that
     * used to be enums, but are now just classes with static fields.
     * This method uses reflection so that it works whether it's a enum or a class.
     *
     * @param <T>   the type of the enum
     * @param types the class of the enum (i.e. Variant.class)
     * @param arg   the key to search for in the enum
     * @param func  the function to call upon success
     * @return true if arg was able to be parsed
     */
    @SuppressWarnings("unchecked")
    protected <T> boolean oldEnumCustomize(Class<T> types, String arg, Consumer<T> func) {
        return valueCustomize(s -> {
            try {
                return (T) types.getDeclaredField(s).get(null);
            } catch (ReflectiveOperationException e) {
                throw new IllegalArgumentException(e);
            }
        }, arg, func);
    }

    protected <T> boolean valueCustomize(Function<String, T> valueFunc, String arg, Consumer<T> func) {
        T value;
        try {
            value = valueFunc.apply(arg.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return false;
        }
        func.accept(value);
        return true;
    }

    protected boolean customizeHeldItem(String customization) {
        String[] parts = customization.split(":", 2);
        Optional<XMaterial> mat = XMaterial.matchXMaterial(parts[0]);
        if (!mat.isPresent() || !mat.get().get().isItem()) {
            return false;
        }
        ItemStack stack = mat.get().parseItem();
        if (parts.length > 1) {
            int model;
            try {
                model = Integer.parseInt(parts[1]);
            } catch (NumberFormatException e) {
                return false;
            }
            ItemFactory.setCustomModelData(stack, model);
        }
        entity.getEquipment().setItemInMainHand(stack);
        return true;
    }
}
