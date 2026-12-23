package com.schematicmod;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.LightType;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.tinyfd.TinyFileDialogs;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

public final class SchematicManager {
	private SchematicManager() {}

	/** Same folder Litematica uses. */
	public static final Path DIR = FabricLoader.getInstance().getGameDir().resolve("schematics");
	private static final Path CONFIG = FabricLoader.getInstance().getConfigDir().resolve("schematicmod.json");
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final String[] EXT = {".schem", ".litematic", ".nbt", ".schematic"};
	public static final int[] DISTANCES = {64, 128, 256, 512};
	/** Max blocks drawn per frame for Low / Medium / High / Max quality. */
	public static final int[] BUDGETS = {40_000, 120_000, 350_000, Integer.MAX_VALUE};
	public static final String[] QUALITY_NAMES = {"Low", "Medium", "High", "Max"};
	/** Seconds each block takes to pop in. */
	public static final double POP = 0.35;

	static final class Config {
		String file;
		int x, y, z;
		int rotation;
		String dimension;
		boolean visible = true;
		int renderDistance = 128;
		int lightMode = 0;
		boolean hideTerrain = true;
		int quality = 2;
		int ver;
	}

	private static Config cfg = new Config();

	/** What the renderer draws. Only touched on the main thread (loader thread hands over via execute()). */
	public static volatile LoadedSchematic base;
	public static volatile LoadedSchematic current;
	public static String activeFile;
	public static int ox, oy, oz;
	public static int rotation;
	public static String dimension;
	public static boolean visible = true;
	public static int renderDistance = 128;
	/** 0 = simulated lighting, 1 = real world light, 2 = full bright */
	public static int lightMode = 0;
	public static boolean hideTerrain = true;
	public static int quality = 2;
	public static volatile String status = "";
	public static volatile boolean loading;

	/** Spawn (or, reversed, despawn) animation clock. */
	public static long animStartNanos;
	public static long animEndNanos;
	public static boolean animReverse;

	private static boolean restoreTried;
	private static int[] lastBox;
	private static java.util.BitSet lastOcc;
	/** Chunk sections (cx, cy, cz) still waiting to be re-meshed after the ghost box changed. */
	private static final ArrayDeque<int[]> pendingRebuild = new ArrayDeque<>();

	public static void init() {
		try { Files.createDirectories(DIR); } catch (IOException ignored) {}
		try {
			if (Files.exists(CONFIG)) {
				Config c = GSON.fromJson(Files.readString(CONFIG), Config.class);
				if (c != null) cfg = c;
			}
		} catch (Exception ignored) {}
		if (cfg.ver < 4) { // older configs: move to the new defaults once
			cfg.ver = 4;
			cfg.quality = 2;
			cfg.renderDistance = 128;
		}
		visible = cfg.visible;
		renderDistance = cfg.renderDistance > 0 ? cfg.renderDistance : 128;
		lightMode = cfg.lightMode >= 0 && cfg.lightMode <= 2 ? cfg.lightMode : 0;
		hideTerrain = cfg.hideTerrain;
		quality = cfg.quality >= 0 && cfg.quality < BUDGETS.length ? cfg.quality : 2;
	}

	public static void tick(MinecraftClient mc) {
		if (mc.world == null) {
			restoreTried = false;
			GhostBounds.clear();
			GhostExtras.clear();
			lastBox = null;
			lastOcc = null;
			pendingRebuild.clear();
			return;
		}
		tickWorldLight(mc);
		if (!restoreTried) {
			restoreTried = true;
			if (current == null && !loading && cfg.file != null && Files.exists(DIR.resolve(cfg.file))) {
				startLoad(cfg.file, cfg.x, cfg.y, cfg.z, cfg.rotation, cfg.dimension, false);
			}
		}
		updateHide(mc);
		drainRebuilds(mc);
	}

	/** Re-mesh a few sections per tick instead of the whole box at once (that was a big lag spike). */
	private static void drainRebuilds(MinecraftClient mc) {
		if (mc.worldRenderer == null) { pendingRebuild.clear(); return; }
		for (int n = 0; n < 4 && !pendingRebuild.isEmpty(); n++) {
			int[] c = pendingRebuild.poll();
			int x = c[0] << 4, y = c[1] << 4, z = c[2] << 4;
			mc.worldRenderer.scheduleBlockRenders(x, y, z, x + 15, y + 15, z + 15);
		}
	}

	public static void save() {
		cfg.file = activeFile;
		cfg.x = ox; cfg.y = oy; cfg.z = oz;
		cfg.rotation = rotation;
		cfg.dimension = dimension;
		cfg.visible = visible;
		cfg.renderDistance = renderDistance;
		cfg.lightMode = lightMode;
		cfg.hideTerrain = hideTerrain;
		cfg.quality = quality;
		cfg.ver = 4;
		try { Files.writeString(CONFIG, GSON.toJson(cfg)); } catch (IOException ignored) {}
	}

