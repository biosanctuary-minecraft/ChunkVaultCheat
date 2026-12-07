package com.chunkvault.bot;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * Loads all vanilla Minecraft 26.2 recipes and item tags directly from the game's
 * {@code data/minecraft} resources and resolves raw gathering sources (including Silk Touch rules).
 */
public final class VanillaRecipeCatalog {

    public enum RecipeType {
        CRAFTING_SHAPED,
        CRAFTING_SHAPELESS,
        SMELTING,
        SMITHING
    }

    public enum CatalogCategory {
        ALL("bot.catalog.tab.all", "minecraft:compass"),
        BLOCKS("bot.catalog.tab.blocks", "minecraft:bricks"),
        WOOD("bot.catalog.tab.wood", "minecraft:oak_log"),
        REDSTONE("bot.catalog.tab.redstone", "minecraft:repeater"),
        ORES("bot.catalog.tab.ores", "minecraft:diamond"),
        MISC("bot.catalog.tab.misc", "minecraft:crafting_table");

        private final String langKey;
        private final String iconItemId;

        CatalogCategory(String langKey, String iconItemId) {
            this.langKey = langKey;
            this.iconItemId = iconItemId;
        }

        public String langKey() {
            return langKey;
        }

        public String iconItemId() {
            return iconItemId;
        }
    }

    public record IngredientChoice(List<String> itemIds) {}

    public record RecipeDef(
            String id,
            RecipeType type,
            String outputItemId,
            int outputCount,
            int width,
            int height,
            List<IngredientChoice> ingredients
    ) {
        public boolean fitsIn2x2() {
            return switch (type) {
                case CRAFTING_SHAPED -> width <= 2 && height <= 2;
                case CRAFTING_SHAPELESS -> ingredients.size() <= 4;
                case SMELTING, SMITHING -> false;
            };
        }
    }

    public record RawSource(
            String itemId,
            List<String> blockIds,
            String dimension,
            boolean requiresSilkTouch,
            boolean isWoodLog,
            int preferredY
    ) {}

    private static final VanillaRecipeCatalog INSTANCE = new VanillaRecipeCatalog();

    private static final Set<String> SILK_ONLY_BLOCKS = Set.of(
            "minecraft:stone",
            "minecraft:deepslate",
            "minecraft:grass_block",
            "minecraft:mycelium",
            "minecraft:podzol",
            "minecraft:ice",
            "minecraft:packed_ice",
            "minecraft:blue_ice",
            "minecraft:glowstone",
            "minecraft:glass",
            "minecraft:clay",
            "minecraft:sea_lantern",
            "minecraft:bookshelf",
            "minecraft:chiseled_bookshelf",
            "minecraft:coal_ore",
            "minecraft:deepslate_coal_ore",
            "minecraft:iron_ore",
            "minecraft:deepslate_iron_ore",
            "minecraft:copper_ore",
            "minecraft:deepslate_copper_ore",
            "minecraft:gold_ore",
            "minecraft:deepslate_gold_ore",
            "minecraft:redstone_ore",
            "minecraft:deepslate_redstone_ore",
            "minecraft:emerald_ore",
            "minecraft:deepslate_emerald_ore",
            "minecraft:lapis_ore",
            "minecraft:deepslate_lapis_ore",
            "minecraft:diamond_ore",
            "minecraft:deepslate_diamond_ore",
            "minecraft:nether_quartz_ore",
            "minecraft:nether_gold_ore",
            "minecraft:sculk",
            "minecraft:sculk_catalyst",
            "minecraft:sculk_sensor",
            "minecraft:sculk_shrieker",
            "minecraft:amethyst_cluster",
            "minecraft:turtle_egg"
    );

    private static final Set<String> WOOD_LOGS = Set.of(
            "minecraft:oak_log",
            "minecraft:birch_log",
            "minecraft:spruce_log",
            "minecraft:jungle_log",
            "minecraft:acacia_log",
            "minecraft:dark_oak_log",
            "minecraft:mangrove_log",
            "minecraft:cherry_log",
            "minecraft:pale_oak_log"
    );

