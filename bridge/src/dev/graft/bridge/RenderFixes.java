package dev.graft.bridge;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Takes work with no visible result off the game's render thread, in Minecraft, Forge and OptiFine code only.
 *
 * <p>Each fix has its own switch, on unless the property says {@code false}, and changes nothing when the
 * code it expects is not there:
 * <ul>
 * <li>{@code graft.bridge.tileRange}: the block entity loop asks Forge for every block entity's bounding box
 *     (through reflection, with a block lookup) and runs the renderer's hooks, and only then drops the ones out
 *     of render range. With a render distance of 36 that is nearly all of them, twice per frame. The renderer's
 *     own range check now comes first.</li>
 * <li>{@code graft.bridge.tileLists}: on top of tileRange, a section whose block entities are all out of range is
 *     dropped by one check of the box around them, not one per block entity: see Graft's TileList. A list with a
 *     block entity from a mod or with a larger range than usual (beacons) is gone through as before.</li>
 * <li>{@code graft.bridge.lightLookup}: World looks up the light of every (block) entity drawn with up to 13 chunk
 *     lookups and 10 new positions. The same answer with three lookups or so: see Graft's LightLookup.</li>
 * <li>{@code graft.bridge.unloadLists}: when chunks unload, World takes their entities and block entities out of its
 *     lists with {@code List.removeAll(List)}, which goes through the whole list of removed ones for each one loaded,
 *     and for block entities twice. Running past bases full of chests that was 30 to 180 ms in one tick. The removed
 *     ones are now looked up in a set. The same ones go: both ask {@code equals}, and Entity's hash code fits it.</li>
 * <li>{@code graft.bridge.taskLock}: not speed but a freeze for good. Minecraft runs the tasks other threads have
 *     queued for it (packets among them) while it holds the queue's lock. A task that changes the world waits for the
 *     chunk builders to finish, and a builder that queues a task meanwhile waits for the lock. The lock is now held
 *     only while the next task is taken out.</li>
 * <li>{@code graft.bridge.walkBounds}: whenever the camera moves or turns, the search for visible chunk sections
 *     walks every section up to the render distance, also where the server never sent a chunk. It now ends two
 *     chunks past the loaded ones. What it finds there stays the same: the walk never turns back on an axis, so a
 *     path that has left the rectangle around the loaded chunks cannot return to one. Past it there is nothing to
 *     draw, and those empty sections no longer queue for a build ahead of new ones or keep the walk running while
 *     the camera is still.</li>
 * <li>{@code graft.bridge.directForge}: OptiFine reaches Forge's per-(block-)entity methods through reflection.
 *     The render loops now call them directly.</li>
 * <li>{@code graft.bridge.armorPath}: the texture path of every armour piece drawn is put together without
 *     {@code String.format}.</li>
 * <li>{@code graft.bridge.layerLight}: before each layer of a living entity (armour, held item, cape, ...) its
 *     renderer looks up the light in the world and one of Lunar's mods. The light is only for renderers with an
 *     overlay colour of their own (creepers), the mod only for the held item: now only they ask.</li>
 * <li>{@code graft.bridge.tagText}: for each name tag Lunar puts the text together and strips the colours from it
 *     every frame, to see whether the name is in it. The answer is kept per text: see Graft's Living.</li>
 * <li>{@code graft.bridge.watcherLock}: each read of an entity's data (sneaking, invisible, name, health, ...; a
 *     dozen per entity and frame) takes a shared lock. It guards the table of entries, which is only added to while
 *     the entity is being made, and never the values in it. Reads no longer take it.</li>
 * <li>{@code graft.bridge.modelBatch}: BlockModelRenderer draws a model outside the world (the body of an item
 *     frame) with one draw per face. It is one per list of faces now. Lunar's own fix for this is off with Forge.</li>
 * <li>{@code graft.bridge.itemModels}: RenderItem puts each item model together face by face every frame. The
 *     finished vertices are kept while the faces and colours stay the same: see Graft's ItemModels.</li>
 * <li>{@code graft.bridge.frameItems}: RenderItemFrame makes a new item entity (with its data table, random id and
 *     Forge events) for every frame it draws, only to ask it for the item it was made from.</li>
 * <li>{@code graft.bridge.fpsLimit}: not a speed fix: the frame rate limit goes up to 995 (then unlimited) instead
 *     of 255. In options.txt 260 still stands for unlimited, so the file means the same with and without this.</li>
 * <li>{@code graft.bridge.shaderSetup}: not speed but players drawn upside down and in the wrong place. Graft does not
 *     report OpenGL 2.1, which keeps Minecraft's own screen effects off, and Minecraft then leaves out what it needs to
 *     build any shader: the names of the shader kinds and states (all 0) and its ShaderLinkHelper (null). Lunar builds
 *     the shader of an animated cloak all the same, while the player is drawn. It failed each time, the exception
 *     skipped the pops of the matrix stack, and what came after was drawn with that player's flipped matrix. Both are
 *     now there; {@code shadersSupported} stays false.</li>
 * <li>{@code graft.bridge.heartFlash}: not speed but a Lunar setting that does nothing with Forge. "Health Flashing" in
 *     1.7 Visuals keeps the hearts just lost from flashing, in GuiIngame's hearts only. Forge draws its own. Now they
 *     go by the setting too.</li>
 * <li>{@code graft.bridge.settingsButton}: "Graft Settings..." in Video Settings, for config/graft.properties.</li>
 * </ul>
 *
 * <p>Names are the SRG ones Lunar defines Minecraft's classes with when Forge (which Graft needs) is running.
 */
final class RenderFixes implements ClassFileTransformer {
    static final String TILE_RANGE = "graft.bridge.tileRange";
    static final String TILE_LISTS = "graft.bridge.tileLists";
    static final String LIGHT_LOOKUP = "graft.bridge.lightLookup";
    static final String UNLOAD_LISTS = "graft.bridge.unloadLists";
    static final String WALK_BOUNDS = "graft.bridge.walkBounds";
    static final String DIRECT_FORGE = "graft.bridge.directForge";
    static final String ARMOR_PATH = "graft.bridge.armorPath";

    static final String MODEL_BATCH = "graft.bridge.modelBatch";
    static final String ITEM_MODELS = "graft.bridge.itemModels";
    static final String MODEL_RENDERER = "net/minecraft/client/renderer/BlockModelRenderer";
    static final String RENDER_ITEM = "net/minecraft/client/renderer/entity/RenderItem";
    private static final String WORLD_RENDERER = "net/minecraft/client/renderer/WorldRenderer";
    private static final String TESSELLATOR = "net/minecraft/client/renderer/Tessellator";
    private static final String KEPT = "dev/graft/legacy/ItemModels";
    private static final String BATCHED = "graft$batched";
    private static final String ADD_KEPT = "graft$addKept";
    private static final String KEEP = "graft$keep";
    private static final String ITEM_FLAGS = "graft$itemFlags";
    private static final String KEPT_OFF = "graft$keptOff";

    static final String FRAME_ITEMS = "graft.bridge.frameItems";
    static final String ITEM_FRAME = "net/minecraft/client/renderer/tileentity/RenderItemFrame";
    private static final String ITEM_ENTITY = "net/minecraft/entity/item/EntityItem";

    static final String LAYER_LIGHT = "graft.bridge.layerLight";
    static final String TAG_TEXT = "graft.bridge.tagText";
    static final String WATCHER_LOCK = "graft.bridge.watcherLock";
    static final String LIVING_RENDERER = "net/minecraft/client/renderer/entity/RendererLivingEntity";
    static final String WATCHER = "net/minecraft/entity/DataWatcher";
    private static final String LIVING = "net/minecraft/entity/EntityLivingBase";
    private static final String LAYER = "net/minecraft/client/renderer/entity/layers/LayerRenderer";
    private static final String HELD_ITEM_LAYER = "net/minecraft/client/renderer/entity/layers/LayerHeldItem";
    private static final String LIVING_HELP = "dev/graft/legacy/Living";
    private static final String BRIGHTNESS = "func_70013_c";
    private static final String OVERLAY_COLOR = "func_77030_a";
    private static final String CONTAINS_DESC =
            "(Lcom/moonsworth/lunar/lib/adventure/text/Component;[Ljava/lang/String;)Z";
    private static final String LIGHT_USE = "graft$lightUse";
    private static final String LIGHT = "graft$light";
    private static final String CONTAINS = "graft$contains";

    static final String FPS_LIMIT = "graft.bridge.fpsLimit";

    static final String SHADER_SETUP = "graft.bridge.shaderSetup";
    static final String GL_HELPER = "net/minecraft/client/renderer/OpenGlHelper";
    static final String LINK_HELPER = "net/minecraft/client/shader/ShaderLinkHelper";
    private static final String GL_SETUP = "func_77474_a";
    private static final String NEW_LINK_HELPER = "func_148076_a";
    /** GL_LINK_STATUS, GL_COMPILE_STATUS, GL_VERTEX_SHADER, GL_FRAGMENT_SHADER */
    private static final String[] SHADER_FIELDS = {"field_153207_o", "field_153208_p", "field_153209_q", "field_153210_r"};
    private static final int[] SHADER_VALUES = {0x8B82, 0x8B81, 0x8B31, 0x8B30};

    static final String TASK_LOCK = "graft.bridge.taskLock";
    static final String MINECRAFT = "net/minecraft/client/Minecraft";

    static final String SETTINGS_BUTTON = "graft.bridge.settingsButton";
    static final String VIDEO_SCREEN = "net/minecraft/client/gui/GuiVideoSettings";
    private static final String SCREEN = "dev/graft/legacy/SettingsScreen";

    static final String HEART_FLASH = "graft.bridge.heartFlash";
    static final String HUD = "net/minecraft/client/gui/GuiIngame";
    static final String FORGE_HUD = "net/minecraftforge/client/GuiIngameForge";
    /** Lunar's own method in GuiIngame: whether 1.7 Visuals and its "Health Flashing" are on. */
    private static final String LUNAR_HEARTS = "lunar$healthAnimation";
    private static final String CALM_HEARTS = "graft$calmHearts";
    private static final String LAST_HEALTH = "graft$lastHealth";
    private static final String HEARTS_OFF = "graft$heartsOff";

    static final String SETTINGS = "net/minecraft/client/settings/GameSettings";
    static final String OPTIONS = "net/minecraft/client/settings/GameSettings$Options";
    private static final String LIMIT_FIELD = "field_74350_i";
    private static final String LOAD_LIMIT = "graft$loadLimit";
    private static final String SAVE_LIMIT = "graft$saveLimit";
    private static final Float OLD_MAX = 260.0F;
    private static final Float NEW_MAX = 1000.0F;

    static final String RENDER_GLOBAL = "net/minecraft/client/renderer/RenderGlobal";
    static final String DISPATCHER = "net/minecraft/client/renderer/tileentity/TileEntityRendererDispatcher";
    static final String ARMOR_LAYER = "net/minecraft/client/renderer/entity/layers/LayerArmorBase";

    static final String TILE = "net/minecraft/tileentity/TileEntity";
    static final String COMPILED_CHUNK = "net/minecraft/client/renderer/chunk/CompiledChunk";
    static final String WORLD = "net/minecraft/world/World";
    private static final String LIGHT_OFF = "graft$lightOff";
    private static final String TILE_LIST = "dev/graft/legacy/TileList";
    private static final String ENTITY = "net/minecraft/entity/Entity";
    private static final String BOX = "net/minecraft/util/AxisAlignedBB";
    private static final String REFLECTOR = "net/optifine/reflect/Reflector";
    private static final String REFLECTOR_METHOD = "Lnet/optifine/reflect/ReflectorMethod;";
    private static final String CALL_ARGS = "(Ljava/lang/Object;" + REFLECTOR_METHOD + "[Ljava/lang/Object;)";
    private static final String FORMAT_DESC = "(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;";

    private static final String SECTION = "net/minecraft/client/renderer/chunk/RenderChunk";
    private static final String BLOCK_POS = "net/minecraft/util/BlockPos";
    private static final String CHUNK = "net/minecraft/world/chunk/Chunk";
    private static final String CLIENT_CHUNKS = "net/minecraft/client/multiplayer/ChunkProviderClient";
    private static final String WORLD_CLIENT = "net/minecraft/client/multiplayer/WorldClient";
    private static final String SECTION_POSITION = "func_178568_j";
    private static final String SET_FRAME = "func_178577_a";
    private static final String POS_X = "func_177958_n";
    private static final String POS_Z = "func_177952_p";
    private static final String SETUP_TERRAIN = "func_174970_a";
    private static final String SETUP_TERRAIN_DESC =
            "(L" + ENTITY + ";DLnet/minecraft/client/renderer/culling/ICamera;IZ)V";
    /** OptiFine's own method, so it has the same name everywhere. */
    private static final String SECTION_OFFSET = "getRenderChunkOffset";
    private static final String SECTION_OFFSET_DESC = "(L" + BLOCK_POS + ";L" + SECTION
            + ";Lnet/minecraft/util/EnumFacing;ZI)L" + SECTION + ";";
    private static final String INSIDE_DESC = "(L" + SECTION + ";)L" + SECTION + ";";
    private static final String START_WALK_DESC = "(L" + RENDER_GLOBAL + ";L" + SECTION + ";Z)V";
    /** Further out than any chunk, and small enough to go to blocks without overflow. */
    private static final int NO_CHUNK = 1 << 26;

    private static final String RENDER_ENTITIES = "func_180446_a";
    private static final String DISPATCHER_INSTANCE = "field_147556_a";
    private static final String RENDER_TILE = "func_180546_a";
    private static final String RENDER_TILE_DESC = "(L" + TILE + ";FI)V";
    private static final String DISTANCE = "func_145835_a";
    private static final String MAX_DISTANCE = "func_145833_n";

    private static final String OUT_OF_RANGE = "graft$outOfRange";
    private static final String SKIP = "graft$skip";
    private static final String RANGE_OFF = "graft$rangeOff";
    private static final String ALL_OUT = "graft$allOutOfRange";
    private static final String NEW_LIST = "graft$newList";
    private static final String MOVE = "graft$move";
    private static final String LISTS_OFF = "graft$listsOff";
    private static final String LIST_FLAG_DESC = "(Ljava/util/List;)Z";
    private static final String POSITION = "field_174879_c";
    private static final String BOUNDED = "graft$bounded";
    private static final String[] BOUNDS = {"graft$minX", "graft$maxX", "graft$minZ", "graft$maxZ"};
    private static final String INSIDE = "graft$inside";
    private static final String START_WALK = "graft$startWalk";
    private static final String ARMOR_FORMAT = "graft$format";
    private static final String TILE_FLAG_DESC = "(L" + TILE + ";)Z";

    static final String ARMOR_TEMPLATE = "%s:textures/models/armor/%s_layer_%d%s.png";
    static final String ARMOR_SUFFIX = "_%s";

    /**
     * Lunar's hooks at the head of the block entity renderer. All they do is cancel the draw, so nothing is lost
     * when they do not run for a block entity the renderer would drop anyway. Any other hook there could do more.
     */
    private static final Set<String> CANCEL_ONLY_HOOKS = new HashSet<String>(Arrays.asList(
            "lunar$replayVisibility", "lunar$renderTileEntity", "lunar$hideTileEntity"));

    private volatile boolean told;

    private RenderFixes() {
    }

