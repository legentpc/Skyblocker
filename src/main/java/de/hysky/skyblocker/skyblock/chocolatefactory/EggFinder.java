package de.hysky.skyblocker.skyblock.chocolatefactory;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.mojang.brigadier.Command;
import com.mojang.serialization.Codec;
import it.unimi.dsi.fastutil.objects.ObjectImmutableList;
import org.apache.commons.text.WordUtils;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.TextColor;
import net.minecraft.util.StringRepresentable;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;

import de.hysky.skyblocker.SkyblockerMod;
import de.hysky.skyblocker.annotations.Init;
import de.hysky.skyblocker.config.SkyblockerConfigManager;
import de.hysky.skyblocker.debug.Debug;
import de.hysky.skyblocker.events.SkyblockEvents;
import de.hysky.skyblocker.utils.ColorUtils;
import de.hysky.skyblocker.utils.Constants;
import de.hysky.skyblocker.utils.ItemUtils;
import de.hysky.skyblocker.utils.Location;
import de.hysky.skyblocker.utils.Utils;
import de.hysky.skyblocker.utils.command.argumenttypes.EggTypeArgumentType;
import de.hysky.skyblocker.utils.render.LevelRenderExtractionCallback;
import de.hysky.skyblocker.utils.render.primitive.PrimitiveCollector;
import de.hysky.skyblocker.utils.scheduler.MessageScheduler;
import de.hysky.skyblocker.utils.time.SkyblockTime;
import de.hysky.skyblocker.utils.waypoint.Waypoint;
import de.hysky.skyblocker.utils.ws.Service;
import de.hysky.skyblocker.utils.ws.WsMessageHandler;
import de.hysky.skyblocker.utils.ws.WsStateManager;
import de.hysky.skyblocker.utils.ws.message.EggWaypointMessage;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal;

public class EggFinder {
	private static final Logger LOGGER = LoggerFactory.getLogger("Skyblocker Egg Finder");
	private static final Pattern EGG_FOUND_PATTERN = Pattern.compile("^(?:HOPPITY'S HUNT You found a Chocolate|You have already collected this Chocolate) (Breakfast|Lunch|Dinner|Brunch|Déjeuner|Supper) Egg");
	private static final Pattern NO_EGGS_PATTERN = Pattern.compile("^There are no hidden Chocolate Rabbit Eggs nearby! Try again later!$");
	private static final Set<Location> LOCATIONS = Set.of(
			Location.BACKWATER_BAYOU, Location.CRIMSON_ISLE, Location.CRYSTAL_HOLLOWS, Location.DEEP_CAVERNS,
			Location.DUNGEON_HUB, Location.DWARVEN_MINES, Location.GALATEA, Location.GOLEMFORGE, Location.HUB,
			Location.LOTUS_ATOLL, Location.SPIDERS_DEN, Location.THE_END, Location.THE_FARMING_ISLAND, Location.THE_PARK,
			Location.TORRHUS_CANYON
	);

	/**
	 * The eggs found at every location, so they can be restored when the player returns to a location.
	 */
	private static final EnumMap<Location, Map<EggType, Egg>> EGGS_BY_LOCATION = new EnumMap<>(Location.class);

	private static boolean isSpring = SkyblockTime.skyblockSeason.get() == SkyblockTime.Season.SPRING;

