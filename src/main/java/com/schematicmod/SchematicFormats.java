package com.schematicmod;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/** Reads .schem (Sponge v2/v3), .litematic and vanilla structure .nbt into a dense block array. */
public final class SchematicFormats {
	private SchematicFormats() {}

	public static final long MAX_VOLUME = 100_000_000L;

	/** Dense schematic: data index = (y * sz + z) * sx + x, values index into palette (blockstate strings). */
	public static final class Raw {
		public final int sx, sy, sz;
		public final String[] palette;
		public final char[] data;
		public final List<Tile> tiles = new ArrayList<>();
		public final List<Ent> entities = new ArrayList<>();

		Raw(int sx, int sy, int sz, String[] palette, char[] data) {
			this.sx = sx; this.sy = sy; this.sz = sz; this.palette = palette; this.data = data;
		}
	}

	/** A block entity's saved data, at a cell of the schematic. */
	public record Tile(int x, int y, int z, Map<String, Object> nbt) {}

	/** An entity, at a position relative to the schematic's min corner. */
	public record Ent(double x, double y, double z, Map<String, Object> nbt) {}

	private static void addEntity(Raw raw, Object pos, Map<String, Object> nbt, double dx, double dy, double dz) {
		List<Object> p = Nbt.list(pos);
		if (p.size() < 3 || Nbt.s(nbt.get("id")).isEmpty()) return;
		raw.entities.add(new Ent(d(p.get(0)) + dx, d(p.get(1)) + dy, d(p.get(2)) + dz, nbt));
	}

	private static double d(Object o) {
		return o instanceof Number n ? n.doubleValue() : 0;
	}

	/** Sponge entries keep their data either inline (v2) or under "Data" (v3), and call the id "Id". */
	private static Map<String, Object> spongeData(Map<String, Object> entry) {
		Map<String, Object> out = new LinkedHashMap<>(entry.containsKey("Data") ? Nbt.map(entry.get("Data")) : entry);
		if (entry.containsKey("Id")) out.put("id", entry.get("Id"));
		return out;
	}

	public static Raw parse(Path path) throws IOException {
		Map<String, Object> root = Nbt.read(path);
		if (root.containsKey("Regions")) return litematic(root);
		if (root.containsKey("Schematic") || root.containsKey("BlockData")) return sponge(root);
		if (root.containsKey("blocks") && root.containsKey("palette")) return vanilla(root);
		if (root.containsKey("Blocks") && root.containsKey("Materials")) {
			throw new IOException("Old MCEdit .schematic files are not supported - convert to .schem or .litematic first");
		}
		throw new IOException("Unrecognised schematic format");
	}

	private static void checkVolume(long x, long y, long z) throws IOException {
		if (x <= 0 || y <= 0 || z <= 0) throw new IOException("Schematic has an empty size");
		if (x * y * z > MAX_VOLUME) throw new IOException("Schematic is too large (" + x + "x" + y + "x" + z + ")");
	}

	// ---- Sponge .schem (v2 and v3) ----
	private static Raw sponge(Map<String, Object> root) throws IOException {
		Map<String, Object> s = root.containsKey("Schematic") ? Nbt.map(root.get("Schematic")) : root;
		int w = Nbt.i(s.get("Width")) & 0xFFFF;
		int h = Nbt.i(s.get("Height")) & 0xFFFF;
		int l = Nbt.i(s.get("Length")) & 0xFFFF;
		checkVolume(w, h, l);
		Map<String, Object> blocks = s.containsKey("Blocks") ? Nbt.map(s.get("Blocks")) : s;
		Map<String, Object> pal = Nbt.map(blocks.get("Palette"));
		Object dataObj = blocks.containsKey("Data") ? blocks.get("Data") : blocks.get("BlockData");
		if (!(dataObj instanceof byte[])) throw new IOException("Schematic has no block data");
		byte[] bytes = (byte[]) dataObj;

		int max = 0;
		for (Object v : pal.values()) max = Math.max(max, Nbt.i(v));
		String[] palette = new String[max + 1];
		Arrays.fill(palette, "minecraft:air");
		for (Map.Entry<String, Object> e : pal.entrySet()) palette[Nbt.i(e.getValue())] = e.getKey();

		int vol = w * h * l;
		char[] data = new char[vol];
		int pos = 0;
		for (int i = 0; i < vol; i++) {
			int v = 0, shift = 0;
			while (true) {
				if (pos >= bytes.length) throw new IOException("Block data is truncated");
				int b = bytes[pos++];
				v |= (b & 0x7F) << shift;
				if ((b & 0x80) == 0) break;
				shift += 7;
			}
			data[i] = (char) v;
		}
		Raw raw = new Raw(w, h, l, palette, data);

		Object bes = blocks.containsKey("BlockEntities") ? blocks.get("BlockEntities") : blocks.get("TileEntities");
		for (Object o : Nbt.list(bes)) {
			Map<String, Object> e = Nbt.map(o);
			if (e.get("Pos") instanceof int[] p && p.length >= 3) raw.tiles.add(new Tile(p[0], p[1], p[2], spongeData(e)));
		}
		int[] off = s.get("Offset") instanceof int[] a && a.length >= 3 ? a : new int[3];
		for (Object o : Nbt.list(s.get("Entities"))) {
			Map<String, Object> e = Nbt.map(o);
			List<Object> p = Nbt.list(e.get("Pos"));
			if (p.size() < 3) continue;
			// some writers store positions relative to the schematic, others in original world coordinates
			boolean relative = near(d(p.get(0)), w) && near(d(p.get(1)), h) && near(d(p.get(2)), l);
			addEntity(raw, p, spongeData(e), relative ? 0 : -off[0], relative ? 0 : -off[1], relative ? 0 : -off[2]);
		}
		return raw;
	}

