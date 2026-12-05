package be.isach.ultracosmetics.menu.buttons;

import be.isach.ultracosmetics.config.MessageManager;
import be.isach.ultracosmetics.menu.Button;
import be.isach.ultracosmetics.menu.ClickData;
import be.isach.ultracosmetics.menu.VirtualCategory;
import be.isach.ultracosmetics.menu.menus.MenuUnified;
import be.isach.ultracosmetics.player.UltraPlayer;
import be.isach.ultracosmetics.util.ItemFactory;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.ChatColor;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Identifying icon placed to the left of a {@link VirtualCategorySelectorButton} in
 * {@link MenuUnified} (e.g. an elytra for "Capes"). Its lore holds the configured
 * description plus the virtual categories it clashes with, so players know beforehand
 * that equipping a cape will remove their trail, for instance.
 */
public class VirtualCategoryIconButton implements Button {
    private final MenuUnified menu;
    private final VirtualCategory category;
    private final String name;
    private final List<String> lore;

    public VirtualCategoryIconButton(MenuUnified menu, VirtualCategory category, List<VirtualCategory> conflicts) {
        this.menu = menu;
        this.category = category;
        this.name = VirtualCategorySelectorButton.renderName(category.getDisplayName());
        this.lore = Collections.unmodifiableList(buildLore(category, conflicts));
    }

    private static List<String> buildLore(VirtualCategory category, List<VirtualCategory> conflicts) {
        List<String> lore = new ArrayList<>();
        for (String line : category.getLore()) {
            lore.add(VirtualCategorySelectorButton.renderName(line));
        }
        if (!conflicts.isEmpty()) {
            if (!lore.isEmpty()) {
                lore.add("");
            }
            lore.addAll(MessageManager.getLore("Menu.Unified.Conflicts.Header", null));
            for (VirtualCategory conflict : conflicts) {
                // Plain name (colors stripped) so the line's own style from messages applies.
                String plainName = ChatColor.stripColor(VirtualCategorySelectorButton.renderName(conflict.getDisplayName()));
                lore.add(MessageManager.getLegacyMessage("Menu.Unified.Conflicts.Line",
                        Placeholder.unparsed("category", plainName)));
            }
        }
        return lore;
    }

    @Override
    public ItemStack getDisplayItem(UltraPlayer ultraPlayer) {
        ItemStack stack = category.getIcon().parseItem();
        ItemMeta meta = stack.getItemMeta();
        meta.setDisplayName(name);
        meta.setLore(lore);
        stack.setItemMeta(meta);
        // Hide vanilla tooltip noise (elytra durability, tool attributes, etc.)
        ItemFactory.setFlags(stack);
        if (menu.getActiveVirtualCategory(ultraPlayer) == category) {
            ItemFactory.addGlow(stack);
        }
        return stack;
    }

    @Override
    public void onClick(ClickData clickData) {
        menu.openVirtual(clickData.getClicker(), category, 1);
    }
}
