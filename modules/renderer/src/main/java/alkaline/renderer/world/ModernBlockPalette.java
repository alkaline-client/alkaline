package alkaline.renderer.world;

import alkaline.config.Json;
import alkaline.renderer.asset.AssetSource;
import alkaline.renderer.image.ImageDecoder;
import alkaline.renderer.image.RgbaImage;
import alkaline.renderer.world.vanilla.BlockModels189;
import alkaline.version.BlockTable;
import alkaline.version.Family;
import alkaline.version.StateTable;
import alkaline.version.VersionData;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Compiled block models, textures, transparency layers and tints for every global state of a 26.3+ (modern-family)
 * Minecraft release (decision 0029, phase 4).
 *
 * <p>Resolves both {@code variants} and {@code multipart} ({@code when} with {@code AND}/{@code OR} and pipe-separated
 * values) from {@code assets/minecraft/blockstates/<block>.json}, bakes {@code assets/minecraft/models/<model>.json}
 * including both axis-angle and 26.3 Euler XYZ element rotations, and derives each texture's render pass
 * ({@link MaterialPass#OPAQUE}, {@link MaterialPass#CUTOUT}, {@link MaterialPass#TRANSLUCENT}) from its PNG alpha
 * channel, matching 26.3 {@code ChunkSectionLayer.byTransparency}.
 *
 * <p>Hot paths ({@link ModernChunkMesher}) read only the flattened primitive arrays here.
 */
public final class ModernBlockPalette {
    public static final int NO_TINT = BlockPalette.NO_TINT;

    private static final String[] FACE_NAMES = {"down", "up", "north", "south", "west", "east"};
    private static final int[] VANILLA_TO_CODE = {
            BlockModels189.DOWN, BlockModels189.UP, BlockModels189.NORTH,
            BlockModels189.SOUTH, BlockModels189.WEST, BlockModels189.EAST
    };
    private static final float[] BRIGHTNESS = {0.5F, 1.0F, 0.8F, 0.8F, 0.6F, 0.6F};
    private static final int D = 0, U = 1, N = 2, S = 3, W = 4, E = 5;
    private static final int[][][] VERTICES = {
            {{W, D, S}, {W, D, N}, {E, D, N}, {E, D, S}},
            {{W, U, N}, {W, U, S}, {E, U, S}, {E, U, N}},
            {{E, U, N}, {E, D, N}, {W, D, N}, {W, U, N}},
            {{W, U, S}, {W, D, S}, {E, D, S}, {E, U, S}},
            {{W, U, N}, {W, D, N}, {W, D, S}, {W, U, S}},
            {{E, U, S}, {E, D, S}, {E, D, N}, {E, U, N}},
    };
    private static final int[][] DIRECTION = {{0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}};
    private static final float SCALE_22_5 = 1.0F / (float) Math.cos(Math.PI / 8.0) - 1.0F;
    private static final float SCALE_45 = 1.0F / (float) Math.cos(Math.PI / 4.0) - 1.0F;

    public static final int TINT_FIXED = 0;
    public static final int TINT_GRASS = 1;
    public static final int TINT_FOLIAGE = 2;
    public static final int TINT_WATER = 3;
    public static final int TINT_DRY_FOLIAGE = 4;

    private static final Set<String> GRASS_TINT_BLOCKS = Set.of(
            "grass_block", "short_grass", "tall_grass", "fern", "large_fern", "potted_fern",
            "sugar_cane", "bush", "pink_petals", "wildflowers"
    );
    private static final Set<String> FOLIAGE_TINT_BLOCKS = Set.of(
            "oak_leaves", "jungle_leaves", "acacia_leaves", "dark_oak_leaves", "mangrove_leaves", "vine"
    );
    private static final Set<String> DRY_FOLIAGE_BLOCKS = Set.of("leaf_litter");
    private static final Set<String> LEAF_BLOCKS = Set.of(
            "oak_leaves", "spruce_leaves", "birch_leaves", "jungle_leaves", "acacia_leaves",
            "dark_oak_leaves", "mangrove_leaves", "azalea_leaves", "flowering_azalea_leaves",
            "cherry_leaves", "pale_oak_leaves",
            "orange_poplar_leaves", "red_poplar_leaves", "yellow_poplar_leaves"
    );

    private final VersionData version;
    private final BlockTable blocks;
    private final StateTable states;
    private final List<String> textures;
    /** MaterialPass ordinal per texture layer: 0 OPAQUE, 1 CUTOUT, 2 TRANSLUCENT. */
    final byte[] texturePass;
    final int missingLayer;
    final int waterStill;
    final int waterFlow;
    final int lavaStill;
    final int lavaFlow;
    final int waterTint;
    private final int[] destroyLayers = new int[10];

    /** Per global state: first part index in {@link #partFirstChoice}, or -1 for no model. */
    final int[] statePartStart;
    /** Per global state: number of parts (1 for variants, >=1 for multipart). */
    final int[] statePartCount;
    /** Per global state: tint 0xRRGGBB (0xFFFFFF for untinted). */
    final int[] stateTint;
    /** Per global state: TINT_* category for biome lookup. */
    final byte[] stateTintKind;
    private final byte[] grassColormap;
    private final byte[] foliageColormap;
    private final byte[] dryFoliageColormap;
    private final int plainsGrassColor;
    private final int plainsFoliageColor;
    private final int plainsDryFoliageColor;
    private volatile BiomeColors biomeColors = BiomeColors.EMPTY;

    private record BiomeColors(int[] grass, int[] foliage, int[] water, int[] dryFoliage) {
        static final BiomeColors EMPTY = new BiomeColors(new int[0], new int[0], new int[0], new int[0]);
    }
    /** Per global state: true if block is a leaf block (for LeafCulling). */
    final boolean[] stateLeaf;
    /** Per global state: 0 none, 1 water, 2 lava (from StateTable.fluid). */
    final byte[] stateFluidKind;
    /** Per global state: true when opaque full cube for culling & flood-fill visibility. */
    final boolean[] stateOpaqueCube;
    /** Per global state: model id when single-part single-choice plain cube with no random offset, else -1. */
    final int[] stateCubeModel;
    /** Per global state: true when single-part with no random offset and every choice is a plain cube. */
    final boolean[] stateAllCube;

    // Parts -> weighted choices -> baked models -> quads
    final int[] partFirstChoice;
    final int[] partChoiceCount;
    final int[] choiceModel;
    final int[] choiceWeight;

    final boolean[] modelAo;
    final int[] modelQuadStart;
    final int[] modelQuadCount;
    /** For plain full cubes: 6 quad indices (relative to modelQuadStart) per face, else -1. */
    final int[] modelCubeFaces;
    /** For plain full cubes: 6 texture orientations (0..7, see {@link ChunkMesher#orient}) per face, else -1. */
    final byte[] modelCubeOrient;

    final float[] quadPositions;
    final float[] quadUvs;
    final int[] quadLayer;
    final boolean[] quadTinted;
    final byte[] quadCullFace;
    final byte[] quadFace;
    final short[] quadShade;

    private ModernBlockPalette(Compiler c) {
        this.version = c.version;
        this.blocks = c.blocks;
        this.states = c.states;
        this.textures = List.copyOf(c.textures);
        this.texturePass = c.texturePass;
        this.missingLayer = c.layer("missingno");
        this.waterStill = c.layer("block/water_still");
        this.waterFlow = c.layer("block/water_flow");
        this.lavaStill = c.layer("block/lava_still");
        this.lavaFlow = c.layer("block/lava_flow");
        this.waterTint = 0x3F76E4;  // Plains water color in 26.3
        for (int stage = 0; stage < 10; stage++) {
            this.destroyLayers[stage] = c.layer("block/destroy_stage_" + stage);
        }
        this.statePartStart = c.statePartStart;
        this.statePartCount = c.statePartCount;
        this.stateTint = c.stateTint;
        this.stateTintKind = c.stateTintKind;
        this.grassColormap = c.grassMap;
        this.foliageColormap = c.foliageMap;
        this.dryFoliageColormap = c.dryFoliageMap;
        this.plainsGrassColor = c.grassColor;
        this.plainsFoliageColor = c.foliageColor;
        this.plainsDryFoliageColor = c.dryFoliageColor;
        this.stateLeaf = c.stateLeaf;
        this.stateFluidKind = c.stateFluidKind;
        this.stateOpaqueCube = c.stateOpaqueCube;
        this.stateCubeModel = c.stateCubeModel;
        this.stateAllCube = c.stateAllCube;
        this.partFirstChoice = c.partFirstChoice.toArray();
        this.partChoiceCount = c.partChoiceCount.toArray();
        this.choiceModel = c.choiceModel.toArray();
        this.choiceWeight = c.choiceWeight.toArray();
        this.modelAo = c.modelAo.toBooleans();
        this.modelQuadStart = c.modelQuadStart.toArray();
        this.modelQuadCount = c.modelQuadCount.toArray();
        this.modelCubeFaces = c.modelCubeFaces.toArray();
        this.modelCubeOrient = c.modelCubeOrient.toBytes();
        this.quadPositions = c.quadPositions.toFloats();
        this.quadUvs = c.quadUvs.toFloats();
        this.quadLayer = c.quadLayer.toArray();
        this.quadTinted = c.quadTinted.toBooleans();
        this.quadCullFace = c.quadCullFace.toBytes();
        this.quadFace = c.quadFace.toBytes();
        this.quadShade = c.quadShade.toShorts();
    }

    /** Compiles every global state of {@code version} from {@code assets}. */
    public static ModernBlockPalette load(AssetSource assets, VersionData version) {
        Objects.requireNonNull(assets, "assets");
        Objects.requireNonNull(version, "version");
        if (version.family() != Family.MODERN) {
            throw new IllegalArgumentException(version.id() + " is not a modern-family release.");
        }
        return new Compiler(assets, version).compile();
    }

    public VersionData version() {
        return version;
    }

    public BlockTable blocks() {
        return blocks;
    }

    public StateTable states() {
        return states;
    }

    /** Texture paths by layer (for {@link alkaline.renderer.vulkan.world.WorldRenderer#loadTextures}). */
    public List<String> textures() {
        return textures;
    }

    public MaterialPass texturePass(int layer) {
        return MaterialPass.values()[texturePass[layer]];
    }

    public int destroyLayer(int stage) {
        return destroyLayers[Math.max(0, Math.min(9, stage))];
    }

    public boolean hasModel(int state) {
        return state >= 0 && state < statePartStart.length && statePartStart[state] >= 0;
    }

    public int modelCount() {
        return modelAo.length;
    }

    public int resolvedStateCount() {
        int count = 0;
        for (int start : statePartStart) {
            if (start >= 0) {
                count++;
            }
        }
        return count;
    }

    // ---- compiler --------------------------------------------------------------------------------------------

    private record BakedQuad(float[] positions, float[] uvs, String texture, int tintIndex, int cullFace, int face,
                             int shade, boolean partRotated) {
    }

    private record BakedModel(List<BakedQuad> quads, boolean ambientOcclusion) {
    }

    private record WeightedModel(BakedModel model, int weight) {
    }

    private static final class Compiler {
        private final AssetSource assets;
        private final VersionData version;
        private final BlockTable blocks;
        private final StateTable states;
        private final List<String> textures = new ArrayList<>();
        private final Map<String, Integer> layerByName = new HashMap<>();
        private final java.util.Set<String> forceTranslucent = new java.util.HashSet<>();
        private byte[] texturePass;

        private final Map<String, Map<?, ?>> blockstateCache = new HashMap<>();
        private final Map<String, Map<?, ?>> modelJsonCache = new HashMap<>();
        private final Map<String, BakedModel> bakedCache = new HashMap<>();
        private final Map<BakedModel, Integer> modelIds = new IdentityHashMap<>();

        final int[] statePartStart;
        final int[] statePartCount;
        final int[] stateTint;
        final byte[] stateTintKind;
        final boolean[] stateLeaf;
        final byte[] stateFluidKind;
        final boolean[] stateOpaqueCube;
        final int[] stateCubeModel;
        final boolean[] stateAllCube;

        final Ints partFirstChoice = new Ints();
        final Ints partChoiceCount = new Ints();
        final Ints choiceModel = new Ints();
        final Ints choiceWeight = new Ints();

        final Ints modelAo = new Ints();
        final Ints modelQuadStart = new Ints();
        final Ints modelQuadCount = new Ints();
        final Ints modelCubeFaces = new Ints();
        final Ints modelCubeOrient = new Ints();

        final Floats quadPositions = new Floats();
        final Floats quadUvs = new Floats();
        final Ints quadLayer = new Ints();
        final Ints quadTinted = new Ints();
        final Ints quadCullFace = new Ints();
        final Ints quadFace = new Ints();
        final Ints quadShade = new Ints();

        private final byte[] grassMap;
        private final byte[] foliageMap;
        private final byte[] dryFoliageMap;
        private final int grassColor;
        private final int foliageColor;
        private final int dryFoliageColor;
        private final int spruceColor = 0x619961;
        private final int birchColor = 0x80A755;
        private final int lilyPadColor = 0x208030;

        Compiler(AssetSource assets, VersionData version) {
            this.assets = assets;
            this.version = version;
            this.blocks = version.blocks();
            this.states = blocks.states();
            int n = blocks.stateCount();
            this.statePartStart = new int[n];
            this.statePartCount = new int[n];
            this.stateTint = new int[n];
            this.stateTintKind = new byte[n];
            this.stateLeaf = new boolean[n];
            this.stateFluidKind = new byte[n];
            this.stateOpaqueCube = new boolean[n];
            this.stateCubeModel = new int[n];
            this.stateAllCube = new boolean[n];
            Arrays.fill(statePartStart, -1);
            Arrays.fill(stateTint, NO_TINT);
            Arrays.fill(stateCubeModel, -1);

            this.grassMap = loadColormap(assets, "assets/minecraft/textures/colormap/grass.png");
            this.foliageMap = loadColormap(assets, "assets/minecraft/textures/colormap/foliage.png");
            this.dryFoliageMap = loadColormap(assets, "assets/minecraft/textures/colormap/dry_foliage.png");
            this.grassColor = sampleColormap(grassMap, 0.8F, 0.4F, 0x91BD59);
            this.foliageColor = sampleColormap(foliageMap, 0.8F, 0.4F, 0x77AB2F);
            this.dryFoliageColor = sampleColormap(dryFoliageMap, 0.8F, 0.4F, 0xA38252);

            layer("missingno");
            layer("block/water_still");
            layer("block/water_flow");
            layer("block/lava_still");
            layer("block/lava_flow");
            for (int stage = 0; stage < 10; stage++) {
                layer("block/destroy_stage_" + stage);
            }
        }

        ModernBlockPalette compile() {
            int stateCount = blocks.stateCount();
            // Fill per-state metadata from StateTable first
            for (int s = 0; s < stateCount; s++) {
                String fluid = states.fluid(s);
                if ("water".equals(fluid) || "flowing_water".equals(fluid)) {
                    stateFluidKind[s] = 1;
                } else if ("lava".equals(fluid) || "flowing_lava".equals(fluid)) {
                    stateFluidKind[s] = 2;
                }
                stateOpaqueCube[s] = states.has(s, StateTable.StateFlag.SOLID_RENDER)
                        && states.has(s, StateTable.StateFlag.CAN_OCCLUDE)
                        && states.occlusion(s) == alkaline.version.ShapeTable.FULL;
            }

            Map<String, String> propMap = new HashMap<>();
            for (int blockId = 0; blockId < blocks.count(); blockId++) {
                if (!blocks.known(blockId)) {
                    continue;
                }
                String name = blocks.name(blockId);
                boolean leaf = LEAF_BLOCKS.contains(name);
                int first = blocks.firstState(blockId);
                int count = (blockId + 1 < blocks.count() ? blocks.firstState(blockId + 1) : stateCount) - first;
                String[][] props = blocks.properties(blockId);
                Map<?, ?> bs = blockstate(name);
                Map<Map<String, String>, List<WeightedModel>> parsedVariants = null;
                List<MultipartCase> parsedMultipart = null;
                if (bs != null) {
                    if (bs.get("variants") instanceof Map<?, ?> variants) {
                        parsedVariants = parseVariants(variants);
                    } else if (bs.get("multipart") instanceof List<?> multipart) {
                        parsedMultipart = parseMultipart(multipart);
                    }
                }

                for (int offset = 0; offset < count; offset++) {
                    int state = first + offset;
                    stateLeaf[state] = leaf;
                    if (!"model".equals(states.renderShape(state))) {
                        continue;
                    }
                    decodeProps(props, offset, propMap);
                    stateTint[state] = tintColor(name, propMap);
                    stateTintKind[state] = tintKind(name);

                    if (parsedVariants != null) {
                        List<WeightedModel> choices = matchVariant(parsedVariants, propMap);
                        if (choices != null && !choices.isEmpty()) {
                            int partIdx = addPart(choices);
                            statePartStart[state] = partIdx;
                            statePartCount[state] = 1;
                            if (states.offsetType(blockId) == StateTable.OFFSET_NONE) {
                                int firstChoice = partFirstChoice.get(partIdx);
                                boolean allCube = true;
                                for (int ci = 0; ci < choices.size(); ci++) {
                                    int modelId = choiceModel.get(firstChoice + ci);
                                    if (modelCubeFaces.get(modelId * 6) < 0) {
                                        allCube = false;
                                        break;
                                    }
                                }
                                if (allCube) {
                                    stateAllCube[state] = true;
                                    if (choices.size() == 1) {
                                        stateCubeModel[state] = choiceModel.get(firstChoice);
                                    }
                                }
                            }
                        }
                    } else if (parsedMultipart != null) {
                        int firstPart = partFirstChoice.size();
                        int parts = 0;
                        for (MultipartCase mc : parsedMultipart) {
                            if (mc.matches(propMap) && !mc.choices.isEmpty()) {
                                addPart(mc.choices);
                                parts++;
                            }
                        }
                        if (parts > 0) {
                            statePartStart[state] = firstPart;
                            statePartCount[state] = parts;
                        }
                    }
                }
            }
            classifyTextures();
            // After classifying textures, clear stateOpaqueCube for any block whose cube model uses non-opaque textures
            // (e.g. leaves, glass) so visibility flood-fill never treats them as occluders.
            for (int s = 0; s < stateCount; s++) {
                if (stateAllCube[s] && stateOpaqueCube[s]) {
                    int m = stateCubeModel[s] >= 0 ? stateCubeModel[s] : choiceModel.get(partFirstChoice.get(statePartStart[s]));
                    int qStart = modelQuadStart.get(m);
                    int qCount = modelQuadCount.get(m);
                    for (int q = qStart; q < qStart + qCount; q++) {
                        if (texturePass[quadLayer.get(q)] != MaterialPass.OPAQUE.ordinal()) {
                            stateOpaqueCube[s] = false;
                            break;
                        }
                    }
                }
            }
            return new ModernBlockPalette(this);
        }

        private int addPart(List<WeightedModel> choices) {
            int partIdx = partFirstChoice.size();
            partFirstChoice.add(choiceModel.size());
            partChoiceCount.add(choices.size());
            for (WeightedModel w : choices) {
                choiceModel.add(internModel(w.model()));
                choiceWeight.add(w.weight());
            }
            return partIdx;
        }

        private void classifyTextures() {
            texturePass = new byte[textures.size()];
            java.util.stream.IntStream.range(0, textures.size()).parallel().forEach(idx -> {
                texturePass[idx] = (byte) detectPass(textures.get(idx)).ordinal();
            });
            // Water is always translucent; lava is opaque
            texturePass[layerByName.get("block/water_still")] = (byte) MaterialPass.TRANSLUCENT.ordinal();
            texturePass[layerByName.get("block/water_flow")] = (byte) MaterialPass.TRANSLUCENT.ordinal();
            texturePass[layerByName.get("block/lava_still")] = (byte) MaterialPass.OPAQUE.ordinal();
            texturePass[layerByName.get("block/lava_flow")] = (byte) MaterialPass.OPAQUE.ordinal();
        }

        /** 26.3 ChunkSectionLayer.byTransparency: OPAQUE if all alpha==255, CUTOUT if only 0/255, else TRANSLUCENT. */
        private MaterialPass detectPass(String texture) {
            if (forceTranslucent.contains(texture)) {
                return MaterialPass.TRANSLUCENT;
            }
            if ("missingno".equals(texture)) {
                return MaterialPass.OPAQUE;
            }
            try (InputStream in = assets.open("assets/minecraft/textures/" + texture + ".png")) {
                if (in == null) {
                    return MaterialPass.OPAQUE;
                }
                RgbaImage img = ImageDecoder.decode(in);
                byte[] px = img.copyPixels();
                boolean hasZero = false;
                for (int i = 3; i < px.length; i += 4) {
                    int a = px[i] & 0xFF;
                    if (a == 0) {
                        hasZero = true;
                    } else if (a < 255) {
                        return MaterialPass.TRANSLUCENT;
                    }
                }
                return hasZero ? MaterialPass.CUTOUT : MaterialPass.OPAQUE;
            } catch (IOException | RuntimeException e) {
                return MaterialPass.OPAQUE;
            }
        }

        private byte tintKind(String block) {
            if (GRASS_TINT_BLOCKS.contains(block)) {
                return TINT_GRASS;
            }
            if (FOLIAGE_TINT_BLOCKS.contains(block)) {
                return TINT_FOLIAGE;
            }
            if (DRY_FOLIAGE_BLOCKS.contains(block)) {
                return TINT_DRY_FOLIAGE;
            }
            return TINT_FIXED;
        }

        private int tintColor(String block, Map<String, String> props) {
            if (GRASS_TINT_BLOCKS.contains(block)) {
                return grassColor;
            }
            if (FOLIAGE_TINT_BLOCKS.contains(block)) {
                return foliageColor;
            }
            if (DRY_FOLIAGE_BLOCKS.contains(block)) {
                return dryFoliageColor;
            }
            if ("spruce_leaves".equals(block)) {
                return spruceColor;
            }
            if ("birch_leaves".equals(block)) {
                return birchColor;
            }
            if ("lily_pad".equals(block)) {
                return lilyPadColor;
            }
            if ("redstone_wire".equals(block)) {
                String p = props.get("power");
                int power = p == null ? 0 : Integer.parseInt(p);
                return BlockPalette.redstone(power);
            }
            if ("melon_stem".equals(block) || "pumpkin_stem".equals(block)) {
                String a = props.get("age");
                int age = a == null ? 0 : Integer.parseInt(a);
                return (age * 32) << 16 | (255 - age * 8) << 8 | (age * 4);
            }
            if ("attached_melon_stem".equals(block) || "attached_pumpkin_stem".equals(block)) {
                return 0xE0C71C;
            }
            return NO_TINT;
        }

        private static void decodeProps(String[][] props, int offset, Map<String, String> out) {
            out.clear();
            int rem = offset;
            for (int i = props.length - 1; i >= 0; i--) {
                int vals = props[i].length - 1;
                int vIdx = rem % vals;
                rem /= vals;
                out.put(props[i][0], props[i][1 + vIdx]);
            }
        }

        private Map<Map<String, String>, List<WeightedModel>> parseVariants(Map<?, ?> variants) {
            Map<Map<String, String>, List<WeightedModel>> map = new HashMap<>();
            for (Map.Entry<?, ?> entry : variants.entrySet()) {
                String key = String.valueOf(entry.getKey());
                Map<String, String> parsedKey = parseKey(key);
                List<WeightedModel> models = parseApply(entry.getValue());
                map.put(parsedKey, models);
            }
            return map;
        }

        private static Map<String, String> parseKey(String key) {
            if (key.isEmpty()) {
                return Map.of();
            }
            Map<String, String> out = new HashMap<>();
            for (String pair : key.split(",")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    out.put(pair.substring(0, eq), pair.substring(eq + 1));
                }
            }
            return out;
        }

        private static List<WeightedModel> matchVariant(Map<Map<String, String>, List<WeightedModel>> variants,
                                                        Map<String, String> props) {
            List<WeightedModel> exact = variants.get(props);
            if (exact != null) {
                return exact;
            }
            List<WeightedModel> empty = variants.get(Map.of());
            if (empty != null) {
                return empty;
            }
            // Fallback: subset match (for variants that omit irrelevant properties)
            for (Map.Entry<Map<String, String>, List<WeightedModel>> entry : variants.entrySet()) {
                boolean ok = true;
                for (Map.Entry<String, String> kv : entry.getKey().entrySet()) {
                    if (!kv.getValue().equals(props.get(kv.getKey()))) {
                        ok = false;
                        break;
                    }
                }
                if (ok) {
                    return entry.getValue();
                }
            }
            return null;
        }

        private record MultipartCase(Object when, List<WeightedModel> choices) {
            boolean matches(Map<String, String> props) {
                return when == null || evalWhen(when, props);
            }
        }

        private List<MultipartCase> parseMultipart(List<?> list) {
            List<MultipartCase> cases = new ArrayList<>(list.size());
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    List<WeightedModel> apply = parseApply(map.get("apply"));
                    if (!apply.isEmpty()) {
                        cases.add(new MultipartCase(map.get("when"), apply));
                    }
                }
            }
            return cases;
        }

        private static boolean evalWhen(Object when, Map<String, String> props) {
            if (!(when instanceof Map<?, ?> map)) {
                return true;
            }
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                Object val = entry.getValue();
                if ("OR".equals(key) && val instanceof List<?> clauses) {
                    boolean any = false;
                    for (Object clause : clauses) {
                        if (evalWhen(clause, props)) {
                            any = true;
                            break;
                        }
                    }
                    if (!any) {
                        return false;
                    }
                } else if ("AND".equals(key) && val instanceof List<?> clauses) {
                    for (Object clause : clauses) {
                        if (!evalWhen(clause, props)) {
                            return false;
                        }
                    }
                } else {
                    String actual = props.get(key);
                    if (actual == null) {
                        return false;
                    }
                    String expected = String.valueOf(val);
                    if (expected.indexOf('|') >= 0) {
                        boolean any = false;
                        for (String option : expected.split("\\|")) {
                            if (option.equals(actual)) {
                                any = true;
                                break;
                            }
                        }
                        if (!any) {
                            return false;
                        }
                    } else if (!expected.equals(actual)) {
                        return false;
                    }
                }
            }
            return true;
        }

        private List<WeightedModel> parseApply(Object raw) {
            List<WeightedModel> result = new ArrayList<>();
            if (raw instanceof Map<?, ?> single) {
                WeightedModel w = parseChoice(single);
                if (w != null) {
                    result.add(w);
                }
            } else if (raw instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> m) {
                        WeightedModel w = parseChoice(m);
                        if (w != null) {
                            result.add(w);
                        }
                    }
                }
            }
            return result;
        }

        private WeightedModel parseChoice(Map<?, ?> json) {
            if (!(json.get("model") instanceof String name)) {
                return null;
            }
            int x = json.get("x") instanceof Number n ? n.intValue() : 0;
            int y = json.get("y") instanceof Number n ? n.intValue() : 0;
            boolean uvlock = Boolean.TRUE.equals(json.get("uvlock"));
            int weight = json.get("weight") instanceof Number n ? n.intValue() : 1;
            BakedModel model = bake(stripNs(name), Math.floorMod(x, 360) / 90, Math.floorMod(y, 360) / 90, uvlock);
            return model == null ? null : new WeightedModel(model, Math.max(1, weight));
        }

        private int internModel(BakedModel model) {
            Integer known = modelIds.get(model);
            if (known != null) {
                return known;
            }
            int id = modelAo.size();
            modelIds.put(model, id);
            modelAo.add(model.ambientOcclusion() ? 1 : 0);
            int qStart = quadLayer.size();
            modelQuadStart.add(qStart);
            modelQuadCount.add(model.quads().size());
            for (BakedQuad q : model.quads()) {
                for (float p : q.positions()) {
                    quadPositions.add(p);
                }
                for (float u : q.uvs()) {
                    quadUvs.add(u);
                }
                quadLayer.add(layer(q.texture()));
                quadTinted.add(q.tintIndex() >= 0 ? 1 : 0);
                quadCullFace.add(q.cullFace());
                quadFace.add(q.face());
                quadShade.add(q.shade());
            }
            int[] cube = detectPlainCube(model);
            for (int f = 0; f < 6; f++) {
                modelCubeFaces.add(cube == null ? -1 : cube[f * 2]);
                modelCubeOrient.add(cube == null ? -1 : cube[f * 2 + 1]);
            }
            return id;
        }

        /**
         * Detects a plain 6-quad unit cube (one unrotated full-face quad per face, matching cullFace == face) so
         * {@link ModernChunkMesher} can greedy-merge its faces. Returns 12 ints: {quadIdx, orient} per face, or null.
         */
        private static int[] detectPlainCube(BakedModel model) {
            List<BakedQuad> quads = model.quads();
            if (quads.size() != 6) {
                return null;
            }
            int[] byFace = new int[12];
            Arrays.fill(byFace, -1);
            for (int i = 0; i < 6; i++) {
                BakedQuad q = quads.get(i);
                int face = q.face();
                if (q.partRotated() || q.cullFace() < 0 || q.cullFace() != face || byFace[face * 2] >= 0) {
                    return null;
                }
                int orient = cubeOrientation(q, face);
                if (orient < 0) {
                    return null;
                }
                byFace[face * 2] = i;
                byFace[face * 2 + 1] = orient;
            }
            return byFace;
        }

        /** Computes the 0..7 texture orientation (see {@link ChunkMesher#orient}) of a full-face cube quad, or -1. */
        private static int cubeOrientation(BakedQuad q, int face) {
            float[] p = q.positions();
            float[] uv = q.uvs();
            int[] natural = new int[8];
            int[] baked = new int[8];
            int axis = face >> 1;
            int expectedPlane = face & 1;
            int cornerMask = 0;
            for (int c = 0; c < 4; c++) {
                float x = p[c * 3], y = p[c * 3 + 1], z = p[c * 3 + 2];
                float u = uv[c * 2], v = uv[c * 2 + 1];
                if (!unit(x) || !unit(y) || !unit(z) || !unit(u) || !unit(v)) {
                    return -1;
                }
                int bx = Math.round(x), by = Math.round(y), bz = Math.round(z);
                int plane = axis == 0 ? bx : axis == 1 ? by : bz;
                if (plane != expectedPlane) {
                    return -1;
                }
                int nu = ChunkMesher.naturalU(face, bx, by, bz);
                int nv = ChunkMesher.naturalV(face, bx, by, bz);
                natural[c * 2] = nu;
                natural[c * 2 + 1] = nv;
                baked[c * 2] = Math.round(u);
                baked[c * 2 + 1] = Math.round(v);
                cornerMask |= 1 << (nu | (nv << 1));
            }
            if (cornerMask != 15) {
                return -1;
            }
            for (int orient = 0; orient < 8; orient++) {
                boolean match = true;
                for (int c = 0; c < 4 && match; c++) {
                    int nu = natural[c * 2], nv = natural[c * 2 + 1];
                    match = ChunkMesher.orient(orient, nu, nv, 1, true) == baked[c * 2]
                            && ChunkMesher.orient(orient, nu, nv, 1, false) == baked[c * 2 + 1];
                }
                if (match) {
                    return orient;
                }
            }
            return -1;
        }

        private static boolean unit(float value) {
            return near(value, 0.0F) || near(value, 1.0F);
        }

        int layer(String texture) {
            String clean = stripNs(texture);
            Integer id = layerByName.get(clean);
            if (id != null) {
                return id;
            }
            int next = textures.size();
            textures.add(clean);
            layerByName.put(clean, next);
            return next;
        }

        private Map<?, ?> blockstate(String name) {
            return blockstateCache.computeIfAbsent(name,
                    k -> readJson("assets/minecraft/blockstates/" + k + ".json"));
        }

        private Map<?, ?> modelJson(String name) {
            String clean = stripNs(name);
            return modelJsonCache.computeIfAbsent(clean,
                    k -> readJson("assets/minecraft/models/" + k + ".json"));
        }

        private Map<?, ?> readJson(String path) {
            try (InputStream in = assets.open(path)) {
                if (in == null) {
                    return null;
                }
                Object parsed = Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                return parsed instanceof Map<?, ?> map ? map : null;
            } catch (IOException | IllegalArgumentException missing) {
                return null;
            }
        }

        // ---- baking (ported from 26.3 FaceBakery & BlockModel) ----

        private BakedModel bake(String name, int quartersX, int quartersY, boolean uvlock) {
            String key = name + "/" + quartersX + "/" + quartersY + "/" + uvlock;
            if (bakedCache.containsKey(key)) {
                return bakedCache.get(key);
            }
            Map<String, String> tex = new HashMap<>();
            List<?> elements = null;
            Boolean ao = null;
            String current = name;
            for (int depth = 0; depth < 24 && current != null; depth++) {
                Map<?, ?> json = modelJson(current);
                if (json == null) {
                    break;
                }
                if (json.get("textures") instanceof Map<?, ?> declared) {
                    for (Map.Entry<?, ?> entry : declared.entrySet()) {
                        Object rawVal = entry.getValue();
                        if (rawVal instanceof String v) {
                            tex.putIfAbsent(String.valueOf(entry.getKey()), v);
                        } else if (rawVal instanceof Map<?, ?> obj && obj.get("sprite") instanceof String sprite) {
                            tex.putIfAbsent(String.valueOf(entry.getKey()), sprite);
                            if (Boolean.TRUE.equals(obj.get("force_translucent"))) {
                                forceTranslucent.add(stripNs(sprite));
                            }
                        }
                    }
                }
                if (elements == null && json.get("elements") instanceof List<?> list) {
                    elements = list;
                }
                if (ao == null && json.get("ambientocclusion") instanceof Boolean flag) {
                    ao = flag;
                }
                current = json.get("parent") instanceof String p ? stripNs(p) : null;
            }
            if (elements == null) {
                bakedCache.put(key, null);
                return null;
            }
            List<List<BakedQuad>> byCullFace = new ArrayList<>(6);
            for (int f = 0; f < 6; f++) {
                byCullFace.add(new ArrayList<>());
            }
            List<BakedQuad> general = new ArrayList<>();
            for (Object el : elements) {
                if (el instanceof Map<?, ?> part) {
                    bakeElement(part, tex, quartersX, quartersY, uvlock, byCullFace, general);
                }
            }
            List<BakedQuad> quads = new ArrayList<>();
            for (int v = 0; v < 6; v++) {
                quads.addAll(byCullFace.get(VANILLA_TO_CODE[v]));
            }
            quads.addAll(general);
            BakedModel baked = new BakedModel(List.copyOf(quads), ao == null || ao);
            bakedCache.put(key, baked);
            return baked;
        }

        private record ElemRot(float[] origin, int axis, float angle, float rx, float ry, float rz, boolean euler,
                               boolean rescale) {
        }

        private static ElemRot parseRotation(Object json) {
            if (!(json instanceof Map<?, ?> map)) {
                return null;
            }
            float[] origin = vec3(map.get("origin"));
            if (origin == null) {
                return null;
            }
            origin[0] *= 0.0625F;
            origin[1] *= 0.0625F;
            origin[2] *= 0.0625F;
            boolean rescale = Boolean.TRUE.equals(map.get("rescale"));
            if (map.containsKey("x") || map.containsKey("y") || map.containsKey("z")) {
                float rx = map.get("x") instanceof Number n ? n.floatValue() : 0;
                float ry = map.get("y") instanceof Number n ? n.floatValue() : 0;
                float rz = map.get("z") instanceof Number n ? n.floatValue() : 0;
                return new ElemRot(origin, -1, 0, rx, ry, rz, true, rescale);
            }
            String axis = map.get("axis") instanceof String s ? s : "y";
            float angle = map.get("angle") instanceof Number n ? n.floatValue() : 0;
            int axisIdx = switch (axis) {
                case "x" -> 0;
                case "z" -> 2;
                default -> 1;
            };
            return new ElemRot(origin, axisIdx, angle, 0, 0, 0, false, rescale);
        }

        private void bakeElement(Map<?, ?> part, Map<String, String> tex, int qx, int qy, boolean uvlock,
                                 List<List<BakedQuad>> byCullFace, List<BakedQuad> general) {
            float[] from = vec3(part.get("from"));
            float[] to = vec3(part.get("to"));
            if (from == null || to == null || !(part.get("faces") instanceof Map<?, ?> faces)) {
                return;
            }
            boolean shade = !Boolean.FALSE.equals(part.get("shade"));
            ElemRot rot = parseRotation(part.get("rotation"));
            float[] bounds = new float[6];
            bounds[W] = from[0] / 16.0F;
            bounds[D] = from[1] / 16.0F;
            bounds[N] = from[2] / 16.0F;
            bounds[E] = to[0] / 16.0F;
            bounds[U] = to[1] / 16.0F;
            bounds[S] = to[2] / 16.0F;

            for (int facing = 0; facing < 6; facing++) {
                if (!(faces.get(FACE_NAMES[facing]) instanceof Map<?, ?> face)) {
                    continue;
                }
                String texRef = face.get("texture") instanceof String s ? s : null;
                if (texRef == null) {
                    continue;
                }
                float[] uv = vec4(face.get("uv"));
                if (uv == null) {
                    uv = defaultUv(facing, from, to);
                }
                int uvRot = face.get("rotation") instanceof Number n ? n.intValue() : 0;
                int tintIndex = face.get("tintindex") instanceof Number n ? n.intValue() : -1;
                int cull = face.get("cullface") instanceof String s ? faceIndex(s) : -1;
                BakedQuad quad = bakeQuad(bounds, facing, uv, uvRot, rot, qx, qy, uvlock, shade,
                        resolveTex(texRef, tex), tintIndex, cull < 0 ? -1 : rotateFace(cull, qx, qy));
                if (quad.cullFace() < 0) {
                    general.add(quad);
                } else {
                    byCullFace.get(quad.cullFace()).add(quad);
                }
            }
        }

        private static BakedQuad bakeQuad(float[] bounds, int facing, float[] uv, int uvRot, ElemRot rot,
                                          int qx, int qy, boolean uvlock, boolean shade, String texture,
                                          int tintIndex, int cullFace) {
            float[] positions = new float[12];
            float[] uvs = new float[8];
            int rotatedFace = rotateVanillaFace(facing, qx, qy);
            int shadeByte = shade ? Math.clamp((int) (BRIGHTNESS[rotatedFace] * 255.0F), 0, 255) : 255;
            float[] p = new float[3];
            for (int v = 0; v < 4; v++) {
                int[] info = VERTICES[facing][v];
                p[0] = bounds[info[0]];
                p[1] = bounds[info[1]];
                p[2] = bounds[info[2]];
                rotatePart(p, rot);
                int store = v;
                if (qx != 0 || qy != 0) {
                    rotateModel(p, qx, qy);
                    store = rotateVertex(facing, v, qx, qy);
                }
                positions[store * 3] = p[0];
                positions[store * 3 + 1] = p[1];
                positions[store * 3 + 2] = p[2];
                int corner = (v + uvRot / 90) % 4;
                uvs[store * 2] = (corner == 0 || corner == 1 ? uv[0] : uv[2]) / 16.0F;
                uvs[store * 2 + 1] = (corner == 0 || corner == 3 ? uv[1] : uv[3]) / 16.0F;
            }
            int lightFace = facingFromVertices(positions);
            if (uvlock) {
                lockUv(positions, uvs, lightFace, uvRot);
            }
            if (rot == null) {
                applyFacing(positions, uvs, lightFace);
            }
            return new BakedQuad(positions, uvs, texture, tintIndex, cullFace, VANILLA_TO_CODE[lightFace], shadeByte,
                    rot != null);
        }

        private static void rotatePart(float[] p, ElemRot rot) {
            if (rot == null) {
                return;
            }
            float x = p[0] - rot.origin()[0];
            float y = p[1] - rot.origin()[1];
            float z = p[2] - rot.origin()[2];
            if (rot.euler()) {
                if (rot.rx() != 0) {
                    double r = Math.toRadians(rot.rx());
                    float c = (float) Math.cos(r), s = (float) Math.sin(r);
                    float ny = y * c - z * s, nz = y * s + z * c;
                    y = ny; z = nz;
                }
                if (rot.ry() != 0) {
                    double r = Math.toRadians(rot.ry());
                    float c = (float) Math.cos(r), s = (float) Math.sin(r);
                    float nx = x * c + z * s, nz = -x * s + z * c;
                    x = nx; z = nz;
                }
                if (rot.rz() != 0) {
                    double r = Math.toRadians(rot.rz());
                    float c = (float) Math.cos(r), s = (float) Math.sin(r);
                    float nx = x * c - y * s, ny = x * s + y * c;
                    x = nx; y = ny;
                }
                p[0] = x + rot.origin()[0];
                p[1] = y + rot.origin()[1];
                p[2] = z + rot.origin()[2];
                return;
            }
            double rad = Math.toRadians(rot.angle());
            float c = (float) Math.cos(rad), s = (float) Math.sin(rad);
            float sx = 1, sy = 1, sz = 1;
            if (rot.rescale()) {
                float sc = Math.abs(rot.angle()) == 22.5F ? SCALE_22_5 : SCALE_45;
                sx = rot.axis() == 0 ? 1 : 1 + sc;
                sy = rot.axis() == 1 ? 1 : 1 + sc;
                sz = rot.axis() == 2 ? 1 : 1 + sc;
            }
            float rx, ry, rz;
            switch (rot.axis()) {
                case 0 -> { rx = x; ry = y * c - z * s; rz = y * s + z * c; }
                case 1 -> { rx = x * c + z * s; ry = y; rz = -x * s + z * c; }
                default -> { rx = x * c - y * s; ry = x * s + y * c; rz = z; }
            }
            p[0] = rx * sx + rot.origin()[0];
            p[1] = ry * sy + rot.origin()[1];
            p[2] = rz * sz + rot.origin()[2];
        }

        private static void rotateModel(float[] p, int qx, int qy) {
            float x = p[0] - 0.5F, y = p[1] - 0.5F, z = p[2] - 0.5F;
            for (int t = 0; t < qx; t++) {
                float ny = z, nz = -y;
                y = ny; z = nz;
            }
            for (int t = 0; t < qy; t++) {
                float nx = -z, nz = x;
                x = nx; z = nz;
            }
            p[0] = x + 0.5F;
            p[1] = y + 0.5F;
            p[2] = z + 0.5F;
        }

        private static int rotateX(int f) {
            return switch (f) { case 2 -> 0; case 0 -> 3; case 3 -> 1; case 1 -> 2; default -> f; };
        }

        private static int rotateY(int f) {
            return switch (f) { case 2 -> 5; case 5 -> 3; case 3 -> 4; case 4 -> 2; default -> f; };
        }

        private static int rotateVanillaFace(int f, int qx, int qy) {
            int r = f;
            for (int t = 0; t < qx; t++) r = rotateX(r);
            if (r > 1) for (int t = 0; t < qy; t++) r = rotateY(r);
            return r;
        }

        private static int rotateFace(int vanilla, int qx, int qy) {
            return VANILLA_TO_CODE[rotateVanillaFace(vanilla, qx, qy)];
        }

        private static int rotateVertex(int facing, int v, int qx, int qy) {
            int idx = v;
            if (facing == 4 || facing == 5) idx = (idx + qx) % 4;
            int rot = facing;
            for (int t = 0; t < qx; t++) rot = rotateX(rot);
            if (rot == 0 || rot == 1) idx = (idx + qy) % 4;
            return idx;
        }

        private static int facingFromVertices(float[] p) {
            float ax = p[0] - p[3], ay = p[1] - p[4], az = p[2] - p[5];
            float bx = p[6] - p[3], by = p[7] - p[4], bz = p[8] - p[5];
            float nx = by * az - bz * ay, ny = bz * ax - bx * az, nz = bx * ay - by * ax;
            float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (len < 1e-6F) return 1;
            nx /= len; ny /= len; nz /= len;
            int best = 1;
            float bestDot = 0.0F;
            for (int f = 0; f < 6; f++) {
                float dot = nx * DIRECTION[f][0] + ny * DIRECTION[f][1] + nz * DIRECTION[f][2];
                if (dot >= 0.0F && dot > bestDot) {
                    bestDot = dot;
                    best = f;
                }
            }
            return best;
        }

        private static void lockUv(float[] positions, float[] uvs, int facing, int uvRot) {
            float[] locked = new float[8];
            for (int v = 0; v < 4; v++) {
                float x = positions[v * 3], y = positions[v * 3 + 1], z = positions[v * 3 + 2];
                if (x < -0.1F || x >= 1.1F) x -= (float) Math.floor(x);
                if (y < -0.1F || y >= 1.1F) y -= (float) Math.floor(y);
                if (z < -0.1F || z >= 1.1F) z -= (float) Math.floor(z);
                float u, vv;
                switch (facing) {
                    case 0 -> { u = x * 16; vv = (1 - z) * 16; }
                    case 1 -> { u = x * 16; vv = z * 16; }
                    case 2 -> { u = (1 - x) * 16; vv = (1 - y) * 16; }
                    case 3 -> { u = x * 16; vv = (1 - y) * 16; }
                    case 4 -> { u = z * 16; vv = (1 - y) * 16; }
                    default -> { u = (1 - z) * 16; vv = (1 - y) * 16; }
                }
                int target = (v + (4 - uvRot / 90)) % 4;
                locked[target * 2] = u / 16.0F;
                locked[target * 2 + 1] = vv / 16.0F;
            }
            System.arraycopy(locked, 0, uvs, 0, 8);
        }

        private static void applyFacing(float[] positions, float[] uvs, int facing) {
            float[] box = {999, 999, 999, -999, -999, -999};
            for (int v = 0; v < 4; v++) {
                for (int a = 0; a < 3; a++) {
                    float val = positions[v * 3 + a];
                    box[a] = Math.min(box[a], val);
                    box[a + 3] = Math.max(box[a + 3], val);
                }
            }
            float[] bounds = {box[1], box[4], box[2], box[5], box[0], box[3]};
            float[] oldP = positions.clone(), oldU = uvs.clone();
            for (int v = 0; v < 4; v++) {
                int[] info = VERTICES[facing][v];
                float x = bounds[info[0]], y = bounds[info[1]], z = bounds[info[2]];
                positions[v * 3] = x;
                positions[v * 3 + 1] = y;
                positions[v * 3 + 2] = z;
                for (int src = 0; src < 4; src++) {
                    if (near(x, oldP[src * 3]) && near(y, oldP[src * 3 + 1]) && near(z, oldP[src * 3 + 2])) {
                        uvs[v * 2] = oldU[src * 2];
                        uvs[v * 2 + 1] = oldU[src * 2 + 1];
                    }
                }
            }
        }

        private static float[] defaultUv(int facing, float[] from, float[] to) {
            return switch (facing) {
                case 0, 1 -> new float[]{from[0], from[2], to[0], to[2]};
                case 2, 3 -> new float[]{from[0], 16.0F - to[1], to[0], 16.0F - from[1]};
                default -> new float[]{from[2], 16.0F - to[1], to[2], 16.0F - from[1]};
            };
        }

        private static String resolveTex(String ref, Map<String, String> tex) {
            String cur = ref;
            for (int d = 0; d < 16 && cur.startsWith("#"); d++) {
                cur = tex.get(cur.substring(1));
                if (cur == null) return "missingno";
            }
            return cur.startsWith("#") ? "missingno" : stripNs(cur);
        }

        private static String stripNs(String s) {
            return s.startsWith("minecraft:") ? s.substring(10) : s;
        }

        private static int faceIndex(String name) {
            for (int i = 0; i < 6; i++) if (FACE_NAMES[i].equals(name)) return i;
            return "bottom".equals(name) ? 0 : -1;
        }

        private static boolean near(float a, float b) {
            return Math.abs(b - a) < 1.0E-4F;
        }

        private static float[] vec3(Object json) {
            if (!(json instanceof List<?> l) || l.size() != 3) return null;
            return new float[]{((Number) l.get(0)).floatValue(), ((Number) l.get(1)).floatValue(),
                    ((Number) l.get(2)).floatValue()};
        }

        private static float[] vec4(Object json) {
            if (!(json instanceof List<?> l) || l.size() != 4) return null;
            return new float[]{((Number) l.get(0)).floatValue(), ((Number) l.get(1)).floatValue(),
                    ((Number) l.get(2)).floatValue(), ((Number) l.get(3)).floatValue()};
        }

        private static byte[] loadColormap(AssetSource assets, String path) {
            try (InputStream in = assets.open(path)) {
                if (in == null) return null;
                RgbaImage img = ImageDecoder.decode(in);
                return img.width() == 256 && img.height() == 256 ? img.copyPixels() : null;
            } catch (IOException | RuntimeException e) {
                return null;
            }
        }
    }

    /** Installs per-biome foliage/grass/water colors built from synced server biome registries. */
    public void setBiomes(int[] grass, int[] foliage, int[] water, int[] dryFoliage) {
        this.biomeColors = new BiomeColors(
                grass == null ? new int[0] : grass.clone(),
                foliage == null ? new int[0] : foliage.clone(),
                water == null ? new int[0] : water.clone(),
                dryFoliage == null ? new int[0] : dryFoliage.clone());
    }

    public int sampleGrassColormap(float temperature, float downfall) {
        return sampleColormap(grassColormap, temperature, downfall, plainsGrassColor);
    }

    public int sampleFoliageColormap(float temperature, float downfall) {
        return sampleColormap(foliageColormap, temperature, downfall, plainsFoliageColor);
    }

    public int sampleDryFoliageColormap(float temperature, float downfall) {
        return sampleColormap(dryFoliageColormap, temperature, downfall, plainsDryFoliageColor);
    }

    /** Resolves block tint for {@code state} at {@code biomeId}, falling back to default plains tint. */
    public int tint(int state, int biomeId) {
        byte kind = stateTintKind[state];
        if (kind == TINT_FIXED) {
            return stateTint[state];
        }
        BiomeColors colors = biomeColors;
        int[] table = switch (kind) {
            case TINT_GRASS -> colors.grass();
            case TINT_FOLIAGE -> colors.foliage();
            case TINT_DRY_FOLIAGE -> colors.dryFoliage();
            default -> null;
        };
        if (table != null && biomeId >= 0 && biomeId < table.length) {
            return table[biomeId];
        }
        return stateTint[state];
    }

    /** Resolves water tint at {@code biomeId}. */
    public int waterTint(int biomeId) {
        int[] water = biomeColors.water();
        return biomeId >= 0 && biomeId < water.length ? water[biomeId] : waterTint;
    }

    /** Block texture layer for break/hit debris particles of {@code state}, or -1 when air/invisible. */
    public int particleLayer(int state) {
        if (state <= 0 || state >= statePartStart.length) {
            return -1;
        }
        int partStart = statePartStart[state];
        if (partStart < 0) {
            if (stateFluidKind[state] == 1) {
                return waterStill;
            }
            if (stateFluidKind[state] == 2) {
                return lavaStill;
            }
            return -1;
        }
        int choiceStart = partFirstChoice[partStart];
        if (choiceStart < 0 || choiceStart >= choiceModel.length) {
            return -1;
        }
        int modelId = choiceModel[choiceStart];
        int qStart = modelQuadStart[modelId];
        int qCount = modelQuadCount[modelId];
        return qCount > 0 ? quadLayer[qStart] : -1;
    }

    /** Particle color tint (0xRRGGBB) for {@code state}, defaulting to white (0xFFFFFF) when untinted. */
    public int particleTint(int state) {
        if (state <= 0 || state >= stateTint.length) {
            return 0xFFFFFF;
        }
        // Only apply tint when the model's first quad is actually tinted (avoids tinting dirt particles on grass_block).
        int partStart = statePartStart[state];
        if (partStart >= 0) {
            int choiceStart = partFirstChoice[partStart];
            if (choiceStart >= 0 && choiceStart < choiceModel.length) {
                int modelId = choiceModel[choiceStart];
                int qStart = modelQuadStart[modelId];
                if (modelQuadCount[modelId] > 0 && !quadTinted[qStart]) {
                    return 0xFFFFFF;
                }
            }
        }
        int color = stateTint[state];
        return color == NO_TINT ? 0xFFFFFF : color & 0xFFFFFF;
    }

    /** Writes the union outline bounding box (minX, minY, minZ, maxX, maxY, maxZ) of {@code state} into {@code out}. */
    public void bounds(int state, float[] out) {
        if (state <= 0 || state >= blocks.stateCount()) {
            out[0] = out[1] = out[2] = 0f;
            out[3] = out[4] = out[5] = 1f;
            return;
        }
        double[] boxes = states.shapes().boxes(states.outline(state));
        if (boxes.length < 6) {
            out[0] = out[1] = out[2] = 0f;
            out[3] = out[4] = out[5] = 1f;
            return;
        }
        double minX = 1.0, minY = 1.0, minZ = 1.0;
        double maxX = 0.0, maxY = 0.0, maxZ = 0.0;
        for (int i = 0; i < boxes.length; i += 6) {
            minX = Math.min(minX, boxes[i]);
            minY = Math.min(minY, boxes[i + 1]);
            minZ = Math.min(minZ, boxes[i + 2]);
            maxX = Math.max(maxX, boxes[i + 3]);
            maxY = Math.max(maxY, boxes[i + 4]);
            maxZ = Math.max(maxZ, boxes[i + 5]);
        }
        out[0] = (float) minX;
        out[1] = (float) minY;
        out[2] = (float) minZ;
        out[3] = (float) maxX;
        out[4] = (float) maxY;
        out[5] = (float) maxZ;
    }

    private static int sampleColormap(byte[] px, float temperature, float downfall, int fallback) {
        if (px == null || px.length < 256 * 256 * 4) {
            return fallback;
        }
        float t = Math.clamp(temperature, 0.0F, 1.0F);
        float d = Math.clamp(downfall, 0.0F, 1.0F) * t;
        int x = (int) ((1.0F - t) * 255.0F);
        int y = (int) ((1.0F - d) * 255.0F);
        int i = (y * 256 + x) * 4;
        return (px[i] & 255) << 16 | (px[i + 1] & 255) << 8 | (px[i + 2] & 255);
    }

    // ---- primitive growable buffers ----

    private static final class Ints {
        private int[] data = new int[256];
        private int size;

        void add(int v) {
            if (size == data.length) data = Arrays.copyOf(data, data.length * 2);
            data[size++] = v;
        }

        int get(int i) { return data[i]; }
        int size() { return size; }
        int[] toArray() { return Arrays.copyOf(data, size); }
        byte[] toBytes() {
            byte[] out = new byte[size];
            for (int i = 0; i < size; i++) out[i] = (byte) data[i];
            return out;
        }
        short[] toShorts() {
            short[] out = new short[size];
            for (int i = 0; i < size; i++) out[i] = (short) data[i];
            return out;
        }
        boolean[] toBooleans() {
            boolean[] out = new boolean[size];
            for (int i = 0; i < size; i++) out[i] = data[i] != 0;
            return out;
        }
    }

    private static final class Floats {
        private float[] data = new float[256];
        private int size;

        void add(float v) {
            if (size == data.length) data = Arrays.copyOf(data, data.length * 2);
            data[size++] = v;
        }

        float[] toFloats() { return Arrays.copyOf(data, size); }
    }
}