	private static boolean near(double v, int size) {
		return v >= -2 && v <= size + 2;
	}

	// ---- Vanilla structure .nbt ----
	private static Raw vanilla(Map<String, Object> root) throws IOException {
		List<Object> size = Nbt.list(root.get("size"));
		if (size.size() < 3) throw new IOException("Structure has no size");
		int sx = Nbt.i(size.get(0)), sy = Nbt.i(size.get(1)), sz = Nbt.i(size.get(2));
		checkVolume(sx, sy, sz);
		List<Object> pal = Nbt.list(root.get("palette"));
		String[] palette = new String[pal.size() + 1];
		for (int i = 0; i < pal.size(); i++) palette[i] = stateString(Nbt.map(pal.get(i)));
		palette[palette.length - 1] = "minecraft:air";
		char[] data = new char[sx * sy * sz];
		Arrays.fill(data, (char) (palette.length - 1));
		Raw raw = new Raw(sx, sy, sz, palette, data);
		for (Object o : Nbt.list(root.get("blocks"))) {
			Map<String, Object> b = Nbt.map(o);
			List<Object> p = Nbt.list(b.get("pos"));
			if (p.size() < 3) continue;
			int x = Nbt.i(p.get(0)), y = Nbt.i(p.get(1)), z = Nbt.i(p.get(2));
			if (x < 0 || y < 0 || z < 0 || x >= sx || y >= sy || z >= sz) continue;
			data[(y * sz + z) * sx + x] = (char) Nbt.i(b.get("state"));
			if (b.containsKey("nbt")) raw.tiles.add(new Tile(x, y, z, Nbt.map(b.get("nbt"))));
		}
		for (Object o : Nbt.list(root.get("entities"))) {
			Map<String, Object> e = Nbt.map(o);
			addEntity(raw, e.get("pos"), Nbt.map(e.get("nbt")), 0, 0, 0);
		}
		return raw;
	}