	@Init
	public static void init() {
		//The eggs of every location are kept when they are always shown, so they can be restored when the player returns to a location.
		ClientPlayConnectionEvents.JOIN.register((_, _, _) -> {
			if (!alwaysShowEggLocations()) clearEggs();
		});
		SkyblockEvents.LOCATION_CHANGE.register(EggFinder::handleLocationChange);
		ClientReceiveMessageEvents.ALLOW_GAME.register(EggFinder::onChatMessage);
		LevelRenderExtractionCallback.EVENT.register(EggFinder::extractRendering);
		ClientLifecycleEvents.CLIENT_STOPPING.register(_ -> saveEggs());
		loadEggs();

		SkyblockTime.HOUR_CHANGE.register(hour -> {
			if (!isSpring) return;
			boolean isOdd = getDayNumber(SkyblockTime.getSkyblockMillis()) % 2 == 1;

			for (EggType type : EggType.entries) {
				if (hour == type.resetHour && isOdd == type.oddDay) {
					type.collected = false;
					type.prevEgg = getEgg(type);
					forgetEggs(type);
				}
			}
		});
		SkyblockTime.SEASON_CHANGE.register(season -> {
			isSpring = season == SkyblockTime.Season.SPRING;
			if (!isSpring) clearEggs();
		});

		ClientCommandRegistrationCallback.EVENT.register((dispatcher, _) -> {
			dispatcher.register(literal(SkyblockerMod.NAMESPACE).then(literal("eggFinder").then(literal("shareLocation").then(argument("eggType", EggTypeArgumentType.eggType())
					.executes(context -> {
						EggType eggType = context.getArgument("eggType", EggType.class);
						Egg egg = getEgg(eggType);
						if (egg == null) {
							context.getSource().sendError(Constants.PREFIX.get().append(Component.translatable("skyblocker.helpers.hoppitysHunt.unableToShareEgg").withStyle(style -> style.withColor(ChatFormatting.RED))));
							return Command.SINGLE_SUCCESS;
						}
						MessageScheduler.INSTANCE.sendMessageAfterCooldown("[Skyblocker] Chocolate %s Egg found at %s".formatted(eggType.name, egg.pos.toShortString()), false);
						return Command.SINGLE_SUCCESS;
					})))));

			if (!Debug.debugEnabled()) return;
			dispatcher.register(literal(SkyblockerMod.NAMESPACE).then(literal("eggFinder").then(literal("resetFoundStatus")
					.executes(_ -> {
						for (EggType type : EggType.entries) {
							type.collected = false;
							Egg egg = getEgg(type);
							if (egg != null) egg.setMissing();
						}
						return Command.SINGLE_SUCCESS;
					}))));

			dispatcher.register(literal(SkyblockerMod.NAMESPACE).then(literal("eggFinder").then(literal("clearWaypoints")
					.executes(_ -> {
						clearEggs();
						return Command.SINGLE_SUCCESS;
					}))));
		});
	}

	public static void onWebsocketMessage(EggWaypointMessage message) {
		EggType eggType = message.eggType();
		setEgg(eggType, new Egg(message.coordinates(), eggType));
		eggType.onEggReceived();
	}

	private static void clearEggs() {
		for (EggType type : EggType.entries) {
			type.prevEgg = null;
		}
		EGGS_BY_LOCATION.clear();
		saveEggs();
	}

	/**
	 * Returns the egg of the given type at the current location, if it is known.
	 */
	private static @Nullable Egg getEgg(EggType type) {
		if (!Utils.isOnSkyblock()) return null;
		Map<EggType, Egg> eggs = EGGS_BY_LOCATION.get(Utils.getLocation());
		return eggs == null ? null : eggs.get(type);
	}

	/**
	 * Sets the egg of the given type at the current location.
	 */
	private static void setEgg(EggType type, @Nullable Egg egg) {
		if (!Utils.isOnSkyblock()) return;
		Map<EggType, Egg> eggs = EGGS_BY_LOCATION.computeIfAbsent(Utils.getLocation(), _ -> new EnumMap<>(EggType.class));
		if (egg == null) {
			eggs.remove(type);
		} else {
			eggs.put(type, egg);
		}
		saveEggs();
	}

	/**
	 * Removes the eggs of the given type from every location, e.g. when they reset.
	 */
	private static void forgetEggs(EggType type) {
		for (Map<EggType, Egg> eggs : EGGS_BY_LOCATION.values()) {
			eggs.remove(type);
		}
		saveEggs();
	}

	/**
	 * Loads the eggs of the previous session, so they are not lost when the game is restarted.
	 */
	private static void loadEggs() {
		if (!alwaysShowEggLocations()) return;
		EGGS_BY_LOCATION.putAll(EggStorage.load());
	}