    private static final Set<String> UNOBTAINABLE_BLOCKS = Set.of(
            "minecraft:air",
            "minecraft:cave_air",
            "minecraft:void_air",
            "minecraft:bedrock",
            "minecraft:barrier",
            "minecraft:light",
            "minecraft:structure_void",
            "minecraft:structure_block",
            "minecraft:jigsaw",
            "minecraft:command_block",
            "minecraft:chain_command_block",
            "minecraft:repeating_command_block",
            "minecraft:command_block_minecart",
            "minecraft:spawner",
            "minecraft:trial_spawner",
            "minecraft:vault",
            "minecraft:end_portal_frame",
            "minecraft:reinforced_deepslate",
            "minecraft:budding_amethyst",
            "minecraft:farmland",
            "minecraft:dirt_path",
            "minecraft:petrified_oak_slab",
            "minecraft:suspicious_sand",
            "minecraft:suspicious_gravel",
            "minecraft:player_head",
            "minecraft:sponge",
            "minecraft:wet_sponge",
            "minecraft:nether_portal",
            "minecraft:end_portal",
            "minecraft:end_gateway",
            "minecraft:frogspawn"
    );

    private volatile boolean loaded;
    private Map<String, List<String>> resolvedTags = Map.of();
    private Map<String, List<RecipeDef>> recipesByOutput = Map.of();
    private Map<String, RawSource> explicitRawSources = Map.of();
    private int totalRecipeCount;
    private volatile List<String> allObtainableIds;

    private VanillaRecipeCatalog() {}

    public static VanillaRecipeCatalog get() {
        INSTANCE.ensureLoaded();
        return INSTANCE;
    }

    private void ensureLoaded() {
        if (loaded) return;
        synchronized (this) {
            if (loaded) return;
            Map<String, List<String>> rawTagRefs = new HashMap<>();
            Map<String, List<RecipeDef>> parsedRecipes = new LinkedHashMap<>();

            try {
                loadFromVanillaData(rawTagRefs, parsedRecipes);
            } catch (Throwable t) {
                System.err.println("[ChunkVault] VanillaRecipeCatalog load error: " + t);
            }

            Map<String, List<String>> resolved = new HashMap<>();
            for (String tagKey : rawTagRefs.keySet()) {
                resolved.put(tagKey, resolveTagRecursive(tagKey, rawTagRefs, resolved, new HashSet<>()));
            }
            this.resolvedTags = Collections.unmodifiableMap(resolved);

            // Re-resolve recipe ingredient choices now that full tag map is ready
            Map<String, List<RecipeDef>> finalized = new LinkedHashMap<>();
            int count = 0;
            for (Map.Entry<String, List<RecipeDef>> entry : parsedRecipes.entrySet()) {
                List<RecipeDef> list = new ArrayList<>(entry.getValue().size());
                for (RecipeDef def : entry.getValue()) {
                    list.add(def);
                    count++;
                }
                finalized.put(entry.getKey(), Collections.unmodifiableList(list));
            }
            this.recipesByOutput = Collections.unmodifiableMap(finalized);
            this.totalRecipeCount = count;
            this.explicitRawSources = buildExplicitRawSources();
            this.loaded = true;
        }
    }