	/** Lists schematics in the schematics folder (the same one Litematica uses), including subfolders. */
	public static List<String> listFiles() {
		List<String> out = new ArrayList<>();
		try {
			Files.createDirectories(DIR);
			try (Stream<Path> s = Files.walk(DIR, 6)) {
				s.filter(Files::isRegularFile).forEach(p -> {
					String n = p.getFileName().toString();
					String l = n.toLowerCase(Locale.ROOT);
					for (String e : EXT) {
						if (l.endsWith(e)) {
							out.add(DIR.relativize(p).toString().replace('\\', '/'));
							break;
						}
					}
				});
			}
		} catch (IOException ignored) {}
		out.sort(String.CASE_INSENSITIVE_ORDER);
		return out;
	}

	/** Copies a file into the schematics folder. Returns the stored name, or null if the type is not supported. */
	public static String importFile(Path src) throws IOException {
		String n = src.getFileName().toString();
		String l = n.toLowerCase(Locale.ROOT);
		boolean ok = false;
		for (String e : EXT) if (l.endsWith(e)) ok = true;
		if (!ok) return null;
		Files.createDirectories(DIR);
		Path dst = DIR.resolve(n);
		if (!src.toAbsolutePath().normalize().equals(dst.toAbsolutePath().normalize())) {
			Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
		}
		return n;
	}

