package autotrade;

import autotrade.mixin.MerchantScreenAccessor;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.inventory.MerchantScreen;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundSelectTradePacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.item.trading.Merchant;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;
import org.lwjgl.glfw.GLFW;

import java.util.HashMap;
import java.util.Map;

public class AutoTrade implements ClientModInitializer {
    enum Speed {
        SLOW(20), MEDIUM(10), FAST(4), INSTANT(0);
        final int delay;
        Speed(int delay) { this.delay = delay; }
    }

    private static final int REVISIT_TICKS = 20 * 60 * 5; // skip a finished villager for 5 minutes

    private KeyMapping toggleKey;
    private boolean autoTrade = true;
    private boolean autoOpen = false;
    private boolean picking = false;
    private Speed speed = Speed.INSTANT;
    private String targetKey = null;
    private Component targetName = Component.literal("none");

    private long tick = 0;
    private int tradeWait = 0;
    private int openWait = 0;
    private int screenAge = 0;
    private boolean openedByMod = false;
    private boolean keepOpen = false; // Shift held while opening
    private int currentId = -1;       // villager last clicked
    private final Map<Integer, Long> visited = new HashMap<>();

    private Button pickButton, tradeButton, openButton;

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "Toggle auto open", InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_RIGHT_BRACKET, KeyMapping.Category.MISC));

        UseEntityCallback.EVENT.register((player, level, hand, entity, hit) -> {
            if (level.isClientSide() && entity instanceof Merchant) {
                currentId = entity.getId();
                visited.put(currentId, tick);
            }
            return InteractionResult.PASS;
        });

        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (!(screen instanceof MerchantScreen merchantScreen)) return;
            screenAge = 0;
            tradeWait = 0;
            picking = false;
            keepOpen = client.hasShiftDown();

            int left = (width - 276) / 2;
            int top = (height - 166) / 2;
            int row1 = Math.max(0, top - 44);
            int row2 = row1 + 22;

            pickButton = Button.builder(Component.empty(), b -> {
                picking = !picking;
                refresh();
            }).bounds(left, row1, 137, 20).build();

            Button speedButton = Button.builder(Component.literal("Speed: " + speed), b -> {
                speed = Speed.values()[(speed.ordinal() + 1) % Speed.values().length];
                tradeWait = speed.delay;
                b.setMessage(Component.literal("Speed: " + speed));
            }).bounds(left + 139, row1, 137, 20).build();

            tradeButton = Button.builder(Component.empty(), b -> {
                autoTrade = !autoTrade;
                refresh();
            })
                    .bounds(left, row2, 137, 20).build();

            openButton = Button.builder(Component.empty(), b -> toggle(client)).bounds(left + 139, row2, 137, 20).build();

            Screens.getButtons(screen).add(pickButton);
            Screens.getButtons(screen).add(speedButton);
            Screens.getButtons(screen).add(tradeButton);
            Screens.getButtons(screen).add(openButton);
            refresh();

            ScreenKeyboardEvents.allowKeyPress(screen).register((s, event) -> {
                if (!toggleKey.matches(event)) return true;
                toggle(client);
                return false;
            });

            // While picking, a click on a trade selects it instead of using it
            ScreenMouseEvents.allowMouseClick(screen).register((s, event) -> {
                if (!picking || event.button() != 0) return true;
                double x = event.x() - (left + 5);
                double y = event.y() - (top + 18);
                if (x < 0 || x >= 88 || y < 0 || y >= 140) return true;

                int index = ((MerchantScreenAccessor) merchantScreen).autotrade$getScrollOff() + (int) (y / 20);
                MerchantOffers offers = merchantScreen.getMenu().getOffers();
                if (index < offers.size()) {
                    ItemStack result = offers.get(index).getResult();
                    targetKey = key(result);
                    targetName = name(result);
                    picking = false;
                    visited.clear();
                    refresh();
                }
                return false;
            });
        });

        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
    }

    private void toggle(Minecraft client) {
        autoOpen = !autoOpen;
        if (autoOpen) autoTrade = true;
        openWait = 0;
        refresh();
        if (client.player != null) {
            client.player.displayClientMessage(
                    Component.literal(autoOpen && targetKey == null
                            ? "Auto open: ON - open a villager and pick an item first"
                            : "Auto open: " + onOff(autoOpen)), true);
        }
    }

    private void refresh() {
        if (pickButton == null) return;
        pickButton.setMessage(picking
                ? Component.literal("Click a trade...")
                : Component.literal("Item: ").append(targetName));
        tradeButton.setMessage(Component.literal("Auto trade: " + onOff(autoTrade)));
        openButton.setMessage(Component.literal("Auto open: " + onOff(autoOpen)));
    }

    private static String onOff(boolean value) {
        return value ? "ON" : "OFF";
    }

    private static String key(ItemStack stack) {
        StringBuilder key = new StringBuilder(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
        ItemEnchantments stored = stack.get(DataComponents.STORED_ENCHANTMENTS);
        if (stored != null) {
            stored.entrySet().stream()
                    .map(e -> e.getKey().getRegisteredName() + ":" + e.getIntValue())
                    .sorted()
                    .forEach(s -> key.append('|').append(s));
        }
        return key.toString();
    }

    private static Component name(ItemStack stack) {
        ItemEnchantments stored = stack.get(DataComponents.STORED_ENCHANTMENTS);
        if (stored != null) {
            for (var e : stored.entrySet()) {
                return Enchantment.getFullname(e.getKey(), e.getIntValue());
            }
        }
        return stack.getHoverName();
    }

    private void onTick(Minecraft client) {
        tick++;
        while (toggleKey.consumeClick()) toggle(client);

        if (client.player == null || client.level == null || client.gameMode == null) {
            autoOpen = false;
            openedByMod = false;
            visited.clear();
            return;
        }

        if (client.screen instanceof MerchantScreen screen) {
            tradeTick(client, screen.getMenu());
        } else if (client.screen == null) {
            openedByMod = openedByMod && openWait > 0;
            openTick(client);
        }
    }

    private void openTick(Minecraft client) {
        if (openWait > 0) {
            openWait--;
            return;
        }
        if (!autoOpen || targetKey == null || client.player.isShiftKeyDown()) return;

        Entity best = null;
        double bestDistance = 9.0; // 3 blocks from your eyes to the villager
        for (Entity entity : client.level.entitiesForRendering()) {
            if (!(entity instanceof Merchant) || !entity.isAlive()) continue;
            Long last = visited.get(entity.getId());
            if (last != null && tick - last < REVISIT_TICKS) continue;
            double distance = entity.getBoundingBox().distanceToSqr(client.player.getEyePosition());
            if (distance <= bestDistance) {
                best = entity;
                bestDistance = distance;
            }
        }
        if (best == null) return;

        currentId = best.getId();
        visited.put(currentId, tick);
        openedByMod = true;
        openWait = 10;
        client.gameMode.interact(client.player, best, InteractionHand.MAIN_HAND);
    }

    private void tradeTick(Minecraft client, MerchantMenu menu) {
        screenAge++;
        if (!autoTrade || keepOpen || picking || targetKey == null) return;
        if (tradeWait > 0) {
            tradeWait--;
            return;
        }

        boolean traded = false;
        int limit = speed == Speed.INSTANT ? 64 : 1;
        for (int i = 0; i < limit; i++) {
            if (!tradeOnce(client, menu)) break;
            traded = true;
        }
        tradeWait = speed.delay;

        boolean loaded = !menu.getOffers().isEmpty();
        if (traded || screenAge <= (loaded ? 2 : 20)) return;

        boolean sells = false;
        boolean stocked = false;
        for (MerchantOffer offer : menu.getOffers()) {
            if (!key(offer.getResult()).equals(targetKey)) continue;
            sells = true;
            if (!offer.isOutOfStock()) stocked = true;
        }

        if (stocked) {
            // Still in stock but the trade failed: no emeralds or inventory full
            client.player.displayClientMessage(
                    Component.literal("Can't trade: check emeralds and inventory space"), true);
            visited.remove(currentId);
            autoOpen = false;
            refresh();
            tradeWait = 20;
        }

        // Close when this villager is finished, or if the mod opened it
        if (openedByMod || (sells && !stocked)) {
            openedByMod = false;
            openWait = 1;
            client.player.closeContainer();
        }
    }

    private boolean tradeOnce(Minecraft client, MerchantMenu menu) {
        MerchantOffers offers = menu.getOffers();
        for (int i = 0; i < offers.size(); i++) {
            MerchantOffer offer = offers.get(i);
            if (offer.isOutOfStock() || !key(offer.getResult()).equals(targetKey)) continue;

            menu.setSelectionHint(i);
            menu.tryMoveItems(i);
            client.getConnection().send(new ServerboundSelectTradePacket(i));
            if (!menu.getSlot(2).hasItem()) continue; // can't afford it

            client.gameMode.handleInventoryMouseClick(
                    menu.containerId, 2, 0, ClickType.QUICK_MOVE, client.player);
            return !menu.getSlot(2).hasItem() || offer.isOutOfStock(); // false if inventory is full
        }
        return false;
    }
}