    private void loadFromVanillaData(
            Map<String, List<String>> rawTagRefs,
            Map<String, List<RecipeDef>> parsedRecipes
    ) throws Exception {
        Map<String, JsonObject> tagJsons = new HashMap<>();
        Map<String, JsonObject> recipeJsons = new HashMap<>();

        boolean loadedViaFabric = false;
        try {
            var opt = FabricLoader.getInstance().getModContainer("minecraft");
            if (opt.isPresent()) {
                for (Path root : opt.get().getRootPaths()) {
                    Path dataRoot = root.resolve("data").resolve("minecraft");
                    if (Files.isDirectory(dataRoot)) {
                        collectFromDirectory(dataRoot, tagJsons, recipeJsons);
                        loadedViaFabric = true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        if (!loadedViaFabric || recipeJsons.isEmpty()) {
            CodeSource cs = BuiltInRegistries.class.getProtectionDomain().getCodeSource();
            if (cs != null && cs.getLocation() != null) {
                Path codePath = Paths.get(cs.getLocation().toURI());
                if (Files.isDirectory(codePath)) {
                    Path dataRoot = codePath.resolve("data").resolve("minecraft");
                    if (Files.isDirectory(dataRoot)) {
                        collectFromDirectory(dataRoot, tagJsons, recipeJsons);
                    }
                } else if (Files.isRegularFile(codePath)) {
                    collectFromJar(codePath, tagJsons, recipeJsons);
                }
            }
        }

        for (Map.Entry<String, JsonObject> e : tagJsons.entrySet()) {
            List<String> entries = new ArrayList<>();
            JsonArray arr = e.getValue().has("values") && e.getValue().get("values").isJsonArray()
                    ? e.getValue().getAsJsonArray("values")
                    : null;
            if (arr != null) {
                for (JsonElement el : arr) {
                    if (el.isJsonPrimitive()) {
                        entries.add(el.getAsString());
                    } else if (el.isJsonObject()) {
                        JsonObject obj = el.getAsJsonObject();
                        if (obj.has("id")) entries.add(obj.get("id").getAsString());
                    }
                }
            }
            rawTagRefs.put(e.getKey(), entries);
        }

        // Temporarily expose rawTagRefs during recipe parsing via local helper map
        Map<String, List<String>> resolvedNow = new HashMap<>();
        for (String tagKey : rawTagRefs.keySet()) {
            resolvedNow.put(tagKey, resolveTagRecursive(tagKey, rawTagRefs, resolvedNow, new HashSet<>()));
        }

        for (Map.Entry<String, JsonObject> e : recipeJsons.entrySet()) {
            RecipeDef def = parseRecipeJson(e.getKey(), e.getValue(), resolvedNow);
            if (def != null) {
                parsedRecipes.computeIfAbsent(def.outputItemId(), k -> new ArrayList<>()).add(def);
            }
        }
    }

    private static void collectFromDirectory(
            Path dataMinecraftRoot,
            Map<String, JsonObject> tagJsons,
            Map<String, JsonObject> recipeJsons
    ) throws IOException {
        Path tagsDir = dataMinecraftRoot.resolve("tags").resolve("item");
        if (Files.isDirectory(tagsDir)) {
            try (Stream<Path> s = Files.walk(tagsDir)) {
                s.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".json"))
                        .forEach(p -> {
                            String rel = tagsDir.relativize(p).toString().replace('\\', '/');
                            String key = "minecraft:" + rel.substring(0, rel.length() - ".json".length());
                            try (InputStream in = Files.newInputStream(p)) {
                                JsonElement el = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                                if (el != null && el.isJsonObject()) {
                                    tagJsons.putIfAbsent(key, el.getAsJsonObject());
                                }
                            } catch (Exception ignored) {
                            }
                        });
            }
        }
        Path recDir = dataMinecraftRoot.resolve("recipe");
        if (Files.isDirectory(recDir)) {
            try (Stream<Path> s = Files.walk(recDir)) {
                s.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".json"))
                        .forEach(p -> {
                            String rel = recDir.relativize(p).toString().replace('\\', '/');
                            String key = "minecraft:" + rel.substring(0, rel.length() - ".json".length());
                            try (InputStream in = Files.newInputStream(p)) {
                                JsonElement el = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                                if (el != null && el.isJsonObject()) {
                                    recipeJsons.putIfAbsent(key, el.getAsJsonObject());
                                }
                            } catch (Exception ignored) {
                            }
                        });
            }
        }
    }