	/** Opens the system file picker. Returns the chosen paths (possibly empty). */
	public static List<String> browse() {
		List<String> out = new ArrayList<>();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			PointerBuffer filters = stack.mallocPointer(4);
			filters.put(stack.UTF8("*.schem")).put(stack.UTF8("*.litematic")).put(stack.UTF8("*.nbt")).put(stack.UTF8("*.schematic"));
			filters.flip();
			String r = TinyFileDialogs.tinyfd_openFileDialog("Choose schematic file(s)", "", filters, "Schematic files", true);
			if (r != null && !r.isEmpty()) out.addAll(Arrays.asList(r.split("\\|")));
		} catch (Throwable t) {
			status = "Couldn't open the file picker - drag files onto this menu instead.";
		}
		return out;
	}

	public static String currentDimension(ClientWorld w) {
		return w.getRegistryKey().getValue().toString();
	}

	public static boolean dimensionMatches(ClientWorld w) {
		return dimension == null || dimension.equals(currentDimension(w));
	}

	/** Load a file and put its corner at the player's feet. */
	public static void loadAtPlayer(String file) {
		MinecraftClient mc = MinecraftClient.getInstance();
		if (mc.player == null || mc.world == null) return;
		BlockPos p = mc.player.getBlockPos();
		startLoad(file, p.getX(), p.getY(), p.getZ(), 0, currentDimension(mc.world), true);
	}

	private static void startLoad(String file, int x, int y, int z, int rot, String dim, boolean forceShow) {
		if (loading) return;
		loading = true;
		status = "Loading " + file + " ...";
		Thread t = new Thread(() -> {
			try {
				LoadedSchematic s = SchematicLoader.load(DIR.resolve(file));
				MinecraftClient.getInstance().execute(() -> {
					base = s;
					rotation = ((rot % 4) + 4) % 4;
					rebuildCurrent();
					activeFile = file;
					ox = x; oy = y; oz = z;
					dimension = dim;
					if (forceShow) visible = true;
					if (visible) startAnim(false);
					String msg = "Loaded " + file + " (" + s.sx + "x" + s.sy + "x" + s.sz + ", " + s.count + " blocks drawn, " + s.entities.size() + " entities)";
					if (s.unknownTypes > 0) msg += " - " + s.unknownTypes + " unknown block types skipped";
					if (s.skippedSpecial > 0) msg += " - " + s.skippedSpecial + " special block types (water, lava...) not drawn";
					status = msg;
					loading = false;
					save();
				});
			} catch (Throwable e) {
				String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
				MinecraftClient.getInstance().execute(() -> { status = "Failed to load " + file + ": " + m; loading = false; });
			}
		}, "schematic-loader");
		t.setDaemon(true);
		t.setPriority(Thread.MIN_PRIORITY);
		t.start();
	}

	private static void rebuildCurrent() {
		LoadedSchematic s = base;
		if (s == null) { current = null; return; }
		for (int i = 0; i < rotation; i++) s = s.rotate90();
		current = s;
	}

	public static void unload() {
		base = null; current = null; activeFile = null; dimension = null; rotation = 0;
		status = "Unloaded.";
		save();
	}

	public static void move(int dx, int dy, int dz) {
		ox += dx; oy += dy; oz += dz;
		save();
	}

	public static void moveToPlayer() {
		MinecraftClient mc = MinecraftClient.getInstance();
		if (mc.player == null || mc.world == null) return;
		BlockPos p = mc.player.getBlockPos();
		ox = p.getX(); oy = p.getY(); oz = p.getZ();
		dimension = currentDimension(mc.world);
		save();
	}

	public static void rotate() {
		if (base == null) return;
		rotation = (rotation + 1) % 4;
		rebuildCurrent();
		save();
	}

	// ---- animation ----

	public static double waveSeconds(LoadedSchematic s) {
		return Math.min(1.4, 0.6 + s.count / 80000.0);
	}

	public static double totalSeconds(LoadedSchematic s) {
		return waveSeconds(s) * 1.1 + POP;
	}

	public static void startAnim(boolean reverse) {
		LoadedSchematic s = current;
		if (s == null) return;
		animStartNanos = System.nanoTime();
		animReverse = reverse;
		// huge builds just appear: animating hundreds of thousands of blocks is what lags
		if (s.count > 150_000) { animEndNanos = animStartNanos; return; }
		animEndNanos = animStartNanos + (long) (totalSeconds(s) * 1e9);
	}

	/** Should the renderer draw anything right now (including while it is still animating away)? */
	public static boolean isDrawn() {
		if (current == null) return false;
		if (visible) return true;
		return animReverse && System.nanoTime() < animEndNanos;
	}

	public static void setVisible(boolean v) {
		if (v == visible) return;
		visible = v;
		if (current != null) startAnim(!v);
		save();
	}

	public static void toggleVisible() { setVisible(!visible); }

	// ---- display options ----

	public static void cycleDistance() {
		int idx = 0;
		for (int i = 0; i < DISTANCES.length; i++) if (DISTANCES[i] == renderDistance) idx = i;
		renderDistance = DISTANCES[(idx + 1) % DISTANCES.length];
		save();
	}

	public static void cycleQuality() {
		quality = (quality + 1) % BUDGETS.length;
		save();
	}

	public static void toggleHideTerrain() {
		hideTerrain = !hideTerrain;
		save();
	}

	public static void cycleLight() {
		lightMode = (lightMode + 1) % 3;
		save();
	}

	public static String lightLabel() {
		return lightMode == 0 ? "Sim" : lightMode == 1 ? "World" : "Bright";
	}

	// ---- hiding real terrain inside the ghost ----

	private static void updateHide(MinecraftClient mc) {
		LoadedSchematic s = current;
		int[] want = null;
		if (hideTerrain && s != null && visible && System.nanoTime() >= animEndNanos && dimensionMatches(mc.world)) {
			want = new int[]{ox, oy, oz, ox + s.sx - 1, oy + s.sy - 1, oz + s.sz - 1};
		}
		java.util.BitSet curOcc = (want == null || s == null) ? null : s.occ;
		if (Arrays.equals(want, lastBox) && curOcc == lastOcc) return;
		int[] old = lastBox;
		lastBox = want;
		lastOcc = curOcc;
		if (want == null || s == null) GhostBounds.clear();
		else GhostBounds.set(want, s.occ, s.sx, s.sz);
		if (mc.worldRenderer == null) return;
		int[] u;
		if (old == null) u = want;
		else if (want == null) u = old;
		else u = new int[]{Math.min(old[0], want[0]), Math.min(old[1], want[1]), Math.min(old[2], want[2]),
				Math.max(old[3], want[3]), Math.max(old[4], want[4]), Math.max(old[5], want[5])};
		if (u == null) return;
		List<int[]> secs = new ArrayList<>();
		for (int cx = u[0] >> 4; cx <= u[3] >> 4; cx++)
			for (int cy = u[1] >> 4; cy <= u[4] >> 4; cy++)
				for (int cz = u[2] >> 4; cz <= u[5] >> 4; cz++) secs.add(new int[]{cx, cy, cz});
		final int pcx = mc.player != null ? mc.player.getBlockX() >> 4 : 0;
		final int pcz = mc.player != null ? mc.player.getBlockZ() >> 4 : 0;
		secs.sort(Comparator.comparingInt(c -> (c[0] - pcx) * (c[0] - pcx) + (c[2] - pcz) * (c[2] - pcz)));
		pendingRebuild.addAll(secs);
	}

	/** In "World" lighting mode: sample the real world's light a slice of blocks at a time (about once a second overall). */
	private static void tickWorldLight(MinecraftClient mc) {
		LoadedSchematic s = current;
		if (s == null || lightMode != 1 || s.count == 0 || !dimensionMatches(mc.world)) return;
		if (s.worldLight == null) {
			s.worldLight = new int[s.count];
			for (int i = 0; i < s.count; i++) s.worldLight[i] = s.light != null ? s.light[i] : 0xF000F0;
		}
		ClientWorld w = mc.world;
		BlockPos.Mutable pos = new BlockPos.Mutable();
		int chunk = Math.min(s.count, Math.max(256, Math.min(4000, s.count / 60)));
		for (int k = 0; k < chunk; k++) {
			int i = s.worldCursor;
			s.worldCursor = (i + 1) % s.count;
			int x = ox + s.xs[i], y = oy + s.ys[i], z = oz + s.zs[i];
			pos.set(x, y, z);
			int sky = w.getLightLevel(LightType.SKY, pos);
			int blk = w.getLightLevel(LightType.BLOCK, pos);
			pos.set(x, y + 1, z);
			sky = Math.max(sky, w.getLightLevel(LightType.SKY, pos));
			blk = Math.max(blk, w.getLightLevel(LightType.BLOCK, pos));
			s.worldLight[i] = (sky << 20) | (blk << 4);
		}
	}
}