	/**
	 * Saves the eggs, so they are not lost when the game is restarted.
	 */
	private static void saveEggs() {
		if (!alwaysShowEggLocations()) return;
		EggStorage.save(EGGS_BY_LOCATION);
	}

	/**
	 * Returns the number of the SkyBlock day at the given time, which increases by one every day.
	 * <p>
	 * The number is odd on the odd days of the year, which are the days the eggs of the odd day types reset on.
	 */
	private static long getDayNumber(long millis) {
		int year = (int) (Math.floor(millis / SkyblockTime.YEAR_LENGTH) + 1);
		int month = (int) (Math.floor(millis / SkyblockTime.MONTH_LENGTH) % 12);
		int day = (int) (Math.floor(millis / SkyblockTime.DAY_LENGTH) % 31 + 1);
		return year * 372L + month * 31L + day;
	}

	/**
	 * Returns the current SkyBlock time in hours, which increases monotonically.
	 */
	private static long getSkyBlockHour() {
		long millis = SkyblockTime.getSkyblockMillis();
		int hour = (int) (Math.floor(millis / SkyblockTime.HOUR_LENGTH) % 24);
		return getDayNumber(millis) * 24 + hour;
	}

	private static void handleLocationChange(Location location) {
		//The eggs of every location are kept when they are always shown, so they can be restored when the player returns to a location.
		if (!alwaysShowEggLocations()) clearEggs();
		if (!isSpring || !LOCATIONS.contains(location) || !SkyblockerConfigManager.get().helpers.chocolateFactory.enableEggFinder) return;
		WsStateManager.subscribeIsland(Service.EGG_WAYPOINTS, Optional.empty());
	}

	private static boolean alwaysShowEggLocations() {
		return SkyblockerConfigManager.get().helpers.chocolateFactory.alwaysShowEggLocations;
	}

	public static boolean checkIfEgg(ArmorStand armorStand, EggType eggType) {
		if (armorStand.hasCustomName() || !armorStand.isInvisible() || armorStand.showBasePlate()) return false;
		return handleArmorStand(armorStand, eggType);
	}

	private static boolean handleArmorStand(ArmorStand armorStand, EggType eggType) {
		for (ItemStack itemStack : ItemUtils.getArmor(armorStand)) {
			Optional<String> texture = ItemUtils.getHeadTextureOptional(itemStack);
			if (texture.isEmpty()) continue;
			if (texture.get().equals(eggType.texture)) {
				return true;
			}
		}
		return false;
	}

	private static void extractRendering(PrimitiveCollector collector) {
		if (!isSpring || !SkyblockerConfigManager.get().helpers.chocolateFactory.enableEggFinder) return;
		for (EggType type : EggType.entries) {
			Egg egg = getEgg(type);
			if (egg != null) egg.extractRendering(collector);
		}
	}

	@SuppressWarnings("SameReturnValue")
	private static boolean onChatMessage(Component text, boolean overlay) {
		if (overlay || !isSpring || !SkyblockerConfigManager.get().helpers.chocolateFactory.enableEggFinder) return true;
		Matcher matcher = NO_EGGS_PATTERN.matcher(text.getString());
		if (matcher.matches()) {
			for (EggType type : EggType.entries) {
				Egg egg = getEgg(type);
				if (egg == null) continue;
				type.collected = true;
				egg.setFound();
			}
			return true;
		}

		matcher.usePattern(EGG_FOUND_PATTERN);
		if (!matcher.find()) return true;

		try {
			EggType eggType = EggType.getTypeByName(matcher.group(1));
			if (eggType == null) return true;

			eggType.collected = true;
			Egg egg = getEgg(eggType);
			if (egg != null) {
				egg.setFound();
				return true;
			}

			LOGGER.info("[Skyblocker Egg Finder] Discovered a new egg!");
			Minecraft client = Minecraft.getInstance();
			if (client.player == null || client.level == null) return true;
			List<ArmorStand> entities = client.level.getEntitiesOfClass(ArmorStand.class,
					AABB.ofSize(client.player.position(), 4f, 4f, 4f),
					entity -> EggFinder.checkIfEgg(entity, eggType)
			);

			if (entities.size() != 1) return true;
			egg = new Egg(entities.getFirst().blockPosition().above(2), eggType);
			setEgg(eggType, egg);
			egg.setFound();
			eggType.sendEggMessage();
			//noinspection DataFlowIssue
			if (egg.equals(eggType.prevEgg)) {
				LOGGER.info("[Skyblocker Egg Finder] Not sharing this egg to the WebSocket - matches previous location");
				return true;
			}
			WsMessageHandler.sendLocationMessage(Service.EGG_WAYPOINTS,
					new EggWaypointMessage(eggType, egg.pos, Optional.empty()));
		} catch (IllegalArgumentException e) {
			LOGGER.error("[Skyblocker Egg Finder] Failed to process an egg!", e);
		}

		return true;
	}