	// ---- Litematica .litematic ----
	private static Raw litematic(Map<String, Object> root) throws IOException {
		Map<String, Object> regions = Nbt.map(root.get("Regions"));
		if (regions.isEmpty()) throw new IOException("Litematic has no regions");

		// Pass 1: global bounds
		int gminX = Integer.MAX_VALUE, gminY = Integer.MAX_VALUE, gminZ = Integer.MAX_VALUE;
		int gmaxX = Integer.MIN_VALUE, gmaxY = Integer.MIN_VALUE, gmaxZ = Integer.MIN_VALUE;
		for (Object ro : regions.values()) {
			Map<String, Object> r = Nbt.map(ro);
			Map<String, Object> pos = Nbt.map(r.get("Position"));
			Map<String, Object> size = Nbt.map(r.get("Size"));
			int[] mn = new int[3], mx = new int[3];
			String[] k = {"x", "y", "z"};
			for (int a = 0; a < 3; a++) {
				int p = Nbt.i(pos.get(k[a])), sz = Nbt.i(size.get(k[a]));
				mn[a] = sz < 0 ? p + sz + 1 : p;
				mx[a] = mn[a] + Math.abs(sz) - 1;
			}
			gminX = Math.min(gminX, mn[0]); gminY = Math.min(gminY, mn[1]); gminZ = Math.min(gminZ, mn[2]);
			gmaxX = Math.max(gmaxX, mx[0]); gmaxY = Math.max(gmaxY, mx[1]); gmaxZ = Math.max(gmaxZ, mx[2]);
		}
		long gsx = (long) gmaxX - gminX + 1, gsy = (long) gmaxY - gminY + 1, gsz = (long) gmaxZ - gminZ + 1;
		checkVolume(gsx, gsy, gsz);
		int sx = (int) gsx, sy = (int) gsy, sz = (int) gsz;

		LinkedHashMap<String, Integer> uni = new LinkedHashMap<>();
		uni.put("minecraft:air", 0);
		char[] data = new char[sx * sy * sz]; // zero = air

		List<Tile> tiles = new ArrayList<>();
		Raw extras = new Raw(sx, sy, sz, new String[0], new char[0]); // collects entities

		// Pass 2: decode regions
		for (Object ro : regions.values()) {
			Map<String, Object> r = Nbt.map(ro);
			Map<String, Object> pos = Nbt.map(r.get("Position"));
			Map<String, Object> size = Nbt.map(r.get("Size"));
			int rsx = Nbt.i(size.get("x")), rsy = Nbt.i(size.get("y")), rsz = Nbt.i(size.get("z"));
			int ax = Math.abs(rsx), ay = Math.abs(rsy), az = Math.abs(rsz);
			int ox = (rsx < 0 ? Nbt.i(pos.get("x")) + rsx + 1 : Nbt.i(pos.get("x"))) - gminX;
			int oy = (rsy < 0 ? Nbt.i(pos.get("y")) + rsy + 1 : Nbt.i(pos.get("y"))) - gminY;
			int oz = (rsz < 0 ? Nbt.i(pos.get("z")) + rsz + 1 : Nbt.i(pos.get("z"))) - gminZ;

			// tile entities are relative to the region's min corner, entities to its "Position"
			for (Object o : Nbt.list(r.get("TileEntities"))) {
				Map<String, Object> e = Nbt.map(o);
				tiles.add(new Tile(Nbt.i(e.get("x")) + ox, Nbt.i(e.get("y")) + oy, Nbt.i(e.get("z")) + oz, e));
			}
			for (Object o : Nbt.list(r.get("Entities"))) {
				Map<String, Object> e = Nbt.map(o);
				addEntity(extras, e.get("Pos"), e, Nbt.i(pos.get("x")) - gminX,
						Nbt.i(pos.get("y")) - gminY, Nbt.i(pos.get("z")) - gminZ);
			}

			List<Object> pal = Nbt.list(r.get("BlockStatePalette"));
			if (pal.isEmpty()) continue;
			int[] remap = new int[pal.size()];
			for (int i = 0; i < pal.size(); i++) {
				String st = stateString(Nbt.map(pal.get(i)));
				Integer idx = uni.get(st);
				if (idx == null) {
					idx = uni.size();
					if (idx > 65535) throw new IOException("Too many different block states");
					uni.put(st, idx);
				}
				remap[i] = idx;
			}
			Object bs = r.get("BlockStates");
			if (!(bs instanceof long[])) continue;
			long[] longs = (long[]) bs;
			int bits = Math.max(2, 32 - Integer.numberOfLeadingZeros(pal.size() - 1));
			long total = (long) ax * ay * az;
			for (long i = 0; i < total; i++) {
				int v = readBits(longs, i * bits, bits);
				if (v >= remap.length) continue;
				int x = (int) (i % ax);
				int z = (int) ((i / ax) % az);
				int y = (int) (i / ((long) ax * az));
				data[((y + oy) * sz + (z + oz)) * sx + (x + ox)] = (char) remap[v];
			}
		}
		Raw raw = new Raw(sx, sy, sz, uni.keySet().toArray(new String[0]), data);
		raw.tiles.addAll(tiles);
		raw.entities.addAll(extras.entities);
		return raw;
	}

	private static int readBits(long[] a, long bitIndex, int n) {
		int w = (int) (bitIndex >>> 6);
		int off = (int) (bitIndex & 63);
		if (w >= a.length) return 0;
		long v = a[w] >>> off;
		if (off + n > 64 && w + 1 < a.length) v |= a[w + 1] << (64 - off);
		return (int) (v & ((1L << n) - 1));
	}

	static String stateString(Map<String, Object> entry) {
		String name = Nbt.s(entry.get("Name"));
		Map<String, Object> props = Nbt.map(entry.get("Properties"));
		if (props.isEmpty()) return name;
		StringBuilder sb = new StringBuilder(name).append('[');
		boolean first = true;
		for (Map.Entry<String, Object> e : props.entrySet()) {
			if (!first) sb.append(',');
			first = false;
			sb.append(e.getKey()).append('=').append(Nbt.s(e.getValue()));
		}
		return sb.append(']').toString();
	}
}
