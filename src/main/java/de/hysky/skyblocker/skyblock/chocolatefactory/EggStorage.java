package de.hysky.skyblocker.skyblock.chocolatefactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.core.BlockPos;

import de.hysky.skyblocker.SkyblockerMod;
import de.hysky.skyblocker.skyblock.chocolatefactory.EggFinder.Egg;
import de.hysky.skyblocker.skyblock.chocolatefactory.EggFinder.EggType;
import de.hysky.skyblocker.utils.Location;

/**
 * Stores the eggs of every location in a file, so they are not lost when the game is restarted.
 */
public class EggStorage {
	private static final Logger LOGGER = LoggerFactory.getLogger("Skyblocker Egg Storage");
	private static final Path EGGS_FILE = SkyblockerMod.CONFIG_DIR.resolve("eggs.json");
	private static final Codec<StoredEgg> STORED_EGG_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Codec.STRING.xmap(Location::from, Location::id).fieldOf("location").forGetter(StoredEgg::location),
			EggType.CODEC.fieldOf("type").forGetter(StoredEgg::type),
			BlockPos.CODEC.fieldOf("pos").forGetter(StoredEgg::pos),
			Codec.BOOL.fieldOf("collected").forGetter(StoredEgg::collected),
			Codec.LONG.fieldOf("cycle").forGetter(StoredEgg::cycle)
	).apply(instance, StoredEgg::new));
	private static final Codec<List<StoredEgg>> STORED_EGGS_CODEC = STORED_EGG_CODEC.listOf();

	private EggStorage() {
	}

	/**
	 * Saves the given eggs to the file.
	 */
	public static void save(Map<Location, Map<EggType, Egg>> eggs) {
		List<StoredEgg> storedEggs = new ArrayList<>();
		for (Map.Entry<Location, Map<EggType, Egg>> location : eggs.entrySet()) {
			for (Map.Entry<EggType, Egg> egg : location.getValue().entrySet()) {
				Egg value = egg.getValue();
				storedEggs.add(new StoredEgg(location.getKey(), egg.getKey(), value.pos, !value.isEnabled(), value.cycle));
			}
		}

		try (BufferedWriter writer = Files.newBufferedWriter(EGGS_FILE)) {
			JsonElement eggsJson = STORED_EGGS_CODEC.encodeStart(JsonOps.INSTANCE, storedEggs).resultOrPartial(LOGGER::error).orElseThrow();
			SkyblockerMod.GSON.toJson(eggsJson, writer);
		} catch (Exception e) {
			LOGGER.error("[Skyblocker Egg Storage] Encountered exception while saving the eggs", e);
		}
	}

	/**
	 * Loads the eggs from the file, discarding the eggs that have reset since they were found.
	 */
	public static Map<Location, Map<EggType, Egg>> load() {
		Map<Location, Map<EggType, Egg>> eggs = new EnumMap<>(Location.class);
		try (BufferedReader reader = Files.newBufferedReader(EGGS_FILE)) {
			for (JsonElement element : SkyblockerMod.GSON.fromJson(reader, JsonArray.class)) {
				//The eggs are parsed one by one, so a single unknown egg type does not discard all of them
				STORED_EGG_CODEC.parse(JsonOps.INSTANCE, element).resultOrPartial(LOGGER::error).ifPresent(storedEgg -> {
					if (storedEgg.cycle() != storedEgg.type().getLastResetTime()) return; //The eggs have reset since they were found
					Egg egg = new Egg(storedEgg.pos(), storedEgg.type(), storedEgg.cycle());
					egg.setEnabled(!storedEgg.collected());
					eggs.computeIfAbsent(storedEgg.location(), _ -> new EnumMap<>(EggType.class)).put(storedEgg.type(), egg);
				});
			}
			LOGGER.info("[Skyblocker Egg Storage] Loaded {} eggs", eggs.size());
		} catch (NoSuchFileException _) {
		} catch (Exception e) {
			LOGGER.error("[Skyblocker Egg Storage] Encountered exception while loading the eggs", e);
		}
		return eggs;
	}

	private record StoredEgg(Location location, EggType type, BlockPos pos, boolean collected, long cycle) {
	}
}