	@SuppressWarnings("DataFlowIssue") //Removes that pesky "unboxing of Integer might cause NPE" warning when we already know it's not null
	public enum EggType implements StringRepresentable {
		BREAKFAST("Breakfast", TextColor.GOLD.getValue(), 7, "ewogICJ0aW1lc3RhbXAiIDogMTcxMTQ2MjY3MzE0OSwKICAicHJvZmlsZUlkIiA6ICJiN2I4ZTlhZjEwZGE0NjFmOTY2YTQxM2RmOWJiM2U4OCIsCiAgInByb2ZpbGVOYW1lIiA6ICJBbmFiYW5hbmFZZzciLAogICJzaWduYXR1cmVSZXF1aXJlZCIgOiB0cnVlLAogICJ0ZXh0dXJlcyIgOiB7CiAgICAiU0tJTiIgOiB7CiAgICAgICJ1cmwiIDogImh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvYTQ5MzMzZDg1YjhhMzE1ZDAzMzZlYjJkZjM3ZDhhNzE0Y2EyNGM1MWI4YzYwNzRmMWI1YjkyN2RlYjUxNmMyNCIKICAgIH0KICB9Cn0", true),
		LUNCH("Lunch", TextColor.BLUE.getValue(), 14, "ewogICJ0aW1lc3RhbXAiIDogMTcxMTQ2MjU2ODExMiwKICAicHJvZmlsZUlkIiA6ICI3NzUwYzFhNTM5M2Q0ZWQ0Yjc2NmQ4ZGUwOWY4MjU0NiIsCiAgInByb2ZpbGVOYW1lIiA6ICJSZWVkcmVsIiwKICAic2lnbmF0dXJlUmVxdWlyZWQiIDogdHJ1ZSwKICAidGV4dHVyZXMiIDogewogICAgIlNLSU4iIDogewogICAgICAidXJsIiA6ICJodHRwOi8vdGV4dHVyZXMubWluZWNyYWZ0Lm5ldC90ZXh0dXJlLzdhZTZkMmQzMWQ4MTY3YmNhZjk1MjkzYjY4YTRhY2Q4NzJkNjZlNzUxZGI1YTM0ZjJjYmM2NzY2YTAzNTZkMGEiCiAgICB9CiAgfQp9", true),
		DINNER("Dinner", TextColor.GREEN.getValue(), 21, "ewogICJ0aW1lc3RhbXAiIDogMTcxMTQ2MjY0OTcwMSwKICAicHJvZmlsZUlkIiA6ICI3NGEwMzQxNWY1OTI0ZTA4YjMyMGM2MmU1NGE3ZjJhYiIsCiAgInByb2ZpbGVOYW1lIiA6ICJNZXp6aXIiLAogICJzaWduYXR1cmVSZXF1aXJlZCIgOiB0cnVlLAogICJ0ZXh0dXJlcyIgOiB7CiAgICAiU0tJTiIgOiB7CiAgICAgICJ1cmwiIDogImh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvZTVlMzYxNjU4MTlmZDI4NTBmOTg1NTJlZGNkNzYzZmY5ODYzMTMxMTkyODNjMTI2YWNlMGM0Y2M0OTVlNzZhOCIKICAgIH0KICB9Cn0", true),
		BRUNCH("Brunch", BREAKFAST.color, BREAKFAST.resetHour, BREAKFAST.texture, false),
		DEJEUNER("Déjeuner", LUNCH.color, LUNCH.resetHour, LUNCH.texture, false),
		SUPPER("Supper", DINNER.color, DINNER.resetHour, DINNER.texture, false);