    static void install(Instrumentation instrumentation) {
        if (enabled(TILE_RANGE) || enabled(TILE_LISTS) || enabled(LIGHT_LOOKUP) || enabled(UNLOAD_LISTS) || enabled(FRAME_ITEMS) || enabled(WALK_BOUNDS) || enabled(DIRECT_FORGE) || enabled(ARMOR_PATH)
                || enabled(FPS_LIMIT) || enabled(SHADER_SETUP) || enabled(SETTINGS_BUTTON) || enabled(TASK_LOCK)
                || enabled(HEART_FLASH)
                || enabled(MODEL_BATCH) || enabled(ITEM_MODELS)
                || enabled(LAYER_LIGHT) || enabled(TAG_TEXT) || enabled(WATCHER_LOCK)) {
            instrumentation.addTransformer(new RenderFixes(), false);
        }
    }

    private static boolean enabled(String property) {
        return !"false".equalsIgnoreCase(System.getProperty(property));
    }

    @Override
    public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (className == null || classBeingRedefined != null
                || !className.startsWith("net/minecraft/client/") && !className.equals(TILE)
                && !className.equals(WORLD) && !className.equals(WATCHER) && !className.equals(FORGE_HUD)) {
            return null;
        }
        if (!GraftBridge.graftPresent()) { // the fixes call Graft's classes, and are for the game as Forge names it
            if (!this.told) {
                this.told = true;
                AgentLog.log("render fixes: no Graft in this game, everything stays as it is");
            }
            return null;
        }
        return rewrite(className, classfileBuffer);
    }

    /** The class with every fix that is on and fits, or null when it stays as it is. */
    static byte[] rewrite(String className, byte[] classBytes) {
        boolean renderGlobal = RENDER_GLOBAL.equals(className);
        boolean dispatcher = DISPATCHER.equals(className);
        byte[] current = classBytes;
        if (renderGlobal || dispatcher) {
            // The range check first: it looks for the reflective calls the other fix replaces.
            current = apply(TILE_RANGE, className, current);
            current = apply(TILE_LISTS, className, current);
            current = apply(DIRECT_FORGE, className, current);
            if (renderGlobal) {
                current = apply(WALK_BOUNDS, className, current);
            }
        }
        else if (TILE.equals(className) || COMPILED_CHUNK.equals(className)) {
            current = apply(TILE_LISTS, className, current);
        }
        else if (WORLD.equals(className)) {
            current = apply(LIGHT_LOOKUP, className, current);
            current = apply(UNLOAD_LISTS, className, current);
        }
        else if (ARMOR_LAYER.equals(className)) {
            current = apply(ARMOR_PATH, className, current);
        }
        else if (SETTINGS.equals(className) || OPTIONS.equals(className)) {
            current = apply(FPS_LIMIT, className, current);
        }
        else if (MODEL_RENDERER.equals(className)) {
            current = apply(MODEL_BATCH, className, current);
        }
        else if (RENDER_ITEM.equals(className)) {
            current = apply(ITEM_MODELS, className, current);
        }
        else if (ITEM_FRAME.equals(className)) {
            current = apply(FRAME_ITEMS, className, current);
        }
        else if (MINECRAFT.equals(className)) {
            current = apply(TASK_LOCK, className, current);
        }
        else if (LIVING_RENDERER.equals(className)) {
            current = apply(LAYER_LIGHT, className, current);
            current = apply(TAG_TEXT, className, current);
        }
        else if (WATCHER.equals(className)) {
            current = apply(WATCHER_LOCK, className, current);
        }
        else if (GL_HELPER.equals(className) || LINK_HELPER.equals(className)) {
            current = apply(SHADER_SETUP, className, current);
        }
        else if (VIDEO_SCREEN.equals(className)) {
            current = apply(SETTINGS_BUTTON, className, current);
        }
        else if (HUD.equals(className) || FORGE_HUD.equals(className)) {
            current = apply(HEART_FLASH, className, current);
        }
        return current == classBytes ? null : current;
    }

    /** One fix on its own copy of the class, so that one that fails leaves no half-made change behind. */
    private static byte[] apply(String fix, String className, byte[] classBytes) {
        if (!enabled(fix)) {
            return classBytes;
        }
        String simpleName = className.substring(className.lastIndexOf('/') + 1);
        try {
            ClassNode node = new ClassNode();
            ClassReader reader = new ClassReader(classBytes);
            // Whole frames where one is put in between: the compressed ones after it build on the one before.
            reader.accept(node, MODEL_BATCH.equals(fix) || ITEM_MODELS.equals(fix)
                    || LIGHT_LOOKUP.equals(fix) || TASK_LOCK.equals(fix) ? ClassReader.EXPAND_FRAMES : 0);
            require(!isPatched(node, fix), "already there");
            String done;
            if (ARMOR_PATH.equals(fix)) {
                done = armorPath(node);
            }
            else if (DIRECT_FORGE.equals(fix)) {
                done = directForge(node);
            }
            else if (FPS_LIMIT.equals(fix)) {
                done = OPTIONS.equals(className) ? raiseLimit(node) : keepLimitFile(node);
            }
            else if (MODEL_BATCH.equals(fix)) {
                done = batchModel(node);
            }
            else if (ITEM_MODELS.equals(fix)) {
                done = keepItemModels(node);
            }
            else if (FRAME_ITEMS.equals(fix)) {
                done = useFrameItem(node);
            }
            else if (TASK_LOCK.equals(fix)) {
                done = freeTaskLock(node);
            }
            else if (LAYER_LIGHT.equals(fix)) {
                done = layerLight(node);
            }
            else if (TAG_TEXT.equals(fix)) {
                done = tagText(node);
            }
            else if (WATCHER_LOCK.equals(fix)) {
                done = readWithoutLock(node);
            }
            else if (SHADER_SETUP.equals(fix)) {
                done = GL_HELPER.equals(className) ? nameShaderKinds(node) : makeLinkHelper(node);
            }
            else if (SETTINGS_BUTTON.equals(fix)) {
                done = settingsButton(node);
            }
            else if (HEART_FLASH.equals(fix)) {
                done = HUD.equals(className) ? shareHeartSetting(node) : calmHearts(node);
            }
            else if (TILE_LISTS.equals(fix)) {
                done = TILE.equals(className) ? reportMoves(node) : COMPILED_CHUNK.equals(className) ? makeTileLists(node)
                        : RENDER_GLOBAL.equals(className) ? skipLists(node) : addListCheck(node);
            }
            else if (LIGHT_LOOKUP.equals(fix)) {
                done = lookUpLightOnce(node);
            }
            else if (UNLOAD_LISTS.equals(fix)) {
                done = removeFromSets(node);
            }
            else if (WALK_BOUNDS.equals(fix)) {
                done = boundWalk(node);
            }
            else {
                done = RENDER_GLOBAL.equals(className) ? skipOutOfRange(node) : addRangeCheck(node);
            }
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            node.accept(writer);
            byte[] result = writer.toByteArray();
            AgentLog.log("render fixes: " + fix + " in " + simpleName + ": " + done);
            return result;
        }
        catch (Throwable error) {
            AgentLog.log("render fixes: " + fix + " left " + simpleName + " alone: " + error);
            return classBytes;
        }
    }

    private static boolean isPatched(ClassNode node, String fix) {
        if (MODEL_BATCH.equals(fix)) {
            for (FieldNode field : node.fields) {
                if (field.name.equals(BATCHED)) {
                    return true;
                }
            }
            return false;
        }
        if (ITEM_MODELS.equals(fix)) {
            for (MethodNode method : node.methods) {
                if (method.name.equals(KEEP)) {
                    return true;
                }
            }
            return false;
        }
        if (TASK_LOCK.equals(fix)) {
            for (MethodNode method : node.methods) {
                if (method.name.equals(RUN_TASKS)) {
                    return true;
                }
            }
            return false;
        }
        if (SETTINGS_BUTTON.equals(fix)) {
            for (MethodNode method : node.methods) {
                if (method.name.equals(ADD_BUTTON)) {
                    return true;
                }
            }
            return false;
        }
        if (FPS_LIMIT.equals(fix)) {
            for (MethodNode method : node.methods) {
                if (method.name.equals(LOAD_LIMIT)) {
                    return true;
                }
            }
            return false;
        }
        if (HEART_FLASH.equals(fix)) {
            for (MethodNode method : node.methods) {
                if (method.name.equals(CALM_HEARTS) || method.name.equals(LAST_HEALTH)) {
                    return true;
                }
            }
            return false;
        }
        if (FRAME_ITEMS.equals(fix)) {
            return false; // a second time there is no item entity to find
        }
        if (UNLOAD_LISTS.equals(fix)) {
            return false; // looks for itself, see removeFromSets
        }
        if (SHADER_SETUP.equals(fix)) {
            return false; // a second time sets the same values again
        }
        if (TILE_LISTS.equals(fix) || LIGHT_LOOKUP.equals(fix)) {
            for (MethodNode method : node.methods) {
                if (method.name.equals(LIGHT) || method.name.equals(ALL_OUT) || method.name.equals(NEW_LIST) || method.name.equals(MOVE)) {
                    return true;
                }
            }
            return false;
        }
        for (MethodNode method : node.methods) {
            if (TILE_RANGE.equals(fix) ? method.name.equals(SKIP) || method.name.equals(OUT_OF_RANGE)
                    : WALK_BOUNDS.equals(fix) ? method.name.equals(INSIDE)
                    : ARMOR_PATH.equals(fix) ? method.name.equals(ARMOR_FORMAT) : method.name.startsWith("graft$Forge")) {
                return true;
            }
        }
        return false;
    }

    // ---- block entities out of range ----

    /**
     * Gives the block entity renderer a method that answers what its own range check would. RenderGlobal only
     * skips what that method says, so when this class is not as expected nothing is skipped.
     */
    private static String addRangeCheck(ClassNode node) {
        MethodNode render = method(node, RENDER_TILE, RENDER_TILE_DESC);
        AbstractInsnNode check = null;
        for (AbstractInsnNode insn = render.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (isCall(insn, TILE, DISTANCE)) {
                check = insn;
                break;
            }
        }
        require(check != null, "no range check");
        // te.getDistanceSq(this.x, this.y, this.z) < te.getMaxRenderDistanceSquared(), or straight to the return.
        String[] position = new String[3];
        AbstractInsnNode insn = check;
        for (int i = 2; i >= 0; --i) {
            insn = previous(insn);
            require(insn.getOpcode() == Opcodes.GETFIELD && DISPATCHER.equals(((FieldInsnNode)insn).owner)
                    && "D".equals(((FieldInsnNode)insn).desc), "range check does not use the renderer's position");
            position[i] = ((FieldInsnNode)insn).name;
            insn = previous(insn);
            require(isLoad(insn, Opcodes.ALOAD, 0), "range check does not use the renderer's position");
        }
        AbstractInsnNode head = previous(insn);
        require(isLoad(head, Opcodes.ALOAD, 1), "range check is on something else");
        insn = next(check);
        require(isLoad(insn, Opcodes.ALOAD, 1), "unexpected range check");
        insn = next(insn);
        require(isCall(insn, TILE, MAX_DISTANCE), "unexpected range check");
        insn = next(insn);
        require(insn.getOpcode() == Opcodes.DCMPG, "unexpected range check");
        insn = next(insn);
        require(insn.getOpcode() == Opcodes.IFGE
                && next(((JumpInsnNode)insn).label).getOpcode() == Opcodes.RETURN, "unexpected range check");
        requireOnlyCancelHooks(node, render, head);

        MethodVisitor code = node.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
                OUT_OF_RANGE, TILE_FLAG_DESC, null, null);
        Label out = new Label();
        code.visitCode();
        code.visitVarInsn(Opcodes.ALOAD, 0);
        for (String field : position) {
            code.visitFieldInsn(Opcodes.GETSTATIC, DISPATCHER, DISPATCHER_INSTANCE, "L" + DISPATCHER + ";");
            code.visitFieldInsn(Opcodes.GETFIELD, DISPATCHER, field, "D");
        }
        code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, TILE, DISTANCE, "(DDD)D", false);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, TILE, MAX_DISTANCE, "()D", false);
        code.visitInsn(Opcodes.DCMPG);
        code.visitJumpInsn(Opcodes.IFGE, out);
        code.visitInsn(Opcodes.ICONST_0);
        code.visitInsn(Opcodes.IRETURN);
        code.visitLabel(out);
        code.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        code.visitInsn(Opcodes.ICONST_1);
        code.visitInsn(Opcodes.IRETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
        return "range check available to the render loop";
    }

    /** Nothing may come before the range check but Lunar's known hooks and the test whether they cancelled. */
    private static void requireOnlyCancelHooks(ClassNode node, MethodNode render, AbstractInsnNode end) {
        for (AbstractInsnNode insn = render.instructions.getFirst(); insn != end; insn = insn.getNext()) {
            int opcode = insn.getOpcode();
            require(opcode != Opcodes.PUTFIELD && opcode != Opcodes.PUTSTATIC, "code before the range check");
            if (insn instanceof MethodInsnNode) {
                MethodInsnNode call = (MethodInsnNode)insn;
                boolean callback = call.owner.startsWith("org/spongepowered/asm/mixin/injection/callback/CallbackInfo");
                require(callback || DISPATCHER.equals(call.owner) && isCancelHook(node, call.name),
                        "unknown hook " + call.name);
            }
            else {
                require(opcode != Opcodes.INVOKEDYNAMIC, "unknown hook");
            }
        }
    }

    /** Whether the handler (its name has a prefix and suffix that change with every build) is a known hook. */
    private static boolean isCancelHook(ClassNode node, String handler) {
        for (String hook : CANCEL_ONLY_HOOKS) {
            if (handler.startsWith("handler$") && (handler.endsWith("$" + hook) || handler.contains("$" + hook + "$"))) {
                return true;
            }
        }
        return false;
    }

    /** Puts the range check at the top of the loop over the block entities of the visible chunks. */
    private static String skipOutOfRange(ClassNode node) {
        MethodNode render = renderEntities(node);
        AbstractInsnNode store = null;
        LabelNode next = null;
        for (AbstractInsnNode insn = render.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            // if (forge && (!shouldRenderInPass(tile, pass) || (box = getRenderBoundingBox(tile)) ...)) continue;
            if (!isReflectorField(insn, "ForgeTileEntity_getRenderBoundingBox")) {
                continue;
            }
            AbstractInsnNode tile = previous(insn);
            AbstractInsnNode jump = previous(tile);
            if (tile.getOpcode() != Opcodes.ALOAD || jump.getOpcode() != Opcodes.GOTO) {
                continue;
            }
            AbstractInsnNode call = previous(previous(jump));
            ReflectiveCall pass = previous(jump).getOpcode() == Opcodes.IFNE ? ReflectiveCall.endingAt(call) : null;
            if (pass == null || !"ForgeTileEntity_shouldRenderInPass".equals(pass.field)) {
                continue;
            }
            int slot = ((VarInsnNode)tile).var;
            AbstractInsnNode load = previous(pass.first);
            AbstractInsnNode exists = previous(load);
            AbstractInsnNode flag = previous(exists);
            AbstractInsnNode candidate = previous(flag);
            require(isLoad(load, Opcodes.ALOAD, slot) && exists.getOpcode() == Opcodes.IFEQ
                    && flag.getOpcode() == Opcodes.ILOAD && isLoad(candidate, Opcodes.ASTORE, slot)
                    && isType(previous(candidate), Opcodes.CHECKCAST, TILE), "unexpected block entity loop");
            require(store == null, "more than one block entity loop");
            store = candidate;
            next = ((JumpInsnNode)jump).label;
        }
        require(store != null, "no block entity loop");
        require(render.instructions.indexOf(next) < render.instructions.indexOf(store), "unexpected block entity loop");
        InsnList skip = new InsnList();
        skip.add(new VarInsnNode(Opcodes.ALOAD, ((VarInsnNode)store).var));
        skip.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RENDER_GLOBAL, SKIP, TILE_FLAG_DESC, false));
        skip.add(new JumpInsnNode(Opcodes.IFNE, next));
        render.instructions.insert(store, skip);

        // static boolean skip(TileEntity tile) {
        //     if (rangeOff) return false;
        //     try { return TileEntityRendererDispatcher.outOfRange(tile); }
        //     catch (Throwable error) { rangeOff = true; return false; }   // the method was not added there
        // }
        node.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, RANGE_OFF, "Z", null, null);
        MethodVisitor code = node.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
                SKIP, TILE_FLAG_DESC, null, null);
        guardedFlag(code, RANGE_OFF, OUT_OF_RANGE, TILE_FLAG_DESC);
        return "block entities out of range are skipped first";
    }

    /** The code above: the renderer's answer, or false from the first error on. */
    private static void guardedFlag(MethodVisitor code, String off, String check, String descriptor) {
        Label start = new Label();
        Label end = new Label();
        Label handler = new Label();
        code.visitCode();
        code.visitTryCatchBlock(start, end, handler, "java/lang/Throwable");
        code.visitFieldInsn(Opcodes.GETSTATIC, RENDER_GLOBAL, off, "Z");
        code.visitJumpInsn(Opcodes.IFEQ, start);
        code.visitInsn(Opcodes.ICONST_0);
        code.visitInsn(Opcodes.IRETURN);
        code.visitLabel(start);
        code.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitMethodInsn(Opcodes.INVOKESTATIC, DISPATCHER, check, descriptor, false);
        code.visitInsn(Opcodes.IRETURN);
        code.visitLabel(end);
        code.visitLabel(handler);
        code.visitFrame(Opcodes.F_SAME1, 0, null, 1, new Object[] {"java/lang/Throwable"});
        code.visitInsn(Opcodes.POP);
        code.visitInsn(Opcodes.ICONST_1);
        code.visitFieldInsn(Opcodes.PUTSTATIC, RENDER_GLOBAL, off, "Z");
        code.visitInsn(Opcodes.ICONST_0);
        code.visitInsn(Opcodes.IRETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
    }

    // ---- sections with every block entity out of range ----

    /**
     * Sends every write of a block entity's position but the first (in the constructor) through a method that tells
     * TileList when it is a different one. Also makes sure that the distance and the range are what TileList expects.
     * TileList looks for the field added here, and leaves every list to the game when it is not there.
     */
    private static String reportMoves(ClassNode node) {
        MethodNode range = method(node, MAX_DISTANCE, "()D");
        AbstractInsnNode value = first(range);
        require(value instanceof LdcInsnNode && next(value).getOpcode() == Opcodes.DRETURN, "the range is not fixed");
        requireUsualDistance(method(node, DISTANCE, "(DDD)D"));
        int writes = 0;
        for (MethodNode method : node.methods) {
            if (method.name.equals("<init>")) {
                continue;
            }
            for (AbstractInsnNode insn : method.instructions.toArray()) {
                if (insn.getOpcode() == Opcodes.PUTFIELD && POSITION.equals(((FieldInsnNode)insn).name)) {
                    method.instructions.set(insn, new MethodInsnNode(Opcodes.INVOKESTATIC, TILE, MOVE,
                            "(L" + TILE + ";L" + BLOCK_POS + ";)V", false));
                    ++writes;
                }
            }
        }
        require(writes > 0, "the position is never set");

        // static void move(TileEntity tile, BlockPos to) {
        //     BlockPos from = tile.pos;
        //     tile.pos = to;
        //     if (listsOff || to != null && to.equals(from)) return;
        //     try { TileList.moved(); } catch (Throwable error) { listsOff = true; }   // a Graft without it
        // }
        node.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, LISTS_OFF, "Z", null, null);
        MethodVisitor code = node.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, MOVE,
                "(L" + TILE + ";L" + BLOCK_POS + ";)V", null, null);
        Label start = new Label();
        Label end = new Label();
        Label handler = new Label();
        Label same = new Label();
        code.visitCode();
        code.visitTryCatchBlock(start, end, handler, "java/lang/Throwable");
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitFieldInsn(Opcodes.GETFIELD, TILE, POSITION, "L" + BLOCK_POS + ";");
        code.visitVarInsn(Opcodes.ASTORE, 2);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitVarInsn(Opcodes.ALOAD, 1);
        code.visitFieldInsn(Opcodes.PUTFIELD, TILE, POSITION, "L" + BLOCK_POS + ";");
        code.visitFieldInsn(Opcodes.GETSTATIC, TILE, LISTS_OFF, "Z");
        code.visitJumpInsn(Opcodes.IFNE, same);
        code.visitVarInsn(Opcodes.ALOAD, 1);
        code.visitJumpInsn(Opcodes.IFNULL, start);
        code.visitVarInsn(Opcodes.ALOAD, 1);
        code.visitVarInsn(Opcodes.ALOAD, 2);
        code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, BLOCK_POS, "equals", "(Ljava/lang/Object;)Z", false);
        code.visitJumpInsn(Opcodes.IFNE, same);
        code.visitLabel(start);
        code.visitFrame(Opcodes.F_APPEND, 1, new Object[] {BLOCK_POS}, 0, null);
        code.visitMethodInsn(Opcodes.INVOKESTATIC, TILE_LIST, "moved", "()V", false);
        code.visitLabel(end);
        code.visitInsn(Opcodes.RETURN);
        code.visitLabel(handler);
        code.visitFrame(Opcodes.F_SAME1, 0, null, 1, new Object[] {"java/lang/Throwable"});
        code.visitInsn(Opcodes.POP);
        code.visitInsn(Opcodes.ICONST_1);
        code.visitFieldInsn(Opcodes.PUTSTATIC, TILE, LISTS_OFF, "Z");
        code.visitLabel(same);
        code.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        code.visitInsn(Opcodes.RETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
        return "block entities report a new position";
    }

    /** x, y, z each: (double)pos.get() + 0.5 - argument; then the sum of the squares. */
    private static void requireUsualDistance(MethodNode method) {
        AbstractInsnNode insn = null;
        int[] difference = new int[3];
        String[] axes = {POS_X, "func_177956_o", POS_Z};
        for (int axis = 0; axis < 3; ++axis) {
            insn = insn == null ? first(method) : next(insn);
            require(isLoad(insn, Opcodes.ALOAD, 0), "unexpected distance");
            insn = next(insn);
            require(insn.getOpcode() == Opcodes.GETFIELD && POSITION.equals(((FieldInsnNode)insn).name), "unexpected distance");
            insn = next(insn);
            require(isCall(insn, BLOCK_POS, axes[axis]) && next(insn).getOpcode() == Opcodes.I2D, "unexpected distance");
            insn = next(next(insn));
            require(insn instanceof LdcInsnNode && Double.valueOf(0.5).equals(((LdcInsnNode)insn).cst)
                    && next(insn).getOpcode() == Opcodes.DADD, "unexpected distance");
            insn = next(next(insn));
            require(isLoad(insn, Opcodes.DLOAD, 1 + 2 * axis) && next(insn).getOpcode() == Opcodes.DSUB, "unexpected distance");
            insn = next(next(insn));
            require(insn.getOpcode() == Opcodes.DSTORE, "unexpected distance");
            difference[axis] = ((VarInsnNode)insn).var;
        }
        for (int axis = 0; axis < 3; ++axis) {
            for (int i = 0; i < 2; ++i) {
                insn = next(insn);
                require(isLoad(insn, Opcodes.DLOAD, difference[axis]), "unexpected distance");
            }
            insn = next(insn);
            require(insn.getOpcode() == Opcodes.DMUL, "unexpected distance");
            if (axis > 0) {
                insn = next(insn);
                require(insn.getOpcode() == Opcodes.DADD, "unexpected distance");
            }
        }
        require(next(insn).getOpcode() == Opcodes.DRETURN, "unexpected distance");
    }

    /** CompiledChunk keeps its block entities in a TileList; in the usual ArrayList with a Graft that has none. */
    private static String makeTileLists(ClassNode node) {
        MethodNode init = method(node, "<init>", "()V");
        AbstractInsnNode make = only(init, "com/google/common/collect/Lists", "newArrayList");
        AbstractInsnNode field = next(make);
        require("()Ljava/util/ArrayList;".equals(((MethodInsnNode)make).desc) && field.getOpcode() == Opcodes.PUTFIELD
                && "field_178499_e".equals(((FieldInsnNode)field).name), "unexpected list of block entities");
        init.instructions.set(make, new MethodInsnNode(Opcodes.INVOKESTATIC, node.name, NEW_LIST, "()Ljava/util/ArrayList;", false));
        MethodVisitor code = node.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, NEW_LIST,
                "()Ljava/util/ArrayList;", null, null);
        Label start = new Label();
        Label end = new Label();
        Label handler = new Label();
        code.visitCode();
        code.visitTryCatchBlock(start, end, handler, "java/lang/Throwable");
        code.visitLabel(start);
        code.visitTypeInsn(Opcodes.NEW, TILE_LIST);
        code.visitInsn(Opcodes.DUP);
        code.visitMethodInsn(Opcodes.INVOKESPECIAL, TILE_LIST, "<init>", "()V", false);
        code.visitTypeInsn(Opcodes.CHECKCAST, "java/util/ArrayList");
        code.visitInsn(Opcodes.ARETURN);
        code.visitLabel(end);
        code.visitLabel(handler);
        code.visitFrame(Opcodes.F_SAME1, 0, null, 1, new Object[] {"java/lang/Throwable"});
        code.visitInsn(Opcodes.POP);
        code.visitMethodInsn(Opcodes.INVOKESTATIC, "com/google/common/collect/Lists", "newArrayList", "()Ljava/util/ArrayList;", false);
        code.visitInsn(Opcodes.ARETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
        return "block entities are kept in lists that know their place";
    }

    /** {@code static boolean allOutOfRange(List tiles)} with the position of the range check that is already there. */
    private static String addListCheck(ClassNode node) {
        MethodNode check = method(node, OUT_OF_RANGE, TILE_FLAG_DESC);
        MethodVisitor code = node.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, ALL_OUT,
                LIST_FLAG_DESC, null, null);
        code.visitCode();
        code.visitVarInsn(Opcodes.ALOAD, 0);
        int axes = 0;
        for (AbstractInsnNode insn = check.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() == Opcodes.GETFIELD) {
                code.visitFieldInsn(Opcodes.GETSTATIC, DISPATCHER, DISPATCHER_INSTANCE, "L" + DISPATCHER + ";");
                code.visitFieldInsn(Opcodes.GETFIELD, DISPATCHER, ((FieldInsnNode)insn).name, "D");
                ++axes;
            }
        }
        require(axes == 3, "unexpected range check");
        code.visitMethodInsn(Opcodes.INVOKESTATIC, TILE_LIST, "outOfRange", "(Ljava/util/List;DDD)Z", false);
        code.visitInsn(Opcodes.IRETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
        return "range check for a section's block entities available to the render loop";
    }

    /** Puts the check of the whole list before the loop over it: if (tiles.isEmpty() || allOutOfRange(tiles)) continue; */
    private static String skipLists(ClassNode node) {
        MethodNode render = renderEntities(node);
        AbstractInsnNode tile = previous(only(render, RENDER_GLOBAL, SKIP));
        AbstractInsnNode iterator = tile;
        while (iterator.getOpcode() != Opcodes.NOP && !isCall(iterator, "java/util/List", "iterator")) {
            iterator = previous(iterator);
        }
        AbstractInsnNode list = previous(iterator);
        AbstractInsnNode jump = previous(list);
        require(list.getOpcode() == Opcodes.ALOAD && jump.getOpcode() == Opcodes.IFNE
                && isCall(previous(jump), "java/util/List", "isEmpty")
                && isLoad(previous(previous(jump)), Opcodes.ALOAD, ((VarInsnNode)list).var), "unexpected block entity loop");
        InsnList skip = new InsnList();
        skip.add(new VarInsnNode(Opcodes.ALOAD, ((VarInsnNode)list).var));
        skip.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RENDER_GLOBAL, ALL_OUT, LIST_FLAG_DESC, false));
        skip.add(new JumpInsnNode(Opcodes.IFNE, ((JumpInsnNode)jump).label));
        render.instructions.insert(jump, skip);

        node.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, LISTS_OFF, "Z", null, null);
        MethodVisitor code = node.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, ALL_OUT,
                LIST_FLAG_DESC, null, null);
        guardedFlag(code, LISTS_OFF, ALL_OUT, LIST_FLAG_DESC);
        return "sections with every block entity out of range are skipped";
    }

    // ---- light of what is drawn ----

    private static final String TYPE_AND_POS = "(Lnet/minecraft/world/EnumSkyBlock;L" + BLOCK_POS + ";)I";

    /**
     * <pre>
     * int getCombinedLight(BlockPos pos, int min) {
     *     int light = graft$light(this, pos, min);   // LightLookup.combined, or -1 from the first error on
     *     if (light != -1) return light;
     *     ...
     * }
     * </pre>
     * Only when the three methods LightLookup stands in for are the ones it was written after.
     */
    private static String removeFromSets(ClassNode node) {
        MethodNode update = method(node, "func_72939_s", "()V"); // updateEntities
        List<AbstractInsnNode> calls = new ArrayList<AbstractInsnNode>();
        for (AbstractInsnNode insn = update.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (isCall(insn, "java/util/List", "removeAll")) {
                require(!isCall(previous(insn), "java/util/HashSet", "<init>"), "already there");
                calls.add(insn);
            }
        }
        require(!calls.isEmpty(), "no removals"); // three: entities, ticking and all block entities
        for (AbstractInsnNode call : calls) { // list, removed -> list, new HashSet(removed)
            InsnList set = new InsnList();
            set.add(new TypeInsnNode(Opcodes.NEW, "java/util/HashSet"));
            set.add(new InsnNode(Opcodes.DUP_X1));
            set.add(new InsnNode(Opcodes.SWAP));
            set.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/util/HashSet", "<init>", "(Ljava/util/Collection;)V", false));
            update.instructions.insertBefore(call, set);
        }
        return "unloaded (block) entities are looked up in a set (" + calls.size() + " lists)";
    }

    private static String lookUpLightOnce(ClassNode node) {
        MethodNode combined = method(node, "func_175626_b", "(L" + BLOCK_POS + ";I)I");
        requireCode(combined, 1662091200);
        requireCode(method(node, "func_175705_a", TYPE_AND_POS), 2037245010);
        requireCode(method(node, "func_175642_b", TYPE_AND_POS), -1668306089);
        String descriptor = "(L" + WORLD + ";L" + BLOCK_POS + ";I)I";
        LabelNode game = new LabelNode();
        InsnList ask = new InsnList();
        ask.add(new VarInsnNode(Opcodes.ALOAD, 0));
        ask.add(new VarInsnNode(Opcodes.ALOAD, 1));
        ask.add(new VarInsnNode(Opcodes.ILOAD, 2));
        ask.add(new MethodInsnNode(Opcodes.INVOKESTATIC, WORLD, LIGHT, descriptor, false));
        ask.add(new VarInsnNode(Opcodes.ISTORE, 3));
        ask.add(new VarInsnNode(Opcodes.ILOAD, 3));
        ask.add(new JumpInsnNode(Opcodes.IFLT, game));
        ask.add(new VarInsnNode(Opcodes.ILOAD, 3));
        ask.add(new InsnNode(Opcodes.IRETURN));
        ask.add(game);
        ask.add(new FrameNode(Opcodes.F_NEW, 3, new Object[] {WORLD, BLOCK_POS, Opcodes.INTEGER}, 0, new Object[0]));
        combined.instructions.insert(ask);

        int hidden = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC;
        node.visitField(hidden, LIGHT_OFF, "Z", null, null);
        MethodVisitor code = node.visitMethod(hidden, LIGHT, descriptor, null, null);
        Object[] locals = {WORLD, BLOCK_POS, Opcodes.INTEGER};
        Label start = new Label();
        Label end = new Label();
        Label failed = new Label();
        Label off = new Label();
        code.visitCode();
        code.visitTryCatchBlock(start, end, failed, "java/lang/Throwable");
        code.visitFieldInsn(Opcodes.GETSTATIC, WORLD, LIGHT_OFF, "Z");
        code.visitJumpInsn(Opcodes.IFNE, off);
        code.visitLabel(start);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitVarInsn(Opcodes.ALOAD, 1);
        code.visitVarInsn(Opcodes.ILOAD, 2);
        code.visitMethodInsn(Opcodes.INVOKESTATIC, "dev/graft/legacy/LightLookup", "combined", descriptor, false);
        code.visitInsn(Opcodes.IRETURN);
        code.visitLabel(end);
        code.visitLabel(failed);
        code.visitFrame(Opcodes.F_NEW, 3, locals, 1, new Object[] {"java/lang/Throwable"});
        code.visitInsn(Opcodes.POP);
        code.visitInsn(Opcodes.ICONST_1);
        code.visitFieldInsn(Opcodes.PUTSTATIC, WORLD, LIGHT_OFF, "Z");
        code.visitLabel(off);
        code.visitFrame(Opcodes.F_NEW, 3, locals, 0, new Object[0]);
        code.visitInsn(Opcodes.ICONST_M1);
        code.visitInsn(Opcodes.IRETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
        return "light is looked up once per question";
    }

    // ---- the walk over the visible chunk sections ----

    /**
     * Ends the walk past the loaded chunks. The rectangle is set where the walk starts from the camera's section;
     * the other start (camera above or below the world) begins everywhere at once and is left as it is, and so is
     * a walk that ignores what blocks the view, since only a walk that does not turn back stays the same.
     */
    private static String boundWalk(ClassNode node) {
        MethodNode setup = method(node, SETUP_TERRAIN, SETUP_TERRAIN_DESC);
        MethodNode offset = method(node, SECTION_OFFSET, SECTION_OFFSET_DESC);
        AbstractInsnNode neighbour = null;
        for (AbstractInsnNode insn = offset.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (isCall(insn, SECTION, "getRenderChunkNeighbour")) {
                require(neighbour == null, "unexpected step of the walk");
                neighbour = insn;
            }
        }
        require(neighbour != null && next(neighbour).getOpcode() == Opcodes.ASTORE
                && next(next(next(neighbour))).getOpcode() == Opcodes.IFNONNULL, "unexpected step of the walk");

        int steps = 0;
        int directions = -1;
        AbstractInsnNode start = null;
        for (AbstractInsnNode insn = setup.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (isCall(insn, RENDER_GLOBAL, SECTION_OFFSET)) {
                ++steps;
            }
            // many ? ChunkVisibility.getFacingsNotOpposite(info.setFacing) : EnumFacing.VALUES
            if (isCall(insn, "net/optifine/render/ChunkVisibility", "getFacingsNotOpposite")) {
                AbstractInsnNode jump = previous(previous(previous(insn)));
                require(directions < 0 && jump.getOpcode() == Opcodes.IFEQ
                        && previous(jump).getOpcode() == Opcodes.ILOAD, "unexpected directions of the walk");
                directions = ((VarInsnNode)previous(jump)).var;
            }
            // start.setFrameIndex(frame); queue.add(info);   with nothing between them but the two loads
            if (isCall(insn, SECTION, SET_FRAME) && next(insn).getOpcode() == Opcodes.POP) {
                AbstractInsnNode queue = next(next(insn));
                AbstractInsnNode info = next(queue);
                AbstractInsnNode section = previous(previous(insn));
                if (queue.getOpcode() == Opcodes.ALOAD && info.getOpcode() == Opcodes.ALOAD
                        && isCall(next(info), "java/util/Deque", "add")) {
                    require(start == null && section.getOpcode() == Opcodes.ALOAD, "unexpected start of the walk");
                    start = section;
                }
            }
        }
        for (MethodNode method : node.methods) {
            if (method != setup) {
                for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                    require(!isCall(insn, RENDER_GLOBAL, SECTION_OFFSET), "another user of the walk's step");
                }
            }
        }
        require(steps == 1 && directions >= 0 && start != null, "unexpected walk");

        InsnList bound = new InsnList();
        bound.add(new VarInsnNode(Opcodes.ALOAD, 0));
        bound.add(new VarInsnNode(Opcodes.ALOAD, ((VarInsnNode)start).var));
        bound.add(new VarInsnNode(Opcodes.ILOAD, directions));
        bound.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RENDER_GLOBAL, START_WALK, START_WALK_DESC, false));
        setup.instructions.insertBefore(start, bound);
        InsnList unbound = new InsnList();
        unbound.add(new InsnNode(Opcodes.ICONST_0));
        unbound.add(new FieldInsnNode(Opcodes.PUTSTATIC, RENDER_GLOBAL, BOUNDED, "Z"));
        setup.instructions.insert(unbound);
        offset.instructions.insert(neighbour, new MethodInsnNode(Opcodes.INVOKESTATIC, RENDER_GLOBAL, INSIDE,
                INSIDE_DESC, false));

        int hidden = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC;
        node.visitField(hidden, BOUNDED, "Z", null, null);
        for (String name : BOUNDS) {
            node.visitField(hidden, name, "I", null, null);
        }
        addInside(node.visitMethod(hidden, INSIDE, INSIDE_DESC, null, null));
        addStartWalk(node.visitMethod(hidden, START_WALK, START_WALK_DESC, null, null));
        return "the walk ends past the loaded chunks";
    }

    /**
     * <pre>
     * static RenderChunk inside(RenderChunk section) {
     *     if (!bounded || section == null) return section;
     *     int x = section.getPosition().getX(), z = section.getPosition().getZ();
     *     return x < minX || x > maxX || z < minZ || z > maxZ ? null : section;
     * }
     * </pre>
     */
    private static void addInside(MethodVisitor code) {
        Label same = new Label();
        Label outside = new Label();
        code.visitCode();
        code.visitFieldInsn(Opcodes.GETSTATIC, RENDER_GLOBAL, BOUNDED, "Z");
        code.visitJumpInsn(Opcodes.IFEQ, same);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitJumpInsn(Opcodes.IFNULL, same);
        for (int axis = 0; axis < 2; ++axis) {
            code.visitVarInsn(Opcodes.ALOAD, 0);
            code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, SECTION, SECTION_POSITION, "()L" + BLOCK_POS + ";", false);
            code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, BLOCK_POS, axis == 0 ? POS_X : POS_Z, "()I", false);
            code.visitVarInsn(Opcodes.ISTORE, 1);
            code.visitVarInsn(Opcodes.ILOAD, 1);
            code.visitFieldInsn(Opcodes.GETSTATIC, RENDER_GLOBAL, BOUNDS[axis * 2], "I");
            code.visitJumpInsn(Opcodes.IF_ICMPLT, outside);
            code.visitVarInsn(Opcodes.ILOAD, 1);
            code.visitFieldInsn(Opcodes.GETSTATIC, RENDER_GLOBAL, BOUNDS[axis * 2 + 1], "I");
            code.visitJumpInsn(Opcodes.IF_ICMPGT, outside);
        }
        code.visitLabel(same);
        code.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitInsn(Opcodes.ARETURN);
        code.visitLabel(outside);
        code.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        code.visitInsn(Opcodes.ACONST_NULL);
        code.visitInsn(Opcodes.ARETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
    }

    /**
     * <pre>
     * static void startWalk(RenderGlobal global, RenderChunk start, boolean many) {
     *     if (!many) return;
     *     Object provider = global.theWorld.getChunkProvider();
     *     if (!(provider instanceof ChunkProviderClient)) return;
     *     List chunks = ((ChunkProviderClient)provider).chunkListing;
     *     // the rectangle around the chunks, two chunks wider on each side, in blocks
     *     bounded = true;
     *     bounded = inside(start) != null;
     * }
     * </pre>
     */
    private static void addStartWalk(MethodVisitor code) {
        Label provided = new Label();
        Label loop = new Label();
        Label done = new Label();
        Label end = new Label();
        Label out = new Label();
        code.visitCode();
        code.visitVarInsn(Opcodes.ILOAD, 2);
        code.visitJumpInsn(Opcodes.IFEQ, end);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitFieldInsn(Opcodes.GETFIELD, RENDER_GLOBAL, "field_72769_h", "L" + WORLD_CLIENT + ";");
        code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, WORLD_CLIENT, "func_72863_F",
                "()Lnet/minecraft/world/chunk/IChunkProvider;", false);
        code.visitVarInsn(Opcodes.ASTORE, 3);
        code.visitVarInsn(Opcodes.ALOAD, 3);
        code.visitTypeInsn(Opcodes.INSTANCEOF, CLIENT_CHUNKS);
        code.visitJumpInsn(Opcodes.IFNE, provided);
        code.visitLabel(end);
        code.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        code.visitInsn(Opcodes.RETURN);
        code.visitLabel(provided);
        code.visitFrame(Opcodes.F_APPEND, 1, new Object[] {"net/minecraft/world/chunk/IChunkProvider"}, 0, null);
        code.visitVarInsn(Opcodes.ALOAD, 3);
        code.visitTypeInsn(Opcodes.CHECKCAST, CLIENT_CHUNKS);
        code.visitFieldInsn(Opcodes.GETFIELD, CLIENT_CHUNKS, "field_73237_c", "Ljava/util/List;");
        code.visitVarInsn(Opcodes.ASTORE, 4);
        code.visitVarInsn(Opcodes.ALOAD, 4);
        code.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/List", "size", "()I", true);
        code.visitVarInsn(Opcodes.ISTORE, 5);
        // 6 to 9: smallest and largest chunk x, smallest and largest chunk z
        for (int i = 0; i < 4; ++i) {
            code.visitLdcInsn(Integer.valueOf(i % 2 == 0 ? NO_CHUNK : -NO_CHUNK));
            code.visitVarInsn(Opcodes.ISTORE, 6 + i);
        }
        code.visitLabel(loop);
        code.visitFrame(Opcodes.F_FULL, 10, new Object[] {RENDER_GLOBAL, SECTION, Opcodes.INTEGER,
                "net/minecraft/world/chunk/IChunkProvider", "java/util/List", Opcodes.INTEGER, Opcodes.INTEGER,
                Opcodes.INTEGER, Opcodes.INTEGER, Opcodes.INTEGER}, 0, new Object[0]);
        code.visitIincInsn(5, -1);
        code.visitVarInsn(Opcodes.ILOAD, 5);
        code.visitJumpInsn(Opcodes.IFLT, done);
        code.visitVarInsn(Opcodes.ALOAD, 4);
        code.visitVarInsn(Opcodes.ILOAD, 5);
        code.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/List", "get", "(I)Ljava/lang/Object;", true);
        code.visitTypeInsn(Opcodes.CHECKCAST, CHUNK);
        code.visitVarInsn(Opcodes.ASTORE, 10);
        for (int i = 0; i < 4; ++i) {
            code.visitVarInsn(Opcodes.ILOAD, 6 + i);
            code.visitVarInsn(Opcodes.ALOAD, 10);
            code.visitFieldInsn(Opcodes.GETFIELD, CHUNK, i < 2 ? "field_76635_g" : "field_76647_h", "I");
            code.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Math", i % 2 == 0 ? "min" : "max", "(II)I", false);
            code.visitVarInsn(Opcodes.ISTORE, 6 + i);
        }
        code.visitJumpInsn(Opcodes.GOTO, loop);
        code.visitLabel(done);
        code.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        for (int i = 0; i < 4; ++i) {
            code.visitVarInsn(Opcodes.ILOAD, 6 + i);
            code.visitInsn(Opcodes.ICONST_2);
            code.visitInsn(i % 2 == 0 ? Opcodes.ISUB : Opcodes.IADD);
            code.visitIntInsn(Opcodes.BIPUSH, 16);
            code.visitInsn(Opcodes.IMUL);
            code.visitFieldInsn(Opcodes.PUTSTATIC, RENDER_GLOBAL, BOUNDS[i], "I");
        }
        code.visitInsn(Opcodes.ICONST_1);
        code.visitFieldInsn(Opcodes.PUTSTATIC, RENDER_GLOBAL, BOUNDED, "Z");
        code.visitVarInsn(Opcodes.ALOAD, 1);
        code.visitMethodInsn(Opcodes.INVOKESTATIC, RENDER_GLOBAL, INSIDE, INSIDE_DESC, false);
        code.visitJumpInsn(Opcodes.IFNONNULL, out);
        code.visitInsn(Opcodes.ICONST_0);
        code.visitFieldInsn(Opcodes.PUTSTATIC, RENDER_GLOBAL, BOUNDED, "Z");
        code.visitLabel(out);
        code.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        code.visitInsn(Opcodes.RETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
    }

    // ---- Forge methods called directly ----

    /** The Forge methods the render loops ask for through OptiFine's reflection. */
    private enum ForgeMethod {
        TILE_IN_PASS("ForgeTileEntity_shouldRenderInPass", TILE, "shouldRenderInPass", "(I)Z", "callBoolean", "Z"),
        ENTITY_IN_PASS("ForgeEntity_shouldRenderInPass", ENTITY, "shouldRenderInPass", "(I)Z", "callBoolean", "Z"),
        TILE_BOX("ForgeTileEntity_getRenderBoundingBox", TILE, "getRenderBoundingBox", "()L" + BOX + ";",
                "call", "Ljava/lang/Object;"),
        TILE_FAST("ForgeTileEntity_hasFastRenderer", TILE, "hasFastRenderer", "()Z", "callBoolean", "Z");

        final String field;
        final String owner;
        final String name;
        final String descriptor;
        final String reflectorCall;
        final String reflectorResult;

        ForgeMethod(String field, String owner, String name, String descriptor, String reflectorCall,
                    String reflectorResult) {
            this.field = field;
            this.owner = owner;
            this.name = name;
            this.descriptor = descriptor;
            this.reflectorCall = reflectorCall;
            this.reflectorResult = reflectorResult;
        }

        boolean takesPass() {
            return this.descriptor.startsWith("(I)");
        }

        String result() {
            return this.descriptor.substring(this.descriptor.indexOf(')') + 1);
        }

        String helper() {
            return "graft$" + this.field;
        }

        String helperDescriptor() {
            return "(Ljava/lang/Object;" + this.descriptor.substring(1);
        }
    }

    /** {@code Reflector.callX(target, Reflector.field, new Object[] {...})} from the field read on, target excluded. */
    private static final class ReflectiveCall {
        final AbstractInsnNode first;
        final AbstractInsnNode last;
        final String field;
        /** Local variable of the single int argument, or -1 when there is no argument. */
        final int argument;

        private ReflectiveCall(AbstractInsnNode first, AbstractInsnNode last, int argument) {
            this.first = first;
            this.last = last;
            this.field = ((FieldInsnNode)first).name;
            this.argument = argument;
        }

        /** The call that ends with this instruction, or null when its arguments are put together some other way. */
        static ReflectiveCall endingAt(AbstractInsnNode last) {
            if (!(last instanceof MethodInsnNode) || last.getOpcode() != Opcodes.INVOKESTATIC
                    || !REFLECTOR.equals(((MethodInsnNode)last).owner)
                    || !((MethodInsnNode)last).desc.startsWith(CALL_ARGS)) {
                return null;
            }
            AbstractInsnNode insn = previous(last);
            int argument = -1;
            if (insn.getOpcode() == Opcodes.AASTORE) {
                AbstractInsnNode box = previous(insn);
                AbstractInsnNode value = previous(box);
                AbstractInsnNode index = previous(value);
                AbstractInsnNode dup = previous(index);
                if (!isCall(box, "java/lang/Integer", "valueOf") || value.getOpcode() != Opcodes.ILOAD
                        || index.getOpcode() != Opcodes.ICONST_0 || dup.getOpcode() != Opcodes.DUP) {
                    return null;
                }
                argument = ((VarInsnNode)value).var;
                insn = previous(dup);
            }
            AbstractInsnNode size = previous(insn);
            if (!isType(insn, Opcodes.ANEWARRAY, "java/lang/Object")
                    || size.getOpcode() != (argument < 0 ? Opcodes.ICONST_0 : Opcodes.ICONST_1)) {
                return null;
            }
            AbstractInsnNode field = previous(size);
            return field.getOpcode() == Opcodes.GETSTATIC && REFLECTOR.equals(((FieldInsnNode)field).owner)
                    ? new ReflectiveCall(field, last, argument) : null;
        }
    }

    private static String directForge(ClassNode node) {
        int replaced = 0;
        Set<ForgeMethod> used = new HashSet<ForgeMethod>();
        for (MethodNode method : node.methods) {
            AbstractInsnNode insn = method.instructions.getFirst();
            while (insn != null) {
                AbstractInsnNode following = insn.getNext();
                ReflectiveCall call = insn.getOpcode() == Opcodes.INVOKESTATIC ? ReflectiveCall.endingAt(insn) : null;
                ForgeMethod target = call == null ? null : forgeMethod(call, (MethodInsnNode)insn);
                if (target != null) {
                    InsnList direct = new InsnList();
                    if (target.takesPass()) {
                        direct.add(new VarInsnNode(Opcodes.ILOAD, call.argument));
                    }
                    direct.add(new MethodInsnNode(Opcodes.INVOKESTATIC, node.name, target.helper(),
                            target.helperDescriptor(), false));
                    method.instructions.insert(call.last, direct);
                    remove(method.instructions, call.first, call.last);
                    used.add(target);
                    ++replaced;
                }
                insn = following;
            }
        }
        require(replaced > 0, "no reflective Forge calls");
        for (ForgeMethod target : ForgeMethod.values()) {
            if (used.contains(target)) {
                addDirectCall(node, target);
            }
        }
        return replaced + " reflective Forge calls made direct";
    }

    private static ForgeMethod forgeMethod(ReflectiveCall call, MethodInsnNode insn) {
        for (ForgeMethod candidate : ForgeMethod.values()) {
            if (candidate.field.equals(call.field) && candidate.reflectorCall.equals(insn.name)
                    && insn.desc.equals(CALL_ARGS + candidate.reflectorResult)
                    && candidate.takesPass() == call.argument >= 0) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * <pre>
     * static R helper(Object target, ...) {
     *     try { return ((Target)target).method(...); }
     *     catch (Throwable error) { return (R)Reflector.callX(target, Reflector.field, ...); }
     * }
     * </pre>
     * OptiFine swallows and logs what these methods throw, so the reflective call gets the last word.
     */
    private static void addDirectCall(ClassNode node, ForgeMethod target) {
        MethodVisitor code = node.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
                target.helper(), target.helperDescriptor(), null, null);
        int returns = "Z".equals(target.result()) ? Opcodes.IRETURN : Opcodes.ARETURN;
        Label start = new Label();
        Label end = new Label();
        Label handler = new Label();
        code.visitCode();
        code.visitTryCatchBlock(start, end, handler, "java/lang/Throwable");
        code.visitLabel(start);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitTypeInsn(Opcodes.CHECKCAST, target.owner);
        if (target.takesPass()) {
            code.visitVarInsn(Opcodes.ILOAD, 1);
        }
        code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, target.owner, target.name, target.descriptor, false);
        code.visitInsn(returns);
        code.visitLabel(end);
        code.visitLabel(handler);
        code.visitFrame(Opcodes.F_SAME1, 0, null, 1, new Object[] {"java/lang/Throwable"});
        code.visitInsn(Opcodes.POP);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitFieldInsn(Opcodes.GETSTATIC, REFLECTOR, target.field, REFLECTOR_METHOD);
        code.visitInsn(target.takesPass() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
        code.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        if (target.takesPass()) {
            code.visitInsn(Opcodes.DUP);
            code.visitInsn(Opcodes.ICONST_0);
            code.visitVarInsn(Opcodes.ILOAD, 1);
            code.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
            code.visitInsn(Opcodes.AASTORE);
        }
        code.visitMethodInsn(Opcodes.INVOKESTATIC, REFLECTOR, target.reflectorCall,
                CALL_ARGS + target.reflectorResult, false);
        if (returns == Opcodes.ARETURN) {
            code.visitTypeInsn(Opcodes.CHECKCAST, BOX);
        }
        code.visitInsn(returns);
        code.visitMaxs(0, 0);
        code.visitEnd();
    }

    // ---- armour texture path ----

    /**
     * Sends the two {@code String.format} calls that make up an armour texture path to a method that knows both
     * templates and leaves every other one to {@code String.format}.
     */
    private static String armorPath(ClassNode node) {
        int replaced = 0;
        for (MethodNode method : node.methods) {
            Set<String> templates = new HashSet<String>();
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof LdcInsnNode && ((LdcInsnNode)insn).cst instanceof String) {
                    templates.add((String)((LdcInsnNode)insn).cst);
                }
            }
            if (!templates.contains(ARMOR_TEMPLATE) || !templates.contains(ARMOR_SUFFIX)) {
                continue;
            }
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (isCall(insn, "java/lang/String", "format") && FORMAT_DESC.equals(((MethodInsnNode)insn).desc)) {
                    ((MethodInsnNode)insn).owner = node.name;
                    ((MethodInsnNode)insn).name = ARMOR_FORMAT;
                    ++replaced;
                }
            }
        }
        require(replaced > 0, "no armour texture path");

        MethodVisitor code = node.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
                ARMOR_FORMAT, FORMAT_DESC, null, null);
        Label suffix = new Label();
        Label other = new Label();
        code.visitCode();
        // String constants are interned, so the templates can be told apart by reference.
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitLdcInsn(ARMOR_TEMPLATE);
        code.visitJumpInsn(Opcodes.IF_ACMPNE, suffix);
        newBuilder(code);
        appendArgument(code, 0);
        appendText(code, ":textures/models/armor/");
        appendArgument(code, 1);
        appendText(code, "_layer_");
        appendArgument(code, 2);
        appendArgument(code, 3);
        appendText(code, ".png");
        finishBuilder(code);
        code.visitLabel(suffix);
        code.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitLdcInsn(ARMOR_SUFFIX);
        code.visitJumpInsn(Opcodes.IF_ACMPNE, other);
        newBuilder(code);
        appendText(code, "_");
        appendArgument(code, 0);
        finishBuilder(code);
        code.visitLabel(other);
        code.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitVarInsn(Opcodes.ALOAD, 1);
        code.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/String", "format", FORMAT_DESC, false);
        code.visitInsn(Opcodes.ARETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
        return replaced + " String.format calls replaced";
    }

    private static void newBuilder(MethodVisitor code) {
        code.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        code.visitInsn(Opcodes.DUP);
        code.visitIntInsn(Opcodes.BIPUSH, 80);
        code.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "(I)V", false);
    }

    private static void appendArgument(MethodVisitor code, int index) {
        code.visitVarInsn(Opcodes.ALOAD, 1);
        code.visitIntInsn(Opcodes.BIPUSH, index);
        code.visitInsn(Opcodes.AALOAD);
        code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
                "(Ljava/lang/Object;)Ljava/lang/StringBuilder;", false);
    }

    private static void appendText(MethodVisitor code, String text) {
        code.visitLdcInsn(text);
        code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
    }

    private static void finishBuilder(MethodVisitor code) {
        code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false);
        code.visitInsn(Opcodes.ARETURN);
    }

    // ---- living entities ----

    /**
     * <pre>
     * private float graft$light(EntityLivingBase entity, float partialTicks) {
     *     if (this.graft$lightUse == 0)
     *         try { this.graft$lightUse = Living.usesLight(this.getClass(), RendererLivingEntity.class, ...) ? 1 : 2; }
     *         catch (Throwable error) { this.graft$lightUse = 1; }   // a Graft without it
     *     return this.graft$lightUse == 1 ? entity.getBrightness(partialTicks) : 0.0F;
     * }
     * </pre>
     * The light goes nowhere but into getColorMultiplier, which here returns 0 whatever it is given.
     */
    private static String layerLight(ClassNode node) {
        MethodNode color = method(node, OVERLAY_COLOR, "(L" + LIVING + ";FF)I");
        AbstractInsnNode zero = first(color);
        require(zero.getOpcode() == Opcodes.ICONST_0 && next(zero).getOpcode() == Opcodes.IRETURN,
                "unexpected overlay colour");
        MethodNode overlay = method(node, "func_177092_a", "(L" + LIVING + ";FZ)Z");
        AbstractInsnNode light = only(overlay, LIVING, BRIGHTNESS);
        AbstractInsnNode ticks = previous(light);
        AbstractInsnNode entity = previous(ticks);
        AbstractInsnNode store = next(light);
        require(isLoad(ticks, Opcodes.FLOAD, 2) && isLoad(entity, Opcodes.ALOAD, 1)
                && store.getOpcode() == Opcodes.FSTORE, "unexpected light lookup");
        int slot = ((VarInsnNode)store).var;
        AbstractInsnNode use = null;
        for (AbstractInsnNode insn = next(store); insn.getOpcode() != Opcodes.NOP; insn = next(insn)) {
            if (insn instanceof VarInsnNode && insn.getOpcode() == Opcodes.FLOAD && ((VarInsnNode)insn).var == slot) {
                require(use == null, "light used more than once");
                use = insn;
            }
        }
        require(use != null && isLoad(previous(use), Opcodes.ALOAD, 1) && isLoad(next(use), Opcodes.FLOAD, 2)
                && isCall(next(next(use)), node.name, OVERLAY_COLOR), "light used for something else");
        overlay.instructions.insertBefore(entity, new VarInsnNode(Opcodes.ALOAD, 0));
        overlay.instructions.set(light, new MethodInsnNode(Opcodes.INVOKESPECIAL, node.name, LIGHT,
                "(L" + LIVING + ";F)F", false));

        node.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC, LIGHT_USE, "I", null, null);
        MethodVisitor code = node.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC, LIGHT,
                "(L" + LIVING + ";F)F", null, null);
        Label known = new Label();
        Label used = new Label();
        Label unused = new Label();
        Label start = new Label();
        Label end = new Label();
        Label failed = new Label();
        code.visitCode();
        code.visitTryCatchBlock(start, end, failed, "java/lang/Throwable");
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitFieldInsn(Opcodes.GETFIELD, node.name, LIGHT_USE, "I");
        code.visitJumpInsn(Opcodes.IFNE, known);
        code.visitLabel(start);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitInsn(Opcodes.ICONST_2);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Object", "getClass", "()Ljava/lang/Class;", false);
        code.visitLdcInsn(Type.getObjectType(node.name));
        code.visitLdcInsn(OVERLAY_COLOR);
        code.visitMethodInsn(Opcodes.INVOKESTATIC, LIVING_HELP, "usesLight",
                "(Ljava/lang/Class;Ljava/lang/Class;Ljava/lang/String;)Z", false);
        code.visitInsn(Opcodes.ISUB);
        code.visitFieldInsn(Opcodes.PUTFIELD, node.name, LIGHT_USE, "I");
        code.visitLabel(end);
        code.visitJumpInsn(Opcodes.GOTO, known);
        code.visitLabel(failed);
        code.visitFrame(Opcodes.F_SAME1, 0, null, 1, new Object[] {"java/lang/Throwable"});
        code.visitInsn(Opcodes.POP);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitInsn(Opcodes.ICONST_1);
        code.visitFieldInsn(Opcodes.PUTFIELD, node.name, LIGHT_USE, "I");
        code.visitLabel(known);
        code.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitFieldInsn(Opcodes.GETFIELD, node.name, LIGHT_USE, "I");
        code.visitInsn(Opcodes.ICONST_1);
        code.visitJumpInsn(Opcodes.IF_ICMPNE, unused);
        code.visitVarInsn(Opcodes.ALOAD, 1);
        code.visitVarInsn(Opcodes.FLOAD, 2);
        code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, LIVING, BRIGHTNESS, "(F)F", false);
        code.visitInsn(Opcodes.FRETURN);
        code.visitLabel(unused);
        code.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        code.visitInsn(Opcodes.FCONST_0);
        code.visitInsn(Opcodes.FRETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
        return "light only for renderers that use it" + (heldItemFirst(node) ? ", mod only for the held item" : "");
    }

    /**
     * Lunar's hook gets one of its mods and then does nothing with it unless the layer is the held item. Asks for the
     * layer first, with the hook's own way out for all others. Leaves a hook that looks different as it is.
     */
    private static boolean heldItemFirst(ClassNode node) {
        MethodNode hook = null;
        for (MethodNode method : node.methods) {
            if (method.name.endsWith("$lunar$colorHeldItem") && method.desc.equals("(ZL" + LAYER + ";L" + LIVING + ";)Z")
                    && (method.access & Opcodes.ACC_STATIC) == 0) {
                if (hook != null) {
                    return false;
                }
                hook = method;
            }
        }
        if (hook == null) {
            return false;
        }
        AbstractInsnNode insn = first(hook);
        if (!(insn instanceof LdcInsnNode) || next(insn).getOpcode() != Opcodes.INVOKESTATIC) {
            return false;
        }
        String mod = ((LdcInsnNode)insn).cst instanceof Type ? ((Type)((LdcInsnNode)insn).cst).getInternalName() : null;
        insn = next(next(insn));
        if (!isType(insn, Opcodes.CHECKCAST, mod) || next(insn).getOpcode() != Opcodes.ASTORE) {
            return false;
        }
        insn = next(next(insn));
        AbstractInsnNode test = next(insn);
        AbstractInsnNode jump = next(test);
        if (!isLoad(insn, Opcodes.ALOAD, 2) || !isType(test, Opcodes.INSTANCEOF, HELD_ITEM_LAYER)
                || jump.getOpcode() != Opcodes.IFEQ) {
            return false;
        }
        AbstractInsnNode self = next(((JumpInsnNode)jump).label);
        AbstractInsnNode off = next(self);
        AbstractInsnNode field = next(off);
        AbstractInsnNode result = next(field);
        if (!isLoad(self, Opcodes.ALOAD, 0) || off.getOpcode() != Opcodes.ICONST_0
                || field.getOpcode() != Opcodes.PUTFIELD || !node.name.equals(((FieldInsnNode)field).owner)
                || !isLoad(result, Opcodes.ILOAD, 1) || next(result).getOpcode() != Opcodes.IRETURN) {
            return false;
        }
        LabelNode held = new LabelNode();
        InsnList first = new InsnList();
        first.add(new VarInsnNode(Opcodes.ALOAD, 2));
        first.add(new TypeInsnNode(Opcodes.INSTANCEOF, HELD_ITEM_LAYER));
        first.add(new JumpInsnNode(Opcodes.IFNE, held));
        first.add(new VarInsnNode(Opcodes.ALOAD, 0));
        first.add(new InsnNode(Opcodes.ICONST_0));
        first.add(new FieldInsnNode(Opcodes.PUTFIELD, node.name, ((FieldInsnNode)field).name, "Z"));
        first.add(new VarInsnNode(Opcodes.ILOAD, 1));
        first.add(new InsnNode(Opcodes.IRETURN));
        first.add(held);
        first.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
        hook.instructions.insert(first);
        return true;
    }

    /**
     * <pre>
     * static boolean graft$contains(Component text, String[] names) {
     *     int known;
     *     try { known = Living.contains(text, names); }
     *     catch (Throwable error) { return [Lunar's method](text, names); }   // a Graft without it
     *     if (known >= 0) return known != 0;
     *     boolean contains = [Lunar's method](text, names);
     *     Living.keep(text, names, contains);
     *     return contains;
     * }
     * </pre>
     */
    private static String tagText(ClassNode node) {
        MethodInsnNode call = null;
        for (MethodNode method : node.methods) {
            if (!method.name.endsWith("$lunar$renderName") || !method.desc.startsWith("(L" + LIVING + ";DDD")) {
                continue;
            }
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn.getOpcode() == Opcodes.INVOKESTATIC && ((MethodInsnNode)insn).desc.equals(CONTAINS_DESC)) {
                    require(call == null && ((MethodInsnNode)insn).name.equals("doesComponentContain"),
                            "unexpected test of the name");
                    call = (MethodInsnNode)insn;
                }
            }
        }
        require(call != null, "no test of the name");
        String owner = call.owner;
        String name = call.name;
        boolean inInterface = call.itf;
        call.owner = node.name;
        call.name = CONTAINS;
        call.itf = false;

        MethodVisitor code = node.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
                CONTAINS, CONTAINS_DESC, null, null);
        Label ask = new Label();
        Label start = new Label();
        Label end = new Label();
        Label failed = new Label();
        code.visitCode();
        code.visitTryCatchBlock(start, end, failed, "java/lang/Throwable");
        code.visitLabel(start);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitVarInsn(Opcodes.ALOAD, 1);
        code.visitMethodInsn(Opcodes.INVOKESTATIC, LIVING_HELP, "contains",
                "(Ljava/lang/Object;[Ljava/lang/String;)I", false);
        code.visitLabel(end);
        code.visitVarInsn(Opcodes.ISTORE, 2);
        code.visitVarInsn(Opcodes.ILOAD, 2);
        code.visitJumpInsn(Opcodes.IFLT, ask);
        code.visitVarInsn(Opcodes.ILOAD, 2);
        code.visitInsn(Opcodes.IRETURN);
        code.visitLabel(ask);
        code.visitFrame(Opcodes.F_APPEND, 1, new Object[] {Opcodes.INTEGER}, 0, null);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitVarInsn(Opcodes.ALOAD, 1);
        code.visitMethodInsn(Opcodes.INVOKESTATIC, owner, name, CONTAINS_DESC, inInterface);
        code.visitVarInsn(Opcodes.ISTORE, 2);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitVarInsn(Opcodes.ALOAD, 1);
        code.visitVarInsn(Opcodes.ILOAD, 2);
        code.visitMethodInsn(Opcodes.INVOKESTATIC, LIVING_HELP, "keep",
                "(Ljava/lang/Object;[Ljava/lang/String;Z)V", false);
        code.visitVarInsn(Opcodes.ILOAD, 2);
        code.visitInsn(Opcodes.IRETURN);
        code.visitLabel(failed);
        code.visitFrame(Opcodes.F_FULL, 2, new Object[] {CONTAINS_DESC.substring(2, CONTAINS_DESC.indexOf(';')), "[Ljava/lang/String;"},
                1, new Object[] {"java/lang/Throwable"});
        code.visitInsn(Opcodes.POP);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitVarInsn(Opcodes.ALOAD, 1);
        code.visitMethodInsn(Opcodes.INVOKESTATIC, owner, name, CONTAINS_DESC, inInterface);
        code.visitInsn(Opcodes.IRETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
        return "answer kept per text";
    }

    /** Drops lock.readLock().lock() and .unlock() around the one lookup in the table of entries. */
    private static String readWithoutLock(ClassNode node) {
        MethodNode read = method(node, "func_75691_i", "(I)L" + WATCHER + "$WatchableObject;");
        String locks = "java/util/concurrent/locks/";
        for (String step : new String[] {"lock", "unlock"}) {
            AbstractInsnNode last = only(read, locks + "Lock", step);
            AbstractInsnNode side = previous(last);
            AbstractInsnNode field = previous(side);
            AbstractInsnNode self = previous(field);
            require(isCall(side, locks + "ReadWriteLock", "readLock") && field.getOpcode() == Opcodes.GETFIELD
                    && isLoad(self, Opcodes.ALOAD, 0), "unexpected " + step);
            remove(read.instructions, self, last);
        }
        for (AbstractInsnNode insn = read.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            require(!(insn instanceof MethodInsnNode) || !((MethodInsnNode)insn).owner.startsWith(locks), "another lock");
        }
        return "reads take no lock";
    }

    // ---- models drawn outside the world ----

    private static AbstractInsnNode only(MethodNode method, String owner, String name) {
        AbstractInsnNode found = null;
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (isCall(insn, owner, name)) {
                require(found == null, name + " more than once");
                found = insn;
            }
        }
        require(found != null, "no " + name);
        return found;
    }

    private static int variable(AbstractInsnNode insn) {
        require(insn != null && insn.getOpcode() == Opcodes.ALOAD, "unexpected code");
        return ((VarInsnNode)insn).var;
    }

    /**
     * <pre>
     *     for (BakedQuad face : faces) { buffer.begin(...); ...; tessellator.draw(); }
     * </pre>
     * becomes
     * <pre>
     *     if (faces.isEmpty()) return;
     *     buffer.begin(...); for (BakedQuad face : faces) { ... } tessellator.draw();
     * </pre>
     * Nothing in between touches the GL state, and the faces stay in their order.
     */
    private static String batchModel(ClassNode node) {
        MethodNode method = method(node, "func_178264_a", "(FFFFLjava/util/List;)V");
        InsnList code = method.instructions;
        AbstractInsnNode begin = only(method, WORLD_RENDERER, "func_181668_a");
        AbstractInsnNode draw = only(method, TESSELLATOR, "func_78381_a");
        AbstractInsnNode iterator = only(method, "java/util/List", "iterator");
        AbstractInsnNode more = only(method, "java/util/Iterator", "hasNext");
        AbstractInsnNode format = previous(begin);
        AbstractInsnNode quads = previous(format);
        AbstractInsnNode buffer = previous(quads);
        require(format.getOpcode() == Opcodes.GETSTATIC && quads instanceof IntInsnNode && ((IntInsnNode)quads).operand == 7,
                "unexpected begin");
        AbstractInsnNode tessellator = previous(draw);
        AbstractInsnNode list = previous(iterator);
        variable(buffer);
        variable(tessellator);
        require(variable(list) == 5, "unexpected faces");
        require(next(more).getOpcode() == Opcodes.IFEQ, "unexpected loop");
        AbstractInsnNode exit = ((JumpInsnNode)next(more)).label;
        AbstractInsnNode end = next(exit);
        require(end.getOpcode() == Opcodes.RETURN && next(draw).getOpcode() == Opcodes.GOTO, "unexpected end of the loop");
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            require(insn == end || insn.getOpcode() != Opcodes.RETURN, "another way out");
        }

        for (AbstractInsnNode insn : new AbstractInsnNode[] {buffer, quads, format, begin}) {
            code.remove(insn);
            code.insertBefore(list, insn);
        }
        for (AbstractInsnNode insn : new AbstractInsnNode[] {tessellator, draw}) {
            code.remove(insn);
            code.insertBefore(end, insn);
        }
        LabelNode some = new LabelNode();
        InsnList empty = new InsnList();
        empty.add(new VarInsnNode(Opcodes.ALOAD, 5));
        empty.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/List", "isEmpty", "()Z", true));
        empty.add(new JumpInsnNode(Opcodes.IFEQ, some));
        empty.add(new InsnNode(Opcodes.RETURN));
        empty.add(some);
        empty.add(new FrameNode(Opcodes.F_NEW, 6, new Object[] {node.name, Opcodes.FLOAT, Opcodes.FLOAT, Opcodes.FLOAT,
                Opcodes.FLOAT, "java/util/List"}, 0, new Object[0]));
        code.insert(empty);
        node.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, BATCHED, "Z", null, null);
        return "one draw per list of faces, not per face";
    }

    /**
     * <pre>
     *     buffer.begin(...);
     *     if (!graft$addKept(buffer, model, color, stack)) {
     *         for (...) this.renderQuads(...); this.renderQuads(...);
     *         graft$keep(buffer, model, color, stack);
     *     }
     *     tessellator.draw();
     * </pre>
     */
    private static String keepItemModels(ClassNode node) {
        MethodNode method = method(node, "func_175045_a", "(L" + MODEL + ";IL" + STACK + ";)V");
        InsnList code = method.instructions;
        AbstractInsnNode begin = only(method, WORLD_RENDERER, "func_181668_a");
        AbstractInsnNode draw = only(method, TESSELLATOR, "func_78381_a");
        AbstractInsnNode tessellator = previous(draw);
        AbstractInsnNode last = previous(tessellator);
        require(isCall(last, node.name, "func_175032_a"), "unexpected end of the faces");
        int out = variable(previous(previous(previous(begin))));
        // Set before the faces: this, model, color, stack, tessellator, buffer and two flags.
        require(variable(tessellator) == 4 && out == 5, "unexpected variables");
        int stores = 0;
        for (AbstractInsnNode insn = code.getFirst(); insn != begin; insn = insn.getNext()) {
            if (insn.getOpcode() == Opcodes.ISTORE) {
                require(((VarInsnNode)insn).var == 6 + stores++, "unexpected variables");
            }
        }
        require(stores == 2, "unexpected variables");

        LabelNode kept = new LabelNode();
        InsnList add = itemCall(node, ADD_KEPT, "Z");
        add.add(new JumpInsnNode(Opcodes.IFNE, kept));
        code.insert(begin, add);
        InsnList keep = itemCall(node, KEEP, "V");
        keep.add(kept);
        keep.add(new FrameNode(Opcodes.F_NEW, 8, new Object[] {node.name, MODEL, Opcodes.INTEGER, STACK, TESSELLATOR,
                WORLD_RENDERER, Opcodes.INTEGER, Opcodes.INTEGER}, 0, new Object[0]));
        // The loop's variables are not there on the way past it; nothing after it may count on them.
        for (AbstractInsnNode insn = tessellator; insn != null; insn = insn.getNext()) {
            require(!(insn instanceof VarInsnNode) || ((VarInsnNode)insn).var < 8, "a variable of the loop is used after it");
            if (insn instanceof FrameNode && ((FrameNode)insn).local.size() > 8) {
                ((FrameNode)insn).local = new ArrayList<>(((FrameNode)insn).local.subList(0, 8));
            }
        }
        code.insert(last, keep);

        node.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, KEPT_OFF, "Z", null, null);
        itemFlags(node);
        itemMethod(node, ADD_KEPT, "add", "Z");
        itemMethod(node, KEEP, "keep", "V");
        return "finished item models are kept";
    }

    private static final String MODEL = "net/minecraft/client/resources/model/IBakedModel";
    private static final String STACK = "net/minecraft/item/ItemStack";

    private static InsnList itemCall(ClassNode node, String name, String result) {
        InsnList call = new InsnList();
        call.add(new VarInsnNode(Opcodes.ALOAD, 0));
        call.add(new VarInsnNode(Opcodes.ALOAD, 5));
        call.add(new VarInsnNode(Opcodes.ALOAD, 1));
        call.add(new VarInsnNode(Opcodes.ILOAD, 2));
        call.add(new VarInsnNode(Opcodes.ALOAD, 3));
        call.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, node.name, name, "(L" + WORLD_RENDERER + ";L" + MODEL + ";IL"
                + STACK + ";)" + result, false));
        return call;
    }

    /** 1 = leave it to the game (shaders, several textures, glowing faces, 3D glasses), 2 = with OptiFine's custom colours. */
    private static void itemFlags(ClassNode node) {
        MethodVisitor code = node.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC, ITEM_FLAGS, "(L" + WORLD_RENDERER
                + ";)I", null, null);
        Label off = new Label();
        Label plain = new Label();
        code.visitCode();
        code.visitMethodInsn(Opcodes.INVOKESTATIC, "Config", "isShaders", "()Z", false);
        code.visitJumpInsn(Opcodes.IFNE, off);
        code.visitVarInsn(Opcodes.ALOAD, 1);
        code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, WORLD_RENDERER, "isMultiTexture", "()Z", false);
        code.visitJumpInsn(Opcodes.IFNE, off);
        code.visitVarInsn(Opcodes.ALOAD, 1);
        code.visitFieldInsn(Opcodes.GETFIELD, WORLD_RENDERER, "animatedSprites", "Ljava/util/BitSet;");
        code.visitJumpInsn(Opcodes.IFNONNULL, off);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitFieldInsn(Opcodes.GETFIELD, node.name, "renderModelEmissive", "Z");
        code.visitJumpInsn(Opcodes.IFNE, off);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitFieldInsn(Opcodes.GETFIELD, node.name, "renderModelHasEmissive", "Z");
        code.visitJumpInsn(Opcodes.IFNE, off);
        code.visitFieldInsn(Opcodes.GETSTATIC, "net/minecraft/client/renderer/EntityRenderer", "field_78517_a", "Z");
        code.visitJumpInsn(Opcodes.IFNE, off);
        code.visitMethodInsn(Opcodes.INVOKESTATIC, "Config", "isCustomColors", "()Z", false);
        code.visitJumpInsn(Opcodes.IFEQ, plain);
        code.visitInsn(Opcodes.ICONST_2);
        code.visitInsn(Opcodes.IRETURN);
        code.visitLabel(plain);
        code.visitFrame(Opcodes.F_NEW, 2, new Object[] {node.name, WORLD_RENDERER}, 0, new Object[0]);
        code.visitInsn(Opcodes.ICONST_0);
        code.visitInsn(Opcodes.IRETURN);
        code.visitLabel(off);
        code.visitFrame(Opcodes.F_NEW, 2, new Object[] {node.name, WORLD_RENDERER}, 0, new Object[0]);
        code.visitInsn(Opcodes.ICONST_1);
        code.visitInsn(Opcodes.IRETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
    }

    /** Calls Graft's ItemModels; on the first error (a Graft without it) never again, and the game does it all. */
    private static void itemMethod(ClassNode node, String name, String target, String result) {
        String arguments = "(L" + WORLD_RENDERER + ";L" + MODEL + ";IL" + STACK + ";";
        Object[] locals = {node.name, WORLD_RENDERER, MODEL, Opcodes.INTEGER, STACK};
        boolean answers = result.equals("Z");
        MethodVisitor code = node.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC, name, arguments + ")" + result, null, null);
        Label start = new Label();
        Label end = new Label();
        Label failed = new Label();
        Label off = new Label();
        code.visitCode();
        code.visitTryCatchBlock(start, end, failed, "java/lang/Throwable");
        code.visitFieldInsn(Opcodes.GETSTATIC, node.name, KEPT_OFF, "Z");
        code.visitJumpInsn(Opcodes.IFNE, off);
        code.visitLabel(start);
        code.visitVarInsn(Opcodes.ALOAD, 1);
        code.visitVarInsn(Opcodes.ALOAD, 2);
        code.visitVarInsn(Opcodes.ILOAD, 3);
        code.visitVarInsn(Opcodes.ALOAD, 4);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitVarInsn(Opcodes.ALOAD, 1);
        code.visitMethodInsn(Opcodes.INVOKESPECIAL, node.name, ITEM_FLAGS, "(L" + WORLD_RENDERER + ";)I", false);
        code.visitMethodInsn(Opcodes.INVOKESTATIC, KEPT, target, arguments + "I)" + result, false);
        code.visitLabel(end);
        code.visitInsn(answers ? Opcodes.IRETURN : Opcodes.RETURN);
        code.visitLabel(failed);
        code.visitFrame(Opcodes.F_NEW, 5, locals, 1, new Object[] {"java/lang/Throwable"});
        code.visitInsn(Opcodes.ICONST_1);
        code.visitFieldInsn(Opcodes.PUTSTATIC, node.name, KEPT_OFF, "Z");
        code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Throwable", "printStackTrace", "()V", false);
        code.visitLabel(off);
        code.visitFrame(Opcodes.F_NEW, 5, locals, 0, new Object[0]);
        if (answers) {
            code.visitInsn(Opcodes.ICONST_0);
        }
        code.visitInsn(answers ? Opcodes.IRETURN : Opcodes.RETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
    }

    // ---- items in item frames ----

    /**
     * <pre>
     *     EntityItem entity = new EntityItem(frame.worldObj, 0.0, 0.0, 0.0, stack);
     *     Item item = entity.getEntityItem().getItem(); ... entity.hoverStart = 0.0F; ...
     * </pre>
     * The entity hands back the very stack it was given, so the stack takes its place wherever the entity is asked for
     * it. Nothing else may be done with the entity.
     */
    private static String useFrameItem(ClassNode node) {
        MethodNode method = method(node, "func_82402_b", "(Lnet/minecraft/entity/item/EntityItemFrame;)V");
        InsnList code = method.instructions;
        AbstractInsnNode init = only(method, ITEM_ENTITY, "<init>");
        require(("(L" + WORLD + ";DDDL" + STACK + ";)V").equals(((MethodInsnNode)init).desc), "unexpected item entity");
        AbstractInsnNode stack = previous(init);
        AbstractInsnNode insn = stack;
        for (int i = 0; i < 3; ++i) {
            insn = previous(insn);
            require(insn.getOpcode() == Opcodes.DCONST_0, "unexpected item entity");
        }
        insn = previous(insn);
        require(insn.getOpcode() == Opcodes.GETFIELD && isLoad(previous(insn), Opcodes.ALOAD, 1), "unexpected item entity");
        insn = previous(previous(insn));
        AbstractInsnNode first = previous(insn);
        AbstractInsnNode store = next(init);
        require(insn.getOpcode() == Opcodes.DUP && isType(first, Opcodes.NEW, ITEM_ENTITY)
                && store.getOpcode() == Opcodes.ASTORE, "unexpected item entity");
        int entity = ((VarInsnNode)store).var;
        int item = variable(stack);
        int asked = 0;
        for (insn = store.getNext(); insn != null; insn = insn.getNext()) {
            require(!isLoad(insn, Opcodes.ASTORE, entity) && !isLoad(insn, Opcodes.ASTORE, item), "another use of the variables");
            if (!isLoad(insn, Opcodes.ALOAD, entity)) {
                continue;
            }
            AbstractInsnNode use = next(insn);
            if (isCall(use, ITEM_ENTITY, "func_92059_d")) {
                ((VarInsnNode)insn).var = item;
                code.remove(use);
                ++asked;
            }
            else {
                AbstractInsnNode field = next(use);
                require(use.getOpcode() == Opcodes.FCONST_0 && field.getOpcode() == Opcodes.PUTFIELD
                        && "field_70290_d".equals(((FieldInsnNode)field).name), "another use of the item entity");
                AbstractInsnNode after = field.getNext();
                remove(code, insn, field);
                insn = after.getPrevious();
            }
        }
        require(asked > 0, "the item entity is not used");
        // The variable stays, with nothing in it: the frames after this name its type.
        remove(code, first, init);
        code.insertBefore(store, new InsnNode(Opcodes.ACONST_NULL));
        return "the item of a frame is drawn without an item entity";
    }

    // ---- tasks queued by other threads ----

    private static final String RUN_TASKS = "graft$runTasks";
    private static final String NEXT_TASK = "graft$nextTask";
    private static final String TASKS = "field_152351_aB";

    /**
     * <pre>
     *     synchronized (this.scheduledTasks) {
     *         while (!this.scheduledTasks.isEmpty()) Util.runTask(this.scheduledTasks.poll(), logger);
     *     }
     * </pre>
     * becomes {@code graft$runTasks(this.scheduledTasks, logger)}: the same tasks in the same order, each one run after
     * the lock is let go. The queue holds no null, so the null that poll gives means it is empty.
     */
    private static String freeTaskLock(ClassNode node) {
        MethodNode loop = method(node, "func_71411_J", "()V");
        InsnList code = loop.instructions;
        AbstractInsnNode run = only(loop, "net/minecraft/util/Util", "func_181617_a");
        AbstractInsnNode logger = previous(run);
        AbstractInsnNode cast = previous(logger);
        AbstractInsnNode poll = previous(cast);
        require(logger.getOpcode() == Opcodes.GETSTATIC && isType(cast, Opcodes.CHECKCAST, "java/util/concurrent/FutureTask")
                && isCall(poll, "java/util/Queue", "poll"), "unexpected task loop");
        AbstractInsnNode empty = previous(previous(previous(poll)));
        require(isTasks(previous(poll)) && empty.getOpcode() == Opcodes.IFNE && isCall(previous(empty), "java/util/Queue", "isEmpty")
                && isTasks(previous(previous(empty))), "unexpected task loop");
        AbstractInsnNode top = previous(previous(previous(empty)));
        AbstractInsnNode enter = previous(top);
        AbstractInsnNode keep = previous(enter);
        AbstractInsnNode dup = previous(keep);
        AbstractInsnNode first = previous(previous(dup));
        require(enter.getOpcode() == Opcodes.MONITORENTER && keep.getOpcode() == Opcodes.ASTORE && dup.getOpcode() == Opcodes.DUP
                && isTasks(previous(dup)) && isLoad(first, Opcodes.ALOAD, 0), "unexpected task lock");
        int lock = ((VarInsnNode)keep).var;
        AbstractInsnNode pop = next(run);
        AbstractInsnNode back = next(pop);
        AbstractInsnNode leave = next(next(back));
        AbstractInsnNode out = next(leave);
        require(pop.getOpcode() == Opcodes.POP && back.getOpcode() == Opcodes.GOTO && next(((JumpInsnNode)back).label) == top
                && isLoad(next(back), Opcodes.ALOAD, lock) && next(((JumpInsnNode)empty).label) == next(back)
                && leave.getOpcode() == Opcodes.MONITOREXIT && out.getOpcode() == Opcodes.GOTO, "unexpected end of the task lock");
        AbstractInsnNode handler = next(out); // store, load the lock, leave it, load, throw
        AbstractInsnNode last = next(next(next(next(handler))));
        require(handler.getOpcode() == Opcodes.ASTORE && isLoad(next(handler), Opcodes.ALOAD, lock)
                && next(next(handler)).getOpcode() == Opcodes.MONITOREXIT && last.getOpcode() == Opcodes.ATHROW
                && next(((JumpInsnNode)out).label) == next(last), "unexpected way out of the task lock");

        // Nothing else may lead into what is taken out, or to where it ends.
        java.util.Set<AbstractInsnNode> gone = new HashSet<AbstractInsnNode>();
        for (AbstractInsnNode insn = first; insn != next(last); insn = insn.getNext()) {
            gone.add(insn);
        }
        for (AbstractInsnNode insn = code.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof JumpInsnNode && !gone.contains(insn)) {
                require(!gone.contains(((JumpInsnNode)insn).label), "another way into the task loop");
            }
            require(!(insn instanceof org.objectweb.asm.tree.TableSwitchInsnNode)
                    && !(insn instanceof org.objectweb.asm.tree.LookupSwitchInsnNode), "a switch in the game loop");
        }
        for (java.util.Iterator<org.objectweb.asm.tree.TryCatchBlockNode> blocks = loop.tryCatchBlocks.iterator(); blocks.hasNext(); ) {
            org.objectweb.asm.tree.TryCatchBlockNode block = blocks.next();
            if (gone.contains(block.handler)) {
                require(gone.contains(block.start) && gone.contains(block.end), "a larger try block");
                blocks.remove();
            }
            else {
                require(!gone.contains(block.start) && !gone.contains(block.end), "another try block in the task loop");
            }
        }
        InsnList call = new InsnList();
        call.add(new VarInsnNode(Opcodes.ALOAD, 0));
        call.add(new FieldInsnNode(Opcodes.GETFIELD, MINECRAFT, TASKS, "Ljava/util/Queue;"));
        call.add(new FieldInsnNode(Opcodes.GETSTATIC, ((FieldInsnNode)logger).owner, ((FieldInsnNode)logger).name, ((FieldInsnNode)logger).desc));
        String descriptor = "(Ljava/util/Queue;" + ((FieldInsnNode)logger).desc + ")V";
        call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, MINECRAFT, RUN_TASKS, descriptor, false));
        code.insertBefore(first, call);
        for (AbstractInsnNode insn : gone) {
            if (insn.getOpcode() >= 0 || insn instanceof FrameNode) { // the frames belong to jumps that are gone
                code.remove(insn);
            }
        }

        int hidden = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC;
        String future = "java/util/concurrent/FutureTask";
        MethodVisitor all = node.visitMethod(hidden, RUN_TASKS, descriptor, null, null);
        Object[] locals = {"java/util/Queue", ((FieldInsnNode)logger).desc.substring(1, ((FieldInsnNode)logger).desc.length() - 1)};
        Label again = new Label();
        Label end = new Label();
        all.visitCode();
        all.visitLabel(again);
        all.visitFrame(Opcodes.F_NEW, 2, locals, 0, new Object[0]);
        all.visitVarInsn(Opcodes.ALOAD, 0);
        all.visitMethodInsn(Opcodes.INVOKESTATIC, MINECRAFT, NEXT_TASK, "(Ljava/util/Queue;)L" + future + ";", false);
        all.visitVarInsn(Opcodes.ASTORE, 2);
        all.visitVarInsn(Opcodes.ALOAD, 2);
        all.visitJumpInsn(Opcodes.IFNULL, end);
        all.visitVarInsn(Opcodes.ALOAD, 2);
        all.visitVarInsn(Opcodes.ALOAD, 1);
        all.visitMethodInsn(Opcodes.INVOKESTATIC, ((MethodInsnNode)run).owner, ((MethodInsnNode)run).name, ((MethodInsnNode)run).desc, false);
        all.visitInsn(Opcodes.POP);
        all.visitJumpInsn(Opcodes.GOTO, again);
        all.visitLabel(end);
        all.visitFrame(Opcodes.F_NEW, 3, new Object[] {locals[0], locals[1], future}, 0, new Object[0]);
        all.visitInsn(Opcodes.RETURN);
        all.visitMaxs(0, 0);
        all.visitEnd();

        MethodVisitor one = node.visitMethod(hidden, NEXT_TASK, "(Ljava/util/Queue;)L" + future + ";", null, null);
        Label start = new Label();
        Label stop = new Label();
        Label failed = new Label();
        Label failedEnd = new Label();
        one.visitCode();
        one.visitTryCatchBlock(start, stop, failed, null);
        one.visitTryCatchBlock(failed, failedEnd, failed, null);
        one.visitVarInsn(Opcodes.ALOAD, 0);
        one.visitInsn(Opcodes.MONITORENTER);
        one.visitLabel(start);
        one.visitVarInsn(Opcodes.ALOAD, 0);
        one.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Queue", "poll", "()Ljava/lang/Object;", true);
        one.visitTypeInsn(Opcodes.CHECKCAST, future);
        one.visitVarInsn(Opcodes.ALOAD, 0);
        one.visitInsn(Opcodes.MONITOREXIT);
        one.visitLabel(stop);
        one.visitInsn(Opcodes.ARETURN);
        one.visitLabel(failed);
        one.visitFrame(Opcodes.F_NEW, 1, new Object[] {"java/util/Queue"}, 1, new Object[] {"java/lang/Throwable"});
        one.visitVarInsn(Opcodes.ALOAD, 0);
        one.visitInsn(Opcodes.MONITOREXIT);
        one.visitLabel(failedEnd);
        one.visitInsn(Opcodes.ATHROW);
        one.visitMaxs(0, 0);
        one.visitEnd();
        return "queued tasks run without the queue's lock";
    }

    private static boolean isTasks(AbstractInsnNode insn) {
        return insn.getOpcode() == Opcodes.GETFIELD && MINECRAFT.equals(((FieldInsnNode)insn).owner) && TASKS.equals(((FieldInsnNode)insn).name)
                && isLoad(previous(insn), Opcodes.ALOAD, 0);
    }

    private static final String ADD_BUTTON = "graft$addButton";

    /**
     * <pre>
     *     initGui() { ...; graft$addButton(); }
     *     private void graft$addButton() {
     *         try { SettingsScreen.addTo(this, this.buttonList); }
     *         catch (Throwable error) { error.printStackTrace(); }   // a Graft without the screen: Video Settings as it was
     *     }
     * </pre>
     */
    private static String settingsButton(ClassNode node) {
        MethodNode init = null;
        for (MethodNode method : node.methods) {
            if (method.name.equals("func_73866_w_") && method.desc.equals("()V")) {
                init = method;
            }
        }
        require(init != null, "no initGui");
        int returns = 0;
        for (AbstractInsnNode insn : init.instructions.toArray()) {
            if (insn.getOpcode() == Opcodes.RETURN) {
                init.instructions.insertBefore(insn, new VarInsnNode(Opcodes.ALOAD, 0));
                init.instructions.insertBefore(insn, new MethodInsnNode(Opcodes.INVOKESPECIAL, node.name, ADD_BUTTON, "()V", false));
                ++returns;
            }
        }
        require(returns > 0, "initGui does not return");

        MethodVisitor code = node.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC, ADD_BUTTON, "()V", null, null);
        Label start = new Label();
        Label end = new Label();
        Label failed = new Label();
        code.visitCode();
        code.visitTryCatchBlock(start, end, failed, "java/lang/Throwable");
        code.visitLabel(start);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitFieldInsn(Opcodes.GETFIELD, node.name, "field_146292_n", "Ljava/util/List;");
        code.visitMethodInsn(Opcodes.INVOKESTATIC, SCREEN, "addTo", "(Ljava/lang/Object;Ljava/util/List;)V", false);
        code.visitLabel(end);
        code.visitInsn(Opcodes.RETURN);
        code.visitLabel(failed);
        code.visitFrame(Opcodes.F_SAME1, 0, null, 1, new Object[] {"java/lang/Throwable"});
        code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Throwable", "printStackTrace", "()V", false);
        code.visitInsn(Opcodes.RETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
        return "Graft Settings button in Video Settings";
    }

    // ---- flashing hearts ----

    /** Lunar's method is private: public static boolean graft$calmHearts() { return lunar$healthAnimation(); } */
    private static String shareHeartSetting(ClassNode node) {
        MethodNode setting = method(node, LUNAR_HEARTS, "()Z");
        require((setting.access & Opcodes.ACC_STATIC) != 0, LUNAR_HEARTS + " is not static");
        MethodVisitor code = node.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
                CALM_HEARTS, "()Z", null, null);
        code.visitCode();
        code.visitMethodInsn(Opcodes.INVOKESTATIC, node.name, LUNAR_HEARTS, "()Z", false);
        code.visitInsn(Opcodes.IRETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
        return "Lunar's Health Flashing setting available to Forge's hearts";
    }

    /**
     * What Lunar does to GuiIngame's hearts, for Forge's: the health before the hit counts as 0, so no lost heart is
     * drawn while the bar blinks.
     * <pre>
     *     int healthLast = graft$lastHealth(this.lastPlayerHealth);
     *     private static int graft$lastHealth(int health) {
     *         if (heartsOff) return health;
     *         try { return GuiIngame.graft$calmHearts() ? 0 : health; }
     *         catch (Throwable error) { heartsOff = true; return health; }   // the method was not added there
     *     }
     * </pre>
     */
    private static String calmHearts(ClassNode node) {
        MethodNode render = method(node, "renderHealth", "(II)V");
        AbstractInsnNode last = null;
        for (AbstractInsnNode insn = render.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            // The only field that goes into a variable as it is.
            if (insn.getOpcode() == Opcodes.GETFIELD && "I".equals(((FieldInsnNode)insn).desc)
                    && next(insn).getOpcode() == Opcodes.ISTORE) {
                require(last == null, "unexpected use of the last health");
                last = insn;
            }
        }
        require(last != null, "no last health");
        render.instructions.insert(last, new MethodInsnNode(Opcodes.INVOKESTATIC, node.name, LAST_HEALTH, "(I)I", false));

        int hidden = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC;
        node.visitField(hidden, HEARTS_OFF, "Z", null, null);
        MethodVisitor code = node.visitMethod(hidden, LAST_HEALTH, "(I)I", null, null);
        Label start = new Label();
        Label end = new Label();
        Label failed = new Label();
        Label same = new Label();
        code.visitCode();
        code.visitTryCatchBlock(start, end, failed, "java/lang/Throwable");
        code.visitFieldInsn(Opcodes.GETSTATIC, node.name, HEARTS_OFF, "Z");
        code.visitJumpInsn(Opcodes.IFNE, same);
        code.visitLabel(start);
        code.visitMethodInsn(Opcodes.INVOKESTATIC, HUD, CALM_HEARTS, "()Z", false);
        code.visitLabel(end);
        code.visitJumpInsn(Opcodes.IFEQ, same);
        code.visitInsn(Opcodes.ICONST_0);
        code.visitInsn(Opcodes.IRETURN);
        code.visitLabel(failed);
        code.visitFrame(Opcodes.F_SAME1, 0, null, 1, new Object[] {"java/lang/Throwable"});
        code.visitInsn(Opcodes.POP);
        code.visitInsn(Opcodes.ICONST_1);
        code.visitFieldInsn(Opcodes.PUTSTATIC, node.name, HEARTS_OFF, "Z");
        code.visitLabel(same);
        code.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        code.visitVarInsn(Opcodes.ILOAD, 0);
        code.visitInsn(Opcodes.IRETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
        return "lost hearts flash only when Lunar's Health Flashing setting says so";
    }

    /** Set when GameSettings could not be changed: the slider stays as it was, or a saved 260 would become a limit. */
    private static volatile boolean limitFileFailed;

    /** The largest value of the frame rate slider, which is what the game compares with to mean "unlimited". */
    private static String raiseLimit(ClassNode node) {
        require(!limitFileFailed, "GameSettings was not changed");
        for (MethodNode method : node.methods) {
            if (!method.name.equals("<clinit>")) {
                continue;
            }
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (!(insn instanceof LdcInsnNode) || !"options.framerateLimit".equals(((LdcInsnNode)insn).cst)) {
                    continue;
                }
                AbstractInsnNode next = insn;
                for (int i = 0; i < 8 && next != null; i++, next = next.getNext()) {
                    if (next instanceof LdcInsnNode && OLD_MAX.equals(((LdcInsnNode)next).cst)) {
                        ((LdcInsnNode)next).cst = NEW_MAX;
                        return "the frame rate limit goes up to 995, then unlimited";
                    }
                }
            }
        }
        throw new IllegalStateException("no frame rate limit of 260");
    }

    /** options.txt keeps 260 for unlimited; a limit of exactly 260 is written as 261. */
    private static String keepLimitFile(ClassNode node) {
        limitFileFailed = true; // until the end of this method
        int loads = 0;
        int saves = 0;
        for (MethodNode method : node.methods) {
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (isCall(insn, "java/lang/Integer", "parseInt") && isLimit(insn.getNext(), Opcodes.PUTFIELD)) {
                    method.instructions.insert(insn, new MethodInsnNode(Opcodes.INVOKESTATIC, node.name, LOAD_LIMIT, "(I)I", false));
                    ++loads;
                }
                else if (insn instanceof LdcInsnNode && "maxFps:".equals(((LdcInsnNode)insn).cst)) {
                    AbstractInsnNode next = insn;
                    for (int i = 0; i < 6 && next != null && !isLimit(next, Opcodes.GETFIELD); i++) {
                        next = next.getNext();
                    }
                    if (isLimit(next, Opcodes.GETFIELD)) {
                        method.instructions.insert(next, new MethodInsnNode(Opcodes.INVOKESTATIC, node.name, SAVE_LIMIT, "(I)I", false));
                        ++saves;
                    }
                }
            }
        }
        require(loads > 0 && saves == 1, "maxFps is read in " + loads + " and written in " + saves + " places");

        limitMethod(node, LOAD_LIMIT, true);
        limitMethod(node, SAVE_LIMIT, false);
        limitFileFailed = false;
        return "maxFps:260 stays the word for unlimited (" + loads + " reads, " + saves + " write)";
    }

    /** load: 260 becomes the slider's maximum. save: the maximum becomes 260, and 260 becomes 261. */
    private static void limitMethod(ClassNode node, String name, boolean load) {
        MethodVisitor code = node.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, name, "(I)I", null, null);
        Label notMax = new Label();
        Label same = new Label();
        code.visitCode();
        code.visitVarInsn(Opcodes.ILOAD, 0);
        if (load) {
            code.visitIntInsn(Opcodes.SIPUSH, 260);
            code.visitJumpInsn(Opcodes.IF_ICMPNE, same);
            limitMax(code);
            code.visitInsn(Opcodes.IRETURN);
        }
        else {
            limitMax(code);
            code.visitJumpInsn(Opcodes.IF_ICMPNE, notMax);
            code.visitIntInsn(Opcodes.SIPUSH, 260);
            code.visitInsn(Opcodes.IRETURN);
            code.visitLabel(notMax);
            code.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
            code.visitVarInsn(Opcodes.ILOAD, 0);
            code.visitIntInsn(Opcodes.SIPUSH, 260);
            code.visitJumpInsn(Opcodes.IF_ICMPNE, same);
            code.visitIntInsn(Opcodes.SIPUSH, 261);
            code.visitInsn(Opcodes.IRETURN);
        }
        code.visitLabel(same);
        code.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        code.visitVarInsn(Opcodes.ILOAD, 0);
        code.visitInsn(Opcodes.IRETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
    }

    private static void limitMax(MethodVisitor code) {
        code.visitFieldInsn(Opcodes.GETSTATIC, OPTIONS, "FRAMERATE_LIMIT", "L" + OPTIONS + ";");
        code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, OPTIONS, "func_148267_f", "()F", false);
        code.visitInsn(Opcodes.F2I);
    }

    private static boolean isLimit(AbstractInsnNode insn, int opcode) {
        return insn instanceof FieldInsnNode && insn.getOpcode() == opcode && LIMIT_FIELD.equals(((FieldInsnNode)insn).name);
    }

    // ---- shaders built without OpenGL 2.1 ----

    /** OpenGlHelper: the four constants, at the end of its setup. They are the same for GL 2.1 and the ARB extensions. */
    private static String nameShaderKinds(ClassNode node) {
        for (String name : SHADER_FIELDS) {
            boolean found = false;
            for (FieldNode field : node.fields) {
                found |= name.equals(field.name) && "I".equals(field.desc)
                        && (field.access & (Opcodes.ACC_STATIC | Opcodes.ACC_FINAL)) == Opcodes.ACC_STATIC;
            }
            require(found, "no " + name);
        }
        MethodNode setup = method(node, GL_SETUP, "()V");
        int ends = 0;
        for (AbstractInsnNode insn = setup.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() != Opcodes.RETURN) {
                continue;
            }
            InsnList code = new InsnList();
            for (int i = 0; i < SHADER_FIELDS.length; i++) {
                code.add(new LdcInsnNode(SHADER_VALUES[i]));
                code.add(new FieldInsnNode(Opcodes.PUTSTATIC, node.name, SHADER_FIELDS[i], "I"));
            }
            setup.instructions.insertBefore(insn, code);
            ++ends;
        }
        require(ends > 0, GL_SETUP + " has no end");
        return "shader kinds and states have their names without OpenGL 2.1 too";
    }

    /** ShaderLinkHelper: the one instance exists from the start. Minecraft makes it only with shaders supported. */
    private static String makeLinkHelper(ClassNode node) {
        method(node, NEW_LINK_HELPER, "()V");
        MethodNode start = method(node, "<clinit>", "()V");
        int ends = 0;
        for (AbstractInsnNode insn = start.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() == Opcodes.RETURN) {
                start.instructions.insertBefore(insn, new MethodInsnNode(Opcodes.INVOKESTATIC, node.name, NEW_LINK_HELPER, "()V", false));
                ++ends;
            }
        }
        require(ends > 0, "<clinit> has no end");
        return "made at the start, not only with OpenGL 2.1";
    }

    // ---- instruction matching ----

    /** The method's code (without line numbers and frames) has to be exactly what this number was taken from. */
    private static void requireCode(MethodNode method, int expected) {
        List<Object> code = new ArrayList<Object>();
        List<AbstractInsnNode> real = new ArrayList<AbstractInsnNode>();
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() >= 0) {
                real.add(insn);
            }
        }
        for (AbstractInsnNode insn : real) {
            code.add(insn.getOpcode());
            if (insn instanceof VarInsnNode) {
                code.add(((VarInsnNode)insn).var);
            }
            else if (insn instanceof IntInsnNode) {
                code.add(((IntInsnNode)insn).operand);
            }
            else if (insn instanceof LdcInsnNode) {
                code.add(((LdcInsnNode)insn).cst.toString());
            }
            else if (insn instanceof TypeInsnNode) {
                code.add(((TypeInsnNode)insn).desc);
            }
            else if (insn instanceof FieldInsnNode) {
                code.add(((FieldInsnNode)insn).owner + '.' + ((FieldInsnNode)insn).name);
            }
            else if (insn instanceof MethodInsnNode) {
                code.add(((MethodInsnNode)insn).owner + '.' + ((MethodInsnNode)insn).name + ((MethodInsnNode)insn).desc);
            }
            else if (insn instanceof JumpInsnNode) {
                code.add(real.indexOf(next(((JumpInsnNode)insn).label)));
            }
            else {
                require(insn instanceof InsnNode, "unexpected code in " + method.name);
            }
        }
        require(code.hashCode() == expected, "other code in " + method.name + " (" + code.hashCode() + ')');
    }

    private static MethodNode renderEntities(ClassNode node) {
        for (MethodNode method : node.methods) {
            if (RENDER_ENTITIES.equals(method.name) && method.desc.endsWith("F)V")) {
                return method;
            }
        }
        throw new IllegalStateException("no " + RENDER_ENTITIES);
    }

    private static MethodNode method(ClassNode node, String name, String descriptor) {
        for (MethodNode method : node.methods) {
            if (name.equals(method.name) && descriptor.equals(method.desc)) {
                return method;
            }
        }
        throw new IllegalStateException("no " + name);
    }

    /** The instruction before this one, past labels, line numbers and frames; a NOP at the start of the method. */
    private static AbstractInsnNode previous(AbstractInsnNode insn) {
        AbstractInsnNode result = insn.getPrevious();
        while (result != null && result.getOpcode() < 0) {
            result = result.getPrevious();
        }
        return result == null ? new InsnNode(Opcodes.NOP) : result;
    }

    private static AbstractInsnNode first(MethodNode method) {
        AbstractInsnNode insn = method.instructions.getFirst();
        return insn == null || insn.getOpcode() >= 0 ? insn : next(insn);
    }

    private static AbstractInsnNode next(AbstractInsnNode insn) {
        AbstractInsnNode result = insn.getNext();
        while (result != null && result.getOpcode() < 0) {
            result = result.getNext();
        }
        return result == null ? new InsnNode(Opcodes.NOP) : result;
    }

    private static void remove(InsnList instructions, AbstractInsnNode first, AbstractInsnNode last) {
        AbstractInsnNode insn = first;
        while (true) {
            AbstractInsnNode following = insn.getNext();
            boolean done = insn == last;
            if (insn.getOpcode() >= 0) {
                instructions.remove(insn);
            }
            if (done) {
                return;
            }
            insn = following;
        }
    }

    private static boolean isLoad(AbstractInsnNode insn, int opcode, int slot) {
        return insn.getOpcode() == opcode && ((VarInsnNode)insn).var == slot;
    }

    private static boolean isType(AbstractInsnNode insn, int opcode, String type) {
        return insn.getOpcode() == opcode && type.equals(((TypeInsnNode)insn).desc);
    }

    private static boolean isCall(AbstractInsnNode insn, String owner, String name) {
        return insn instanceof MethodInsnNode && owner.equals(((MethodInsnNode)insn).owner)
                && name.equals(((MethodInsnNode)insn).name);
    }

    private static boolean isReflectorField(AbstractInsnNode insn, String name) {
        return insn.getOpcode() == Opcodes.GETSTATIC && REFLECTOR.equals(((FieldInsnNode)insn).owner)
                && name.equals(((FieldInsnNode)insn).name);
    }

    private static void require(boolean condition, String problem) {
        if (!condition) {
            throw new IllegalStateException(problem);
        }
    }
}
