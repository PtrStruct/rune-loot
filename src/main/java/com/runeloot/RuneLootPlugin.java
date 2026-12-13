package com.runeloot;

import com.google.inject.Provides;
import java.awt.image.BufferedImage;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import javax.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.events.NpcLootReceived;
import net.runelite.client.game.ItemManager;
import net.runelite.client.game.ItemStack;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.plugins.loottracker.LootReceived;
import net.runelite.client.ui.overlay.OverlayManager;
import net.runelite.http.api.item.ItemPrice;

@Slf4j
@PluginDescriptor(
	name = "Rune Loot",
	description = "Shows an animated popup for drops at or above a configurable GP value threshold",
	tags = {"loot", "drop", "notification", "value", "popup", "rune"}
)
public class RuneLootPlugin extends Plugin
{
	/**
	 * How long a drop seen through one loot event waits for its duplicate from the other.
	 * NPC loot normally arrives through both within a tick of each other.
	 */
	private static final int LOOT_MATCH_WINDOW_TICKS = 10;

	@Inject private Client client;
	@Inject private RuneLootConfig config;
	@Inject private RuneLootOverlay overlay;
	@Inject private OverlayManager overlayManager;
	@Inject private ItemManager itemManager;
	@Inject private ClientThread clientThread;
	@Inject private RuneLootSoundPlayer soundPlayer;
	@Inject private ConfigManager configManager;

	/** Drops recently shown from one loot event, so the same drop from the other event is skipped. */
	private final Deque<SeenLoot> recentLoot = new ArrayDeque<>();

	@Override
	protected void startUp()
	{
		overlayManager.add(overlay);
		log.debug("Rune Loot started");
	}

	@Override
	protected void shutDown()
	{
		overlayManager.remove(overlay);
		overlay.clearQueue();
		recentLoot.clear();
		log.debug("Rune Loot stopped");
	}

	/**
	 * NPC loot detected from the drops appearing on the ground. For most NPCs this fires a game tick
	 * before the loot tracker's {@link LootReceived}, and it is the event Dink takes its loot screenshot
	 * on, so the popup must be queued here to be in that screenshot.
	 */
	@Subscribe
	public void onNpcLootReceived(NpcLootReceived event)
	{
		if (isDuplicate(event.getItems(), true)) return;
		if (!config.showNpcDrops()) return;
		checkItems(event.getItems());
	}

	@Subscribe
	public void onLootReceived(LootReceived event)
	{
		if (isDuplicate(event.getItems(), false)) return;

		switch (event.getType())
		{
			case NPC:
			case PICKPOCKET:
				if (!config.showNpcDrops()) return;
				break;
			case PLAYER:
				if (!config.showPlayerDrops()) return;
				break;
			case EVENT:
			{
				String name = event.getName().toLowerCase(Locale.ROOT);
				boolean isRaid = name.contains("chambers") || name.contains("theatre")
					|| name.contains("tombs") || name.contains("raids");
				boolean isClue = name.contains("casket") || name.contains("clue");
				if (isRaid && !config.showRaidLoot()) return;
				if (isClue && !config.showClueRewards()) return;
				if (!isRaid && !isClue && !config.showOtherEvents()) return;
				break;
			}
			default:
				return;
		}
		checkItems(event.getItems());
	}

	@Subscribe
	public void onConfigChanged(ConfigChanged event)
	{
		if (!"rune-loot".equals(event.getGroup())) return;
		if ("testTrigger".equals(event.getKey()) && "true".equals(event.getNewValue()))
		{
			configManager.setConfiguration("rune-loot", "testTrigger", false);
			String name = config.testItemName();
			if (name != null && !name.isEmpty())
			{
				clientThread.invokeLater(() -> fireTestNotification(name));
			}
		}
	}

	private void fireTestNotification(String input)
	{
		String trimmed = input.trim();
		int id;

		try
		{
			id = Integer.parseInt(trimmed);
		}
		catch (NumberFormatException ignored)
		{
			List<ItemPrice> results = itemManager.search(trimmed);
			if (results.isEmpty())
			{
				log.debug("No item found for test input: {}", trimmed);
				return;
			}
			id = results.get(0).getId();
		}

		var comp = itemManager.getItemComposition(id);
		long gePrice = itemManager.getItemPrice(id);
		boolean geTradeable = comp.isGeTradeable() || gePrice > 0;
		long value = gePrice > 0 ? gePrice : comp.getHaPrice();
		queueNotification(comp.getName(), value, itemManager.getImage(id, 1, comp.isStackable()), geTradeable);
	}

	/**
	 * NPC drops arrive through both {@link NpcLootReceived} and {@link LootReceived}, in either order.
	 * Returns true if the other event already reported this exact drop; otherwise remembers it.
	 */
	private boolean isDuplicate(Collection<ItemStack> items, boolean fromGroundItems)
	{
		int tick = client.getTickCount();
		String key = lootKey(items);

		Iterator<SeenLoot> it = recentLoot.iterator();
		while (it.hasNext())
		{
			SeenLoot seen = it.next();
			if (tick - seen.tick > LOOT_MATCH_WINDOW_TICKS)
			{
				it.remove();
			}
			else if (seen.fromGroundItems != fromGroundItems && seen.key.equals(key))
			{
				it.remove();
				return true;
			}
		}

		recentLoot.add(new SeenLoot(key, fromGroundItems, tick));
		return false;
	}

	/** Item IDs and total quantities, independent of order and stack splitting. */
	private static String lootKey(Collection<ItemStack> items)
	{
		Map<Integer, Long> totals = new TreeMap<>();
		for (ItemStack item : items)
		{
			totals.merge(item.getId(), (long) item.getQuantity(), Long::sum);
		}
		return totals.toString();
	}

	private static final class SeenLoot
	{
		private final String key;
		private final boolean fromGroundItems;
		private final int tick;

		private SeenLoot(String key, boolean fromGroundItems, int tick)
		{
			this.key = key;
			this.fromGroundItems = fromGroundItems;
			this.tick = tick;
		}
	}

	private void checkItems(Collection<ItemStack> items)
	{
		for (ItemStack item : items)
		{
			var comp = itemManager.getItemComposition(item.getId());

			if (isExcluded(comp.getName())) continue;

			long gePrice = itemManager.getItemPrice(item.getId());

			boolean geTradeable = comp.isGeTradeable() || gePrice > 0;

			if (!geTradeable && !config.showUntradeable()) continue;

			long unitValue = gePrice > 0 ? gePrice : comp.getHaPrice();
			long totalValue = unitValue * item.getQuantity();

			if (geTradeable && totalValue < config.valueThreshold()) continue;

			queueNotification(comp.getName(), totalValue,
				itemManager.getImage(item.getId(), item.getQuantity(), comp.isStackable()),
				geTradeable);
		}
	}

	private void queueNotification(String name, long value, BufferedImage icon, boolean geTradeable)
	{
		overlay.addNotification(new RuneLootNotification(cleanName(name), value, icon, geTradeable));
		soundPlayer.playAsync();
	}

	private static String cleanName(String name)
	{
		return name.replaceAll("\\s*\\(Members'?\\)", "").trim();
	}

	private boolean isExcluded(String name)
	{
		String excluded = config.excludedItems();
		if (excluded == null || excluded.isEmpty()) return false;

		String cleaned = cleanName(name);
		for (String token : excluded.split(","))
		{
			if (token.trim().equalsIgnoreCase(cleaned)) return true;
		}
		return false;
	}

	@Provides
	RuneLootConfig provideConfig(ConfigManager configManager)
	{
		return configManager.getConfig(RuneLootConfig.class);
	}
}