		public static final Codec<EggType> CODEC = StringRepresentable.fromValues(EggType::values);

		//This is to not create an array each time we iterate over the values
		public static final ObjectImmutableList<EggType> entries = ObjectImmutableList.of(EggType.values());

		public final String name;
		public final int color;
		public final int resetHour;
		public final String texture;
		/**
		 * Whether the egg refreshes on an odd day.
		 */
		public final boolean oddDay;

		boolean collected = false;
		private @Nullable Egg prevEgg = null;

		EggType(String name, int color, int resetHour, String texture, Boolean oddDay) {
			this.name = name;
			this.color = color;
			this.resetHour = resetHour;
			this.texture = texture;
			this.oddDay = oddDay;
		}

		public void onEggReceived() {
			Egg egg = getEgg(this);
			if (egg == null) return;
			if (collected) {
				egg.setFound();
			} else if (SkyblockerConfigManager.get().helpers.chocolateFactory.sendEggFoundMessages) {
				sendEggMessage();
			}
		}

		public void sendEggMessage() {
			Egg egg = getEgg(this);
			if (egg == null) return;
			MutableComponent eggName = Component.translatable("skyblocker.helpers.hoppitysHunt.chocolateEgg", this.name).withColor(color);
			Minecraft.getInstance().player.sendSystemMessage(
					Constants.PREFIX.get().append(Component.translatable("skyblocker.helpers.hoppitysHunt.newEggDiscovered", eggName, egg.pos.toShortString())
					).withStyle(style -> style.withClickEvent(new ClickEvent.RunCommand("/skyblocker eggFinder shareLocation " + this))
							.withHoverEvent(new HoverEvent.ShowText(Component.translatable("skyblocker.helpers.hoppitysHunt.shareEggPrompt").withStyle(ChatFormatting.GREEN)))
					)
			);
		}

		@Override
		public String toString() {
			return WordUtils.capitalizeFully(this.name());
		}

		@Override
		public String getSerializedName() {
			return name;
		}

		public static @Nullable EggType getTypeByName(String eggType) {
			for (EggType type : EggType.entries) {
				if (type.name.equals(eggType)) {
					return type;
				}
			}

			LOGGER.info("[Skyblocker Egg Finder] Failed to get egg type for egg '{}'", eggType);
			return null;
		}

		/**
		 * Returns the time of the last reset of these eggs in SkyBlock hours.
		 * <p>
		 * The eggs of an earlier cycle have reset and do no longer exist.
		 */
		public long getLastResetTime() {
			long now = getSkyBlockHour();
			int day = (int) (now / 24);
			int hour = (int) (now % 24);
			//The eggs reset at the reset hour on the days matching the parity of the type
			int lastResetDay = day - (day % 2 == (oddDay ? 1 : 0) ? 0 : 1);
			if (lastResetDay == day && hour < resetHour) lastResetDay -= 2;
			return (long) lastResetDay * 24 + resetHour;
		}
	}

	static class Egg extends Waypoint {
		/**
		 * The time of the last reset of the eggs when they were found, used to discard them when they have reset.
		 */
		final long cycle;

		Egg(BlockPos pos, EggType eggType) {
			this(pos, eggType, eggType.getLastResetTime());
		}

		Egg(BlockPos pos, EggType eggType, long cycle) {
			super(pos, SkyblockerConfigManager.get().helpers.chocolateFactory.waypointType, ColorUtils.getFloatComponents(eggType.color), SkyblockerConfigManager.get().helpers.chocolateFactory.showThroughWalls);
			this.cycle = cycle;
		}

		/**
		 * The eggs are always rendered when they are always shown, even after they have been collected.
		 */
		@Override
		public boolean shouldRender() {
			return alwaysShowEggLocations() || super.shouldRender();
		}
	}
}