    private static void collectFromJar(
            Path jarPath,
            Map<String, JsonObject> tagJsons,
            Map<String, JsonObject> recipeJsons
    ) throws IOException {
        String tagPrefix = "data/minecraft/tags/item/";
        String recPrefix = "data/minecraft/recipe/";
        try (JarFile jf = new JarFile(jarPath.toFile())) {
            Enumeration<JarEntry> entries = jf.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if (!name.endsWith(".json")) continue;
                if (name.startsWith(tagPrefix)) {
                    String key = "minecraft:" + name.substring(tagPrefix.length(), name.length() - ".json".length());
                    try (InputStream in = jf.getInputStream(entry)) {
                        JsonElement el = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                        if (el != null && el.isJsonObject()) {
                            tagJsons.putIfAbsent(key, el.getAsJsonObject());
                        }
                    } catch (Exception ignored) {
                    }
                } else if (name.startsWith(recPrefix)) {
                    String key = "minecraft:" + name.substring(recPrefix.length(), name.length() - ".json".length());
                    try (InputStream in = jf.getInputStream(entry)) {
                        JsonElement el = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                        if (el != null && el.isJsonObject()) {
                            recipeJsons.putIfAbsent(key, el.getAsJsonObject());
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }

    private static List<String> resolveTagRecursive(
            String tagKey,
            Map<String, List<String>> raw,
            Map<String, List<String>> cache,
            Set<String> visiting
    ) {
        List<String> cached = cache.get(tagKey);
        if (cached != null) return cached;
        if (!visiting.add(tagKey)) return List.of();
        List<String> entries = raw.get(tagKey);
        if (entries == null) {
            visiting.remove(tagKey);
            return List.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String entry : entries) {
            if (entry == null || entry.isEmpty()) continue;
            if (entry.startsWith("#")) {
                out.addAll(resolveTagRecursive(entry.substring(1), raw, cache, visiting));
            } else {
                out.add(normalizeId(entry));
            }
        }
        visiting.remove(tagKey);
        List<String> result = Collections.unmodifiableList(new ArrayList<>(out));
        cache.put(tagKey, result);
        return result;
    }

    private static RecipeDef parseRecipeJson(String recipeId, JsonObject json, Map<String, List<String>> tags) {
        if (json == null || !json.has("type") || !json.has("result")) return null;
        String type = json.get("type").getAsString();
        JsonObject resObj = json.getAsJsonObject("result");
        if (resObj == null || !resObj.has("id")) return null;
        String outputId = normalizeId(resObj.get("id").getAsString());
        int outputCount = resObj.has("count") ? Math.max(1, resObj.get("count").getAsInt()) : 1;

        switch (type) {
            case "minecraft:crafting_shaped" -> {
                if (!json.has("pattern") || !json.has("key")) return null;
                JsonArray pat = json.getAsJsonArray("pattern");
                JsonObject keyObj = json.getAsJsonObject("key");
                int height = pat.size();
                if (height <= 0 || height > 3) return null;
                int width = 0;
                List<String> rows = new ArrayList<>(height);
                for (JsonElement rowEl : pat) {
                    String r = rowEl.getAsString();
                    rows.add(r);
                    width = Math.max(width, r.length());
                }
                if (width <= 0 || width > 3) return null;

                List<IngredientChoice> slots = new ArrayList<>(width * height);
                for (int r = 0; r < height; r++) {
                    String row = rows.get(r);
                    for (int c = 0; c < width; c++) {
                        char ch = c < row.length() ? row.charAt(c) : ' ';
                        if (ch == ' ') {
                            slots.add(null);
                        } else {
                            JsonElement keyEl = keyObj.get(String.valueOf(ch));
                            IngredientChoice choice = parseIngredient(keyEl, tags);
                            if (choice == null || choice.itemIds().isEmpty()) {
                                return null;
                            }
                            slots.add(choice);
                        }
                    }
                }
                return new RecipeDef(recipeId, RecipeType.CRAFTING_SHAPED, outputId, outputCount, width, height,
                        Collections.unmodifiableList(slots));
            }
            case "minecraft:crafting_shapeless" -> {
                if (!json.has("ingredients")) return null;
                JsonArray ingArr = json.getAsJsonArray("ingredients");
                if (ingArr.isEmpty() || ingArr.size() > 9) return null;
                List<IngredientChoice> list = new ArrayList<>(ingArr.size());
                for (JsonElement el : ingArr) {
                    IngredientChoice choice = parseIngredient(el, tags);
                    if (choice == null || choice.itemIds().isEmpty()) {
                        return null;
                    }
                    list.add(choice);
                }
                return new RecipeDef(recipeId, RecipeType.CRAFTING_SHAPELESS, outputId, outputCount,
                        list.size(), 1, Collections.unmodifiableList(list));
            }
            case "minecraft:smelting" -> {
                if (!json.has("ingredient")) return null;
                IngredientChoice choice = parseIngredient(json.get("ingredient"), tags);
                if (choice == null || choice.itemIds().isEmpty()) return null;
                return new RecipeDef(recipeId, RecipeType.SMELTING, outputId, outputCount, 1, 1, List.of(choice));
            }
            case "minecraft:smithing_transform" -> {
                if (!json.has("template") || !json.has("base") || !json.has("addition")) return null;
                IngredientChoice template = parseIngredient(json.get("template"), tags);
                IngredientChoice base = parseIngredient(json.get("base"), tags);
                IngredientChoice addition = parseIngredient(json.get("addition"), tags);
                if (template == null || template.itemIds().isEmpty()
                        || base == null || base.itemIds().isEmpty()
                        || addition == null || addition.itemIds().isEmpty()) {
                    return null;
                }
                return new RecipeDef(recipeId, RecipeType.SMITHING, outputId, outputCount, 3, 1,
                        List.of(template, base, addition));
            }
            default -> {
                return null;
            }
        }
    }

    private static IngredientChoice parseIngredient(JsonElement el, Map<String, List<String>> tags) {
        if (el == null || el.isJsonNull()) return null;
        LinkedHashSet<String> items = new LinkedHashSet<>();
        collectIngredientItems(el, tags, items);
        if (items.isEmpty()) return null;
        return new IngredientChoice(Collections.unmodifiableList(new ArrayList<>(items)));
    }

    private static void collectIngredientItems(JsonElement el, Map<String, List<String>> tags, Set<String> out) {
        if (el.isJsonPrimitive()) {
            String raw = el.getAsString();
            if (raw.startsWith("#")) {
                List<String> members = tags.get(normalizeId(raw.substring(1)));
                if (members != null) out.addAll(members);
            } else {
                out.add(normalizeId(raw));
            }
        } else if (el.isJsonArray()) {
            for (JsonElement child : el.getAsJsonArray()) {
                collectIngredientItems(child, tags, out);
            }
        } else if (el.isJsonObject()) {
            JsonObject obj = el.getAsJsonObject();
            if (obj.has("item")) {
                out.add(normalizeId(obj.get("item").getAsString()));
            }
            if (obj.has("tag")) {
                List<String> members = tags.get(normalizeId(obj.get("tag").getAsString()));
                if (members != null) out.addAll(members);
            }
        }
    }

    private static Map<String, RawSource> buildExplicitRawSources() {
        Map<String, RawSource> m = new LinkedHashMap<>();

        // Ores & dropped minerals (Overworld)
        putRaw(m, "minecraft:redstone", List.of("minecraft:redstone_ore", "minecraft:deepslate_redstone_ore"),
                "minecraft:overworld", false, false, -59);
        putRaw(m, "minecraft:coal", List.of("minecraft:coal_ore", "minecraft:deepslate_coal_ore"),
                "minecraft:overworld", false, false, 95);
        putRaw(m, "minecraft:raw_iron", List.of("minecraft:iron_ore", "minecraft:deepslate_iron_ore"),
                "minecraft:overworld", false, false, 16);
        putRaw(m, "minecraft:raw_copper", List.of("minecraft:copper_ore", "minecraft:deepslate_copper_ore"),
                "minecraft:overworld", false, false, 48);
        putRaw(m, "minecraft:raw_gold", List.of("minecraft:gold_ore", "minecraft:deepslate_gold_ore"),
                "minecraft:overworld", false, false, -16);
        putRaw(m, "minecraft:diamond", List.of("minecraft:diamond_ore", "minecraft:deepslate_diamond_ore"),
                "minecraft:overworld", false, false, -59);
        putRaw(m, "minecraft:emerald", List.of("minecraft:emerald_ore", "minecraft:deepslate_emerald_ore"),
                "minecraft:overworld", false, false, 120);
        putRaw(m, "minecraft:lapis_lazuli", List.of("minecraft:lapis_ore", "minecraft:deepslate_lapis_ore"),
                "minecraft:overworld", false, false, 0);
        putRaw(m, "minecraft:amethyst_shard", List.of("minecraft:amethyst_cluster"),
                "minecraft:overworld", false, false, 30);
        putRaw(m, "minecraft:flint", List.of("minecraft:gravel"), "minecraft:overworld", false, false, 64);
        putRaw(m, "minecraft:clay_ball", List.of("minecraft:clay"), "minecraft:overworld", false, false, 60);
        putRaw(m, "minecraft:snowball", List.of("minecraft:snow_block", "minecraft:snow"),
                "minecraft:overworld", false, false, 70);

        // Cobblestone & cobbled deepslate (without Silk Touch)
        putRaw(m, "minecraft:cobblestone", List.of("minecraft:stone", "minecraft:cobblestone"),
                "minecraft:overworld", false, false, 64);
        putRaw(m, "minecraft:cobbled_deepslate", List.of("minecraft:deepslate", "minecraft:cobbled_deepslate"),
                "minecraft:overworld", false, false, 0);

        // Wood logs (Overworld)
        for (String logId : WOOD_LOGS) {
            putRaw(m, logId, List.of(logId), "minecraft:overworld", false, true, 64);
        }

        // Common Overworld natural terrain/plants
        for (String id : List.of(
                "minecraft:dirt", "minecraft:coarse_dirt", "minecraft:rooted_dirt", "minecraft:mud",
                "minecraft:sand", "minecraft:red_sand", "minecraft:gravel", "minecraft:granite",
                "minecraft:diorite", "minecraft:andesite", "minecraft:tuff", "minecraft:calcite",
                "minecraft:sandstone", "minecraft:red_sandstone", "minecraft:terracotta",
                "minecraft:obsidian", "minecraft:crying_obsidian", "minecraft:dripstone_block",
                "minecraft:pointed_dripstone", "minecraft:moss_block", "minecraft:moss_carpet",
                "minecraft:sugar_cane", "minecraft:cactus", "minecraft:bamboo",
                "minecraft:pumpkin", "minecraft:melon", "minecraft:kelp",
                "minecraft:prismarine", "minecraft:dark_prismarine", "minecraft:prismarine_bricks"
        )) {
            putRaw(m, id, List.of(id), "minecraft:overworld", false, false, 64);
        }

        // Nether resources
        putRaw(m, "minecraft:quartz", List.of("minecraft:nether_quartz_ore"), "minecraft:the_nether", false, false, 64);
        putRaw(m, "minecraft:gold_nugget", List.of("minecraft:nether_gold_ore"), "minecraft:the_nether", false, false, 64);
        putRaw(m, "minecraft:ancient_debris", List.of("minecraft:ancient_debris"), "minecraft:the_nether", false, false, 15);
        putRaw(m, "minecraft:glowstone_dust", List.of("minecraft:glowstone"), "minecraft:the_nether", false, false, 80);
        for (String id : List.of(
                "minecraft:netherrack", "minecraft:soul_sand", "minecraft:soul_soil", "minecraft:basalt",
                "minecraft:blackstone", "minecraft:magma_block", "minecraft:crimson_stem",
                "minecraft:warped_stem", "minecraft:shroomlight", "minecraft:nether_wart_block",
                "minecraft:warped_wart_block", "minecraft:gilded_blackstone"
        )) {
            putRaw(m, id, List.of(id), "minecraft:the_nether", false, false, 64);
        }

        // End resources
        putRaw(m, "minecraft:end_stone", List.of("minecraft:end_stone"), "minecraft:the_end", false, false, 64);

        return Collections.unmodifiableMap(m);
    }

    private static void putRaw(
            Map<String, RawSource> m,
            String itemId,
            List<String> blocks,
            String dim,
            boolean silk,
            boolean woodLog,
            int preferredY
    ) {
        m.put(itemId, new RawSource(itemId, blocks, dim, silk, woodLog, preferredY));
    }

    public int recipeCount() {
        ensureLoaded();
        return totalRecipeCount;
    }

    public int tagCount() {
        ensureLoaded();
        return resolvedTags.size();
    }

    public List<RecipeDef> recipesFor(String outputItemId) {
        ensureLoaded();
        if (outputItemId == null) return List.of();
        return recipesByOutput.getOrDefault(normalizeId(outputItemId), List.of());
    }

    public List<String> tagMembers(String tagId) {
        ensureLoaded();
        if (tagId == null) return List.of();
        String norm = tagId.startsWith("#") ? tagId.substring(1) : tagId;
        return resolvedTags.getOrDefault(normalizeId(norm), List.of());
    }

    public RawSource rawSourceFor(String itemId, boolean hasSilkTouch) {
        ensureLoaded();
        String norm = normalizeId(itemId);
        if (norm == null || UNOBTAINABLE_BLOCKS.contains(norm) || norm.startsWith("minecraft:infested_")) {
            return null;
        }
        if (SILK_ONLY_BLOCKS.contains(norm)) {
            if (!hasSilkTouch) return null;
            String dim = (norm.startsWith("minecraft:nether_") || norm.equals("minecraft:glowstone"))
                    ? "minecraft:the_nether"
                    : "minecraft:overworld";
            return new RawSource(norm, List.of(norm), dim, true, false, 64);
        }

        RawSource explicit = explicitRawSources.get(norm);
        if (explicit != null) {
            return explicit;
        }

        // Fallback: naturally breakable world BlockItems with no recipe (leaves, vines, ores handled above, etc.)
        if (!recipesByOutput.containsKey(norm)) {
            Identifier rl = Identifier.tryParse(norm);
            if (rl != null) {
                Item item = BuiltInRegistries.ITEM.getValue(rl);
                if (item instanceof BlockItem bi) {
                    Block block = bi.getBlock();
                    if (block.defaultDestroyTime() >= 0.0f) {
                        String dim = inferDimensionFromId(norm);
                        return new RawSource(norm, List.of(norm), dim, false, false, 64);
                    }
                }
            }
        }
        return null;
    }

    private static String inferDimensionFromId(String norm) {
        if (norm.contains("nether") || norm.contains("crimson") || norm.contains("warped")
                || norm.contains("soul_") || norm.contains("basalt") || norm.contains("blackstone")
                || norm.contains("shroomlight")) {
            return "minecraft:the_nether";
        }
        if (norm.contains("end_stone") || norm.contains("chorus") || norm.contains("purpur")) {
            return "minecraft:the_end";
        }
        return "minecraft:overworld";
    }

    public boolean isObtainable(String itemId, boolean hasSilkTouch) {
        ensureLoaded();
        String norm = normalizeId(itemId);
        if (norm == null || norm.isEmpty() || "minecraft:air".equals(norm)) return false;
        if (UNOBTAINABLE_BLOCKS.contains(norm)) return false;
        return rawSourceFor(norm, hasSilkTouch) != null || !recipesFor(norm).isEmpty();
    }

    public String displayName(String itemId) {
        String norm = normalizeId(itemId);
        if (norm == null) return "";
        Identifier rl = Identifier.tryParse(norm);
        if (rl != null) {
            Item item = BuiltInRegistries.ITEM.getValue(rl);
            if (item != Items.AIR) {
                String name = item.getName(new ItemStack(item)).getString();
                if (name != null && !name.isEmpty()) {
                    return name;
                }
            }
        }
        String path = norm.startsWith("minecraft:") ? norm.substring("minecraft:".length()) : norm;
        return path.replace('_', ' ');
    }

    public List<String> searchObtainableItems(String query, int limit) {
        ensureLoaded();
        int cap = Math.max(1, limit);
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) {
            List<String> defaults = List.of(
                    "minecraft:repeater",
                    "minecraft:comparator",
                    "minecraft:piston",
                    "minecraft:sticky_piston",
                    "minecraft:observer",
                    "minecraft:hopper",
                    "minecraft:stone",
                    "minecraft:redstone"
            );
            return defaults.subList(0, Math.min(cap, defaults.size()));
        }

        List<String> pool = getAllObtainableIds();
        List<String> prefixMatches = new ArrayList<>();
        List<String> containsMatches = new ArrayList<>();
        for (String id : pool) {
            String path = id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
            String nameLower = displayName(id).toLowerCase(Locale.ROOT);
            if (nameLower.startsWith(q) || path.startsWith(q)) {
                prefixMatches.add(id);
            } else if (nameLower.contains(q) || path.contains(q) || id.contains(q)) {
                containsMatches.add(id);
            }
        }

        prefixMatches.sort(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder()));
        containsMatches.sort(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder()));

        List<String> out = new ArrayList<>(cap);
        for (String id : prefixMatches) {
            out.add(id);
            if (out.size() >= cap) return out;
        }
        for (String id : containsMatches) {
            out.add(id);
            if (out.size() >= cap) return out;
        }
        return out;
    }

    public List<String> itemsInCategory(CatalogCategory cat, String query) {
        ensureLoaded();
        CatalogCategory effCat = cat != null ? cat : CatalogCategory.ALL;
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<String> pool = getAllObtainableIds();

        List<String> prefix = new ArrayList<>();
        List<String> rest = new ArrayList<>();
        for (String id : pool) {
            if (!matchesCategory(id, effCat)) continue;
            if (q.isEmpty()) {
                rest.add(id);
            } else {
                String path = id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
                String nameLower = displayName(id).toLowerCase(Locale.ROOT);
                if (nameLower.startsWith(q) || path.startsWith(q)) {
                    prefix.add(id);
                } else if (nameLower.contains(q) || path.contains(q) || id.contains(q)) {
                    rest.add(id);
                }
            }
        }

        if (!q.isEmpty()) {
            prefix.sort(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder()));
            rest.sort(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder()));
            List<String> combined = new ArrayList<>(prefix.size() + rest.size());
            combined.addAll(prefix);
            combined.addAll(rest);
            return combined;
        }
        return rest;
    }

    private static boolean matchesCategory(String id, CatalogCategory cat) {
        if (cat == CatalogCategory.ALL) return true;
        String path = id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
        return switch (cat) {
            case WOOD -> isWoodPath(path);
            case REDSTONE -> isRedstonePath(path);
            case ORES -> isOresPath(path);
            case BLOCKS -> {
                Identifier rl = Identifier.tryParse(id);
                Item item = rl != null ? BuiltInRegistries.ITEM.getValue(rl) : Items.AIR;
                yield item instanceof BlockItem && !isRedstonePath(path);
            }
            case MISC -> !isWoodPath(path) && !isRedstonePath(path) && !isOresPath(path) && !(
                    (Identifier.tryParse(id) != null && BuiltInRegistries.ITEM.getValue(Identifier.tryParse(id)) instanceof BlockItem)
            ) || path.equals("crafting_table") || path.equals("furnace") || path.equals("chest")
                    || path.equals("barrel") || path.equals("torch") || path.equals("soul_torch")
                    || path.equals("blast_furnace") || path.equals("smoker") || path.equals("anvil");
            default -> true;
        };
    }

    private static boolean isWoodPath(String path) {
        return path.endsWith("_log") || path.endsWith("_wood") || path.endsWith("_planks")
                || path.endsWith("_sapling") || path.endsWith("_stem") || path.endsWith("_hyphae")
                || path.contains("bamboo") || path.equals("stick")
                || path.endsWith("_fence") || path.endsWith("_fence_gate")
                || path.endsWith("_door") || path.endsWith("_trapdoor")
                || path.endsWith("_sign") || path.endsWith("_boat")
                || path.startsWith("oak_") || path.startsWith("birch_") || path.startsWith("spruce_")
                || path.startsWith("jungle_") || path.startsWith("acacia_") || path.startsWith("dark_oak_")
                || path.startsWith("pale_oak_") || path.startsWith("cherry_") || path.startsWith("mangrove_")
                || path.startsWith("crimson_") || path.startsWith("warped_");
    }

    private static boolean isRedstonePath(String path) {
        return path.contains("redstone") || path.equals("repeater") || path.equals("comparator")
                || path.equals("piston") || path.equals("sticky_piston") || path.equals("observer")
                || path.equals("hopper") || path.equals("dropper") || path.equals("dispenser")
                || path.equals("lever") || path.endsWith("_button") || path.endsWith("_pressure_plate")
                || path.contains("tripwire") || path.endsWith("rail") || path.equals("daylight_detector")
                || path.equals("target") || path.equals("crafter") || path.equals("note_block")
                || path.equals("jukebox") || path.contains("sculk_sensor") || path.equals("tnt")
                || path.equals("slime_block") || path.equals("honey_block") || path.equals("lectern")
                || path.contains("copper_bulb");
    }

    private static boolean isOresPath(String path) {
        return path.endsWith("_ore") || path.startsWith("raw_") || path.endsWith("_ingot")
                || path.endsWith("_nugget") || path.equals("coal") || path.equals("charcoal")
                || path.contains("diamond") || path.contains("emerald") || path.contains("lapis")
                || path.contains("quartz") || path.contains("amethyst")
                || path.equals("netherite_ingot") || path.equals("netherite_scrap")
                || path.equals("netherite_block") || path.equals("netherite_upgrade_smithing_template")
                || path.contains("glowstone") || path.equals("flint") || path.equals("clay_ball")
                || path.equals("obsidian") || path.equals("crying_obsidian") || path.equals("ancient_debris")
                || path.equals("coal_block") || path.equals("iron_block") || path.equals("gold_block")
                || path.equals("copper_block") || path.equals("redstone_block");
    }

    private List<String> getAllObtainableIds() {
        List<String> cached = allObtainableIds;
        if (cached != null) return cached;
        List<String> ids = new ArrayList<>();
        for (Item item : BuiltInRegistries.ITEM) {
            if (item == Items.AIR) continue;
            Identifier key = BuiltInRegistries.ITEM.getKey(item);
            String id = key.toString();
            if (isObtainable(id, true)) {
                ids.add(id);
            }
        }
        allObtainableIds = Collections.unmodifiableList(ids);
        return allObtainableIds;
    }

    public static String normalizeId(String id) {
        if (id == null) return null;
        String t = id.trim().toLowerCase(Locale.ROOT);
        if (t.isEmpty()) return t;
        return t.indexOf(':') >= 0 ? t : "minecraft:" + t;
    }
}
